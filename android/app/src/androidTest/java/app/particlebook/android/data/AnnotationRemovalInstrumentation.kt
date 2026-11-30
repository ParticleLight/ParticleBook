package app.particlebook.android.data

import android.app.Activity
import android.app.Instrumentation
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import app.particlebook.android.reader.html.HtmlTextExtractor
import app.particlebook.android.reader.text.TextImageBytes
import app.particlebook.android.ui.data.HtmlBundleManifest
import app.particlebook.android.ui.data.HtmlTreeEntry
import app.particlebook.android.ui.data.HtmlTreeSource
import app.particlebook.android.ui.data.copyHtmlTree
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
import java.util.UUID
import android.os.Bundle
import android.util.Log
import app.particlebook.android.reader.ReaderAnnotation
import app.particlebook.android.reader.ReaderAnnotationType
import app.particlebook.android.reader.ReaderLocator
import app.particlebook.android.ui.data.JsonLibraryIndexCodec
import app.particlebook.android.ui.data.LibraryCatalogBridge
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Native checks for annotation removal, identity, EPUB progress and isolated local HTML resources.
 *
 * Scope and safety:
 * - Creates an in-memory database (`SQLiteDatabase.create(null)`) and applies the production
 *   [LibrarySchema]; never touches LibraryRuntime, LibraryDatabaseProvider, the on-disk database,
 *   the shelf, or SharedPreferences.
 * - No AndroidX/JUnit dependency: SQL cases use only memory SQLite. The HTML case creates and
 *   removes one uniquely named cache directory, without reading user library files.
 *   Build with -PpbAnnotationRemovalTests=true to select it; AGP rewrites the manifest runner
 *   from testInstrumentationRunner. Run the resulting test APK explicitly:
 *     adb shell am instrument -w \
 *       app.particlebook.test/app.particlebook.android.data.AnnotationRemovalInstrumentation
 *
 * Contracts under test (locked by the implementation tasks):
 *   fun LibraryRepository.removeAnnotationsForBooks(ids: Set<Long>, deletedAt: Long): Int
 *   fun SqliteAnnotationStore.retireBooks(removed: List<BookRow>, remaining: List<BookRow>): Int
 * The DAO call must be a single transaction: chunked id binding, only rows with deleted_at IS
 * NULL, deleted_at and updated_at set to the same caller-supplied timestamp, idempotent, and a
 * failure in any chunk rolls back the whole call.
 *
 * The store resolves a UI book id through the current BookRow snapshot (`activeBooks`):
 * ui id -> stable key -> canonical books.id, and maps results back to the ui id.
 * `activeBooks` is nullable: null keeps the legacy raw-id mode, while the production runtime always
 * passes the committed catalog snapshot.
 * `retireBooks` purges the canonical ids of `removed` minus any canonical id still reachable from
 * a live alias in `remaining`; an unresolvable stable key is skipped and never guessed from the
 * raw row id. The retired set holds old ui ids only, so a re-import that reuses the canonical row
 * under a new ui id may still add annotations.
 */
class AnnotationRemovalInstrumentation : Instrumentation() {
    private data class Case(val name: String, val body: () -> Unit)

    private val runnerClass = "app.particlebook.android.data.AnnotationRemovalInstrumentation"

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        super.onStart()
        val cases = listOf(
            Case("chunkingOver1000Ids", ::chunkingOver1000Ids),
            Case("softDeleteTimestampsAndIsolation", ::softDeleteTimestampsAndIsolation),
            Case("idempotentAndEmptySets", ::idempotentAndEmptySets),
            Case("lateChunkAbortRollsBackWholeCall", ::lateChunkAbortRollsBackWholeCall),
            Case("outerTransactionAfterInnerFailure", ::outerTransactionAfterInnerFailure),
            Case("legacyRawModeWithoutSnapshot", ::legacyRawModeWithoutSnapshot),
            Case("coldStoreHidesSoftDeletedRows", ::coldStoreHidesSoftDeletedRows),
            Case("aliasWriteReadUsesCanonicalId", ::aliasWriteReadUsesCanonicalId),
            Case("retireSkipsLiveAlias", ::retireSkipsLiveAlias),
            Case("retireThenReimportReusesCanonical", ::retireThenReimportReusesCanonical),
            Case("retireThenPhysicalDeleteReimportUsesFreshRow", ::retireThenPhysicalDeleteReimportUsesFreshRow),
            Case("retireDoesNotGuessRawId", ::retireDoesNotGuessRawId),
            Case("snapshotAliasProtectsWhenRemainingIsEmpty", ::snapshotAliasProtectsWhenRemainingIsEmpty),
            Case("pinnedIdentitySurvivesCodecTagEnrichment", ::pinnedIdentitySurvivesCodecTagEnrichment),
            Case("schemaV1UpgradePreservesRowsAndAudit", ::schemaV1UpgradePreservesRowsAndAudit),
            Case("failedSchemaAuditRollsBackAlter", ::failedSchemaAuditRollsBackAlter),
            Case("schemaV1UpgradeKeepsSplitIdentityRows", ::schemaV1UpgradeKeepsSplitIdentityRows),
            Case("bookFractionRoundTripsThroughSqliteStore", ::bookFractionRoundTripsThroughSqliteStore),
            Case("htmlBundlePreservesImageAndColdManifest", ::htmlBundlePreservesImageAndColdManifest),
            Case("sweepKeepsSymlinkedStagingRoot", ::sweepKeepsSymlinkedStagingRoot),
            Case("sweepNestedSymlinkDoesNotFollowOutsideStage", ::sweepNestedSymlinkDoesNotFollowOutsideStage),
        )
        var passed = 0
        val failures = ArrayList<String>()
        for ((index, case) in cases.withIndex()) {
            val status = Bundle().apply {
                putString("class", runnerClass)
                putString("test", case.name)
                putInt("numtests", cases.size)
                putInt("current", index + 1)
            }
            sendStatus(1, status)
            var failure: Throwable? = null
            try {
                case.body()
            } catch (error: Throwable) {
                failure = error
            }
            if (failure == null) {
                passed++
                status.putString("stream", "PASS " + case.name + "\n")
                sendStatus(0, status)
            } else {
                val trace = Log.getStackTraceString(failure)
                failures += case.name + ": " + trace
                status.putString("stack", trace)
                status.putString("stream", "FAIL " + case.name + ": " + trace + "\n")
                sendStatus(-2, status)
            }
        }
        finish(if (failures.isEmpty()) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putInt("tests", cases.size)
            putInt("passed", passed)
            putInt("failed", failures.size)
            putString(
                "stream",
                "ANNOTATION_REMOVAL tests=" + cases.size + " passed=" + passed +
                    " failed=" + failures.size + "\n" + failures.joinToString("\n"),
            )
        })
    }

    // ------------------------------------------------------------------ cases

    /** >1000 ids must be bound in chunks inside one transaction, with an exact return count. */
    private fun chunkingOver1000Ids() = withDatabase { db, repo ->
        val total = 1203
        val untouched = 5001L
        seedBook(repo, untouched)
        for (id in 1L..total) {
            seedBook(repo, id)
            addHighlight(repo, id)
        }
        addHighlight(repo, untouched)

        val removed = repo.removeAnnotationsForBooks((1L..total).toSet(), DELETED_AT)

        check(removed == total) { "expected $total soft-deleted rows, got $removed" }
        check(activeCount(db) == 1L) { "only the untouched book may stay active, got " + activeCount(db) }
        check(activeCountForBook(db, untouched) == 1L) { "untouched book was modified" }
        check(softDeletedCount(db, DELETED_AT) == total.toLong()) {
            "deleted_at stamp mismatch: " + softDeletedCount(db, DELETED_AT)
        }
        check(repo.annotations(1L).isEmpty()) { "soft-deleted rows leaked through the repository filter" }
    }

    /** Timestamps, already-deleted rows, and books outside the id set must not change. */
    private fun softDeleteTimestampsAndIsolation() = withDatabase { db, repo ->
        val bookA = 2001L
        val bookB = 2002L
        seedBook(repo, bookA)
        seedBook(repo, bookB)
        val first = addHighlight(repo, bookA, createdAt = 10L, updatedAt = 10L)
        val second = addHighlight(repo, bookA, createdAt = 10L, updatedAt = 20L)
        val oldDeleted = addAnnotation(
            repo,
            AnnotationRow(
                bookId = bookA,
                kind = "highlight",
                locatorJson = LOCATOR,
                quote = "old",
                createdAt = 5L,
                updatedAt = 5L,
                deletedAt = 111L,
            ),
        )
        val bAnnotation = addHighlight(repo, bookB)

        val removed = repo.removeAnnotationsForBooks(setOf(bookA), DELETED_AT)

        check(removed == 2) { "expected 2 active rows for A, got $removed" }
        check(stampCount(db, first, DELETED_AT) == 1L) { "first row missing exact deleted_at/updated_at" }
        check(stampCount(db, second, DELETED_AT) == 1L) { "second row missing exact deleted_at/updated_at" }
        check(deletedAtOf(db, oldDeleted) == 111L) { "already-deleted row timestamp changed" }
        check(updatedAtOf(db, oldDeleted) == 5L) { "already-deleted row updated_at changed" }
        check(deletedAtOf(db, bAnnotation) == null) { "book B annotation was soft-deleted" }
        check(activeCountForBook(db, bookB) == 1L) { "book B lost its annotation" }
    }

    /** Repeat calls, empty sets, unknown ids, and known books without annotations are no-ops. */
    private fun idempotentAndEmptySets() = withDatabase { db, repo ->
        val ids = setOf(3001L, 3002L, 3003L)
        ids.forEach { id ->
            seedBook(repo, id)
            addHighlight(repo, id)
        }
        seedBook(repo, 3004L) // no annotation

        check(repo.removeAnnotationsForBooks(ids, DELETED_AT) == 3) { "first call count" }
        check(repo.removeAnnotationsForBooks(ids, DELETED_AT) == 0) { "second call must be idempotent" }
        check(repo.removeAnnotationsForBooks(emptySet(), DELETED_AT) == 0) { "empty set must be 0" }
        check(repo.removeAnnotationsForBooks(setOf(999_999L), DELETED_AT) == 0) { "unknown ids must be 0" }
        check(repo.removeAnnotationsForBooks(setOf(3004L), DELETED_AT) == 0) { "book without annotations must be 0" }
        check(softDeletedCount(db, DELETED_AT) == 3L) { "unexpected rows were touched" }
    }

    /**
     * Aborts after 500 row updates (inside the call, regardless of chunk order). The whole call must
     * roll back: zero rows deleted and zero updated_at changes. A design that commits per chunk
     * fails this case with 500 deleted rows.
     */
    private fun lateChunkAbortRollsBackWholeCall() = withDatabase { db, repo ->
        val total = 520
        for (id in 1L..total) {
            seedBook(repo, id)
            addHighlight(repo, id, createdAt = 1L, updatedAt = 1L)
        }
        installAbortTrigger(db)

        var thrown: Throwable? = null
        var returned: Int? = null
        try {
            returned = repo.removeAnnotationsForBooks((1L..total).toSet(), DELETED_AT)
        } catch (error: Throwable) {
            thrown = error
        }

        check(thrown != null) {
            "fault injection did not fire: DAO returned $returned without failing"
        }
        val deleted = softDeletedCount(db, DELETED_AT)
        check(deleted == 0L) {
            "partial commit: deleted=$deleted returned=$returned thrown=$thrown"
        }
        check(activeCount(db) == total.toLong()) { "rollback lost active rows: " + activeCount(db) }
        check(updatedAtCount(db, 1L) == total.toLong()) {
            "rollback left updated_at changes: " + updatedAtCount(db, 1L)
        }
        Log.i(
            TAG,
            "late chunk abort: returned=$returned thrown=" +
                (thrown?.let { it.javaClass.name + ": " + it.message } ?: "none"),
        )
    }

    /**
     * Observes Android SQLite nesting when the DAO's later-chunk failure escapes inside an outer
     * transaction. The platform may cascade the failure into the parent transaction or confine it
     * to a savepoint; both outcomes are legal, a partially deleted set is not. The observed mode is
     * logged so the device run defines the boundary; production transaction code is not changed.
     */
    private fun outerTransactionAfterInnerFailure() = withDatabase { db, repo ->
        val total = 520
        for (id in 1L..total) {
            seedBook(repo, id)
            addHighlight(repo, id, createdAt = 1L, updatedAt = 1L)
        }
        installAbortTrigger(db)
        db.execSQL("CREATE TABLE outer_marker (id INTEGER PRIMARY KEY)")

        var innerFailure: Throwable? = null
        db.beginTransaction()
        try {
            try {
                repo.removeAnnotationsForBooks((1L..total).toSet(), DELETED_AT)
            } catch (error: Throwable) {
                innerFailure = error
            }
            runCatching { db.execSQL("INSERT INTO outer_marker (id) VALUES (1)") }
            runCatching { db.setTransactionSuccessful() }
        } finally {
            runCatching { db.endTransaction() }
        }

        val failure = requireNotNull(innerFailure) {
            "fault injection did not fire: DAO completed inside the outer transaction"
        }
        val deleted = softDeletedCount(db, DELETED_AT)
        val marker = scalar(db, "SELECT COUNT(*) FROM outer_marker")
        Log.i(
            TAG,
            "outer transaction: thrown=" + failure.javaClass.name + ": " + failure.message +
                " deleted=$deleted marker=$marker",
        )
        check(deleted == 0L) {
            "whole-call rollback violated inside the outer transaction: deleted=$deleted of $total"
        }
        check(activeCount(db) == total.toLong()) {
            "rolled-back call left inactive rows: active=" + activeCount(db)
        }
    }

    /** A null snapshot keeps the legacy raw-id mode: ids pass through without alias resolution. */
    private fun legacyRawModeWithoutSnapshot() = withDatabase { db, repo ->
        val bookId = 700L
        seedBook(repo, bookId)
        val store = SqliteAnnotationStore(repo)
        val saved = store.add(readerAnnotation(bookId, "legacy raw mode"))
        check(saved.bookId == bookId) { "legacy mode must echo the raw id" }
        check(rawBookId(db, saved.id) == bookId) { "legacy mode must store the raw id" }
        check(store.list(bookId).size == 1) { "legacy mode must list by raw id" }
    }

    /** A freshly constructed store must not see soft-deleted rows (cold-read contract). */
    private fun coldStoreHidesSoftDeletedRows() = withDatabase { db, repo ->
        val bookId = 4001L
        seedBook(repo, bookId)
        addHighlight(repo, bookId)
        check(repo.removeAnnotationsForBooks(setOf(bookId), DELETED_AT) == 1) { "seed removal failed" }

        val cold = SqliteAnnotationStore(
            repo,
            activeBooks = { listOf(bookRow(bookId, "instrumentation-annotation-removal:" + bookId)) },
        )
        check(cold.list(bookId).isEmpty()) { "cold store returned a soft-deleted annotation" }
        check(repo.annotations(bookId).isEmpty()) { "repository filter returned a soft-deleted row" }
        check(softDeletedCount(db, DELETED_AT) == 1L) { "row was not soft-deleted" }
    }

    /**
     * A UI id that differs from the canonical books.id must write/read through the canonical row
     * while the API keeps returning the UI id (FK stays enabled: the canonical book row exists).
     */
    private fun aliasWriteReadUsesCanonicalId() = withDatabase { db, repo ->
        val canonical = 100L
        val ui = 900L
        val key = "instrumentation-alias-write:" + canonical
        // DB canonical row and shelf snapshot are different identities: BookRow.id in the
        // snapshot is the UI id; canonical resolution goes ui -> stableKey -> books.id.
        seedBookRow(repo, bookRow(canonical, key))
        val store = buildStore(repo, { listOf(bookRow(ui, key)) })

        val saved = store.add(readerAnnotation(ui, "alias write"))
        check(saved.bookId == ui) { "add must echo the ui id, got " + saved.bookId }
        check(rawBookId(db, saved.id) == canonical) {
            "raw row must use the canonical id, got " + rawBookId(db, saved.id)
        }
        val listed = store.list(ui)
        check(listed.size == 1 && listed[0].id == saved.id) { "alias list must see the row" }
        check(listed[0].bookId == ui) { "list must map the row back to the ui id, got " + listed[0].bookId }
    }

    /**
     * Retiring an old UI id must not purge a canonical row that a live alias in `remaining` still
     * resolves to; writing through that live alias keeps working.
     */
    private fun retireSkipsLiveAlias() = withDatabase { db, repo ->
        val canonical = 100L
        val oldUi = 900L
        val liveUi = 901L
        val key = "instrumentation-alias-live"
        seedBookRow(repo, bookRow(canonical, key))
        val active = listOf(bookRow(liveUi, key))
        val store = buildStore(repo, { active })

        val saved = store.add(readerAnnotation(liveUi, "live alias"))
        check(rawBookId(db, saved.id) == canonical) { "seed write missed the canonical row" }

        val purged = store.retireBooks(
            removed = listOf(bookRow(oldUi, key, legacyId = oldUi)),
            remaining = active,
        )
        check(purged == 0) { "live alias must block the purge, got " + purged }
        check(deletedAtOf(db, saved.id) == null) { "live alias row was soft-deleted" }

        val second = store.add(readerAnnotation(liveUi, "still live"))
        check(rawBookId(db, second.id) == canonical) { "live alias write lost the canonical id" }
    }

    /**
     * After a real retire the old UI id is rejected, while a re-import under a new UI id may reuse
     * the same canonical row and add successfully (retired set is ui-id scoped).
     */
    private fun retireThenReimportReusesCanonical() = withDatabase { db, repo ->
        val canonical = 100L
        val oldUi = 900L
        val newUi = 901L
        val key = "instrumentation-alias-reimport"
        seedBookRow(repo, bookRow(canonical, key))
        var active = listOf(bookRow(oldUi, key))
        val store = buildStore(repo, { active }, clock = { DELETED_AT })

        val saved = store.add(readerAnnotation(oldUi, "before retire"))
        check(rawBookId(db, saved.id) == canonical)

        val purged = store.retireBooks(
            removed = listOf(bookRow(oldUi, key, legacyId = oldUi)),
            remaining = emptyList(),
        )
        check(purged == 1) { "expected one purged canonical row, got " + purged }
        check(stampCount(db, saved.id, DELETED_AT) == 1L) { "retire must stamp deleted_at/updated_at" }
        check(store.list(oldUi).isEmpty()) { "retired ui id still lists annotations" }
        check(
            store.retireBooks(
                removed = listOf(bookRow(oldUi, key, legacyId = oldUi)),
                remaining = emptyList(),
            ) == 0,
        ) { "second retire must be idempotent" }

        val rejected = runCatching { store.add(readerAnnotation(oldUi, "after retire")) }
        val failure = rejected.exceptionOrNull()
        check(failure is IllegalStateException) {
            "retired ui id must fail with IllegalStateException, got " + failure
        }
        check(failure.message == "书籍已移除") {
            "unexpected rejection message: " + failure.message
        }
        check(scalar(db, "SELECT COUNT(*) FROM annotations") == 1L) {
            "rejected write inserted a row"
        }

        active = listOf(bookRow(newUi, key))
        val reimported = store.add(readerAnnotation(newUi, "reimport"))
        check(reimported.bookId == newUi) { "reimport must echo the new ui id" }
        check(rawBookId(db, reimported.id) == canonical) { "reimport lost the canonical row" }
    }

    /**
     * Real retire + **physical** delete of the canonical row: the old annotation is gone with the
     * book (FK CASCADE), so a re-import of the same stable key must allocate a fresh row and write
     * into that row.
     *
     * The JVM case cannot reach this: `retireThenReimportReusesCanonical` keeps row 100 alive, so a
     * stale canonical id still satisfies the foreign key. Here `repository.deleteBook` really
     * removes it. Before [SqliteAnnotationStore.retireBooks] invalidated the canonical cache by
     * value, the re-import's add reused the dead id and Android SQLite threw:
     * `SQLiteConstraintException: FOREIGN KEY constraint failed`.
     *
     * Deliberately does not call LibraryRuntime.invalidateCanonicalIds: this locks the
     * retireBooks-side invalidation only; the runtime facade is a separate fallback with its own
     * JVM tests.
     */
    private fun retireThenPhysicalDeleteReimportUsesFreshRow() = withDatabase { db, repo ->
        val canonical = 100L
        val oldUi = 100L
        val newUi = 101L
        val key = "instrumentation-physical-delete:" + canonical
        seedBookRow(repo, bookRow(canonical, key))
        var active = listOf(bookRow(oldUi, key))
        val store = buildStore(repo, { active }, clock = { DELETED_AT })

        val saved = store.add(readerAnnotation(oldUi, "before physical delete"))
        check(rawBookId(db, saved.id) == canonical) {
            "seed write must land on the canonical row, got " + rawBookId(db, saved.id)
        }

        // Real retire: soft-deletes the row and (after this fix) drops the dead canonical from cache.
        check(store.retireBooks(listOf(bookRow(oldUi, key, legacyId = oldUi)), emptyList()) == 1) {
            "expected the canonical row to be purged"
        }
        check(stampCount(db, saved.id, DELETED_AT) == 1L) { "retire must stamp deleted_at/updated_at" }

        // Physical delete: the books row goes away and the soft-deleted annotation cascades with it.
        check(repo.deleteBook(canonical)) { "deleteBook must report the row as removed" }
        check(scalar(db, "SELECT COUNT(*) FROM books WHERE id = ?", arrayOf(canonical.toString())) == 0L) {
            "books row survived deleteBook"
        }
        check(scalar(db, "SELECT COUNT(*) FROM annotations") == 0L) {
            "FK cascade did not remove annotations of the deleted book"
        }
        check(scalar(db, "PRAGMA foreign_keys") == 1L) {
            "foreign_keys must be ON for this case to prove the FK failure mode"
        }

        // The dead id must really be rejected: this is exactly what a stale cache would produce.
        val stale = runCatching {
            repo.addAnnotation(
                AnnotationRow(
                    bookId = canonical,
                    kind = "highlight",
                    locatorJson = LOCATOR,
                    quote = "stale id",
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            )
        }.exceptionOrNull()
        check(stale is SQLiteConstraintException) {
            "dead book id must raise SQLiteConstraintException, got " + stale
        }
        check(stale?.message?.contains("FOREIGN KEY", ignoreCase = true) == true) {
            "unexpected FK failure message: " + stale?.message
        }

        // Re-import under a new ui id with the same stable key: no canonical row is left, so add must
        // sync a fresh books row and write the annotation under the new raw id.
        active = listOf(bookRow(newUi, key))
        val reimported = store.add(readerAnnotation(newUi, "after physical delete"))
        check(reimported.bookId == newUi) { "add must echo the new ui id, got " + reimported.bookId }
        check(rawBookId(db, reimported.id) == newUi) {
            "re-import must write into the fresh row, got raw book_id=" + rawBookId(db, reimported.id)
        }
        check(scalar(db, "SELECT COUNT(*) FROM books WHERE stable_key = ?", arrayOf(key)) == 1L) {
            "re-import must leave exactly one books row for the stable key"
        }
        check(scalar(db, "SELECT id FROM books WHERE stable_key = ?", arrayOf(key)) == newUi) {
            "re-import must allocate the new id, not resurrect the deleted one"
        }
        check(rawBookId(db, reimported.id) != canonical) { "dead canonical id was reused" }
        val listed = store.list(newUi)
        check(listed.size == 1 && listed[0].id == reimported.id) { "new ui id must list the row" }
        check(listed[0].bookId == newUi) { "list must map back to the new ui id" }
        check(store.list(oldUi).isEmpty()) { "retired ui id must not list anything" }
    }

    /**
     * An unresolvable stable key must not fall back to the raw row id: a removed row whose id
     * happens to equal a live canonical id leaves that canonical row untouched.
     */
    private fun retireDoesNotGuessRawId() = withDatabase { db, repo ->
        val canonical = 500L
        val key = "instrumentation-keep:" + canonical
        seedBookRow(repo, bookRow(canonical, key, legacyId = canonical))
        val store = buildStore(repo, { listOf(bookRow(canonical, key, legacyId = canonical)) })
        val saved = store.add(readerAnnotation(canonical, "keep me"))

        val purged = store.retireBooks(
            removed = listOf(bookRow(canonical, "instrumentation-missing:" + canonical, legacyId = canonical)),
            remaining = emptyList(),
        )
        check(purged == 0) { "unresolvable stable key must not purge by raw id, got " + purged }
        check(deletedAtOf(db, saved.id) == null) { "raw id row was purged by a guess" }
    }

    /**
     * Symmetric protection to the stale-snapshot case: a live alias present in the committed
     * catalog snapshot must keep the canonical annotations alive even when the caller passes an
     * empty remaining list. Pins the documented survivors = snapshot ∪ remaining rule.
     */
    private fun snapshotAliasProtectsWhenRemainingIsEmpty() = withDatabase { db, repo ->
        val canonical = 100L
        val removedUi = 900L
        val liveUi = 901L
        val key = "instrumentation-alias-snapshot"
        seedBookRow(repo, bookRow(canonical, key))
        val store = buildStore(repo, { listOf(bookRow(liveUi, key)) })
        val added = store.add(readerAnnotation(liveUi, "snapshot alias"))
        check(rawBookId(db, added.id) == canonical) { "snapshot alias write missed canonical" }

        val purged = store.retireBooks(
            removed = listOf(bookRow(removedUi, key)),
            remaining = emptyList(),
        )
        check(purged == 0) { "snapshot alias must protect the canonical row, got $purged" }
        check(deletedAtOf(db, added.id) == null) { "snapshot alias row was soft-deleted" }
    }

    /**
     * Production JSON codec + real in-memory SQLite: an old row without a stableKey stays null
     * through decode, is pinned once, survives encode/decode and tag enrichment, and keeps the
     * same canonical row with its existing annotation and progress.
     */
    private fun pinnedIdentitySurvivesCodecTagEnrichment() = withDatabase { db, repo ->
        val oldJson = JSONObject().put("version", 1).put(
            "books",
            JSONArray().put(
                JSONObject()
                    .put("id", 42L)
                    .put("title", "PB30 pinned")
                    .put("author", JSONObject.NULL)
                    .put("format", "epub")
                    .put("filePath", "/instrumentation/pb30-pinned.epub")
                    .put("fileSize", 236L)
                    .put("addedAt", "2026-11-27T00:00:00Z")
                    .put("tags", JSONArray()),
            ),
        ).toString()

        val codec = JsonLibraryIndexCodec()
        val old = codec.decode(oldJson).single()
        check(old.stableKey == null) { "old JSON without stableKey must decode as null, got " + old.stableKey }

        val pinned = old.withPinnedIdentity()
        check(pinned.identityKey == StableKey.stableKeyFor(42L, emptyList())) {
            "pin must use the tag-only creation rule, got " + pinned.identityKey
        }

        val roundTrip = codec.decode(codec.encode(listOf(pinned))).single()
        check(roundTrip.identityKey == pinned.identityKey) {
            "encode/decode changed the pinned key: " + roundTrip.identityKey
        }

        val firstRemap = CatalogSync.syncBookIds(
            repo,
            LibraryCatalogBridge.bookRows(listOf(roundTrip), now = 1L),
        )
        check(firstRemap[42L] == 42L) { "pinned row did not sync to canonical 42: " + firstRemap }
        val annotationId = addAnnotation(
            repo,
            AnnotationRow(
                bookId = 42L,
                kind = "note",
                locatorJson = LOCATOR,
                quote = "pinned old note",
                note = "keep",
                createdAt = 2L,
                updatedAt = 2L,
            ),
        )
        repo.saveProgress(
            ProgressRow(
                bookId = 42L,
                locatorJson = LOCATOR,
                page = 3,
                totalPages = 10,
                updatedAt = 2L,
            ),
        )

        val enriched = roundTrip.copy(
            tags = roundTrip.tags + listOf(
                "saf-uri:" + StableKey.sha256Hex("instrumentation-pinned-saf"),
                "fp:236-" + StableKey.sha256Hex("instrumentation-pinned-content"),
            ),
        )
        check(enriched.identityKey == pinned.identityKey) {
            "copy(tags) recomputed the identity: " + enriched.identityKey
        }
        val secondRemap = CatalogSync.syncBookIds(
            repo,
            LibraryCatalogBridge.bookRows(listOf(enriched), now = 3L),
        )
        check(secondRemap[42L] == 42L) { "enriched copy split the canonical row: " + secondRemap }
        check(repo.bookCount() == 1) { "enriched copy created a second book row: " + repo.bookCount() }
        check(repo.bookById(42L)?.stableKey == pinned.identityKey) {
            "SQLite stable_key drifted: " + repo.bookById(42L)?.stableKey
        }
        check(repo.annotations(42L).singleOrNull()?.id == annotationId) {
            "old annotation is no longer visible on canonical 42"
        }
        check(repo.progress(42L)?.page == 3) { "old progress is no longer visible on canonical 42" }
    }

    /** Exercise the production upgrade callback only against an explicit in-memory v1 schema. */
    private fun schemaV1UpgradePreservesRowsAndAudit() = withVersionOneDatabase { db, repo ->
        check(LibrarySchema.VERSION == 2) { "book fraction requires schema v2" }
        val oldProjection = "book_id,locator_json,page,total_pages,percent,updated_at,finished_at"
        val oldProgress = queryRows(db, "SELECT " + oldProjection + " FROM progress ORDER BY book_id")
        val protectedTables = listOf("books", "annotations", "reading_sessions", "migration_state")
            .associateWith { queryRows(db, "SELECT * FROM " + it + " ORDER BY rowid") }
        val oldSettings = queryRows(db, "SELECT * FROM settings ORDER BY key")
        val helper = LibraryDatabase(targetContext)
        try {
            db.beginTransaction()
            try {
                helper.onUpgrade(db, 1, 2)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            helper.close()
        }
        check(progressColumns(db) == listOf("book_id", "locator_json", "page", "total_pages", "percent", "updated_at", "finished_at", "book_fraction")) {
            "upgrade must append only the nullable fraction column"
        }
        db.rawQuery("PRAGMA table_info(progress)", null).use { columns ->
            check(columns.moveToLast() && columns.getString(columns.getColumnIndexOrThrow("type")) == "REAL" &&
                columns.getInt(columns.getColumnIndexOrThrow("notnull")) == 0 &&
                columns.isNull(columns.getColumnIndexOrThrow("dflt_value"))) { "wrong fraction column contract" }
        }
        check(queryRows(db, "SELECT " + oldProjection + " FROM progress ORDER BY book_id") == oldProgress) {
            "v1 progress fields changed during ALTER"
        }
        check(scalar(db, "SELECT COUNT(*) FROM progress WHERE book_fraction IS NULL") == 6L) {
            "old progress must remain unknown whole-book fractions"
        }
        protectedTables.forEach { (table, rows) ->
            check(queryRows(db, "SELECT * FROM " + table + " ORDER BY rowid") == rows) {
                "upgrade changed protected table " + table
            }
        }
        check(queryRows(db, "SELECT * FROM settings WHERE key = 'instrumentation.seed' ORDER BY key") == oldSettings) {
            "upgrade changed an existing setting"
        }
        check(scalar(db, "SELECT COUNT(*) FROM settings") == 2L) { "upgrade audit must add exactly one setting" }
        db.rawQuery("SELECT value FROM settings WHERE key = ?", arrayOf(LibrarySchema.UPGRADE_V2_AUDIT_KEY)).use {
            check(it.moveToFirst()) { "missing upgrade audit" }
            val audit = JSONObject(it.getString(0))
            check(audit.getInt("from") == 1 && audit.getInt("to") == 2) { "wrong upgrade audit versions" }
            check(audit.getLong("at") > 0L) { "upgrade audit must record its time" }
            check(audit.getString("action") == "add progress.book_fraction") { "wrong upgrade audit action" }
        }
        for (id in 100L..105L) check(repo.progress(id)?.bookFraction == null) {
            "DAO must return null for upgraded legacy progress"
        }
    }

    /** SQLiteOpenHelper wraps onUpgrade in a transaction; mirror that wrapper and abort its audit. */
    private fun failedSchemaAuditRollsBackAlter() = withVersionOneDatabase { db, _ ->
        val before = queryRows(db, "SELECT * FROM progress ORDER BY book_id")
        val oldMarker = queryRows(db, "SELECT * FROM migration_state")
        db.execSQL("CREATE TRIGGER fail_schema_audit BEFORE INSERT ON settings WHEN NEW.key = '" +
            LibrarySchema.UPGRADE_V2_AUDIT_KEY + "' BEGIN SELECT RAISE(ABORT, 'audit abort'); END")
        val helper = LibraryDatabase(targetContext)
        try {
            var failed = false
            db.beginTransaction()
            try {
                helper.onUpgrade(db, 1, 2)
                db.setTransactionSuccessful()
            } catch (_: Exception) {
                failed = true
            } finally {
                db.endTransaction()
            }
            check(failed) { "audit abort must fail the upgrade" }
            check("book_fraction" !in progressColumns(db)) { "failed audit left ALTER committed" }
            check(queryRows(db, "SELECT * FROM progress ORDER BY book_id") == before) { "rollback changed old progress" }
            check(queryRows(db, "SELECT * FROM migration_state") == oldMarker) { "rollback changed legacy migration marker" }
            check(scalar(db, "SELECT COUNT(*) FROM settings") == 1L) { "failed audit added a setting" }
            var unknownRejected = false
            try {
                helper.onUpgrade(db, 1, 3)
            } catch (_: IllegalStateException) {
                unknownRejected = true
            }
            check(unknownRejected && "book_fraction" !in progressColumns(db)) {
                "unsupported upgrade must fail before changing schema"
            }
        } finally {
            helper.close()
        }
    }

    /** Save/hydrate/update/NULL use the real DAO and SQLite, not an in-memory repository fake. */
    private fun bookFractionRoundTripsThroughSqliteStore() = withDatabase { db, repo ->
        seedBook(repo, 42L)
        val row = ProgressRow(
            bookId = 42L, locatorJson = ReaderLocator.Epub("OEBPS/ch1.xhtml", 0).encode(),
            page = 1, totalPages = 2, percent = 0.5, updatedAt = 20L, finishedAt = 9L,
            bookFraction = 0.5,
        )
        repo.saveProgress(row)
        check(repo.progress(42L) == row) { "DAO roundtrip lost a field" }
        val first = runBlocking { SqliteProgressStore(repo).hydrate().getValue(42L) }
        check(first.bookFraction == 0.5 && first.percentLabel() == "已读 50%" && !first.isFinished()) {
            "first chapter end was mistaken for the whole book end"
        }
        check(first.savedPage() == 1 && first.totalPages == 2 && first.locatorJson == row.locatorJson) {
            "whole-book fraction changed chapter-local restore data"
        }
        val store = SqliteProgressStore(repo)
        runBlocking { store.save(first.copy(bookFraction = 1.0)) }
        val finished = runBlocking { SqliteProgressStore(repo).hydrate().getValue(42L) }
        check(finished.bookFraction == 1.0 && finished.isFinished() && finished.percentLabel() == "已读 100%") {
            "last page whole-book completion did not survive a cold store"
        }
        runBlocking { store.save(finished.copy(bookFraction = null)) }
        check(scalar(db, "SELECT COUNT(*) FROM progress WHERE book_id=42 AND book_fraction IS NULL") == 1L) {
            "DAO must explicitly clear book_fraction when null is saved"
        }
        val unknown = runBlocking { SqliteProgressStore(repo).hydrate().getValue(42L) }
        check(unknown.percentLabel() == "阅读中" && unknown.fraction() == null && !unknown.isFinished()) {
            "legacy chapter-local end must not become whole-book completion"
        }
        check(unknown.finishedAt == 9L) { "retained finished_at is not a new whole-book completion flag" }
        runBlocking { store.delete(setOf(42L)) }
        check(repo.progress(42L) == null) { "clear must delete progress including the new fraction" }
    }

    /**
     * A real sha256: key (the v1 migration formula's output) must survive v1->v2 byte-for-byte,
     * including next to a split row that carries the same tags: the upgrade may only append
     * progress.book_fraction, and a following CatalogSync may reuse or create a twin row but must
     * never rewrite a frozen key, merge the pair, or move its children.
     *
     * Block 1 models an already-split library (same tags, two keys, one file path). Block 2 models
     * the first sync after migration, where the shelf key does not exist yet and the occupied ui
     * id must force an insert instead of a rewrite.
     */
    private fun schemaV1UpgradeKeepsSplitIdentityRows() {
        val hash = StableKey.sha256Hex("instrumentation-split-identity")
        val shaKey = "sha256:" + hash
        val shelfKey = "fp:236-" + hash
        val sharedPath = "/instrumentation/split/pb-split.epub"
        val v1ProgressColumns = "book_id,locator_json,page,total_pages,percent,updated_at,finished_at"
        val frozenTables = listOf("books", "annotations", "reading_sessions", "migration_state")

        // (1) Already split: the migration row keeps sha256:, the twin carries the tag-derived key.
        withVersionOneDatabase { db, repo ->
            val migratedId = 900L
            val twinId = 901L
            seedBookRow(repo, bookRow(migratedId, shaKey).copy(title = "Split", filePath = sharedPath))
            seedBookRow(repo, bookRow(twinId, shelfKey).copy(title = "Split", filePath = sharedPath))
            repo.addTag(migratedId, shelfKey)
            repo.addTag(twinId, shelfKey)
            val annotationId = addHighlight(repo, migratedId)
            // v1 has no book_fraction column, so the DAO cannot write it yet: seed v1 progress raw.
            db.execSQL(
                "INSERT INTO progress(book_id,locator_json,page,total_pages,percent,updated_at,finished_at) VALUES(?,?,?,?,?,?,?)",
                arrayOf<Any>(migratedId, LOCATOR, 2, 7, 0.2, 5L, 6L),
            )

            val keysBefore = bookKeys(db)
            val progressBefore = queryRows(db, "SELECT " + v1ProgressColumns + " FROM progress ORDER BY book_id")
            val progressRows = scalar(db, "SELECT COUNT(*) FROM progress")
            val frozenBefore = frozenTables.associateWith { queryRows(db, "SELECT * FROM " + it + " ORDER BY rowid") }

            applyProductionUpgrade(db, 1, 2)

            check(bookKeys(db) == keysBefore) { "v1->v2 rekeyed books: " + bookKeys(db) }
            check(repo.bookById(migratedId)?.stableKey == shaKey) { "the migration key was rewritten" }
            check(repo.bookById(twinId)?.stableKey == shelfKey) { "the split twin key was rewritten" }
            check(progressColumns(db) == (v1ProgressColumns + ",book_fraction").split(",")) {
                "the upgrade must only append book_fraction"
            }
            check(queryRows(db, "SELECT " + v1ProgressColumns + " FROM progress ORDER BY book_id") == progressBefore) {
                "the upgrade changed existing progress fields"
            }
            check(scalar(db, "SELECT COUNT(*) FROM progress WHERE book_fraction IS NULL") == progressRows) {
                "upgraded rows must keep book_fraction null"
            }
            frozenBefore.forEach { (table, rows) ->
                check(queryRows(db, "SELECT * FROM " + table + " ORDER BY rowid") == rows) {
                    "v1->v2 changed protected table " + table
                }
            }

            // The shelf derives shelfKey, which already belongs to the twin: sync must bind the ui
            // id to that row and leave the sha256: row untouched.
            val beforeSync = repo.bookCount()
            val remap = CatalogSync.syncBookIds(
                repo,
                listOf(
                    BookRow(
                        id = migratedId,
                        stableKey = shelfKey,
                        legacyId = migratedId,
                        title = "Split",
                        filePath = sharedPath,
                    ),
                ),
            )
            check(remap[migratedId] == twinId) { "sync must reuse the existing twin, got " + remap }
            check(repo.bookCount() == beforeSync) { "sync inserted a third row for an existing key" }
            check(bookKeys(db) == keysBefore) { "CatalogSync rekeyed a frozen row" }
            check(repo.bookById(migratedId)?.stableKey == shaKey) { "CatalogSync rewrote the migration key" }
            check(repo.annotations(migratedId).singleOrNull()?.id == annotationId) {
                "CatalogSync moved the migration row's annotations"
            }
            check(repo.progress(migratedId)?.page == 2) { "CatalogSync moved the migration row's progress" }
        }

        // (2) First sync after migration: the shelf key is new and the ui id is occupied.
        withVersionOneDatabase { db, repo ->
            val migratedId = 900L
            seedBookRow(repo, bookRow(migratedId, shaKey).copy(title = "Migrated only", filePath = sharedPath))
            repo.addTag(migratedId, shelfKey)
            val annotationId = addHighlight(repo, migratedId)
            db.execSQL(
                "INSERT INTO progress(book_id,locator_json,page,total_pages,percent,updated_at,finished_at) VALUES(?,?,?,?,?,?,?)",
                arrayOf<Any>(migratedId, LOCATOR, 3, 9, 0.3, 6L, 7L),
            )
            val keysBefore = bookKeys(db)
            val beforeSync = repo.bookCount()

            applyProductionUpgrade(db, 1, 2)
            check(bookKeys(db) == keysBefore) { "v1->v2 rekeyed the migrated row" }

            val remap = CatalogSync.syncBookIds(
                repo,
                listOf(
                    BookRow(
                        id = migratedId,
                        stableKey = shelfKey,
                        legacyId = migratedId,
                        title = "Migrated only",
                        filePath = sharedPath,
                    ),
                ),
            )
            val twinId = checkNotNull(remap[migratedId]) { "sync returned no id for the shelf row" }
            check(twinId != migratedId) { "an occupied ui id must not be reused for a new key, got " + twinId }
            check(repo.bookCount() == beforeSync + 1) { "sync must create exactly one twin, got " + repo.bookCount() }
            check(repo.bookById(migratedId)?.stableKey == shaKey) { "the twin insert rewrote the frozen migration key" }
            check(repo.bookById(twinId)?.stableKey == shelfKey) {
                "the twin row has the wrong key: " + repo.bookById(twinId)?.stableKey
            }
            check(repo.annotations(migratedId).singleOrNull()?.id == annotationId) { "the twin insert stole the annotation" }
            check(repo.annotations(twinId).isEmpty()) { "the twin must start without annotations" }
            check(repo.progress(migratedId)?.page == 3 && repo.progress(twinId) == null) { "the twin insert moved progress" }

            // Idempotent: the second sync resolves the twin it just created and adds nothing.
            val second = CatalogSync.syncBookIds(
                repo,
                listOf(BookRow(id = migratedId, stableKey = shelfKey, legacyId = migratedId, filePath = sharedPath)),
            )
            check(second[migratedId] == twinId) { "the second sync moved the binding: " + second }
            check(repo.bookCount() == beforeSync + 1) { "the second sync duplicated the twin" }
        }
    }

    /** id -> stable_key in table order; neither the upgrade nor sync may reorder or rewrite rows. */
    private fun bookKeys(db: SQLiteDatabase): List<List<String?>> =
        queryRows(db, "SELECT id, stable_key FROM books ORDER BY id")

    /**
     * Mirrors the SQLiteOpenHelper transaction wrapper used by
     * [schemaV1UpgradePreservesRowsAndAudit]. That frozen case keeps its inline copy so it stays
     * byte-identical; this helper runs the same production [LibraryDatabase.onUpgrade] callback.
     */
    private fun applyProductionUpgrade(db: SQLiteDatabase, from: Int, to: Int) {
        val helper = LibraryDatabase(targetContext)
        try {
            db.beginTransaction()
            try {
                helper.onUpgrade(db, from, to)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            helper.close()
        }
    }

    private fun withVersionOneDatabase(block: (SQLiteDatabase, SqliteLibraryRepository) -> Unit) {
        val db = checkNotNull(SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?))
        try {
            db.setForeignKeyConstraintsEnabled(true)
            val v1Progress = """
                CREATE TABLE progress (
                    book_id INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
                    locator_json TEXT NOT NULL DEFAULT '', page INTEGER, total_pages INTEGER,
                    percent REAL, updated_at INTEGER NOT NULL DEFAULT 0, finished_at INTEGER
                )
            """.trimIndent()
            check(LibrarySchema.allStatements.count { it == LibrarySchema.CREATE_PROGRESS } == 1)
            LibrarySchema.allStatements.forEach { db.execSQL(if (it == LibrarySchema.CREATE_PROGRESS) v1Progress else it) }
            check("book_fraction" !in progressColumns(db)) { "fixture must independently model v1" }
            val repo = SqliteLibraryRepository(db)
            for (i in 0..5) {
                val id = 100L + i
                seedBookRow(repo, bookRow(id, "instrumentation-progress-v1:" + id).copy(format = if (i % 2 == 0) "epub" else "pdf"))
                val page = i % 3
                val locator = if (i % 2 == 0) ReaderLocator.Epub("old-" + i + ".xhtml", page).encode() else ReaderLocator.Pdf(page).encode()
                db.execSQL("INSERT INTO progress(book_id,locator_json,page,total_pages,percent,updated_at,finished_at) VALUES(?,?,?,?,?,?,?)",
                    arrayOf<Any>(id, locator, page, 4, page.toDouble() / 4, 1000L + i, 2000L + i))
            }
            addHighlight(repo, 100L)
            db.execSQL("INSERT INTO settings(key,value,updated_at) VALUES('instrumentation.seed','{\"keep\":true}',7)")
            db.execSQL("INSERT INTO migration_state(id,status,started_at,finished_at,details_json) VALUES(1,'completed',3,5,'{\"books\":6}')")
            db.execSQL("INSERT INTO reading_sessions(book_id,started_at,ended_at,duration_ms,pages_delta) VALUES(100,10,40,30,1)")
            block(db, repo)
        } finally {
            db.close()
        }
    }

    private fun progressColumns(db: SQLiteDatabase): List<String> = db.rawQuery("PRAGMA table_info(progress)", null).use { c ->
        buildList { while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("name"))) }
    }

    private fun queryRows(db: SQLiteDatabase, sql: String): List<List<String?>> = db.rawQuery(sql, null).use { c ->
        buildList {
            while (c.moveToNext()) add((0 until c.columnCount).map { i -> if (c.isNull(i)) null else c.getString(i) })
        }
    }

    /** The HTML check uses only its own cache directory; it does not open the real shelf or database. */
    private fun htmlBundlePreservesImageAndColdManifest() {
        val workspace = File(targetContext.cacheDir, "pb-html-native-" + UUID.randomUUID())
        check(workspace.mkdirs()) { "cannot create the isolated HTML workspace" }
        try {
            val library = File(workspace, "library").apply { check(mkdir()) }
            val html = "<h1>Native HTML</h1><img src=\"images/PB33Figure.png?native=1#picture\" alt=\"Native figure\">".toByteArray(Charsets.UTF_8)
            val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAIAAAABACAIAAABdtOgoAAAAm0lEQVR4nO3RQQmAQAAAwavhz1hGsaRtDHAVRJADd2ADLMy4z10LG8sP4gEA0A4AgHYAALR7BLAdl14EAEA7AADaAQDQDgCAdgAAtAMAoB0AAO0AAGgHAEA7AADaAQDQDgCAdgAAtAMAoB0AAO0AAGgHAEA7AADaAQDQDgCAdgAAtAMAoB0AAO0A/AVA3wUAQDsAANoBANAOwOImvxeRhjGNZ1cAAAAASUVORK5CYII=")
            val entry = HtmlTreeEntry("html", "book.html", false, html.size.toLong())
            val source = object : HtmlTreeSource {
                override val rootId = "root"
                override fun children(documentId: String): List<HtmlTreeEntry> = when (documentId) {
                    "root" -> listOf(entry, HtmlTreeEntry("images", "images", true))
                    "images" -> listOf(HtmlTreeEntry("figure", "PB33Figure.png", false, png.size.toLong()))
                    else -> error("unexpected directory " + documentId)
                }
                override fun open(documentId: String): java.io.InputStream = when (documentId) {
                    "html" -> html.inputStream()
                    "figure" -> png.inputStream()
                    else -> error("unexpected document " + documentId)
                }
            }
            val sourceTag = "saf-uri:" + "a".repeat(64)
            val bundle = runBlocking { copyHtmlTree(source, entry, library, sourceTag) }
            check(bundle.entryFile.readBytes().contentEquals(html)) { "HTML bytes were rewritten" }
            val image = HtmlTextExtractor.extract(bundle.entryFile.readText(), bundle.root)
                .mapNotNull { it.image }.single()
            val bytes = checkNotNull(TextImageBytes.read(image)) { "copied encoded-URL image is unreadable" }
            check(bytes.contentEquals(png)) { "copied image bytes changed" }
            val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) {
                "native BitmapFactory could not decode copied PNG"
            }
            try {
                check(bitmap.width == 128 && bitmap.height == 64) { "wrong native image dimensions" }
                check(bitmap.getPixel(64, 32) == android.graphics.Color.rgb(25, 88, 205)) { "wrong native image pixels" }
            } finally {
                bitmap.recycle()
            }
            check(HtmlBundleManifest.matchesContents(bundle.root)) { "cold content fingerprint verification failed" }
            val cold = checkNotNull(HtmlBundleManifest.read(bundle.root)) { "cold manifest read failed" }
            check(cold.entryName == entry.name && cold.sourceTag == sourceTag &&
                cold.fingerprintTag == bundle.metadata.fingerprintTag) { "cold bundle identity changed" }
            check(library.listFiles().orEmpty().none { it.name.endsWith(".tmp") }) { "staging directory leaked" }
        } finally {
            check(workspace.deleteRecursively()) { "isolated HTML workspace cleanup failed" }
        }
    }

    // ------------------------------------------------ html-bundle staging sweep

    /**
     * Sweep rule 4: a staging-shaped name that is a symbolic link is kept, because the old
     * `File.deleteRecursively` walk decides whether to descend through `File.isDirectory`, and that
     * check follows links: a directory link would let the sweep delete files outside the library
     * directory. The link points at a real directory on purpose, because a link to a plain file is
     * rejected earlier by `child.isDirectory` and would prove nothing. A genuine stale directory in
     * the same listing is the positive control that the sweep really ran.
     */
    private fun sweepKeepsSymlinkedStagingRoot() {
        val workspace = File(targetContext.cacheDir, "pb-sweep-link-root-" + UUID.randomUUID())
        check(workspace.mkdirs()) { "cannot create the isolated sweep workspace" }
        val library = File(workspace, "library").apply { check(mkdir()) }
        val external = File(workspace, "external-root").apply { check(mkdir()) }
        val target = File(external, "keep.txt")
        val targetBytes = "sweep-root-target".toByteArray(Charsets.UTF_8)
        target.writeBytes(targetBytes)
        val link = File(library, legacyStagingName())
        val control = File(library, legacyStagingName()).apply { check(mkdir()) }
        File(control, "junk.txt").writeBytes(byteArrayOf(7))
        try {
            Files.createSymbolicLink(link.toPath(), external.toPath())
            val swept = StagingSweep.sweep(library, UUID.randomUUID().toString())
            check(swept.map { it.name } == listOf(control.name)) {
                "sweep must delete only the real stale staging directory, got " + swept.map { it.name }
            }
            check(!control.exists()) { "the real stale staging directory survived the sweep" }
            check(Files.isSymbolicLink(link.toPath())) { "the symlinked staging root was removed" }
            check(Files.isDirectory(external.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "the sweep followed the staging link and removed its target directory"
            }
            check(target.readBytes().contentEquals(targetBytes)) { "the staging link target bytes changed" }
        } finally {
            deleteNoFollow(link)
            deleteNoFollow(workspace)
        }
    }

    /**
     * A foreign-token staging directory is swept, but a nested link that points at an unrelated
     * directory outside it must not be traversed: the link itself disappears with the stage, the
     * external target keeps every byte.
     */
    private fun sweepNestedSymlinkDoesNotFollowOutsideStage() {
        val workspace = File(targetContext.cacheDir, "pb-sweep-link-nested-" + UUID.randomUUID())
        check(workspace.mkdirs()) { "cannot create the isolated sweep workspace" }
        val library = File(workspace, "library").apply { check(mkdir()) }
        val external = File(workspace, "external-target").apply { check(mkdir()) }
        val target = File(external, "keep.bin")
        val targetBytes = "sweep-outside-target".toByteArray(Charsets.UTF_8)
        target.writeBytes(targetBytes)
        val stage = File(library, foreignStagingName()).apply { check(mkdir()) }
        File(stage, "index.html").writeBytes("<html>stage</html>".toByteArray(Charsets.UTF_8))
        val escape = File(stage, "escape")
        try {
            Files.createSymbolicLink(escape.toPath(), external.toPath())
            val swept = StagingSweep.sweep(library, UUID.randomUUID().toString())
            check(swept.map { it.name } == listOf(stage.name)) {
                "the foreign staging directory was not swept, got " + swept.map { it.name }
            }
            check(!Files.exists(stage.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "the foreign staging directory survived the sweep"
            }
            check(Files.isDirectory(external.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "the sweep followed the nested link and removed the external directory"
            }
            check(target.readBytes().contentEquals(targetBytes)) { "the nested link target bytes changed" }
            check(!Files.exists(escape.toPath(), LinkOption.NOFOLLOW_LINKS)) { "the nested link was left behind" }
        } finally {
            deleteNoFollow(escape)
            deleteNoFollow(workspace)
        }
    }

    /** `.html-bundle-<uuid>.tmp`: the legacy staging shape documented in `HtmlBundleStaging`. */
    private fun legacyStagingName(): String = ".html-bundle-" + UUID.randomUUID() + ".tmp"

    /** `.html-bundle-<foreign-token>-<uuid>.tmp`: a staging directory owned by another process. */
    private fun foreignStagingName(): String =
        ".html-bundle-" + UUID.randomUUID() + "-" + UUID.randomUUID() + ".tmp"

    /**
     * `HtmlBundleStaging` is `internal` to the app module, so androidTest cannot link against it.
     * The sweep entry point is resolved reflectively; because Kotlin mangles internal member names
     * with a module suffix, the lookup matches the documented name prefix and fails loudly when the
     * contract disappears instead of skipping the case.
     */
    private object StagingSweep {
        private const val OBJECT_NAME = "app.particlebook.android.ui.data.HtmlBundleStaging"

        fun sweep(libraryDir: File, currentToken: String): List<File> {
            val type = try {
                Class.forName(OBJECT_NAME)
            } catch (error: ClassNotFoundException) {
                throw AssertionError("HtmlBundleStaging is missing from the androidTest classpath", error)
            }
            val instance = try {
                type.getField("INSTANCE").get(null)
            } catch (error: ReflectiveOperationException) {
                throw AssertionError("HtmlBundleStaging.INSTANCE is missing", error)
            }
            val method = type.declaredMethods.firstOrNull { candidate ->
                candidate.name.startsWith("sweepStaleHtmlStaging") &&
                    candidate.parameterTypes.size == 2 &&
                    candidate.parameterTypes[0] == File::class.java &&
                    candidate.parameterTypes[1] == String::class.java
            } ?: throw AssertionError(
                "HtmlBundleStaging.sweepStaleHtmlStaging(File, String) is missing; declared=" +
                    type.declaredMethods.joinToString { it.name },
            )
            method.isAccessible = true
            val result = try {
                method.invoke(instance, libraryDir, currentToken)
            } catch (error: ReflectiveOperationException) {
                throw AssertionError("HtmlBundleStaging sweep failed", error)
            }
            return (result as? List<*>)?.filterIsInstance<File>()
                ?: throw AssertionError("HtmlBundleStaging sweep returned " + result)
        }
    }

    /** Deletes a tree the way the production helper does: links are removed, never traversed. */
    private fun deleteNoFollow(root: File) {
        val path = root.absoluteFile.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        val cleaned = runCatching {
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                    if (error != null) throw error
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }.isSuccess
        if (!cleaned) Log.w(TAG, "isolated sweep workspace cleanup failed: " + root)
    }

    // ------------------------------------------------------------------ helpers

    private fun installAbortTrigger(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE abort_guard (id INTEGER PRIMARY KEY, hits INTEGER NOT NULL)")
        db.execSQL("INSERT INTO abort_guard (id, hits) VALUES (1, 0)")
        db.execSQL(
            """
            CREATE TRIGGER abort_after_500 BEFORE UPDATE OF deleted_at ON annotations
            BEGIN
                UPDATE abort_guard SET hits = hits + 1 WHERE id = 1;
                SELECT RAISE(ABORT, 'late chunk abort')
                WHERE (SELECT hits FROM abort_guard WHERE id = 1) > 500;
            END
            """.trimIndent(),
        )
    }

    private fun withDatabase(block: (SQLiteDatabase, SqliteLibraryRepository) -> Unit) {
        val db = checkNotNull(SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?)) {
            "in-memory database creation failed"
        }
        try {
            db.setForeignKeyConstraintsEnabled(true)
            db.rawQuery("PRAGMA busy_timeout = " + LibrarySchema.BUSY_TIMEOUT_MS, null).use { cursor ->
                cursor.moveToFirst()
            }
            LibrarySchema.allStatements.forEach { db.execSQL(it) }
            val repo = SqliteLibraryRepository(db)
            block(db, repo)
        } finally {
            db.close()
        }
    }

    private fun bookRow(id: Long, stableKey: String, legacyId: Long = id): BookRow = BookRow(
        id = id,
        stableKey = stableKey,
        legacyId = legacyId,
        title = "Book " + id,
        format = "epub",
        filePath = "/instrumentation/book-" + id + ".epub",
    )

    private fun seedBook(repo: SqliteLibraryRepository, id: Long) {
        seedBookRow(repo, bookRow(id, "instrumentation-annotation-removal:" + id))
    }

    private fun seedBookRow(repo: SqliteLibraryRepository, row: BookRow): Long {
        val saved = repo.saveBook(row)
        check(saved == row.id) { "book seed id mismatch: expected=" + row.id + " actual=" + saved }
        return saved
    }

    private fun buildStore(
        repo: SqliteLibraryRepository,
        active: () -> List<BookRow>,
        clock: () -> Long = { DELETED_AT },
    ): SqliteAnnotationStore = SqliteAnnotationStore(repo, activeBooks = active, clock = clock)

    private fun readerAnnotation(bookId: Long, quote: String, createdAt: Long = 1L): ReaderAnnotation =
        ReaderAnnotation(
            bookId = bookId,
            type = ReaderAnnotationType.HIGHLIGHT,
            locator = ReaderLocator.Text(0),
            quote = quote,
            color = "yellow",
            createdAt = createdAt,
            updatedAt = createdAt,
        )

    private fun rawBookId(db: SQLiteDatabase, annotationId: Long): Long =
        scalar(db, "SELECT book_id FROM annotations WHERE id = ?", arrayOf(annotationId.toString()))

    private fun addHighlight(
        repo: SqliteLibraryRepository,
        bookId: Long,
        createdAt: Long = 1L,
        updatedAt: Long = 1L,
    ): Long = addAnnotation(
        repo,
        AnnotationRow(
            bookId = bookId,
            kind = "highlight",
            locatorJson = LOCATOR,
            quote = "quote " + bookId,
            color = "yellow",
            createdAt = createdAt,
            updatedAt = updatedAt,
        ),
    )

    private fun addAnnotation(repo: SqliteLibraryRepository, row: AnnotationRow): Long {
        val id = repo.addAnnotation(row)
        check(id > 0L) { "annotation insert failed for book " + row.bookId }
        return id
    }

    private fun scalar(db: SQLiteDatabase, sql: String, args: Array<String> = emptyArray()): Long =
        db.rawQuery(sql, args).use { cursor ->
            check(cursor.moveToFirst()) { "scalar query returned no row: " + sql }
            cursor.getLong(0)
        }

    private fun activeCount(db: SQLiteDatabase): Long =
        scalar(db, "SELECT COUNT(*) FROM annotations WHERE deleted_at IS NULL")

    private fun activeCountForBook(db: SQLiteDatabase, bookId: Long): Long =
        scalar(db, "SELECT COUNT(*) FROM annotations WHERE book_id = ? AND deleted_at IS NULL",
            arrayOf(bookId.toString()))

    private fun softDeletedCount(db: SQLiteDatabase, deletedAt: Long): Long =
        scalar(db, "SELECT COUNT(*) FROM annotations WHERE deleted_at = ?", arrayOf(deletedAt.toString()))

    private fun stampCount(db: SQLiteDatabase, annotationId: Long, stamp: Long): Long =
        scalar(db, "SELECT COUNT(*) FROM annotations WHERE id = ? AND deleted_at = ? AND updated_at = ?",
            arrayOf(annotationId.toString(), stamp.toString(), stamp.toString()))

    private fun updatedAtCount(db: SQLiteDatabase, updatedAt: Long): Long =
        scalar(db, "SELECT COUNT(*) FROM annotations WHERE updated_at = ?", arrayOf(updatedAt.toString()))

    private fun deletedAtOf(db: SQLiteDatabase, annotationId: Long): Long? =
        db.rawQuery("SELECT deleted_at FROM annotations WHERE id = ?", arrayOf(annotationId.toString()))
            .use { cursor ->
                check(cursor.moveToFirst()) { "annotation missing: " + annotationId }
                if (cursor.isNull(0)) null else cursor.getLong(0)
            }

    private fun updatedAtOf(db: SQLiteDatabase, annotationId: Long): Long =
        scalar(db, "SELECT updated_at FROM annotations WHERE id = ?", arrayOf(annotationId.toString()))

    private companion object {
        private const val TAG = "AnnotationRemovalIT"
        private const val DELETED_AT = 1_900_000_000_000L
        private const val LOCATOR = "v1|epub|dGVzdC54aHRtbA|0|0|5"
    }
}

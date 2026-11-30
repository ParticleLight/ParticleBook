package app.particlebook.android.data

import app.particlebook.android.ui.data.Book
import app.particlebook.android.ui.data.BookFormat
import app.particlebook.android.ui.data.LibraryCatalogBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round4 身份行为测试（当前 API，不改变生产公式）。
 *
 * 预期红：
 * 1. 同一个 Book 对象只做 tags 富化后，真实 Bridge/CatalogSync 不得把书、标注、进度拆成两行。
 * 2. Migration 与 Bridge 对同一组 saf-uri + fp 标签必须派生同一个新身份。
 *
 * 当前应绿守卫：
 * 3. 不同书复用同一个 raw UI id 时，不能覆盖/偷走原书的行、标注或进度。
 * 4. 不同 raw UI id 使用同一个 stable_key 时，复用已有 canonical 行。
 *
 * Book 新增 stableKey 后，构造默认值只派生一次；stable_key 仍由 BookRow 持久化。
 * 富化用例必须走 original.copy(tags = ...)，不能另造一个同 id、不同 tags 的 Book 冒充富化。
 */
class IdentityRedTest {

    private val safSha = StableKey.sha256Hex("pb30-saf-uri-42")
    private val otherSafSha = StableKey.sha256Hex("pb30-saf-uri-other")
    private val contentSha = StableKey.sha256Hex("pb30-content-42")

    /** 模拟真实富化后追加的系统标签：同一文件既有 SAF 身份，也有内容指纹。 */
    private val enrichedTags = listOf("saf-uri:" + safSha, "fp:236-" + contentSha)

    private fun book(
        id: Long,
        title: String = "PB30 Identity",
        filePath: String = "/books/pb30-identity.txt",
        fileSize: Long = 236,
        tags: List<String> = emptyList(),
    ): Book = Book(
        id = id,
        title = title,
        author = null,
        format = BookFormat.Text,
        filePath = filePath,
        fileSize = fileSize,
        addedAt = "2026-11-27T00:00:00Z",
        tags = tags,
    )

    /** 走真实 Bridge → CatalogSync，返回 uiId → SQLite id。 */
    private fun seed(repository: TestLibraryRepository, book: Book): Map<Long, Long> =
        CatalogSync.syncBookIds(
            repository,
            LibraryCatalogBridge.bookRows(listOf(book), now = 1_000L),
        )

    @Test
    fun enrichingSameBookTagsKeepsAnnotationsAndProgressOnOneCanonicalRow() {
        val repository = TestLibraryRepository()
        val original = book(id = 42L)
        assertEquals(mapOf(42L to 42L), seed(repository, original))

        repository.addAnnotation(
            AnnotationRow(
                bookId = 42L,
                kind = "note",
                locatorJson = "v1|text|0|10",
                note = "keep me",
                createdAt = 1_001L,
                updatedAt = 1_001L,
            ),
        )
        repository.saveProgress(
            ProgressRow(
                bookId = 42L,
                locatorJson = "v1|text|3|10",
                updatedAt = 1_002L,
            ),
        )

        // 真实富化：同一个对象只替换 tags；不是另造一个同 id 的 Book。
        val enriched = original.copy(tags = original.tags + enrichedTags)
        val remap = seed(repository, enriched)
        val canonicalId = remap.getValue(42L)

        assertEquals("旧标注必须仍挂在 canonical id", 1, repository.annotations(canonicalId).size)
        assertNotNull("旧进度必须仍挂在 canonical id", repository.progress(canonicalId))
        assertEquals("富化后不得分裂 canonical 行", 1, repository.bookCount())
        assertEquals("富化后必须继续使用原 canonical id", 42L, canonicalId)
    }

    @Test
    fun migrationAndBridgeDeriveSameIdentityFromSafAndFingerprintTags() {
        val legacy = LegacyBook(
            id = 42L,
            title = "PB30 Identity",
            author = "",
            format = "txt",
            filePath = "/books/pb30-identity.txt",
            fileSize = 236,
            addedAtRaw = "2026-11-27T00:00:00Z",
            tags = enrichedTags,
        )
        val migrationKey = LibraryMigrator(fileExists = { true })
            .buildPlan(LegacySnapshot(books = listOf(legacy), progress = emptyList(), downloads = emptyList()))
            .books
            .single()
            .stableKey

        val bridgeKey = LibraryCatalogBridge.bookRows(
            // 与 LegacyBook 相同的创建输入：一开始就带富化 tags，不是创建后再 copy。
            listOf(book(id = 42L, tags = enrichedTags)),
            now = 1_000L,
        ).single().stableKey

        assertEquals(
            "Migration 与 Bridge 对同一 saf+fp 必须收敛到同一身份",
            migrationKey,
            bridgeKey,
        )
    }

    @Test
    fun rawIdCollisionDoesNotStealExistingAnnotationsOrProgress() {
        val repository = TestLibraryRepository()
        assertEquals(mapOf(42L to 42L), seed(repository, book(id = 42L)))
        repository.addAnnotation(
            AnnotationRow(
                bookId = 42L,
                kind = "highlight",
                locatorJson = "v1|text|0|10",
                quote = "old book",
                createdAt = 1_003L,
                updatedAt = 1_003L,
            ),
        )
        repository.saveProgress(
            ProgressRow(bookId = 42L, locatorJson = "v1|text|2|10", updatedAt = 1_004L),
        )

        // 不同书复用了同一个 raw UI id；这是碰撞，不是富化，故意重新构造。
        val colliding = book(
            id = 42L,
            title = "Other Book",
            filePath = "/books/other.txt",
            fileSize = 99L,
            tags = listOf("saf-uri:" + otherSafSha),
        )
        val newId = seed(repository, colliding).getValue(42L)

        assertEquals(2, repository.bookCount())
        assertTrue("碰撞书必须获得不同 id，实际 " + newId, newId != 42L)
        assertEquals("legacy:42", repository.bookById(42L)?.stableKey)
        assertEquals("原标注仍属原书", 1, repository.annotations(42L).size)
        assertNotNull("原进度仍属原书", repository.progress(42L))
        assertTrue("碰撞书不得继承原标注", repository.annotations(newId).isEmpty())
        assertNull("碰撞书不得继承原进度", repository.progress(newId))
    }

    @Test
    fun sameStableKeyAliasReusesCanonicalRow() {
        val repository = TestLibraryRepository()
        val safeTag = "saf-uri:" + safSha
        assertEquals(mapOf(42L to 42L), seed(repository, book(id = 42L, tags = listOf(safeTag))))
        repository.addAnnotation(
            AnnotationRow(
                bookId = 42L,
                kind = "note",
                locatorJson = "v1|text|0|10",
                note = "kept",
                createdAt = 1_005L,
                updatedAt = 1_005L,
            ),
        )
        repository.saveProgress(
            ProgressRow(bookId = 42L, locatorJson = "v1|text|4|10", updatedAt = 1_006L),
        )

        // 不同 raw UI id，同一 stable_key：真实 alias 应复用 canonical 42。
        val alias = book(id = 900L, title = "Alias View", tags = listOf(safeTag))
        val remap = seed(repository, alias)

        assertEquals(42L, remap.getValue(900L))
        assertEquals(1, repository.bookCount())
        assertNull(repository.bookById(900L))
        assertEquals(1, repository.annotations(42L).size)
        assertNotNull(repository.progress(42L))
    }
}

package app.particlebook.android.data.backup

import app.particlebook.android.data.LibrarySchema
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 容器层校验：一个乱七八糟的 zip 必须在 stage 之前就被拦下。
 *
 * 这里刻意全部用坏包（重名、穿越、缺失、篡改、超版本），因为恢复路径的破坏性最大——
 * 只要有一个坏包被放行到 stage，用户的书库就会在重启后被替换成垃圾。
 */
class LibraryBackupZipSafetyTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var layout: LibraryBackupLayout
    private lateinit var stager: LibraryBackupStager
    private var archiveCounter = 0

    @Before
    fun setUp() {
        layout = LibraryBackupLayout(temporary.newFolder("files"))
        stager = LibraryBackupStager(layout)
    }

    @Test
    fun inspectAcceptsWellFormedArchive() {
        val payload = BackupTestData.payload(bookPaths = listOf("a.epub", "b.epub"))
        val manifest = BackupTestData.manifestForPayload(payload, bookCount = 2)
        val archive = archiveWith(payload, manifest)

        val inspected = stager.inspect(archive)

        assertEquals(2, inspected.bookCount)
        assertEquals(2, inspected.fileCount)
        assertEquals(manifest.totalBytes, inspected.totalBytes)
    }

    @Test
    fun inspectAcceptsEmptyLibrary() {
        val payload = BackupTestData.payload(bookPaths = emptyList())
        val archive = archiveWith(payload, BackupTestData.manifestForPayload(payload, bookCount = 0))

        assertEquals(0, stager.inspect(archive).fileCount)
    }

    @Test
    fun inspectRejectsFileWithoutManifest() {
        val archive = archive()
        TestZip.write(archive, BackupTestData.payload())

        assertBackupFailure(LibraryBackupFailure.NOT_ARCHIVE) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsNonZipFile() {
        val archive = archive()
        archive.writeText("这不是 zip")

        assertBackupFailure(LibraryBackupFailure.NOT_ARCHIVE) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsEmptyFile() {
        val archive = archive()
        archive.writeBytes(ByteArray(0))

        assertBackupFailure(LibraryBackupFailure.NOT_ARCHIVE) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsTraversalEntry() {
        val payload = BackupTestData.payload()
        val archive = archiveWith(
            payload,
            BackupTestData.manifestForPayload(payload),
            extra = listOf("../escape.bin" to "x".toByteArray()),
        )

        assertBackupFailure(LibraryBackupFailure.UNSAFE_ENTRY) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsNestedTraversalEntry() {
        val payload = BackupTestData.payload()
        val archive = archiveWith(
            payload,
            BackupTestData.manifestForPayload(payload),
            extra = listOf(LibraryBackupFormat.BOOK_FILES_PREFIX + "../escape.bin" to "x".toByteArray()),
        )

        assertBackupFailure(LibraryBackupFailure.UNSAFE_ENTRY) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsAbsolutePathEntry() {
        val payload = BackupTestData.payload()
        val archive = archiveWith(
            payload,
            BackupTestData.manifestForPayload(payload),
            extra = listOf("/data/evil.db" to "x".toByteArray()),
        )

        assertBackupFailure(LibraryBackupFailure.UNSAFE_ENTRY) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsWindowsDriveEntry() {
        val payload = BackupTestData.payload()
        val archive = archiveWith(
            payload,
            BackupTestData.manifestForPayload(payload),
            extra = listOf("C:/evil.db" to "x".toByteArray()),
        )

        assertBackupFailure(LibraryBackupFailure.UNSAFE_ENTRY) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsDuplicateEntry() {
        val payload = BackupTestData.payload()
        val archive = archiveWith(
            payload,
            BackupTestData.manifestForPayload(payload),
            extra = listOf(payload.first()),
        )

        assertBackupFailure(LibraryBackupFailure.DUPLICATE_ENTRY) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsMissingEntry() {
        val payload = BackupTestData.payload()
        val ghost = BackupTestData.entryOf(
            LibraryBackupFormat.BOOK_FILES_PREFIX + "ghost.epub",
            "ghost".toByteArray(),
        )
        val manifest = BackupTestData.manifestOf(
            entries = payload.map { (path, bytes) -> BackupTestData.entryOf(path, bytes) } + ghost,
            bookCount = 1,
        )
        val archive = archiveWith(payload, manifest)

        assertBackupFailure(LibraryBackupFailure.MISSING_ENTRY) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsUnregisteredEntry() {
        val payload = BackupTestData.payload()
        val archive = archiveWith(
            payload,
            BackupTestData.manifestForPayload(payload),
            extra = listOf(LibraryBackupFormat.BOOK_FILES_PREFIX + "sneaky.epub" to "sneaky".toByteArray()),
        )

        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsTamperedContent() {
        val original = BackupTestData.payload(bookPaths = listOf("a.epub"))
        val manifest = BackupTestData.manifestForPayload(original, bookCount = 1)
        // 同样的长度、不同的内容：只有 sha256 能发现。
        val tampered = original.map { (path, bytes) ->
            if (path == LibraryBackupFormat.BOOK_FILES_PREFIX + "a.epub") {
                path to "content:A.epub".toByteArray(Charsets.UTF_8)
            } else {
                path to bytes
            }
        }
        val archive = archiveWith(tampered, manifest)

        assertBackupFailure(LibraryBackupFailure.HASH_MISMATCH) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsDeclaredSizeMismatch() {
        val payload = BackupTestData.payload(bookPaths = listOf("a.epub"))
        val entries = payload.map { (path, bytes) ->
            val entry = BackupTestData.entryOf(path, bytes)
            if (path == LibraryBackupFormat.BOOKS_ENTRY) entry.copy(size = entry.size + 1) else entry
        }
        val archive = archiveWith(payload, BackupTestData.manifestOf(entries = entries, bookCount = 1))

        assertBackupFailure(LibraryBackupFailure.SIZE_MISMATCH) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsNewerFormatVersion() {
        val payload = BackupTestData.payload()
        val manifest = BackupTestData.manifestForPayload(payload)
        val bumped = manifest.encode().replace("\"formatVersion\":1", "\"formatVersion\":2")
        val archive = archive()
        TestZip.write(
            archive,
            payload + (LibraryBackupFormat.MANIFEST_ENTRY to bumped.toByteArray(Charsets.UTF_8)),
        )

        assertBackupFailure(LibraryBackupFailure.FORMAT_UNSUPPORTED) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsBooksCountMismatch() {
        val payload = BackupTestData.payload(bookPaths = listOf("a.epub"))
        val archive = archiveWith(payload, BackupTestData.manifestForPayload(payload, bookCount = 2))

        assertBackupFailure(LibraryBackupFailure.LIBRARY_INDEX_INVALID) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsInvalidDatabase() {
        val payload = BackupTestData.payload(database = "not a database".toByteArray())
        val archive = archiveWith(payload, BackupTestData.manifestForPayload(payload))

        assertBackupFailure(LibraryBackupFailure.DATABASE_INVALID) { stager.inspect(archive) }
    }

    @Test
    fun inspectRejectsDatabaseFromNewerSchema() {
        val payload = BackupTestData.payload(
            database = BackupTestData.sqliteBytes(userVersion = LibrarySchema.VERSION + 1),
        )
        val archive = archiveWith(payload, BackupTestData.manifestForPayload(payload))

        assertBackupFailure(LibraryBackupFailure.DATABASE_INVALID) { stager.inspect(archive) }
    }

    private fun archive(): File {
        archiveCounter += 1
        return File(temporary.root, "archive-" + archiveCounter + ".zip")
    }

    private fun archiveWith(
        payload: List<Pair<String, ByteArray>>,
        manifest: LibraryBackupManifest,
        extra: List<Pair<String, ByteArray>> = emptyList(),
    ): File {
        val archive = archive()
        if (extra.isEmpty()) {
            BackupTestData.writeArchive(archive, payload, manifest)
        } else {
            TestZip.write(archive, payload + extra + (LibraryBackupFormat.MANIFEST_ENTRY to manifest.encode().toByteArray(Charsets.UTF_8)))
        }
        return archive
    }
}

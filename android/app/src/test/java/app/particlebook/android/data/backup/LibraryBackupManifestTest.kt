package app.particlebook.android.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** manifest 是"这份备份能不能被信任"的唯一声明，所以它的编解码与自校验都要单独测。 */
class LibraryBackupManifestTest {

    @Test
    fun roundTripKeepsEveryField() {
        val payload = BackupTestData.payload(bookPaths = listOf("a.epub", "b.epub"))
        val manifest = BackupTestData.manifestForPayload(payload, bookCount = 2)

        val decoded = LibraryBackupManifest.decode(manifest.encode())

        assertEquals(LibraryBackupFormat.FORMAT_VERSION, decoded.formatVersion)
        assertEquals(BackupTestData.CREATED_AT, decoded.createdAt)
        assertEquals(BackupTestData.APP_VERSION, decoded.appVersion)
        assertEquals(2, decoded.bookCount)
        assertEquals(2, decoded.fileCount)
        assertEquals(manifest.totalBytes, decoded.totalBytes)
        assertEquals(manifest.entries.map { it.path }, decoded.entries.map { it.path })
        assertEquals(manifest.entries.map { it.sha256 }, decoded.entries.map { it.sha256 })
    }

    @Test
    fun ofDerivesCountsFromEntries() {
        val payload = BackupTestData.payload(bookPaths = listOf("a.epub", "b.epub", "c.epub"))
        val entries = payload.map { (path, bytes) -> BackupTestData.entryOf(path, bytes) }

        val manifest = BackupTestData.manifestOf(entries = entries, bookCount = 3)

        assertEquals(3, manifest.fileCount)
        assertEquals(payload.sumOf { it.second.size.toLong() }, manifest.totalBytes)
    }

    @Test
    fun decodeRejectsNewerFormatVersion() {
        val entries = validEntries()
        val json = manifestJson(entries = entries, totalBytes = sum(entries), formatVersion = 2)

        assertBackupFailure(LibraryBackupFailure.FORMAT_UNSUPPORTED) { LibraryBackupManifest.decode(json) }
    }

    @Test
    fun decodeRejectsZeroFormatVersion() {
        val entries = validEntries()
        val json = manifestJson(entries = entries, totalBytes = sum(entries), formatVersion = 0)

        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) { LibraryBackupManifest.decode(json) }
    }

    @Test
    fun decodeRejectsDuplicatePaths() {
        val entries = validEntries()
        val duplicated = entries + entries.last()
        val json = manifestJson(entries = duplicated, totalBytes = sum(duplicated))

        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) { LibraryBackupManifest.decode(json) }
    }

    @Test
    fun decodeRejectsMissingRequiredEntry() {
        val entries = validEntries().filterNot { it.path == LibraryBackupFormat.DATABASE_ENTRY }
        val json = manifestJson(entries = entries, totalBytes = sum(entries))

        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) { LibraryBackupManifest.decode(json) }
    }

    @Test
    fun decodeRejectsTotalBytesMismatch() {
        val entries = validEntries()
        val json = manifestJson(entries = entries, totalBytes = sum(entries) + 1)

        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) { LibraryBackupManifest.decode(json) }
    }

    @Test
    fun decodeRejectsTraversalPath() {
        val entries = validEntries() + LibraryBackupEntry("../evil.bin", 1, hash("x"))
        val json = manifestJson(entries = entries, totalBytes = sum(entries))

        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) { LibraryBackupManifest.decode(json) }
    }

    @Test
    fun decodeRejectsDirectoryEntryInManifest() {
        val entries = validEntries() + LibraryBackupEntry(LibraryBackupFormat.BOOK_FILES_PREFIX, 0, hash(""))
        val json = manifestJson(entries = entries, totalBytes = sum(entries))

        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) { LibraryBackupManifest.decode(json) }
    }

    @Test
    fun decodeRejectsUppercaseHash() {
        val entries = validEntries().map { entry ->
            if (entry.path == LibraryBackupFormat.BOOKS_ENTRY) entry.copy(sha256 = "A".repeat(64)) else entry
        }
        val json = manifestJson(entries = entries, totalBytes = sum(entries))

        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) { LibraryBackupManifest.decode(json) }
    }

    @Test
    fun decodeRejectsBrokenJson() {
        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) {
            LibraryBackupManifest.decode("{\"formatVersion\":1,")
        }
    }

    @Test
    fun decodeRejectsEmptyEntryList() {
        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) {
            LibraryBackupManifest.decode(manifestJson(entries = emptyList(), totalBytes = 0))
        }
    }

    @Test
    fun sha256HexShapeIsEnforced() {
        val entries = validEntries()
        val json = manifestJson(
            entries = listOf(entries.first().copy(sha256 = "zz")) + entries.drop(1),
            totalBytes = sum(entries),
        )
        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) { LibraryBackupManifest.decode(json) }

        assertTrue(isSha256Hex(hash("payload")))
        assertFalse(isSha256Hex("payload"))
        // 固定用大写十六进制，避免依赖 hash 内容恰好含字母而时真时假。
        assertFalse(isSha256Hex("A".repeat(64)))
    }

    @Test
    fun suggestedFileNameUsesLocalClockAndMillis() {
        val name = LibraryBackupFormat.suggestedFileName(1_700_000_000_000L)
        assertTrue(name, name.startsWith("particlebook-library-"))
        assertTrue(name, name.endsWith(".zip"))
        assertEquals("particlebook-library-".length + 13 + ".zip".length, name.length)
    }

    private fun validEntries(): List<LibraryBackupEntry> =
        BackupTestData.payload(bookPaths = listOf("a.epub"))
            .map { (path, bytes) -> BackupTestData.entryOf(path, bytes) }

    private fun hash(text: String): String = BackupTestData.sha256(text.toByteArray(Charsets.UTF_8))

    private fun sum(entries: List<LibraryBackupEntry>): Long = entries.sumOf { it.size }

    private fun manifestJson(
        entries: List<LibraryBackupEntry>,
        totalBytes: Long,
        formatVersion: Int = LibraryBackupFormat.FORMAT_VERSION,
        bookCount: Int = 1,
        fileCount: Int = 1,
    ): String {
        val entryJson = entries.joinToString(separator = ",") { entry ->
            "{\"path\":\"" + entry.path + "\",\"size\":" + entry.size +
                ",\"sha256\":\"" + entry.sha256 + "\"}"
        }
        return "{\"formatVersion\":" + formatVersion +
            ",\"createdAt\":" + BackupTestData.CREATED_AT +
            ",\"appVersion\":\"" + BackupTestData.APP_VERSION + "\"" +
            ",\"bookCount\":" + bookCount +
            ",\"fileCount\":" + fileCount +
            ",\"totalBytes\":" + totalBytes +
            ",\"entries\":[" + entryJson + "]}"
    }
}

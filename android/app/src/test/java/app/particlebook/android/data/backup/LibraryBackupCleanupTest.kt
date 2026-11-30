package app.particlebook.android.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 导出失败/取消的清理契约。
 *
 * 真机上"取消"发生在系统文件选择器里（不进导出代码）；一旦进了导出，失败必须自己擦干净：
 * cache 里不能留半截 zip，否则用户下一次可能把残包当成本次结果拷走。
 */
class LibraryBackupCleanupTest {

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun exportDeletesPartialArchiveWhenSourceDisappearsMidWrite() {
        val layout = libraryWithTwoBooks()
        val scratch = temporary.newFolder("scratch")
        val exporter = LibraryBackupExporter(layout, scratch, BackupTestData.APP_VERSION) {
            BackupTestData.CREATED_AT
        }
        var deleted = false

        try {
            exporter.export(layout.database) {
                if (!deleted) {
                    deleted = true
                    // 大文件写到一半时删掉后面才写的小文件：写 zip 已经发生，必须走清理分支。
                    assertTrue(File(layout.libraryDir, LATE_BOOK).delete())
                }
            }
            fail("备份源消失后导出必须失败")
        } catch (error: LibraryBackupException) {
            assertEquals(LibraryBackupFailure.EXPORT_FAILED, error.failure)
            assertTrue(error.message, error.message.contains("备份源"))
        }

        assertTrue("进度回调没有触发，测试前提不成立", deleted)
        assertEquals(
            "失败的导出不能在 cache 里留下 zip",
            emptyList<String>(),
            scratch.listFiles().orEmpty().map { it.name },
        )
    }

    @Test
    fun exportRefusesWhileARestoreIsPendingAndWritesNothing() {
        val layout = libraryWithTwoBooks()
        layout.prepareWorkRoot()
        PendingRestoreStore.write(
            layout,
            PendingRestoreMarker(RestoreDirection.APPLY, BackupTestData.CREATED_AT, BackupTestData.CREATED_AT, 2, 2),
        )
        val scratch = temporary.newFolder("scratch")

        assertBackupFailure(LibraryBackupFailure.PENDING_RESTORE_EXISTS) {
            LibraryBackupExporter(layout, scratch, BackupTestData.APP_VERSION).export(layout.database)
        }
        assertEquals(emptyList<String>(), scratch.listFiles().orEmpty().map { it.name })
    }

    @Test
    fun exportWithMissingSnapshotLeavesNoArchive() {
        val layout = libraryWithTwoBooks()
        val scratch = temporary.newFolder("scratch")
        val missing = File(temporary.root, "missing-snapshot.db")

        assertBackupFailure(LibraryBackupFailure.EXPORT_FAILED) {
            LibraryBackupExporter(layout, scratch, BackupTestData.APP_VERSION).export(missing)
        }
        assertTrue(scratch.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun successfulExportLeavesOnlyTheArchive() {
        val layout = libraryWithTwoBooks()
        val scratch = temporary.newFolder("scratch")

        val archive = LibraryBackupExporter(layout, scratch, BackupTestData.APP_VERSION) {
            BackupTestData.CREATED_AT
        }.export(layout.database)

        assertEquals(listOf(archive.file.name), scratch.listFiles().orEmpty().map { it.name })
        assertTrue(archive.file.isFile)
        assertTrue(archive.file.length() > 0L)
        LibraryBackupLayout.deleteRecursively(archive.file)
    }

    @Test
    fun clearDirectoryKeepsTheDirectoryAndDropsStaleFiles() {
        val scratch = temporary.newFolder("scratch")
        File(scratch, "half-written.zip").writeText("broken")
        val nested = File(scratch, "nested")
        assertTrue(nested.mkdirs())
        File(nested, "leftover").writeText("x")

        LibraryBackupLayout.clearDirectory(scratch)

        assertTrue(scratch.isDirectory)
        assertEquals(emptyList<String>(), scratch.listFiles().orEmpty().map { it.name })
    }

    @Test
    fun clearDirectoryToleratesMissingDirectory() {
        val missing = File(temporary.root, "not-created")

        LibraryBackupLayout.clearDirectory(missing)

        assertFalse(missing.exists())
    }

    /** 两份书 + 真实的 books.json/墓碑/db；大文件保证进度回调在写小文件之前触发。 */
    private fun libraryWithTwoBooks(): LibraryBackupLayout {
        val files = temporary.newFolder("files")
        val databases = temporary.newFolder("databases")
        val layout = LibraryBackupLayout(files, databaseDir = databases)
        layout.booksIndex.writeBytes(BackupTestData.booksIndex(BIG_BOOK, LATE_BOOK))
        layout.deletedFiles.writeText("fp:11-deadbeef")
        layout.database.writeBytes(BackupTestData.sqliteBytes())
        assertTrue(layout.libraryDir.mkdirs())
        File(layout.libraryDir, BIG_BOOK).writeBytes(ByteArray(600 * 1024) { index -> (index % 251).toByte() })
        File(layout.libraryDir, LATE_BOOK).writeBytes(ByteArray(1024))
        return layout
    }

    private companion object {
        const val BIG_BOOK = "aaa-big.epub"
        const val LATE_BOOK = "zzz-late.epub"
    }
}

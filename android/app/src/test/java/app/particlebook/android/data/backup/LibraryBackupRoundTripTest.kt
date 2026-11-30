package app.particlebook.android.data.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 端到端往返：导出器产出的 zip 必须能被恢复侧原样装回另一个书库。
 *
 * 其它测试各自盯一层（ExporterTest 看 zip 结构、StagerTest 看 stage、CoordinatorTest 看换库），
 * 这里只回答用户真正关心的问题：整库备份出去、删掉几本书、再恢复回来，拿到的是不是同一份字节。
 * 两套布局的 dataDir 与 databaseDir 刻意分开，覆盖"书在 filesDir、库在 filesDir/databases"的真机形状。
 */
class LibraryBackupRoundTripTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var source: LibraryBackupLayout
    private lateinit var target: LibraryBackupLayout
    private lateinit var scratch: File

    @Before
    fun setUp() {
        val root = temporary.newFolder("round-trip")
        source = layout(File(root, "source/files"), File(root, "source/files/databases"))
        target = layout(File(root, "target/files"), File(root, "target/files/databases"))
        scratch = File(root, "scratch").apply { mkdirs() }
    }

    @Test
    fun exportedLibraryRestoresByteForByte() {
        writeFullLibrary(source, "book-1.epub", "book-2.epub")
        // 过程文件不是书籍：导出时必须被跳过，恢复后也不能出现在书架里。
        File(source.libraryDir, "book-1.epub.tmp").writeText("half-written")
        File(source.libraryDir, "book-2.epub.deleted").writeText("quarantined")
        val expectedBooks = source.booksIndex.readBytes()
        val expectedDeleted = source.deletedFiles.readBytes()
        val expectedDatabase = source.database.readBytes()
        assertTrue(
            "数据库条目必须大于 100 字节的 SQLite 头，才能覆盖 prefix 读取",
            expectedDatabase.size > LibraryBackupContent.SQLITE_HEADER_BYTES,
        )

        val archive = export(source)
        try {
            val manifest = LibraryBackupStager(target).inspect(archive.file)
            assertEquals(2, manifest.bookCount)
            assertEquals(2, manifest.fileCount)
            assertEquals(
                setOf(
                    LibraryBackupFormat.BOOKS_ENTRY,
                    LibraryBackupFormat.DELETED_FILES_ENTRY,
                    LibraryBackupFormat.DATABASE_ENTRY,
                    LibraryBackupFormat.BOOK_FILES_PREFIX + "book-1.epub",
                    LibraryBackupFormat.BOOK_FILES_PREFIX + "book-2.epub",
                ),
                manifest.entries.map { it.path }.toSet(),
            )
            assertFalse(
                "manifest 不能登记过程文件",
                manifest.entries.any {
                    it.path.endsWith(".tmp") || it.path.endsWith(".deleted")
                },
            )
            assertEquals(
                expectedDatabase.size.toLong(),
                manifest.byPath.getValue(LibraryBackupFormat.DATABASE_ENTRY).size,
            )
            assertFalse("inspect 阶段不能碰 live", target.pendingMarker.exists())

            writeFullLibrary(target, "old.epub")
            target.database.writeBytes(BackupTestData.sqliteBytes(pageCount = 7))
            target.deletedFiles.writeText("fp:old")

            val staged = LibraryBackupStager(target).stage(archive.file, manifest)
            assertEquals(manifest.createdAt, staged.createdAt)
            assertEquals(2, staged.fileCount)
            assertTrue("stage 之后应有 pending 标记", target.pendingMarkerExists())
            assertEquals(
                "stage 不换入，live 应该还是旧书",
                listOf("old.epub"),
                target.libraryDir.listFiles().orEmpty().map { it.name },
            )

            val coordinator = RestoreCoordinator(target) { APPLIED_AT }
            val outcome = coordinator.applyPendingIfAny()

            assertNotNull(outcome)
            assertEquals(true, outcome?.applied)
            assertEquals(manifest.createdAt, outcome?.createdAt)
            assertEquals(APPLIED_AT, outcome?.at)
            assertArrayEquals(expectedBooks, target.booksIndex.readBytes())
            assertArrayEquals(expectedDeleted, target.deletedFiles.readBytes())
            assertArrayEquals(expectedDatabase, target.database.readBytes())
            assertEquals(
                listOf("book-1.epub", "book-2.epub"),
                target.libraryDir.listFiles().orEmpty().map { it.name }.sorted(),
            )
            assertFalse(File(target.libraryDir, "old.epub").exists())
            assertEquals(outcome, coordinator.lastOutcome())
            assertFalse(coordinator.hasPendingRestore())
            assertFalse(target.stage.exists())
            assertFalse(target.stageTemp.exists())
            assertFalse(target.rollback.exists())
        } finally {
            archive.file.delete()
        }
    }

    @Test
    fun emptyLibraryBackupRestoresEmptyLibrary() {
        // 全新安装、从未导入过书：没有 books.json、没有墓碑文件、没有 _pb_files。
        source.database.writeBytes(BackupTestData.sqliteBytes(pageCount = 2))
        val expectedDatabase = source.database.readBytes()

        val archive = export(source)
        try {
            val manifest = LibraryBackupStager(target).inspect(archive.file)
            assertEquals(0, manifest.bookCount)
            assertEquals(0, manifest.fileCount)
            assertEquals(
                setOf(
                    LibraryBackupFormat.BOOKS_ENTRY,
                    LibraryBackupFormat.DELETED_FILES_ENTRY,
                    LibraryBackupFormat.DATABASE_ENTRY,
                ),
                manifest.entries.map { it.path }.toSet(),
            )

            writeFullLibrary(target, "old.epub")
            LibraryBackupStager(target).stage(archive.file, manifest)
            val outcome = RestoreCoordinator(target) { APPLIED_AT }.applyPendingIfAny()

            assertEquals(true, outcome?.applied)
            assertArrayEquals(
                LibraryBackupFormat.EMPTY_BOOKS_INDEX.toByteArray(Charsets.UTF_8),
                target.booksIndex.readBytes(),
            )
            assertTrue(target.libraryDir.isDirectory)
            assertEquals(0, target.libraryDir.listFiles().orEmpty().size)
            assertTrue(target.deletedFiles.isFile)
            assertEquals(0L, target.deletedFiles.length())
            assertArrayEquals(expectedDatabase, target.database.readBytes())
        } finally {
            archive.file.delete()
        }
    }

    @Test
    fun inspectRefusesWhileRestoreIsPending() {
        writeFullLibrary(source, "book-1.epub")
        val archive = export(source)
        try {
            PendingRestoreStore.write(
                target,
                PendingRestoreMarker(
                    direction = RestoreDirection.APPLY,
                    createdAt = CREATED_AT,
                    stagedAt = APPLIED_AT,
                    bookCount = 0,
                    fileCount = 0,
                ),
            )
            assertBackupFailure(LibraryBackupFailure.PENDING_RESTORE_EXISTS) {
                LibraryBackupStager(target).inspect(archive.file)
            }
        } finally {
            archive.file.delete()
        }
    }

    @Test
    fun blockedRollbackDirectoryLeavesLiveUntouched() {
        writeFullLibrary(source, "book-1.epub", "book-2.epub")
        val archive = export(source)
        try {
            val manifest = LibraryBackupStager(target).inspect(archive.file)
            writeFullLibrary(target, "old.epub")
            target.database.writeBytes(BackupTestData.sqliteBytes(pageCount = 7))
            target.deletedFiles.writeText("fp:old")
            val oldBooks = target.booksIndex.readBytes()
            val oldDatabase = target.database.readBytes()
            LibraryBackupStager(target).stage(archive.file, manifest)

            // 用普通文件占住 rollback 目录：换库第一步就失败，此时 live 还没被搬动。
            target.rollback.writeText("blocked")
            val outcome = RestoreCoordinator(target) { APPLIED_AT }.applyPendingIfAny()

            assertNotNull(outcome)
            assertEquals(false, outcome?.applied)
            assertTrue(
                outcome?.detail.orEmpty(),
                outcome?.detail.orEmpty().contains("已回滚到原书库"),
            )
            assertArrayEquals(oldBooks, target.booksIndex.readBytes())
            assertArrayEquals(oldDatabase, target.database.readBytes())
            assertEquals("fp:old", target.deletedFiles.readText())
            assertEquals(
                listOf("old.epub"),
                target.libraryDir.listFiles().orEmpty().map { it.name },
            )
            assertFalse(target.pendingMarker.exists())
            assertFalse(target.stage.exists())
            assertFalse(target.rollback.exists())
        } finally {
            archive.file.delete()
        }
    }

    private fun layout(dataDir: File, databaseDir: File): LibraryBackupLayout {
        dataDir.mkdirs()
        databaseDir.mkdirs()
        return LibraryBackupLayout(dataDir = dataDir, databaseDir = databaseDir)
    }

    private fun writeFullLibrary(layout: LibraryBackupLayout, vararg bookNames: String) {
        layout.booksIndex.writeBytes(BackupTestData.booksIndex(*bookNames))
        layout.deletedFiles.writeText("fp:11-deadbeef")
        layout.database.writeBytes(BackupTestData.sqliteBytes(pageCount = 3))
        layout.libraryDir.mkdirs()
        bookNames.forEach { name -> File(layout.libraryDir, name).writeText("content:" + name) }
    }

    private fun export(layout: LibraryBackupLayout): LibraryBackupArchive {
        val snapshot = File(scratch, "snapshot.db")
        snapshot.writeBytes(layout.database.readBytes())
        return LibraryBackupExporter(
            layout = layout,
            scratchDir = scratch,
            appVersion = APP_VERSION,
        ).export(snapshot)
    }

    private companion object {
        const val CREATED_AT = BackupTestData.CREATED_AT
        const val APPLIED_AT = CREATED_AT + 60_000L
        const val APP_VERSION = BackupTestData.APP_VERSION
    }
}

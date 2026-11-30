package app.particlebook.android.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

/**
 * 导出：zip 里必须恰好有"manifest + 书库数据"，不多不少，且 manifest 永远在最后。
 *
 * 这个类只用临时目录，不碰 Android：导出的正确性（条目集合、哈希、顺序、失败清理）
 * 全部可以在纯 JVM 上钉死。
 */
class LibraryBackupExporterTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var dataDir: File
    private lateinit var scratchDir: File
    private lateinit var snapshotDir: File
    private lateinit var layout: LibraryBackupLayout

    @Before
    fun setUp() {
        dataDir = temporary.newFolder("files")
        scratchDir = temporary.newFolder("scratch")
        snapshotDir = temporary.newFolder("snapshots")
        layout = LibraryBackupLayout(dataDir)
    }

    @Test
    fun exportWritesManifestLastWithEveryLiveItem() {
        val snapshot = libraryOnDisk(bookNames = listOf("b1.epub"))

        val archive = exporter().export(snapshot)

        assertEquals(
            listOf(
                LibraryBackupFormat.BOOKS_ENTRY,
                LibraryBackupFormat.DELETED_FILES_ENTRY,
                LibraryBackupFormat.DATABASE_ENTRY,
                LibraryBackupFormat.BOOK_FILES_PREFIX + "b1.epub",
                LibraryBackupFormat.MANIFEST_ENTRY,
            ),
            entryNames(archive.file),
        )
        assertEquals(LibraryBackupFormat.suggestedFileName(BackupTestData.CREATED_AT), archive.export.fileName)
        assertEquals(1, archive.export.bookCount)
        assertEquals(1, archive.export.fileCount)
        assertEquals(archive.file.length(), archive.export.archiveBytes)
    }

    @Test
    fun exportManifestMatchesWrittenBytes() {
        val snapshot = libraryOnDisk(bookNames = listOf("b1.epub", "b2.epub"))

        val archive = exporter().export(snapshot)

        val manifest = readManifest(archive.file)
        assertEquals(BackupTestData.APP_VERSION, manifest.appVersion)
        assertEquals(2, manifest.bookCount)
        assertEquals(2, manifest.fileCount)
        assertEquals(archive.export.totalBytes, manifest.totalBytes)
        assertEquals(manifest.totalBytes, manifest.entries.sumOf { it.size })
        manifest.entries.forEach { entry ->
            assertEquals(entry.sha256, BackupTestData.sha256(readEntry(archive.file, entry.path)))
        }
    }

    @Test
    fun exportNeverIncludesWalShmOrBackupWorkspace() {
        val snapshot = libraryOnDisk(bookNames = listOf("b1.epub"))
        File(dataDir, "particlebook.db-wal").writeText("wal")
        File(dataDir, "particlebook.db-shm").writeText("shm")
        File(dataDir, LibraryBackupLayout.WORK_DIR_NAME).mkdirs()
        File(File(dataDir, LibraryBackupLayout.WORK_DIR_NAME), "leftover.txt").writeText("secret")
        File(File(dataDir, LibraryBackupFormat.BOOK_FILES_DIR), "nested").mkdirs()
        File(File(File(dataDir, LibraryBackupFormat.BOOK_FILES_DIR), "nested"), "deep.epub").writeText("deep")

        val names = entryNames(exporter().export(snapshot).file)

        assertTrue(names.toString(), names.none { it.endsWith("-wal") || it.endsWith("-shm") })
        assertTrue(names.toString(), names.none { it.startsWith(LibraryBackupLayout.WORK_DIR_NAME) })
        assertTrue(names.toString(), names.none { it.contains("nested") })
    }

    @Test
    fun exportSkipsTransientBookFiles() {
        val snapshot = libraryOnDisk(bookNames = listOf("b1.epub"))
        val library = File(dataDir, LibraryBackupFormat.BOOK_FILES_DIR)
        // 导入中途的 .tmp 与被隔离的 .deleted 都不是书；打包进去会在恢复后被冷启扫描误登记。
        File(library, "b1.epub.tmp").writeText("half-copied")
        File(library, "orphan.epub.deleted").writeText("isolated")

        val archive = exporter().export(snapshot)

        val names = entryNames(archive.file).filter { it.startsWith(LibraryBackupFormat.BOOK_FILES_PREFIX) }
        assertEquals(listOf("_pb_files/b1.epub"), names)
        assertEquals(1, archive.export.fileCount)
    }

    @Test
    fun exportOfEmptyLibraryWritesEmptyIndexAndNoBookFiles() {
        val snapshot = sqliteSnapshot()
        // 全新安装：既没有 books.json，也没有墓碑文件与 _pb_files 目录。

        val archive = exporter().export(snapshot)

        val manifest = readManifest(archive.file)
        assertEquals(0, manifest.bookCount)
        assertEquals(0, manifest.fileCount)
        assertEquals(
            LibraryBackupFormat.EMPTY_BOOKS_INDEX,
            String(readEntry(archive.file, LibraryBackupFormat.BOOKS_ENTRY), Charsets.UTF_8),
        )
        assertEquals(0, readEntry(archive.file, LibraryBackupFormat.DELETED_FILES_ENTRY).size)
        assertTrue(entryNames(archive.file).none { it.startsWith(LibraryBackupFormat.BOOK_FILES_PREFIX) })
    }

    @Test
    fun exportKeepsRawIndexWhenItCannotBeParsed() {
        val snapshot = sqliteSnapshot()
        val broken = "{\"version\":1,\"books\":[".toByteArray(Charsets.UTF_8)
        File(dataDir, LibraryBackupFormat.BOOKS_ENTRY).writeBytes(broken)

        val archive = exporter().export(snapshot)

        // 索引坏了也照样把原始字节备份出去；恢复侧再给"不是书库索引"的明确报错。
        assertEquals(0, archive.export.bookCount)
        assertTrue(readEntry(archive.file, LibraryBackupFormat.BOOKS_ENTRY).contentEquals(broken))
    }

    @Test
    fun exportOrdersBookFilesByName() {
        val snapshot = libraryOnDisk(bookNames = listOf("z.epub", "a.epub", "m.epub"))

        val names = entryNames(exporter().export(snapshot).file)
            .filter { it.startsWith(LibraryBackupFormat.BOOK_FILES_PREFIX) }

        assertEquals(
            listOf("_pb_files/a.epub", "_pb_files/m.epub", "_pb_files/z.epub"),
            names,
        )
    }

    @Test
    fun exportIsRejectedWhileRestoreIsPending() {
        val snapshot = libraryOnDisk(bookNames = listOf("b1.epub"))
        PendingRestoreStore.write(
            layout,
            PendingRestoreMarker(RestoreDirection.APPLY, BackupTestData.CREATED_AT, BackupTestData.CREATED_AT, 1, 1),
        )

        assertBackupFailure(LibraryBackupFailure.PENDING_RESTORE_EXISTS) { exporter().export(snapshot) }
        assertEquals(0, scratchDir.listFiles().orEmpty().size)
    }

    @Test
    fun exportFailsWhenSnapshotIsMissing() {
        libraryOnDisk(bookNames = listOf("b1.epub"))
        val missing = File(snapshotDir, "missing.db")

        assertBackupFailure(LibraryBackupFailure.EXPORT_FAILED) { exporter().export(missing) }
        assertEquals(0, scratchDir.listFiles().orEmpty().size)
    }

    @Test
    fun exportReportsProgressEndingAtOneHundredPercent() {
        val snapshot = libraryOnDisk(bookNames = listOf("b1.epub", "b2.epub"))
        val reports = ArrayList<LibraryBackupProgress>()

        val archive = exporter().export(snapshot) { progress -> reports.add(progress) }

        assertTrue(reports.isNotEmpty())
        assertEquals(archive.export.totalBytes, reports.last().doneBytes)
        assertEquals(100, reports.last().percent)
        reports.zipWithNext().forEach { (earlier, later) ->
            assertTrue("进度必须单调", later.doneBytes >= earlier.doneBytes)
        }
    }

    @Test
    fun exportedArchivePassesRestoreInspection() {
        val snapshot = libraryOnDisk(bookNames = listOf("b1.epub", "b2.epub"))
        val archive = exporter().export(snapshot)
        val restoreTarget = LibraryBackupLayout(temporary.newFolder("restore-target"))

        val manifest = LibraryBackupStager(restoreTarget).inspect(archive.file)

        assertEquals(2, manifest.bookCount)
        assertEquals(archive.export.totalBytes, manifest.totalBytes)
    }

    private fun exporter(): LibraryBackupExporter = LibraryBackupExporter(
        layout = layout,
        scratchDir = scratchDir,
        appVersion = BackupTestData.APP_VERSION,
        now = { BackupTestData.CREATED_AT },
    )

    /** 在 dataDir 里铺一份"有书"的书库，返回一个独立的数据库快照文件。 */
    private fun libraryOnDisk(bookNames: List<String>): File {
        File(dataDir, LibraryBackupFormat.BOOKS_ENTRY).writeBytes(BackupTestData.booksIndex(*bookNames.toTypedArray()))
        File(dataDir, LibraryBackupFormat.DELETED_FILES_ENTRY).writeText("fp:11-deadbeef")
        File(dataDir, LibraryBackupFormat.DATABASE_ENTRY).writeBytes(BackupTestData.sqliteBytes())
        val library = File(dataDir, LibraryBackupFormat.BOOK_FILES_DIR)
        library.mkdirs()
        bookNames.forEach { name -> File(library, name).writeText("body:" + name) }
        return sqliteSnapshot()
    }

    private fun sqliteSnapshot(): File = File(snapshotDir, "snapshot.db").apply {
        writeBytes(BackupTestData.sqliteBytes())
    }

    private fun entryNames(archive: File): List<String> = ZipFile(archive).use { zip ->
        zip.entries().asSequence().map { it.name }.toList()
    }

    private fun readEntry(archive: File, name: String): ByteArray = ZipFile(archive).use { zip ->
        zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
    }

    private fun readManifest(archive: File): LibraryBackupManifest =
        LibraryBackupManifest.decode(String(readEntry(archive, LibraryBackupFormat.MANIFEST_ENTRY), Charsets.UTF_8))
}

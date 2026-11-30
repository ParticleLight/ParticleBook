package app.particlebook.android.data.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * stage：把"用户已确认"的备份落到 stage 目录 + 写标记，全程不碰 live。
 *
 * 这里最关键的断言全在失败分支上——stage 半途失败时，live 必须一个字节都没变，
 * 也不能留下任何能被下次启动误认成"待应用恢复"的残骸。
 */
class LibraryBackupStagerTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var dataDir: File
    private lateinit var layout: LibraryBackupLayout
    private lateinit var stager: LibraryBackupStager
    private var counter = 0

    @Before
    fun setUp() {
        dataDir = temporary.newFolder("files")
        layout = LibraryBackupLayout(dataDir)
        stager = LibraryBackupStager(layout, now = { STAGED_AT })
    }

    @Test
    fun stageWritesStagedLibraryAndApplyMarker() {
        val liveBefore = liveLibrary()
        val payload = BackupTestData.payload(bookPaths = listOf("a.epub", "b.epub"))
        val archive = archiveWith(payload, BackupTestData.manifestForPayload(payload, bookCount = 2))

        val staged = stager.stage(archive, stager.inspect(archive))

        assertEquals(BackupTestData.CREATED_AT, staged.createdAt)
        assertEquals(2, staged.bookCount)
        assertEquals(2, staged.fileCount)

        assertArrayEquals(
            payload.first { it.first == LibraryBackupFormat.BOOKS_ENTRY }.second,
            layout.stagedFile(LibraryDataItem.BOOKS).readBytes(),
        )
        assertTrue(layout.stagedFile(LibraryDataItem.DELETED_FILES).isFile)
        assertTrue(layout.stagedFile(LibraryDataItem.DATABASE).isFile)
        assertEquals(
            listOf("a.epub", "b.epub"),
            layout.stagedFile(LibraryDataItem.BOOK_FILES).listFiles().orEmpty().map { it.name }.sorted(),
        )
        assertFalse(layout.stageTemp.exists())

        val marker = PendingRestoreStore.read(layout)
        assertEquals(RestoreDirection.APPLY, marker?.direction)
        assertEquals(BackupTestData.CREATED_AT, marker?.createdAt)
        assertEquals(STAGED_AT, marker?.stagedAt)
        assertEquals(2, marker?.bookCount)

        // live 仍是旧的。
        assertLiveUnchanged(liveBefore)
        assertTrue(File(layout.libraryDir, "old.epub").isFile)
    }

    @Test
    fun stageLeavesLiveUntouchedWhenArchiveChangedAfterInspect() {
        val liveBefore = liveLibrary()
        val payload = BackupTestData.payload(bookPaths = listOf("a.epub"))
        val manifest = BackupTestData.manifestForPayload(payload)
        val archive = archiveWith(payload, manifest)
        stager.inspect(archive)

        // 校验与暂存之间 zip 被换掉：截断的书籍文件与 manifest 对不上。
        val swapped = payload.map { (path, bytes) ->
            if (path == LibraryBackupFormat.BOOK_FILES_PREFIX + "a.epub") path to "tiny".toByteArray() else path to bytes
        }
        BackupTestData.writeArchive(archive, swapped, manifest)

        assertBackupFailure(LibraryBackupFailure.SIZE_MISMATCH) { stager.stage(archive, manifest) }

        assertFalse(layout.stage.exists())
        assertFalse(layout.stageTemp.exists())
        assertFalse(layout.pendingMarker.exists())
        assertLiveUnchanged(liveBefore)
    }

    @Test
    fun stageFailsWhenArchiveDisappearsAfterInspect() {
        val liveBefore = liveLibrary()
        val payload = BackupTestData.payload(bookPaths = listOf("a.epub"))
        val manifest = BackupTestData.manifestForPayload(payload)
        val archive = archiveWith(payload, manifest)
        stager.inspect(archive)
        assertTrue(archive.delete())

        assertBackupFailure(LibraryBackupFailure.NOT_ARCHIVE) { stager.stage(archive, manifest) }

        assertFalse(layout.stage.exists())
        assertFalse(layout.stageTemp.exists())
        assertFalse(layout.pendingMarker.exists())
        assertLiveUnchanged(liveBefore)
    }

    @Test
    fun stageRefusesWhileAnotherRestoreIsPending() {
        val payload = BackupTestData.payload(bookPaths = listOf("a.epub"))
        val manifest = BackupTestData.manifestForPayload(payload)
        val archive = archiveWith(payload, manifest)
        PendingRestoreStore.write(
            layout,
            PendingRestoreMarker(RestoreDirection.APPLY, 1L, 2L, 0, 0),
        )

        assertBackupFailure(LibraryBackupFailure.PENDING_RESTORE_EXISTS) { stager.inspect(archive) }
        assertBackupFailure(LibraryBackupFailure.PENDING_RESTORE_EXISTS) { stager.stage(archive, manifest) }
    }

    @Test
    fun stageCreatesEmptyBookFilesDirectoryForEmptyLibrary() {
        val payload = BackupTestData.payload(bookPaths = emptyList())
        val archive = archiveWith(payload, BackupTestData.manifestForPayload(payload, bookCount = 0))

        val staged = stager.stage(archive, stager.inspect(archive))

        assertEquals(0, staged.fileCount)
        val stagedLibrary = layout.stagedFile(LibraryDataItem.BOOK_FILES)
        assertTrue(stagedLibrary.isDirectory)
        assertEquals(0, stagedLibrary.listFiles().orEmpty().size)
    }

    @Test
    fun stageRemovesLeftoversFromInterruptedAttempts() {
        liveLibrary()
        layout.prepareWorkRoot()
        File(layout.stageTemp, "garbage.txt").parentFile?.mkdirs()
        File(layout.stageTemp, "garbage.txt").writeText("garbage")
        File(layout.stage, "garbage.txt").parentFile?.mkdirs()
        File(layout.stage, "garbage.txt").writeText("garbage")
        val payload = BackupTestData.payload(bookPaths = listOf("a.epub"))
        val archive = archiveWith(payload, BackupTestData.manifestForPayload(payload))

        stager.stage(archive, stager.inspect(archive))

        assertFalse(File(layout.stage, "garbage.txt").exists())
        assertFalse(File(layout.stageTemp, "garbage.txt").exists())
        assertTrue(File(layout.stage, LibraryBackupFormat.BOOKS_ENTRY).isFile)
    }

    @Test
    fun stageReportsProgressEndingAtTotalBytes() {
        liveLibrary()
        val payload = BackupTestData.payload(bookPaths = listOf("a.epub", "b.epub"))
        val manifest = BackupTestData.manifestForPayload(payload, bookCount = 2)
        val archive = archiveWith(payload, manifest)
        val reports = ArrayList<LibraryBackupProgress>()

        stager.stage(archive, manifest) { progress -> reports.add(progress) }

        assertTrue(reports.isNotEmpty())
        assertEquals(manifest.totalBytes, reports.last().doneBytes)
        assertEquals(100, reports.last().percent)
    }

    @Test
    fun inspectDoesNotWriteAnything() {
        liveLibrary()
        val payload = BackupTestData.payload(bookPaths = listOf("a.epub"))
        val archive = archiveWith(payload, BackupTestData.manifestForPayload(payload))

        stager.inspect(archive)

        assertNull(PendingRestoreStore.read(layout))
        assertFalse(layout.stage.exists())
        assertFalse(layout.stageTemp.exists())
    }

    private fun liveLibrary(): Map<String, ByteArray> {
        File(dataDir, LibraryBackupFormat.BOOKS_ENTRY).writeBytes(BackupTestData.booksIndex("old.epub"))
        File(dataDir, LibraryBackupFormat.DELETED_FILES_ENTRY).writeText("fp:old")
        File(dataDir, LibraryBackupFormat.DATABASE_ENTRY).writeBytes(BackupTestData.sqliteBytes(pageCount = 3))
        File(dataDir, LibraryBackupFormat.BOOK_FILES_DIR).mkdirs()
        File(File(dataDir, LibraryBackupFormat.BOOK_FILES_DIR), "old.epub").writeText("old-body")
        return liveSnapshot()
    }

    private fun assertLiveUnchanged(expected: Map<String, ByteArray>) {
        expected.forEach { (path, bytes) ->
            val live = if (path.startsWith(LibraryBackupFormat.BOOK_FILES_PREFIX)) {
                File(layout.libraryDir, path.removePrefix(LibraryBackupFormat.BOOK_FILES_PREFIX))
            } else {
                File(dataDir, path)
            }
            assertArrayEquals("live 被改动：" + path, bytes, live.readBytes())
        }
    }

    private fun liveSnapshot(): Map<String, ByteArray> = mapOf(
        LibraryBackupFormat.BOOKS_ENTRY to layout.booksIndex.readBytes(),
        LibraryBackupFormat.DELETED_FILES_ENTRY to layout.deletedFiles.readBytes(),
        LibraryBackupFormat.DATABASE_ENTRY to layout.database.readBytes(),
        LibraryBackupFormat.BOOK_FILES_PREFIX + "old.epub" to File(layout.libraryDir, "old.epub").readBytes(),
    )

    private fun archiveWith(
        payload: List<Pair<String, ByteArray>>,
        manifest: LibraryBackupManifest,
    ): File {
        counter += 1
        val archive = File(temporary.root, "archive-" + counter + ".zip")
        BackupTestData.writeArchive(archive, payload, manifest)
        return archive
    }

    private companion object {
        const val STAGED_AT = 1_700_000_500_000L
    }
}

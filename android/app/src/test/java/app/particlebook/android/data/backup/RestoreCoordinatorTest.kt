package app.particlebook.android.data.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 启动期换库状态机：这是唯一会真正覆盖用户书库的代码，所以每条失败路径都要有断言。
 *
 * 断言的重点不是"成功时换了"，而是"失败时 live 一个字节没变、标记与现场还能让下次启动接上"。
 */
class RestoreCoordinatorTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var dataDir: File
    private lateinit var layout: LibraryBackupLayout
    private lateinit var coordinator: RestoreCoordinator

    @Before
    fun setUp() {
        dataDir = temporary.newFolder("files")
        layout = LibraryBackupLayout(dataDir)
        coordinator = RestoreCoordinator(layout) { APPLIED_AT }
    }

    @Test
    fun applySwapsStagedLibraryIntoLive() {
        liveLibrary()
        stageLibrary()
        writeMarker(RestoreDirection.APPLY)

        val outcome = coordinator.applyPendingIfAny()

        assertNotNull(outcome)
        assertEquals(true, outcome?.applied)
        assertEquals(APPLIED_AT, outcome?.at)
        assertEquals(CREATED_AT, outcome?.createdAt)
        assertArrayEquals(indexJson("new"), layout.booksIndex.readBytes())
        assertEquals("fp:new", layout.deletedFiles.readText())
        assertEquals(20480L, layout.database.length())
        assertEquals(listOf("new.epub"), layout.libraryDir.listFiles().orEmpty().map { it.name })

        assertFalse(layout.stage.exists())
        assertFalse(layout.stageTemp.exists())
        assertFalse(layout.rollback.exists())
        assertFalse(layout.pendingMarker.exists())
        assertFalse(coordinator.hasPendingRestore())
        assertNull(coordinator.pendingRestore())
        assertEquals(outcome, coordinator.lastOutcome())
    }

    @Test
    fun applyResumesAfterPartialSwap() {
        // 模拟上次"换了 books/deleted/_pb_files，换 db 时被杀"。
        liveLibrary(booksMarker = "new", bookNames = listOf("new.epub"))
        layout.rollback.mkdirs()
        File(layout.rollback, LibraryBackupFormat.BOOKS_ENTRY).writeBytes(indexJson("old"))
        File(layout.rollback, LibraryBackupFormat.DELETED_FILES_ENTRY).writeText("fp:old")
        File(layout.rollback, LibraryBackupFormat.BOOK_FILES_DIR).mkdirs()
        File(File(layout.rollback, LibraryBackupFormat.BOOK_FILES_DIR), "old.epub").writeText("old-body")
        layout.stage.mkdirs()
        File(layout.stage, LibraryBackupFormat.DATABASE_ENTRY).writeBytes(BackupTestData.sqliteBytes(pageCount = 5))
        writeMarker(RestoreDirection.APPLY)

        val outcome = coordinator.applyPendingIfAny()

        assertEquals(true, outcome?.applied)
        assertArrayEquals(indexJson("new"), layout.booksIndex.readBytes())
        assertEquals(20480L, layout.database.length())
        assertEquals(listOf("new.epub"), layout.libraryDir.listFiles().orEmpty().map { it.name })
        assertFalse(layout.stage.exists())
        assertFalse(layout.rollback.exists())
        assertFalse(layout.pendingMarker.exists())
    }

    @Test
    fun applyRollsBackToPreviousLibraryWhenSwapFails() {
        liveLibrary()
        stageLibrary()
        writeMarker(RestoreDirection.APPLY)
        // rollback 位置被一个普通文件占住：换库第一步就失败，但 live 还没被搬动。
        layout.rollback.writeText("blocked")

        val outcome = coordinator.applyPendingIfAny()

        assertNotNull(outcome)
        assertEquals(false, outcome?.applied)
        assertTrue(outcome?.detail.orEmpty(), outcome?.detail.orEmpty().contains("已回滚到原书库"))
        assertLiveLibraryIntact()

        assertFalse(layout.stage.exists())
        assertFalse(layout.rollback.exists())
        assertFalse(layout.pendingMarker.exists())
        assertEquals(outcome, coordinator.lastOutcome())
    }

    @Test
    fun resumeRollbackRestoresPreviousLibrary() {
        liveLibrary(booksMarker = "new", bookNames = listOf("new.epub"), pageCount = 5)
        layout.rollback.mkdirs()
        File(layout.rollback, LibraryBackupFormat.BOOKS_ENTRY).writeBytes(indexJson("old"))
        File(layout.rollback, LibraryBackupFormat.DELETED_FILES_ENTRY).writeText("fp:old")
        File(layout.rollback, LibraryBackupFormat.DATABASE_ENTRY).writeBytes(BackupTestData.sqliteBytes(pageCount = 3))
        File(layout.rollback, LibraryBackupFormat.BOOK_FILES_DIR).mkdirs()
        File(File(layout.rollback, LibraryBackupFormat.BOOK_FILES_DIR), "old.epub").writeText("old-body")
        writeMarker(RestoreDirection.ROLLBACK)

        val outcome = coordinator.applyPendingIfAny()

        assertEquals(false, outcome?.applied)
        assertTrue(outcome?.detail.orEmpty(), outcome?.detail.orEmpty().contains("已回滚到原书库"))
        assertArrayEquals(indexJson("old"), layout.booksIndex.readBytes())
        assertEquals(12288L, layout.database.length())
        assertEquals(listOf("old.epub"), layout.libraryDir.listFiles().orEmpty().map { it.name })

        assertFalse(layout.rollback.exists())
        assertFalse(layout.pendingMarker.exists())
    }

    @Test
    fun emptyLibraryBackupClearsBookFiles() {
        liveLibrary()
        stageLibrary(booksMarker = null, bookNames = emptyList())
        writeMarker(RestoreDirection.APPLY)

        val outcome = coordinator.applyPendingIfAny()

        assertEquals(true, outcome?.applied)
        assertEquals(0, layout.libraryDir.listFiles().orEmpty().size)
        assertArrayEquals(emptyIndexJson(), layout.booksIndex.readBytes())
        assertFalse(layout.rollback.exists())
    }

    @Test
    fun noMarkerOnlyCleansOrphans() {
        liveLibrary()
        layout.workRoot.mkdirs()
        layout.stage.mkdirs()
        File(layout.stage, "garbage.txt").writeText("garbage")
        layout.stageTemp.mkdirs()
        File(layout.stageTemp, "garbage.txt").writeText("garbage")

        assertNull(coordinator.applyPendingIfAny())

        assertLiveLibraryIntact()
        assertFalse(layout.stage.exists())
        assertFalse(layout.stageTemp.exists())
    }

    @Test
    fun corruptMarkerIsQuarantinedWithoutTouchingLive() {
        liveLibrary()
        stageLibrary()
        layout.pendingMarker.writeText("{ this is not json")

        val outcome = coordinator.applyPendingIfAny()

        assertEquals(false, outcome?.applied)
        assertTrue(outcome?.detail.orEmpty(), outcome?.detail.orEmpty().contains("标记损坏"))
        assertLiveLibraryIntact()
        assertFalse(layout.pendingMarker.exists())
        // 现场保留：stage 与隔离出来的损坏标记都还在，供人工排查。
        assertTrue(layout.stage.exists())
        val quarantined = layout.workRoot.listFiles().orEmpty()
            .filter { it.name.startsWith(layout.pendingMarker.name + ".corrupt-") }
        assertEquals(1, quarantined.size)
        assertFalse(coordinator.hasPendingRestore())
    }

    @Test
    fun cancelPendingOnlyClearsApplyDirection() {
        liveLibrary()
        stageLibrary()
        writeMarker(RestoreDirection.APPLY)

        assertTrue(coordinator.cancelPending())
        assertFalse(layout.stage.exists())
        assertFalse(layout.pendingMarker.exists())
        assertLiveLibraryIntact()

        writeMarker(RestoreDirection.ROLLBACK)
        assertFalse(coordinator.cancelPending())
        assertTrue(layout.pendingMarker.exists())
    }

    @Test
    fun pendingRestoreSummarisesMarker() {
        liveLibrary()
        layout.prepareWorkRoot()
        PendingRestoreStore.write(
            layout,
            PendingRestoreMarker(RestoreDirection.APPLY, CREATED_AT, STAGED_AT, 3, 4),
        )

        assertEquals(
            LibraryPendingRestore(createdAt = CREATED_AT, stagedAt = STAGED_AT, bookCount = 3, fileCount = 4),
            coordinator.pendingRestore(),
        )
        assertTrue(coordinator.hasPendingRestore())
        assertEquals(RestoreDirection.APPLY, coordinator.pendingDirection())
    }

    @Test
    fun applySwapsDatabaseInItsOwnDirectory() {
        // Android 上主库在 filesDir/databases，books.json 与 _pb_files 在 filesDir 根：
        // 两处必须各自换入，否则会出现"书架换了、进度还是旧的"。
        val databaseDir = temporary.newFolder("databases")
        val split = LibraryBackupLayout(dataDir, databaseDir = databaseDir)
        val splitCoordinator = RestoreCoordinator(split) { APPLIED_AT }
        File(dataDir, LibraryBackupFormat.BOOKS_ENTRY).writeBytes(indexJson("old"))
        File(dataDir, LibraryBackupFormat.DELETED_FILES_ENTRY).writeText("fp:old")
        File(databaseDir, LibraryBackupFormat.DATABASE_ENTRY).writeBytes(BackupTestData.sqliteBytes(pageCount = 3))
        split.prepareWorkRoot()
        split.stage.mkdirs()
        File(split.stage, LibraryBackupFormat.BOOKS_ENTRY).writeBytes(indexJson("new"))
        File(split.stage, LibraryBackupFormat.DELETED_FILES_ENTRY).writeText("fp:new")
        File(split.stage, LibraryBackupFormat.DATABASE_ENTRY).writeBytes(BackupTestData.sqliteBytes(pageCount = 5))
        PendingRestoreStore.write(
            split,
            PendingRestoreMarker(RestoreDirection.APPLY, CREATED_AT, STAGED_AT, 1, 0),
        )

        val outcome = splitCoordinator.applyPendingIfAny()

        assertEquals(true, outcome?.applied)
        assertEquals(20480L, split.database.length())
        assertArrayEquals(indexJson("new"), File(dataDir, LibraryBackupFormat.BOOKS_ENTRY).readBytes())
        // 关键断言：主库没有被搬到 filesDir 根下。
        assertFalse(File(dataDir, LibraryBackupFormat.DATABASE_ENTRY).exists())
        assertFalse(split.rollback.exists())
        assertFalse(split.pendingMarker.exists())
    }

    @Test
    fun rollbackRestoresDatabaseIntoItsOwnDirectory() {
        val databaseDir = temporary.newFolder("databases")
        val split = LibraryBackupLayout(dataDir, databaseDir = databaseDir)
        val splitCoordinator = RestoreCoordinator(split) { APPLIED_AT }
        File(dataDir, LibraryBackupFormat.BOOKS_ENTRY).writeBytes(indexJson("new"))
        File(databaseDir, LibraryBackupFormat.DATABASE_ENTRY).writeBytes(BackupTestData.sqliteBytes(pageCount = 5))
        split.prepareWorkRoot()
        split.rollback.mkdirs()
        File(split.rollback, LibraryBackupFormat.BOOKS_ENTRY).writeBytes(indexJson("old"))
        File(split.rollback, LibraryBackupFormat.DATABASE_ENTRY).writeBytes(BackupTestData.sqliteBytes(pageCount = 3))
        PendingRestoreStore.write(
            split,
            PendingRestoreMarker(RestoreDirection.ROLLBACK, CREATED_AT, STAGED_AT, 1, 0),
        )

        val outcome = splitCoordinator.applyPendingIfAny()

        assertEquals(false, outcome?.applied)
        assertEquals(12288L, split.database.length())
        assertArrayEquals(indexJson("old"), File(dataDir, LibraryBackupFormat.BOOKS_ENTRY).readBytes())
        assertFalse(File(dataDir, LibraryBackupFormat.DATABASE_ENTRY).exists())
        assertFalse(split.rollback.exists())
        assertFalse(split.pendingMarker.exists())
    }

    @Test
    fun acknowledgeOutcomeClearsOnlyTheNotice() {
        liveLibrary()
        layout.prepareWorkRoot()
        PendingRestoreStore.writeOutcome(
            layout,
            LibraryRestoreOutcome(
                applied = false,
                at = APPLIED_AT,
                createdAt = CREATED_AT,
                detail = "恢复失败，已回滚到原书库：暂存缺失",
            ),
        )

        assertTrue(coordinator.acknowledgeOutcome())

        assertNull(coordinator.lastOutcome())
        assertFalse(layout.lastOutcome.exists())
        // live 一个字节没动：确认提示不是恢复流程的一部分。
        assertLiveLibraryIntact()
    }

    @Test
    fun acknowledgeOutcomeIsIdempotentAndKeepsPendingMarker() {
        liveLibrary()
        stageLibrary()
        writeMarker(RestoreDirection.APPLY)
        PendingRestoreStore.writeOutcome(
            layout,
            LibraryRestoreOutcome(applied = false, at = APPLIED_AT, createdAt = CREATED_AT, detail = "已回滚"),
        )

        assertTrue(coordinator.acknowledgeOutcome())
        assertFalse(coordinator.acknowledgeOutcome())

        assertTrue(coordinator.hasPendingRestore())
        assertTrue(layout.pendingMarker.isFile)
        assertTrue(layout.stage.isDirectory)
        assertLiveLibraryIntact()
    }

    private fun liveLibrary(
        booksMarker: String? = "old",
        bookNames: List<String> = listOf("old.epub"),
        pageCount: Int = 3,
    ) {
        layout.booksIndex.writeBytes(if (booksMarker == null) emptyIndexJson() else indexJson(booksMarker))
        layout.deletedFiles.writeText("fp:old")
        layout.database.writeBytes(BackupTestData.sqliteBytes(pageCount = pageCount))
        layout.libraryDir.mkdirs()
        bookNames.forEach { name -> File(layout.libraryDir, name).writeText("old-body") }
    }

    private fun assertLiveLibraryIntact() {
        assertArrayEquals(indexJson("old"), layout.booksIndex.readBytes())
        assertEquals("fp:old", layout.deletedFiles.readText())
        assertEquals(12288L, layout.database.length())
        assertEquals(listOf("old.epub"), layout.libraryDir.listFiles().orEmpty().map { it.name })
    }

    /** 铺一份"新书库"的 stage（与 stager.stage 的产物同名同结构）。 */
    private fun stageLibrary(
        booksMarker: String? = "new",
        bookNames: List<String> = listOf("new.epub"),
    ) {
        layout.prepareWorkRoot()
        layout.stage.mkdirs()
        File(layout.stage, LibraryBackupFormat.BOOKS_ENTRY)
            .writeBytes(if (booksMarker == null) emptyIndexJson() else indexJson(booksMarker))
        File(layout.stage, LibraryBackupFormat.DELETED_FILES_ENTRY).writeText("fp:new")
        File(layout.stage, LibraryBackupFormat.DATABASE_ENTRY).writeBytes(BackupTestData.sqliteBytes(pageCount = 5))
        val stagedLibrary = File(layout.stage, LibraryBackupFormat.BOOK_FILES_DIR)
        stagedLibrary.mkdirs()
        bookNames.forEach { name -> File(stagedLibrary, name).writeText("new-body") }
    }

    private fun writeMarker(direction: RestoreDirection) {
        PendingRestoreStore.write(
            layout,
            PendingRestoreMarker(
                direction = direction,
                createdAt = CREATED_AT,
                stagedAt = STAGED_AT,
                bookCount = 1,
                fileCount = 1,
            ),
        )
    }

    private fun indexJson(marker: String): ByteArray = ("{\"version\":1,\"books\":[{\"id\":\"" + marker +
        "\",\"title\":\"t\",\"filePath\":\"" + marker + ".epub\"}]}").toByteArray(Charsets.UTF_8)

    private fun emptyIndexJson(): ByteArray = LibraryBackupFormat.EMPTY_BOOKS_INDEX.toByteArray(Charsets.UTF_8)

    private companion object {
        const val CREATED_AT = 1_700_000_000_000L
        const val STAGED_AT = 1_700_000_500_000L
        const val APPLIED_AT = 1_700_001_000_000L
    }
}

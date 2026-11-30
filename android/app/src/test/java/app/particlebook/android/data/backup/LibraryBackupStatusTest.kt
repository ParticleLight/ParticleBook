package app.particlebook.android.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置页文案的纯函数测试。
 *
 * 重点钉住两条用户可见承诺：待应用时必须说"重启后生效"；启动期失败必须把原因原样带到提醒里。
 */
class LibraryBackupStatusTest {

    private val pending = LibraryPendingRestore(
        createdAt = CREATED_AT,
        stagedAt = STAGED_AT,
        bookCount = 3,
        fileCount = 4,
    )

    @Test
    fun exportMessageReportsCountsAndArchiveSize() {
        val export = LibraryBackupExport(
            fileName = "particlebook-library-20261130-1200.zip",
            bookCount = 2,
            fileCount = 3,
            totalBytes = 9_000L,
            archiveBytes = 2048L,
        )

        assertEquals("已备份 2 本书、3 个文件（2 KB）", LibraryBackupStatus.exportMessage(export))
    }

    @Test
    fun pendingSupportTellsUserToRestart() {
        val text = LibraryBackupStatus.restoreSupport(
            pending = pending,
            outcome = null,
            restoring = false,
            progress = null,
        )

        assertTrue(text, text.contains("重启应用后生效"))
        assertTrue(text, text.contains(LibraryBackupStatus.formatTime(STAGED_AT)))
    }

    @Test
    fun appliedOutcomeReportsCompletion() {
        val outcome = LibraryRestoreOutcome(applied = true, at = APPLIED_AT, createdAt = CREATED_AT, detail = null)

        val text = LibraryBackupStatus.restoreSupport(pending = null, outcome = outcome, restoring = false, progress = null)

        assertTrue(text, text.startsWith("上次恢复已完成"))
        assertTrue(text, text.contains(LibraryBackupStatus.formatTime(APPLIED_AT)))
    }

    @Test
    fun failedOutcomeSurfacesCoordinatorDetailVerbatim() {
        val detail = "恢复失败，已回滚到原书库：暂存数据缺失"
        val outcome = LibraryRestoreOutcome(applied = false, at = APPLIED_AT, createdAt = CREATED_AT, detail = detail)

        assertEquals(
            detail,
            LibraryBackupStatus.restoreSupport(pending = null, outcome = outcome, restoring = false, progress = null),
        )
    }

    @Test
    fun restoringShowsProgressInsteadOfStaleOutcome() {
        val outcome = LibraryRestoreOutcome(applied = true, at = APPLIED_AT, createdAt = CREATED_AT, detail = null)
        val progress = LibraryBackupProgress(doneBytes = 512L, totalBytes = 1024L)

        assertEquals(
            "正在校验 50%",
            LibraryBackupStatus.restoreSupport(pending = null, outcome = outcome, restoring = true, progress = progress),
        )
    }

    @Test
    fun defaultSupportWarnsAboutReplacement() {
        val text = LibraryBackupStatus.restoreSupport(pending = null, outcome = null, restoring = false, progress = null)

        assertTrue(text, text.contains("会替换当前书库"))
    }

    @Test
    fun failureNoticeIsNullForSuccessOrNoOutcome() {
        assertNull(LibraryBackupStatus.failureNotice(null))
        assertNull(
            LibraryBackupStatus.failureNotice(
                LibraryRestoreOutcome(applied = true, at = APPLIED_AT, createdAt = CREATED_AT, detail = null),
            ),
        )
    }

    @Test
    fun failureNoticeKeepsDetailAndFallsBackWithoutOne() {
        val detail = "回滚仍未完成，重启后会继续尝试"
        assertEquals(
            detail,
            LibraryBackupStatus.failureNotice(
                LibraryRestoreOutcome(applied = false, at = APPLIED_AT, createdAt = CREATED_AT, detail = detail),
            ),
        )
        val fallback = LibraryBackupStatus.failureNotice(
            LibraryRestoreOutcome(applied = false, at = APPLIED_AT, createdAt = CREATED_AT, detail = " "),
        )
        assertTrue(fallback.orEmpty(), fallback.orEmpty().contains("没有完成"))
    }

    @Test
    fun progressLabelDoesNotPrintFakePercentWithoutTotal() {
        assertEquals("正在校验…", LibraryBackupStatus.progressLabel("正在校验", null))
        assertEquals(
            "正在校验…",
            LibraryBackupStatus.progressLabel("正在校验", LibraryBackupProgress(doneBytes = 10L, totalBytes = 0L)),
        )
        assertEquals(
            "正在导出 100%",
            LibraryBackupStatus.progressLabel("正在导出", LibraryBackupProgress(doneBytes = 10L, totalBytes = 10L)),
        )
    }

    @Test
    fun bytesAndTimeFormattingStayHumanReadable() {
        assertEquals("0 B", LibraryBackupStatus.formatBytes(0L))
        assertEquals("1023 B", LibraryBackupStatus.formatBytes(1023L))
        assertEquals("1 KB", LibraryBackupStatus.formatBytes(1024L))
        assertEquals("1.0 MB", LibraryBackupStatus.formatBytes(1024L * 1024L))
        assertEquals("1.0 GB", LibraryBackupStatus.formatBytes(1024L * 1024L * 1024L))
        assertEquals("未知时间", LibraryBackupStatus.formatTime(0L))
        assertTrue(LibraryBackupStatus.formatTime(CREATED_AT).contains("-"))
    }

    private companion object {
        const val CREATED_AT = 1_700_000_000_000L
        const val STAGED_AT = 1_700_000_500_000L
        const val APPLIED_AT = 1_700_001_000_000L
    }
}

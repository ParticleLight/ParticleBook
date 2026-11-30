package app.particlebook.android.data.backup

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 备份/恢复在设置页上的文案。纯 JVM，可单测；Compose 只负责摆位置。
 *
 * 为什么放在 data/backup：这些中文串与 [LibraryBackupException.message] 同属"能直接给用户看"
 * 的领域输出（约定见 LibraryBackupErrors.kt），而写在 Compose 文件里的同一段逻辑没法用单元测试钉住。
 */
internal object LibraryBackupStatus {

    /** 导出成功的 snackbar 文案。 */
    fun exportMessage(export: LibraryBackupExport): String =
        "已备份 " + export.bookCount + " 本书、" + export.fileCount + " 个文件（" +
            formatBytes(export.archiveBytes) + "）"

    /**
     * 「恢复书库」行的说明文字：待重启状态、上次结果、默认说明都在这里区分。
     *
     * 待应用时必须以"重启"结尾——用户做完一次恢复后最容易误以为已经生效。
     */
    fun restoreSupport(
        pending: LibraryPendingRestore?,
        outcome: LibraryRestoreOutcome?,
        restoring: Boolean,
        progress: LibraryBackupProgress?,
    ): String = when {
        restoring -> progressLabel("正在校验", progress)
        pending != null -> "已校验 " + formatTime(pending.stagedAt) + " 的备份，重启应用后生效"
        outcome != null && outcome.applied -> "上次恢复已完成（" + formatTime(outcome.at) + "）"
        outcome != null && !outcome.detail.isNullOrBlank() -> outcome.detail.orEmpty()
        outcome != null -> "上次恢复未完成（" + formatTime(outcome.at) + "）"
        else -> "从书库备份 zip 恢复；会替换当前书库，重启后生效"
    }

    /**
     * 启动期恢复失败时要展示的正文；成功、没有结果都返回 null。
     *
     * 失败发生在数据库打开之前，那时还没有界面，snackbar 来不及；两行说明又会被省略号截断，
     * 所以设置页会把这段完整弹一次，用户点「知道了」后清掉 last-restore.json。
     */
    fun failureNotice(outcome: LibraryRestoreOutcome?): String? {
        if (outcome == null || outcome.applied) return null
        val detail = outcome.detail?.takeIf { it.isNotBlank() }
        return detail ?: "上一次恢复没有完成，当前书库没有被这份备份完整替换；请重启应用后再试一次。"
    }

    fun progressLabel(prefix: String, progress: LibraryBackupProgress?): String {
        val current = progress ?: return prefix + "…"
        if (current.totalBytes <= 0L) return prefix + "…"
        return prefix + " " + current.percent + "%"
    }

    fun formatTime(millis: Long): String {
        if (millis <= 0L) return "未知时间"
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
    }

    fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L ->
            String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))

        bytes >= 1024L * 1024L ->
            String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))

        bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> bytes.toString() + " B"
    }
}

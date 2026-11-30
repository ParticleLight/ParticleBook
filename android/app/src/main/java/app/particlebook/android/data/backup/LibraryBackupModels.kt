package app.particlebook.android.data.backup

/**
 * 对外（UI / 未来其它调用方）的只读结果类型。
 *
 * 这些都是纯值对象，不含 Context / File 之外的能力；[LibraryBackupPreview] 持有 cache 副本，
 * 用 [LibraryBackupPreview.discard] 释放。
 */

/** 导入/导出进度：只报字节，文案由 UI 决定（"导出 42%" / "校验 42%"）。 */
class LibraryBackupProgress(
    val doneBytes: Long,
    val totalBytes: Long,
) {
    val percent: Int
        get() = if (totalBytes <= 0L) {
            0
        } else {
            ((doneBytes.coerceAtLeast(0L) * 100L) / totalBytes).toInt().coerceIn(0, 100)
        }
}

/** 导出结果：写进 zip 的规模，用于 snackbar 报告。 */
data class LibraryBackupExport(
    val fileName: String,
    val bookCount: Int,
    val fileCount: Int,
    val totalBytes: Long,
    val archiveBytes: Long,
)

/**
 * 恢复预览：zip 已复制进 cache 并通过结构校验（manifest、条目名、必需项），等待用户确认。
 *
 * 确认前不会碰当前书库；用户取消或预览被丢弃时必须调用 [discard]（同一时刻只保留一份预览）。
 */
class LibraryBackupPreview internal constructor(
    internal val archiveFile: java.io.File,
    internal val manifest: LibraryBackupManifest,
) {
    val createdAt: Long get() = manifest.createdAt
    val appVersion: String get() = manifest.appVersion
    val bookCount: Int get() = manifest.bookCount
    val fileCount: Int get() = manifest.fileCount
    val totalBytes: Long get() = manifest.totalBytes

    /** 删除 cache 副本；重复调用无副作用（文件已不存在时是 no-op）。 */
    fun discard() {
        archiveFile.delete()
    }
}

/** stage 完成、等重启应用的结果。 */
data class LibraryRestoreStaged(
    val createdAt: Long,
    val bookCount: Int,
    val fileCount: Int,
    val totalBytes: Long,
)

/** 待应用恢复的摘要（设置页显示"待重启"）。 */
data class LibraryPendingRestore(
    val createdAt: Long,
    val stagedAt: Long,
    val bookCount: Int,
    val fileCount: Int,
)

/** 上次启动期应用恢复的结果：applied=false 表示已回滚到原书库。 */
data class LibraryRestoreOutcome(
    val applied: Boolean,
    val at: Long,
    val createdAt: Long,
    val detail: String?,
)

/**
 * 进度节流器：每累计 [stepBytes]（或达到总量）才回调一次。
 *
 * 导出/校验都是 64 KiB 一块地读，直接回调会把主线程消息队列灌满；节流后
 * UI 看到的百分比既连续又不抖。
 */
internal class BackupProgressReporter(
    private val totalBytes: Long,
    private val listener: (LibraryBackupProgress) -> Unit,
    private val stepBytes: Long = DEFAULT_STEP_BYTES,
) {
    private var doneBytes = 0L
    private var lastReportBytes = 0L

    fun advance(delta: Long) {
        doneBytes += delta
        if (doneBytes - lastReportBytes < stepBytes && doneBytes < totalBytes) return
        lastReportBytes = doneBytes
        listener(LibraryBackupProgress(doneBytes.coerceAtMost(totalBytes), totalBytes))
    }

    companion object {
        const val DEFAULT_STEP_BYTES = 512L * 1024L
    }
}


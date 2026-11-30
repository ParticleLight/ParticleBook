package app.particlebook.android.data.backup

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import app.particlebook.android.data.LibraryDatabaseProvider
import app.particlebook.android.data.LibrarySchema
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * 书库整库备份/恢复的门面：唯一需要 Android 的一层。
 *
 * 职责刻意做薄——只做三件纯 JVM 层做不到的事：
 * 1. 用 SAF Uri 读写 zip（[Uri] / ContentResolver）；
 * 2. 让 [LibraryDatabaseProvider] 产出"已 checkpoint、已 quick_check"的数据库快照；
 * 3. 把 filesDir / cacheDir 的位置交给 [LibraryBackupLayout] 与 [LibraryBackupStager]。
 *
 * 所有耗时方法都是阻塞的：调用方（UI）负责放到 IO 线程。方法内部不捕获异常成
 * "静默成功"——失败一律抛 [LibraryBackupException]，由 UI 翻成中文 snackbar。
 *
 * 导出的临时 zip 与恢复的 cache 副本都放在 cacheDir/library-backup 下，调用结束即删；
 * cacheDir 可能被系统清理，所以它只放"过程文件"，真正的 stage 数据在 filesDir。
 */
object LibraryBackup {

    /** 单个备份 zip 的字节上限：与单条目上限一致，超过直接拒绝（防止把整块存储读爆）。 */
    const val MAX_ARCHIVE_BYTES: Long = 4L * 1024L * 1024L * 1024L

    fun suggestedFileName(now: Long = System.currentTimeMillis()): String =
        LibraryBackupFormat.suggestedFileName(now)

    internal fun layout(context: Context): LibraryBackupLayout {
        val appContext = context.applicationContext
        return LibraryBackupLayout(
            dataDir = appContext.filesDir,
            databaseDir = databaseDirectory(appContext),
        )
    }

    /**
     * SQLite 主库目录。框架把库放在 `filesDir/databases`，而 books.json / _pb_files 在 filesDir 根，
     * 所以换库必须知道两个目录：漏掉这一点就会"恢复了书架却还是旧进度"。
     */
    private fun databaseDirectory(context: Context): File =
        context.getDatabasePath(LibrarySchema.DATABASE_NAME).parentFile ?: context.filesDir

    internal fun coordinator(context: Context): RestoreCoordinator = RestoreCoordinator(layout(context))

    fun pendingRestore(context: Context): LibraryPendingRestore? = coordinator(context).pendingRestore()

    fun lastOutcome(context: Context): LibraryRestoreOutcome? = coordinator(context).lastOutcome()

    /** 取消"已校验、等重启"的恢复；live 书库不会被改动。 */
    fun cancelPendingRestore(context: Context): Boolean = coordinator(context).cancelPending()

    /** 用户确认过「上次恢复未完成」的提示后清掉结果文件；不影响 pending 与书库。 */
    fun acknowledgeOutcome(context: Context): Boolean = coordinator(context).acknowledgeOutcome()

    /**
     * 把书库导出到已由系统文件选择器创建好的 Uri。
     *
     * 顺序：数据库快照 → 写 cache 里的临时 zip → 复读校验 → 拷贝到 Uri → 无论成败都清临时文件。
     * 拷贝到 Uri 失败时异常消息已带"删除所选文件"的提示（目标文档可能已被截断/写了一半）。
     * 调用方必须串行调用（UI 用 busy 保证），否则开头的 cache 清理会误删另一路的过程文件。
     */
    fun exportTo(
        context: Context,
        target: Uri,
        onProgress: (LibraryBackupProgress) -> Unit = {},
    ): LibraryBackupExport {
        val appContext = context.applicationContext
        val backupLayout = layout(appContext)
        // 早退：有待应用的恢复时不要白做一次 WAL checkpoint + 库复制；导出器内部还有同样的检查。
        if (RestoreCoordinator(backupLayout).hasPendingRestore()) {
            throw LibraryBackupException(
                LibraryBackupFailure.PENDING_RESTORE_EXISTS,
                "有已校验、等待重启应用的书库恢复，先重启完成或取消它再做备份",
            )
        }
        val scratch = scratchDir(appContext)
        // 上一次导出被取消/进程被杀留下的半截 zip 不能留在这里冒充本次结果。
        LibraryBackupLayout.clearDirectory(scratch)
        val snapshot = LibraryDatabaseProvider.prepareBackupSnapshot(appContext)
            ?: throw LibraryBackupException(
                LibraryBackupFailure.EXPORT_FAILED,
                "无法创建数据库快照，请稍后重试",
            )
        try {
            val exporter = LibraryBackupExporter(
                layout = backupLayout,
                scratchDir = scratch,
                appVersion = appVersion(appContext),
            )
            val archive = exporter.export(snapshot, onProgress)
            try {
                copyToUri(appContext, archive.file, target)
            } finally {
                LibraryBackupLayout.deleteRecursively(archive.file)
            }
            return archive.export
        } finally {
            releaseSnapshot(snapshot)
        }
    }

    /**
     * 校验一个用户选中的 zip：先复制到 cache（大小受限），再做结构 + 全量哈希校验。
     * 校验通过才返回预览；返回 null 由调用方处理"用户在系统选择器里取消了"。
     */
    fun prepareRestore(
        context: Context,
        source: Uri,
        onProgress: (LibraryBackupProgress) -> Unit = {},
    ): LibraryBackupPreview {
        val appContext = context.applicationContext
        val backupLayout = layout(appContext)
        val coordinator = RestoreCoordinator(backupLayout)
        if (coordinator.hasPendingRestore()) {
            throw LibraryBackupException(
                LibraryBackupFailure.PENDING_RESTORE_EXISTS,
                "已经有等待重启应用的书库恢复，先重启完成或取消它",
            )
        }
        val scratch = scratchDir(appContext)
        LibraryBackupLayout.clearDirectory(scratch)
        val copy = File(scratch, "restore-source.zip")
        try {
            copyFromUri(appContext, source, copy, onProgress)
            val stager = LibraryBackupStager(backupLayout)
            val manifest = stager.inspect(copy, onProgress)
            return LibraryBackupPreview(archiveFile = copy, manifest = manifest)
        } catch (error: Throwable) {
            LibraryBackupLayout.deleteRecursively(copy)
            throw error.asBackupFailure(LibraryBackupFailure.RESTORE_FAILED, "读取备份失败")
        }
    }

    /**
     * 把预览里的内容解压到 stage 并写 pending 标记；返回后仍需重启才生效。
     * 无论成败都会释放 cache 里的 zip 副本。
     */
    fun stageRestore(
        context: Context,
        preview: LibraryBackupPreview,
        onProgress: (LibraryBackupProgress) -> Unit = {},
    ): LibraryRestoreStaged {
        val backupLayout = layout(context.applicationContext)
        return try {
            LibraryBackupStager(backupLayout).stage(preview.archiveFile, preview.manifest, onProgress)
        } finally {
            preview.discard()
        }
    }

    private fun scratchDir(context: Context): File {
        val dir = File(context.cacheDir, SCRATCH_DIR_NAME)
        LibraryBackupLayout.ensureDirectory(dir, "备份临时目录")
        return dir
    }

    /** 快照由 provider 放在独立的 cache 子目录里，导出结束整目录删掉。 */
    private fun releaseSnapshot(snapshot: File) {
        val parent = snapshot.parentFile
        LibraryBackupLayout.deleteRecursively(snapshot)
        if (parent != null && parent.name.startsWith(SNAPSHOT_DIR_PREFIX)) {
            LibraryBackupLayout.deleteRecursively(parent)
        }
    }

    private fun copyToUri(context: Context, archive: File, target: Uri) {
        // 打开模式见 BackupStreams.SAF_WRITE_MODE（必须是 "wt"，否则覆盖长文件会残留尾部）。
        val output = try {
            context.contentResolver.openOutputStream(target, BackupStreams.SAF_WRITE_MODE)
        } catch (error: IOException) {
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "无法写入所选文件：" + failureMessage(error),
                error,
            )
        } ?: throw LibraryBackupException(LibraryBackupFailure.IO_FAILED, "无法写入所选文件")
        val expected = archive.length()
        val written = try {
            output.use { sink -> BackupStreams.copy(archive, sink) }
        } catch (error: LibraryBackupException) {
            // 目标文档此时可能已被截断/写了一半，不能让它看起来像一个可用的备份。
            throw LibraryBackupException(
                error.failure,
                error.message + PARTIAL_FILE_HINT,
                error,
            )
        }
        if (written != expected) {
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "写入的字节数与备份不一致（" + written + " / " + expected + "）" + PARTIAL_FILE_HINT,
            )
        }
    }

    private fun copyFromUri(
        context: Context,
        source: Uri,
        target: File,
        onProgress: (LibraryBackupProgress) -> Unit,
    ) {
        val declaredSize = declaredSizeOf(context, source)
        if (declaredSize > MAX_ARCHIVE_BYTES) {
            throw LibraryBackupException(
                LibraryBackupFailure.LIMIT_EXCEEDED,
                "备份文件超过 " + (MAX_ARCHIVE_BYTES / (1024 * 1024)) + " MB 上限",
            )
        }
        val usable = target.parentFile?.usableSpace ?: 0L
        if (declaredSize > 0 && usable in 1 until declaredSize + LibraryBackupFormat.MIN_FREE_BYTES_MARGIN) {
            throw LibraryBackupException(LibraryBackupFailure.NOT_ENOUGH_SPACE, "存储空间不足以校验这个备份")
        }
        val input = try {
            context.contentResolver.openInputStream(source)
        } catch (error: IOException) {
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "无法读取所选文件：" + failureMessage(error),
                error,
            )
        } ?: throw LibraryBackupException(LibraryBackupFailure.IO_FAILED, "无法读取所选文件")

        val progress = BackupProgressReporter(
            totalBytes = declaredSize.coerceAtLeast(0L),
            listener = onProgress,
        )
        var total = 0L
        try {
            FileOutputStream(target).use { sink ->
                input.use { stream: InputStream ->
                    val buffer = ByteArray(BackupStreams.BUFFER_BYTES)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        total += read.toLong()
                        if (total > MAX_ARCHIVE_BYTES) {
                            throw LibraryBackupException(
                                LibraryBackupFailure.LIMIT_EXCEEDED,
                                "备份文件超过 " + (MAX_ARCHIVE_BYTES / (1024 * 1024)) + " MB 上限",
                            )
                        }
                        sink.write(buffer, 0, read)
                        progress.advance(read.toLong())
                    }
                }
                sink.flush()
                sink.fd.sync()
            }
        } catch (error: IOException) {
            LibraryBackupLayout.deleteRecursively(target)
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "拷贝备份文件失败：" + failureMessage(error),
                error,
            )
        }
        if (total == 0L) {
            LibraryBackupLayout.deleteRecursively(target)
            throw LibraryBackupException(LibraryBackupFailure.NOT_ARCHIVE, "所选文件是空的")
        }
    }

    private fun declaredSizeOf(context: Context, source: Uri): Long {
        var descriptor: ParcelFileDescriptor? = null
        return try {
            descriptor = context.contentResolver.openFileDescriptor(source, "r")
            descriptor?.statSize ?: -1L
        } catch (error: IOException) {
            -1L
        } finally {
            descriptor?.close()
        }
    }

    @Suppress("DEPRECATION")
    private fun appVersion(context: Context): String = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        info.versionName ?: "unknown"
    } catch (error: Exception) {
        "unknown"
    }

    private const val SCRATCH_DIR_NAME = "library-backup"
    private const val SNAPSHOT_DIR_PREFIX = "library-backup-db"

    /** 拷贝到 SAF 失败后目标文档可能残缺，提示用户删除，避免下次误选到一个坏包。 */
    private const val PARTIAL_FILE_HINT = "；所选文件可能不完整，请删除后重试"
}

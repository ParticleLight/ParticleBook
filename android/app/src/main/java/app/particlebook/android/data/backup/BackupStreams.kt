package app.particlebook.android.data.backup

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream

/**
 * 把已经写完并自检过的备份 zip 拷贝到目标流（真机上是 SAF 文档）。
 *
 * 单独拆出来是为了能在纯 JVM 测试里钉住两条契约：
 * 1. 拷贝的字节数必须与源文件一致（少写就是坏包）；
 * 2. 任何 IO 失败都收敛成带中文原因的 [LibraryBackupException]。
 *
 * Android 依赖（ContentResolver / Uri / 打开模式）留在 [LibraryBackup]，这里不引 android.*。
 */
internal object BackupStreams {

    /**
     * 打开 SAF 目标文档时必须用的模式："wt" = write + truncate。
     *
     * CreateDocument 允许用户在系统文件选择器里覆盖同名文档；默认的 "w" 对部分 provider
     * 不截断，旧文档更长时尾部字节会残留，zip 中央目录后面挂着垃圾，导出"成功"却打不开。
     * 这是真机验收最容易踩到的静默坑，用常量 + 测试钉住，不要改回 "w"。
     */
    const val SAF_WRITE_MODE = "wt"

    const val BUFFER_BYTES = 64 * 1024

    /**
     * 把 [source] 全部写入 [sink]，返回实际写入的字节数。
     *
     * 不关闭 [sink]（调用方用 use 管生命周期），结束时 flush 一次，避免调用方忘了刷缓冲。
     */
    fun copy(source: File, sink: OutputStream): Long {
        var written = 0L
        try {
            FileInputStream(source).use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    sink.write(buffer, 0, read)
                    written += read.toLong()
                }
            }
            sink.flush()
        } catch (error: IOException) {
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "写入备份文件失败：" + failureMessage(error),
                error,
            )
        }
        return written
    }
}

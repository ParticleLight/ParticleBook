package app.particlebook.android.reader.comic

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * 压缩包内条目的读取工具。
 *
 * 只做一件事：**带上限地读**。漫画包来自用户目录，单页大小与 ComicInfo.xml 都不能信：
 * 声明 20 MB 的条目实际可能是解压炸弹，读之前定好预算、读超了返回 null，比事后 OOM 好收场。
 * 读取在调用方的锁内进行（ZIP 的 InputStream 与 RAR 的解压线程都不是为并发读设计的）。
 */
internal object ComicStreams {

    /** ComicInfo.xml 上限：真实文件通常 < 10 KB，1 MB 足够宽容且能挡住异常包。 */
    const val MAX_METADATA_BYTES: Int = 1 shl 20

    private const val BUFFER_BYTES = 64 * 1024

    /**
     * 读满 [limit] 字节以内返回原文；超过 [limit] 立即返回 null（不截断——截断的图片只会解码失败）。
     * 输入流由调用方负责关闭。
     */
    fun readCapped(input: InputStream, limit: Int): ByteArray? {
        if (limit <= 0) return null
        val output = ByteArrayOutputStream(minOf(limit, BUFFER_BYTES))
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) return null
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }
}

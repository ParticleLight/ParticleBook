package app.particlebook.android.reader.docx

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * DOCX 包的只读视图：按部件名取流，所有读取都记在同一份解压预算里。
 *
 * 设计约束：
 * - **不落盘解包**：部件按需读，图片字节直接交给 TextImage，所以不存在 zip slip——
 *   条目名从不被当成文件系统路径；
 * - 预算分两层：单部件上限挡住「一个 4 GB 的 document.xml」，总量上限挡住「一万个 500 KB 的部件」；
 *   超限抛 [DocxLimitExceededException]，由 DocxParser 统一换成带 DOCX_PARSE 前缀的异常；
 * - 条目名先按原样查，查不到才做一次忽略大小写的全表扫描（少数生成器把部件名写成大写），
 *   扫描结果缓存，正常包永远走不到这一步。
 */
internal class DocxArchive private constructor(
    private val zip: ZipFile,
    private val totalBudgetBytes: Long,
) : Closeable {

    private var remainingBytes: Long = totalBudgetBytes

    private val namesByLowerCase: Map<String, String> by lazy(LazyThreadSafetyMode.NONE) {
        val map = HashMap<String, String>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            map.putIfAbsent(entry.name.replace('\\', '/').lowercase(), entry.name)
        }
        map
    }

    /** 包内是否存在该部件。 */
    fun hasEntry(name: String): Boolean = entryOf(name) != null

    /** 部件的包内真实条目名；不存在返回 null。 */
    fun entryName(name: String): String? = entryOf(name)?.name

    /**
     * 以流的方式打开部件；不存在返回 null。读取过程中超过 [maxBytes] 或总量预算时抛
     * [DocxLimitExceededException]。调用方负责关闭。
     */
    fun openPart(name: String, maxBytes: Long = MAX_PART_BYTES): InputStream? {
        val entry = entryOf(name) ?: return null
        return BoundedInputStream(
            input = zip.getInputStream(entry),
            label = entry.name,
            maxBytes = maxBytes,
            consume = { count -> consume(count) },
        )
    }

    /**
     * 整个部件读成字节（图片专用）：不存在、超过 [maxBytes]、总量不够或读出错都返回 null。
     *
     * 图片读不出来只是少一张图，不该让整本书解析失败，所以这里吞掉异常返回 null；
     * 与 [openPart]「必需部件失败就抛」的分工是刻意的。
     */
    fun readPartBytes(name: String, maxBytes: Int): ByteArray? {
        val entry = entryOf(name) ?: return null
        val limit = minOf(maxBytes.toLong(), remainingBytes)
        if (entry.size >= 0 && entry.size > limit) return null
        if (limit <= 0L) return null
        val bytes = try {
            zip.getInputStream(entry).use { readBounded(it, limit) }
        } catch (error: IOException) {
            return null
        } ?: return null
        consume(bytes.size.toLong())
        return bytes
    }

    override fun close() {
        zip.close()
    }

    private fun entryOf(name: String): ZipEntry? {
        if (name.isEmpty()) return null
        zip.getEntry(name)?.let { return it }
        val actual = namesByLowerCase[name.replace('\\', '/').lowercase()] ?: return null
        return zip.getEntry(actual)
    }

    /** 记账：总量扣减到负数就说明包是压缩炸弹，立刻中断而不是把内存吃光。 */
    private fun consume(count: Long) {
        if (count <= 0L) return
        remainingBytes -= count
        if (remainingBytes < 0L) {
            throw DocxLimitExceededException("解压总量超过 " + totalBudgetBytes + " 字节上限")
        }
    }

    private fun readBounded(input: InputStream, limit: Long): ByteArray? {
        val out = ByteArrayOutputStream(minOf(limit, READ_CHUNK_BYTES.toLong()).toInt())
        val buffer = ByteArray(READ_CHUNK_BYTES)
        var total = 0L
        while (total < limit) {
            val want = minOf(buffer.size.toLong(), limit - total).toInt()
            val read = input.read(buffer, 0, want)
            if (read <= 0) break
            out.write(buffer, 0, read)
            total += read
        }
        // 读满 limit 还没到流尾 = 条目比声明的更大；宁可不给这张图，也不要截断的半张。
        if (total >= limit && input.read() >= 0) return null
        return out.toByteArray()
    }

    companion object {
        /** 单部件上限：10 MB 的 docx 里 document.xml 解压后常见几十 MB，留到 128 MB 仍能挡住炸弹。 */
        const val MAX_PART_BYTES: Long = 128L * 1024 * 1024

        /** 整包解压总量上限。 */
        const val MAX_TOTAL_EXTRACTED_BYTES: Long = 256L * 1024 * 1024

        /** 读盘缓冲：64 KB 一次，小部件不预分配整块上限。 */
        private const val READ_CHUNK_BYTES = 64 * 1024

        fun open(file: File, totalBudgetBytes: Long = MAX_TOTAL_EXTRACTED_BYTES): DocxArchive {
            if (!file.isFile) {
                throw DocxParseException("DOCX_PARSE: 文件不存在或不是普通文件: " + file.name)
            }
            val zip = try {
                ZipFile(file)
            } catch (error: Exception) {
                throw DocxParseException(
                    "DOCX_PARSE: 不是有效的 OOXML/ZIP 包: " + (error.message ?: error.toString()),
                    error,
                )
            }
            return DocxArchive(zip, totalBudgetBytes)
        }
    }
}

/** 解压预算超限；DocxParser 会把它换成带 DOCX_PARSE 前缀的 [DocxParseException]。 */
internal class DocxLimitExceededException(message: String) : IOException(message)

/** 计数字节流：先记账再判断，超限当场中断，SAX 不会先把整个炸弹读完才发现。 */
private class BoundedInputStream(
    input: InputStream,
    private val label: String,
    private val maxBytes: Long,
    private val consume: (Long) -> Unit,
) : FilterInputStream(input) {

    private var readBytes = 0L

    override fun read(): Int {
        val value = super.read()
        if (value >= 0) account(1L)
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = super.read(buffer, offset, length)
        if (count > 0) account(count.toLong())
        return count
    }

    private fun account(count: Long) {
        readBytes += count
        if (readBytes > maxBytes) {
            throw DocxLimitExceededException(label + " 解压后超过 " + maxBytes + " 字节上限")
        }
        consume(count)
    }
}

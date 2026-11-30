package app.particlebook.android.reader.comic

import java.io.File
import java.io.IOException
import java.util.Locale

/** 漫画容器类型。RAR5 单列一个成员：它的错误提示与 RAR4 不同，必须能在打开前就说清楚。 */
internal enum class ComicContainer { Zip, Rar, Rar5, Unknown }

/**
 * 按文件头识别漫画容器。
 *
 * 设计约束：**文件头优先，扩展名只兜底**。不少资源站把 CBZ 存成 `.cbr`、或者干脆叫 `.zip`/`.rar`；
 * 反过来，把 ZIP 交给 junrar 只会得到一句「not a RAR archive」，用户看不出真正原因。
 * 只有前 8 字节既不是 PK 也不是 Rar! 时，才退回扩展名猜一次（猜错由对应解析器报明确错误）。
 *
 * RAR5 在这里就拦下：junrar 7.5.5 不解 RAR5，提前判定能给出「请转 CBZ」这种可执行的文案，
 * 而不是等 junrar 抛一个没有 message 的 UnsupportedRarV5Exception。
 */
internal object ComicMagic {

    private const val HEAD_BYTES = 8

    private val RAR_MAGIC = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)

    /** RAR5 的 mark header 是 Rar!\x1A\x07\x01\x00（第 7 字节 0x01）。 */
    private const val RAR5_VERSION_BYTE: Byte = 0x01

    fun detect(file: File): ComicContainer {
        val buffer = ByteArray(HEAD_BYTES)
        var total = 0
        file.inputStream().use { stream ->
            while (total < buffer.size) {
                val read = stream.read(buffer, total, buffer.size - total)
                if (read < 0) break
                total += read
            }
        }
        return sniff(buffer.copyOf(total), file.name)
    }

    /** 纯函数入口：单测直接喂 magic 字节，不碰磁盘。 */
    fun sniff(head: ByteArray, fileName: String): ComicContainer {
        if (isZip(head)) return ComicContainer.Zip
        if (isRar(head)) {
            return if (head.size > 6 && head[6] == RAR5_VERSION_BYTE) ComicContainer.Rar5 else ComicContainer.Rar
        }
        return when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "cbz", "zip" -> ComicContainer.Zip
            "cbr", "rar" -> ComicContainer.Rar
            else -> ComicContainer.Unknown
        }
    }

    /**
     * ZIP：PK 开头。标准包是 \x03\x04；空包是 \x05\x06、分卷是 \x07\x08。
     * 只有 2 字节的极短文件也按 ZIP 认，交给 ZipFile 报具体错误。
     */
    private fun isZip(head: ByteArray): Boolean {
        if (head.size < 2) return false
        if (head[0] != 0x50.toByte() || head[1] != 0x4B.toByte()) return false
        if (head.size < 4) return true
        val third = head[2]
        val fourth = head[3]
        return (third == 0x03.toByte() && fourth == 0x04.toByte()) ||
            (third == 0x05.toByte() && fourth == 0x06.toByte()) ||
            (third == 0x07.toByte() && fourth == 0x08.toByte())
    }

    private fun isRar(head: ByteArray): Boolean {
        if (head.size < RAR_MAGIC.size) return false
        for (index in RAR_MAGIC.indices) {
            if (head[index] != RAR_MAGIC[index]) return false
        }
        return true
    }
}

/**
 * 打开漫画包的唯一入口（[ComicArchiveFactory.open] 的实现）。
 *
 * 顺序固定：识别容器 → 建归档视图 → 校验页数 → 取标题。任何一步失败都关掉已打开的归档再抛
 * [ComicParseException]，避免「提示打不开、文件句柄却还开着」。
 */
internal object ComicArchiveOpener {

    fun open(file: File): ComicBook {
        if (!file.isFile) {
            throw ComicParseException("COMIC_PARSE: 漫画文件不存在：" + file.name)
        }
        val container = try {
            ComicMagic.detect(file)
        } catch (error: IOException) {
            throw ComicParseException("COMIC_PARSE: 无法读取漫画文件", error)
        }
        val archive = try {
            when (container) {
                ComicContainer.Zip -> ZipComicArchive.open(file)
                ComicContainer.Rar -> RarComicArchive.open(file)
                ComicContainer.Rar5 -> throw ComicParseException(RAR5_MESSAGE)
                ComicContainer.Unknown -> throw ComicParseException("COMIC_PARSE: 不是可识别的 ZIP/RAR 漫画包")
            }
        } catch (error: ComicParseException) {
            throw error
        } catch (error: Exception) {
            throw ComicParseException("COMIC_PARSE: 打开漫画失败：" + describe(error), error)
        }
        try {
            if (archive.pageCount <= 0) {
                throw ComicParseException("COMIC_PARSE: 包里没有可显示的图片页")
            }
            // 只认包内元数据：文件名往往是导入副本名（import-<时间戳>-<随机>），
            // 交给 UI 用书架书名兜底才不会盖掉用户看到的书名。
            return ComicBook(ComicInfoParser.title(archive), archive)
        } catch (error: Throwable) {
            runCatching { archive.close() }
            throw error
        }
    }

    private fun describe(error: Throwable): String = error.message ?: error.javaClass.simpleName

    /** RAR5 文案只在这里定义一次：magic 预判与 junrar 抛错两条路径用同一句话。 */
    const val RAR5_MESSAGE: String = "COMIC_PARSE: 暂不支持 RAR5 压缩包（CBR），请转成 CBZ 或 RAR4"
}

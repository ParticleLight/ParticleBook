package app.particlebook.android.reader.search

import app.particlebook.android.data.SearchDocumentInput
import app.particlebook.android.reader.ReaderLocator
import app.particlebook.android.reader.text.TextDocument
import app.particlebook.android.reader.text.TextDocumentParser
import app.particlebook.android.reader.text.TextFileDecoder
import java.io.File

/**
 * 一种格式 → search_documents 的抽取器。索引器只认这个接口，不认识具体格式。
 *
 * 契约（三个索引器共有）：
 * - 返回空 [ExtractedSearchDocuments.documents] 表示「这次抽不出文本」，调用方抛
 *   [SearchIndexException] 并保留旧索引，**不要**提交空批；
 * - 抛异常同理（解析失败 ≠ 这本书没内容）；
 * - 实现必须是阻塞 IO，由调用方放到 IO dispatcher；
 * - locator 在同一本书的同一 docType 内必须唯一（search_documents 的唯一键）。
 */
internal interface SearchDocumentSource {

    val format: SearchIndexFormat

    /** 抽取规则版本：清洗/locator 规则变化时 +1，强制这本书重建。 */
    val algorithmVersion: Int get() = SearchTextLimits.ALGORITHM_VERSION

    fun extract(file: File): ExtractedSearchDocuments
}

/** 一次抽取的结果，字段口径与 [SearchIndexResult.Indexed] 一一对应。 */
internal data class ExtractedSearchDocuments(
    val documents: List<SearchDocumentInput>,
    /** 扫描单元数（段落 / 页），用于诊断与「这本书有多大」的日志。 */
    val unitCount: Int,
    val skippedUnits: Int = 0,
    val truncated: Boolean = false,
    val warnings: List<String> = emptyList(),
)

internal object SearchTextLimits {

    /**
     * 文本类文件大小上限：与阅读器 openDocument 的门槛保持一致（TextReaderScreen 里是私有常量）。
     *
     * 索引不应该接受阅读器打不开的文件：否则会出现「搜得到但点进去说文件太大」。
     */
    const val MAX_FILE_BYTES: Long = 24L * 1024L * 1024L

    /**
     * 单本最多写多少条文档。一条文档就是一行 search_documents + 一条 FTS 行；
     * 几十万段的无换行 txt 会把库撑爆，而搜索结果只需要能定位到大致位置。
     * 超过时按段合并（见 [SearchTextDocuments.build]），不丢内容。
     */
    const val MAX_DOCUMENTS_PER_BOOK: Int = 20_000

    /** 抽取规则版本（所有文本类格式共用；HTML/FB2 若单独改规则再拆开）。 */
    const val ALGORITHM_VERSION: Int = 1
}

/**
 * 读文本类源文件：先看 stat 上限，读完再按实际字节数复查一次（读的瞬间文件可能变大）。
 *
 * 二进制文件直接拒绝：拿 GB18030 兜底解码一个 .doc 或压缩包不会抛异常，只会产出
 * 一整本乱码并写进索引，比不索引更糟。
 */
internal fun readTextBytes(
    file: File,
    maxFileBytes: Long = SearchTextLimits.MAX_FILE_BYTES,
): ByteArray {
    val declared = file.length()
    if (declared > maxFileBytes) {
        throw SearchIndexException(
            "text file too large: " + file.name + " (" + declared + " > " + maxFileBytes + " bytes)",
        )
    }
    val bytes = file.readBytes()
    if (bytes.size.toLong() > maxFileBytes) {
        throw SearchIndexException(
            "text file too large: " + file.name + " (" + bytes.size + " > " + maxFileBytes + " bytes)",
        )
    }
    if (isProbablyBinary(bytes)) {
        throw SearchIndexException("refusing to index binary file: " + file.name)
    }
    return bytes
}

/**
 * 粗判二进制：BOM 命中直接算文本（UTF-16 文本天然含大量 NUL 字节）；
 * 否则前 4 KB 里出现 NUL，或 C0 控制字符超过 10%，就当它是二进制。
 */
internal fun isProbablyBinary(bytes: ByteArray): Boolean {
    if (bytes.isEmpty()) return false
    if (hasTextBom(bytes)) return false
    val window = minOf(bytes.size, BINARY_SNIFF_BYTES)
    var controls = 0
    for (index in 0 until window) {
        val value = bytes[index].toInt() and 0xFF
        if (value == 0) return true
        if (value < 0x20 && value != 0x09 && value != 0x0A && value != 0x0D && value != 0x0C) {
            controls++
        }
    }
    return controls * 10 > window
}

private fun hasTextBom(bytes: ByteArray): Boolean {
    if (bytes.size >= 3 && unsigned(bytes[0]) == 0xEF && unsigned(bytes[1]) == 0xBB && unsigned(bytes[2]) == 0xBF) {
        return true
    }
    if (bytes.size >= 2 && unsigned(bytes[0]) == 0xFF && unsigned(bytes[1]) == 0xFE) return true
    if (bytes.size >= 2 && unsigned(bytes[0]) == 0xFE && unsigned(bytes[1]) == 0xFF) return true
    return false
}

private fun unsigned(byte: Byte): Int = byte.toInt() and 0xFF

private const val BINARY_SNIFF_BYTES = 4096

/**
 * 纯文本 / Markdown 的抽取器。
 *
 * 解码交给 [TextFileDecoder]（BOM → 严格 UTF-8 → GB18030），分段交给 [TextDocumentParser]：
 * 索引器不重新实现「什么是一段」——阅读器怎么分段，搜索就怎么定位，否则点击命中会跳错地方。
 */
internal class PlainTextSearchDocumentSource(
    private val markdown: Boolean,
    private val maxFileBytes: Long = SearchTextLimits.MAX_FILE_BYTES,
    private val maxChars: Int = TextFileDecoder.MAX_TEXT_CHARS,
) : SearchDocumentSource {

    override val format: SearchIndexFormat =
        if (markdown) SearchIndexFormat.Markdown else SearchIndexFormat.Txt

    override fun extract(file: File): ExtractedSearchDocuments {
        val decoded = TextFileDecoder.decode(readTextBytes(file, maxFileBytes), maxChars)
        val document = TextDocumentParser.parse(decoded.text, markdown)
        val extracted = SearchTextDocuments.build(format.docType, document)
        // TextFileDecoder 不回报是否截断，只能按「解码结果顶到上限」推断；宁可多标一次。
        val truncated = extracted.truncated || (maxChars > 0 && decoded.text.length >= maxChars)
        return extracted.copy(truncated = truncated)
    }
}

/**
 * [TextDocument] → 文档行：一段一条，locator 用该段首字符偏移。
 *
 * 段落数超过 [maxDocuments] 时按顺序合并连续段落（每组合并 ceil(n / max) 段），
 * locator 仍取组内第一段的偏移：仍然单调递增、仍然能跳到大概位置，
 * 但不再丢正文——合并比截断更安全，用户至少还能搜到后半本书。
 */
internal object SearchTextDocuments {

    fun build(
        docType: String,
        document: TextDocument,
        maxDocuments: Int = SearchTextLimits.MAX_DOCUMENTS_PER_BOOK,
    ): ExtractedSearchDocuments {
        val paragraphs = document.paragraphs
        val offsets = document.charOffsets
        val usable = ArrayList<Int>(paragraphs.size)
        for (index in paragraphs.indices) {
            if (paragraphs[index].text.isNotEmpty()) usable += index
        }
        if (usable.isEmpty()) {
            return ExtractedSearchDocuments(documents = emptyList(), unitCount = paragraphs.size)
        }
        val skipped = paragraphs.size - usable.size
        val limit = maxDocuments.coerceAtLeast(1)
        if (usable.size <= limit) {
            val documents = ArrayList<SearchDocumentInput>(usable.size)
            for (index in usable) {
                documents += SearchDocumentInput(
                    docType = docType,
                    locator = ReaderLocator.Text(offset = offsetAt(offsets, index)).encode(),
                    rawText = paragraphs[index].text,
                )
            }
            return ExtractedSearchDocuments(
                documents = documents,
                unitCount = paragraphs.size,
                skippedUnits = skipped,
            )
        }
        val groupSize = (usable.size + limit - 1) / limit
        val documents = ArrayList<SearchDocumentInput>(limit)
        var cursor = 0
        while (cursor < usable.size) {
            val end = minOf(cursor + groupSize, usable.size)
            val first = usable[cursor]
            val text = buildString {
                var position = cursor
                while (position < end) {
                    if (isNotEmpty()) append('\n')
                    append(paragraphs[usable[position]].text)
                    position++
                }
            }
            documents += SearchDocumentInput(
                docType = docType,
                locator = ReaderLocator.Text(offset = offsetAt(offsets, first)).encode(),
                rawText = text,
            )
            cursor = end
        }
        return ExtractedSearchDocuments(
            documents = documents,
            unitCount = paragraphs.size,
            skippedUnits = skipped,
            truncated = true,
            warnings = listOf(
                "DOCUMENT_LIMIT paragraphs=" + usable.size +
                    " docs=" + documents.size +
                    " group=" + groupSize,
            ),
        )
    }

    private fun offsetAt(offsets: IntArray, index: Int): Int =
        if (index in offsets.indices) offsets[index].coerceAtLeast(0) else 0
}

package app.particlebook.android.reader.docx

import java.io.File
import java.io.InputStream

/**
 * DOCX → [DocxDocument] 的解析入口（契约）。
 *
 * 实现归属：docx-engine。契约冻结后本文件的签名不允许改：
 * - [parse] 在 IO 线程调用，只读文件、不写盘；
 * - 不是合法 OOXML（缺少 word/document.xml）时抛 [DocxParseException]；
 * - 不执行宏、不解析外部关系（external hyperlink 只取显示文字，不联网）。
 *
 * 实现要点：
 * - 五份 XML 各扫一遍，全部是 SAX 流式读取，内存里不留 DOM；
 * - 样式表 / 编号表 / 关系表 / core.xml 都是**可选部件**：读坏或缺失只降级（没有标题级别、没有编号前缀、
 *   没有插图、没有书名），正文照读；只有 document.xml 缺失或损坏才是致命错误；
 * - 解压总量与单部件大小都有上限（见 [DocxArchive]），超限抛 [DocxParseException] 而不是把内存吃光。
 */
internal object DocxParser {

    private const val MESSAGE_PREFIX = "DOCX_PARSE: "

    private const val DOCUMENT_PART = "word/document.xml"
    private const val STYLES_PART = "word/styles.xml"
    private const val NUMBERING_PART = "word/numbering.xml"
    private const val DOCUMENT_RELATIONSHIPS_PART = "word/_rels/document.xml.rels"
    private const val CORE_PROPERTIES_PART = "docProps/core.xml"

    /** document.xml.rels 里的 Target 都相对于 word/ 写。 */
    private const val DOCUMENT_BASE_DIRECTORY = "word"

    /** 异常链的查找深度：坏包会把解析器的异常一层层包起来，但不会包出几十层。 */
    private const val MAX_CAUSE_DEPTH = 8

    fun parse(file: File): DocxDocument = try {
        DocxArchive.open(file).use { archive -> read(archive) }
    } catch (error: DocxParseException) {
        throw error
    } catch (error: Exception) {
        throw failureOf(error)
    }

    private fun read(archive: DocxArchive): DocxDocument {
        if (!archive.hasEntry(DOCUMENT_PART)) {
            throw DocxParseException(MESSAGE_PREFIX + "缺少 " + DOCUMENT_PART)
        }
        val metadata = optionalPart(archive, CORE_PROPERTIES_PART, DocxMetadata.EMPTY) {
            DocxMetadata.parse(it)
        }
        val styles = optionalPart(archive, STYLES_PART, DocxStyles.EMPTY) { DocxStyles.parse(it) }
        val numbering = optionalPart(archive, NUMBERING_PART, DocxNumbering.EMPTY) { DocxNumbering.parse(it) }
        val relationships = optionalPart(archive, DOCUMENT_RELATIONSHIPS_PART, DocxRelationships.EMPTY) {
            DocxRelationships.parse(it, DOCUMENT_BASE_DIRECTORY)
        }
        val handler = DocxBodyHandler(styles, numbering, DocxMedia(archive, relationships))
        val input = archive.openPart(DOCUMENT_PART)
            ?: throw DocxParseException(MESSAGE_PREFIX + "缺少 " + DOCUMENT_PART)
        input.use { DocxXml.parse(it, handler) }
        return DocxDocument(metadata.title, metadata.author, handler.paragraphs)
    }

    /**
     * 可选部件：不存在或解析失败都返回 [fallback]。
     *
     * 这里连解压超限也吞掉——样式表超限说明包本身可疑，正文那一步还会再撞一次上限并报错，
     * 由那条路径给出统一的 DOCX_PARSE 消息，不必在可选部件里提前炸。
     */
    private fun <T> optionalPart(
        archive: DocxArchive,
        partName: String,
        fallback: T,
        parse: (InputStream) -> T,
    ): T {
        val input = try {
            archive.openPart(partName)
        } catch (error: Exception) {
            return fallback
        } ?: return fallback
        return try {
            input.use(parse)
        } catch (error: Exception) {
            fallback
        }
    }

    /** 把底层异常（ZipException / SAXParseException / 超限）统一成契约要求的 DOCX_PARSE 前缀消息。 */
    private fun failureOf(error: Exception): DocxParseException {
        var current: Throwable? = error
        var hops = 0
        while (current != null && hops < MAX_CAUSE_DEPTH) {
            if (current is DocxLimitExceededException) {
                return DocxParseException(MESSAGE_PREFIX + (current.message ?: "解压数据超过上限"), error)
            }
            current = current.cause
            hops++
        }
        val reason = error.message?.takeIf { it.isNotBlank() } ?: error.toString()
        return DocxParseException(MESSAGE_PREFIX + reason, error)
    }
}

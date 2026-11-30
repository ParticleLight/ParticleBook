package app.particlebook.android.reader.docx

import app.particlebook.android.reader.text.TextParagraph

/**
 * DOCX 解析结果。
 *
 * DOCX 没有固定版式，投影成段落模型（标题级别 + 正文 + 插图）后与 TXT / FB2 / HTML
 * 共用同一个滚动式阅读器；表格按「行 → 单元格用制表符连接」拍平成段落，不做表格渲染。
 */
internal data class DocxDocument(
    val title: String?,
    val author: String?,
    val paragraphs: List<TextParagraph>,
)

/** DOCX 解析失败；message 统一以 "DOCX_PARSE: " 开头并带上原始原因。 */
internal class DocxParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

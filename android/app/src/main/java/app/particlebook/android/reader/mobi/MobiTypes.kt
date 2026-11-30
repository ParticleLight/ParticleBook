package app.particlebook.android.reader.mobi

import app.particlebook.android.reader.text.TextParagraph

/**
 * MOBI / AZW / AZW3（KF8）解析结果。
 *
 * [paragraphs] 直接复用文本阅读器的段落模型：MOBI 家族最终都投影成「标题 + 正文 + 插图」，
 * 因此与 FB2 / HTML 走同一条 [app.particlebook.android.reader.text.TextDocumentParser.fromParagraphs]
 * 链路，阅读、进度、搜索、朗读、标注不需要为 MOBI 再分叉一套。
 *
 * [title] / [author] 来自 MOBI 头部与 EXTH（PalmDB 里没有就是 null），只用于导入补全，
 * 不覆盖书架里用户已编辑的元数据。
 */
internal data class MobiDocument(
    val title: String?,
    val author: String?,
    val paragraphs: List<TextParagraph>,
    /** 容器类型：`mobi6`（PalmDOC / MOBI 6）、`kf8`（AZW3）或 `hybrid`（双通道）。只用于日志与诊断。 */
    val flavor: String,
)

/** MOBI 解析失败；message 统一以 "MOBI_PARSE: " 开头并带上原始原因。 */
internal class MobiParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

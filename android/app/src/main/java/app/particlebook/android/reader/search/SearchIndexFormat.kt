package app.particlebook.android.reader.search

import java.io.File

/**
 * 支持跨书全文搜索的格式。**枚举成员 == 有生产索引器**：回填只按这张表选书，
 * 没有索引写入方的格式不在这里出现，也就不需要额外的白名单。
 *
 * 漫画（CBZ / CBR）故意缺席：包里只有页图像、没有文本层，建索引只会得到零文档，
 * 却要按书写入一行 checkpoint。缺席即「不索引」，[fromRaw] 对它们返回 null。
 *
 * [docType] 是 search_documents.doc_type，也是 checkpoint 键的一部分：
 * - Txt / Markdown 共用 `text`：两者都落到 [app.particlebook.android.reader.ReaderLocator.Text]，
 *   且索引按书隔离（search_documents 的唯一键是 book_id + doc_type + locator），不会串；
 * - Html / Mobi / Azw3 / Docx 各自单列：locator 虽然也是 Text，但抽取规则来自完全不同的解析器
 *   （HTML 清洗 / PalmDOC 解压 / OOXML 抽段），单列才能让某一族的规则变化只让那一族的索引失效。
 */
enum class SearchIndexFormat(
    val docType: String,
    /** 日志 / 诊断用的短名。 */
    val label: String,
) {
    Epub("epub", "EPUB"),
    Pdf("pdf", "PDF"),
    Txt("text", "TXT"),
    Markdown("text", "Markdown"),
    Fb2("fb2", "FB2"),
    Html("html", "HTML"),
    Mobi("mobi", "MOBI"),
    Azw3("azw3", "AZW3"),
    Docx("docx", "DOCX"),
    ;

    /**
     * 该格式当前生产索引器的算法号；回填写 checkpoint 时用它判断「索引还算不算数」。
     *
     * 直接引用各索引器的常量，不在这里再写一份数字：索引器改版本时回填自动跟上，
     * 不会出现「索引器升了、门禁还按老版本判」的漂移。
     *
     * Mobi / Azw3 / Docx 都走 [TextSearchIndexer] + 默认 source 版本，所以归到 [SearchTextLimits]：
     * 解析器自身换代（例如 MOBI 换解压实现）应当显式改这里的映射，而不是靠数字巧合。
     */
    val algorithmVersion: Int
        get() = when (this) {
            Epub -> EpubSearchIndexer.ALGORITHM_VERSION
            Pdf -> PdfSearchIndexer.ALGORITHM_VERSION
            Txt, Markdown, Fb2, Html, Mobi, Azw3, Docx -> SearchTextLimits.ALGORITHM_VERSION
        }

    companion object {

        /** [app.particlebook.android.ui.data.BookFormat.raw] → 索引格式；不索引的格式返回 null。 */
        fun fromRaw(raw: String?): SearchIndexFormat? = when (raw?.trim()?.lowercase()) {
            "epub" -> Epub
            "pdf" -> Pdf
            "txt", "text" -> Txt
            "md", "markdown" -> Markdown
            "fb2" -> Fb2
            "html", "htm", "xhtml" -> Html
            "mobi", "azw" -> Mobi
            "azw3" -> Azw3
            "docx" -> Docx
            else -> null
        }

        /** 按扩展名识别；[book] 的 format 列缺失/为 unsupported 时的兜底。 */
        fun fromFileName(fileName: String): SearchIndexFormat? {
            val extension = fileName.substringAfterLast('.', "").trim().lowercase()
            if (extension.isEmpty()) return null
            return when (extension) {
                "epub" -> Epub
                "pdf" -> Pdf
                "txt", "text" -> Txt
                "md", "markdown" -> Markdown
                "fb2" -> Fb2
                "html", "htm", "xhtml" -> Html
                "mobi", "azw" -> Mobi
                "azw3" -> Azw3
                "docx" -> Docx
                else -> null
            }
        }

        fun fromFile(file: File): SearchIndexFormat? = fromFileName(file.name)
    }
}

package app.particlebook.android.reader.search

import app.particlebook.android.reader.fb2.Fb2Parser
import app.particlebook.android.reader.html.HtmlTextExtractor
import app.particlebook.android.reader.text.TextDocumentParser
import app.particlebook.android.reader.text.TextFileDecoder
import app.particlebook.android.reader.text.TextParagraph
import java.io.File

/**
 * FB2 的抽取器：走仓库里已有的 [Fb2Parser]（namespace-aware DOM，禁 DOCTYPE/外部实体），
 * 不引入任何新依赖、也不在这里重写 XML 处理。
 *
 * 只索引正文（第一个无 name 的 body）：description / annotation / binary 由解析器静默跳过，
 * 所以书名、作者、封面 base64 不会污染全文搜索。
 */
internal object Fb2SearchDocumentSource : SearchDocumentSource {

    override val format: SearchIndexFormat = SearchIndexFormat.Fb2

    override fun extract(file: File): ExtractedSearchDocuments {
        val decoded = TextFileDecoder.decode(readTextBytes(file))
        val parsed = try {
            Fb2Parser.parse(decoded.text)
        } catch (error: Exception) {
            // DOM 解析失败不保证都是 Fb2ParseException（不同 XML 实现会抛 SAXException /
            // IllegalStateException）；统一成索引异常，坏书只跳过这一本，不打断整轮回填。
            throw SearchIndexException("invalid fb2: " + file.name + " (" + error.message + ")", error)
        }
        val paragraphs = parsed.paragraphs.map { paragraph ->
            TextParagraph(
                text = paragraph.text,
                headingLevel = paragraph.headingLevel,
                image = paragraph.image,
            )
        }
        return SearchTextDocuments.build(format.docType, TextDocumentParser.fromParagraphs(paragraphs))
    }
}

/**
 * HTML 的抽取器：复用 [HtmlTextExtractor]（剥 script/style/head，解实体，块级分段，
 * h1..h6 映射标题级别，img 映射成图片段）。
 *
 * baseDir 传文件所在目录，相对路径的插图才能解析；索引只取文字，图片段落会被
 * [SearchTextDocuments] 按「空文本」跳过。
 */
internal object HtmlSearchDocumentSource : SearchDocumentSource {

    override val format: SearchIndexFormat = SearchIndexFormat.Html

    override fun extract(file: File): ExtractedSearchDocuments {
        val bytes = readTextBytes(file)
        val decoded = TextFileDecoder.decode(bytes)
        val paragraphs = HtmlTextExtractor.extract(decoded.text, baseDir = file.parentFile)
        return SearchTextDocuments.build(format.docType, TextDocumentParser.fromParagraphs(paragraphs))
    }
}

package app.particlebook.android.reader.search

import app.particlebook.android.reader.docx.DocxParser
import app.particlebook.android.reader.fb2.Fb2Parser
import app.particlebook.android.reader.html.HtmlTextExtractor
import app.particlebook.android.reader.mobi.MobiParser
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

/**
 * MOBI 的抽取器：容器知识全部留在 [MobiParser]（PalmDOC 解压、KF8 的 zip 骨架、编码探测），
 * 这里只做「解析结果 → 索引文档」的折算，不复制一份解析逻辑 —— 索引与阅读必须看到同一份段落，
 * 否则搜到的位置点进去会落在别处。
 *
 * 与 [Azw3SearchDocumentSource] 共用同一条折算路径、只差 docType：两者段落来源一致，
 * 拆成两份实现只会让两边慢慢长歪，而 docType 分开是为了让 checkpoint 与失效范围各自独立。
 */
internal object MobiSearchDocumentSource : SearchDocumentSource {

    override val format: SearchIndexFormat = SearchIndexFormat.Mobi

    override fun extract(file: File): ExtractedSearchDocuments = extractKindle(file, format)
}

/** AZW3（KF8）的抽取器；与 [MobiSearchDocumentSource] 同一实现，见那里的说明。 */
internal object Azw3SearchDocumentSource : SearchDocumentSource {

    override val format: SearchIndexFormat = SearchIndexFormat.Azw3

    override fun extract(file: File): ExtractedSearchDocuments = extractKindle(file, format)
}

private fun extractKindle(file: File, format: SearchIndexFormat): ExtractedSearchDocuments {
    val parsed = try {
        MobiParser.parse(file)
    } catch (error: Exception) {
        // 坏书只跳过这一本，不打断整轮回填：统一成索引异常，日志里能看出是哪个文件。
        throw SearchIndexException(
            "invalid " + format.docType + ": " + file.name + " (" + error.message + ")",
            error,
        )
    }
    return SearchTextDocuments.build(
        format.docType,
        TextDocumentParser.fromParagraphs(parsed.paragraphs),
    )
}

/**
 * DOCX 的抽取器：交给 [DocxParser]（SAX 流式读五份 XML，样式/编号/关系缺失只降级）。
 *
 * 表格已被解析器拍平成「行 → 制表符连接的单元格」段落，所以索引侧不需要再处理表格结构；
 * 图片段落在 [SearchTextDocuments] 里按空文本跳过。
 */
internal object DocxSearchDocumentSource : SearchDocumentSource {

    override val format: SearchIndexFormat = SearchIndexFormat.Docx

    override fun extract(file: File): ExtractedSearchDocuments {
        val parsed = try {
            DocxParser.parse(file)
        } catch (error: Exception) {
            throw SearchIndexException("invalid docx: " + file.name + " (" + error.message + ")", error)
        }
        return SearchTextDocuments.build(
            format.docType,
            TextDocumentParser.fromParagraphs(parsed.paragraphs),
        )
    }
}

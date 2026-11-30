package app.particlebook.android.reader.search

import app.particlebook.android.data.SearchDocumentRow
import app.particlebook.android.data.SearchTokenizer
import app.particlebook.android.reader.ReaderLocator
import app.particlebook.android.reader.fb2.Fb2Parser
import app.particlebook.android.reader.html.HtmlTextExtractor
import app.particlebook.android.reader.pdf.PdfBox
import app.particlebook.android.reader.pdf.PdfTextDocumentHandle
import app.particlebook.android.reader.pdf.PdfTextFailureReason
import app.particlebook.android.reader.pdf.PdfTextOpenResult
import app.particlebook.android.reader.pdf.PdfTextPageHandle
import app.particlebook.android.reader.pdf.PdfTextSource
import app.particlebook.android.reader.pdf.PdfTextTextHandle
import app.particlebook.android.reader.text.TextAnnotations
import app.particlebook.android.reader.text.TextDocument
import app.particlebook.android.reader.text.TextDocumentParser
import app.particlebook.android.reader.text.TextFileDecoder
import app.particlebook.android.reader.text.TextParagraph
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset

/**
 * 真字节 fixture 回归：用真实编码的 TXT / Markdown / FB2 / HTML / PDF 文件走生产索引器，
 * 而不是只用手写字符串或 mock。
 *
 * fake-store 单测覆盖的是「流程」；这里补的是「文件真的长这样」才会暴露的问题：UTF-16LE /
 * GB18030 解码、BOM 残留、FB2 的命名 body 与内嵌图片、HTML 的 head/script/style、PDF 的
 * xref 偏移与页句柄关闭。断言分两层：
 * 1. 落库文档能被 FTS phrase 命中（用 SearchTokenizer 复刻 MATCH 语义）；
 * 2. locator 的字符偏移能被阅读器侧 TextAnnotations 还原到同一段正文。
 */
class SearchRealFixtureTest {

    private val temp = ArrayList<File>()

    @After
    fun cleanup() {
        temp.forEach { it.delete() }
    }

    private fun bytesFile(suffix: String, bytes: ByteArray): File {
        val file = File.createTempFile("pb-real-", suffix)
        file.writeBytes(bytes)
        temp += file
        return file
    }

    private fun textFile(suffix: String, text: String): File = bytesFile(suffix, text.toByteArray(Charsets.UTF_8))

    private fun txt(): SearchDocumentSource = PlainTextSearchDocumentSource(markdown = false)

    private fun markdown(): SearchDocumentSource = PlainTextSearchDocumentSource(markdown = true)

    private fun indexText(
        store: FakeSearchIndexStore,
        source: SearchDocumentSource,
        bookId: Long,
        file: File,
        now: Long = 1_000L,
    ): SearchIndexResult = runBlocking { TextSearchIndexer(store, source) { now }.index(bookId, file) }

    private fun textOffset(locator: String): Int {
        val decoded = ReaderLocator.decode(locator)
        assertTrue("文本 locator 必须是 ReaderLocator.Text: " + locator, decoded is ReaderLocator.Text)
        return (decoded as ReaderLocator.Text).offset
    }

    /**
     * 复刻 search_fts 的 phrase 语义：MATCH "a b c" 命中的是 indexed_text 里连续出现的一串 token。
     * 这样不用 SQLite 也能验证「这段正文真的能被搜到」。
     */
    private fun assertFtsSearchable(rows: List<SearchDocumentRow>, needle: String) {
        val query = SearchTokenizer.queryTokens(needle)
        assertTrue("queryTokens 不能为空: " + needle, query.isNotEmpty())
        val hit = rows.any { row ->
            row.indexedText.split(' ').windowed(query.size).any { window -> window == query }
        }
        assertTrue("「" + needle + "」应能按 FTS phrase 命中，queryTokens=" + query, hit)
    }

    /**
     * 索引文档的 locator 必须能被阅读器还原：偏移落在同一段正文上，且该段正文包含文档首行。
     * 这条断言把「索引侧的 charOffsets」和「阅读侧的 TextAnnotations」绑在一起，防止两边各改各的。
     */
    private fun assertLocatorsMatchReaderParagraphs(
        rows: List<SearchDocumentRow>,
        document: TextDocument,
        label: String,
    ) {
        assertTrue(label + " 至少要有一条文档", rows.isNotEmpty())
        rows.forEach { row ->
            val offset = textOffset(row.locator)
            val index = TextAnnotations.paragraphIndexOfOffset(document, offset)
            assertTrue(
                label + " offset=" + offset + " 段落下标越界 index=" + index + " size=" + document.paragraphs.size,
                index in document.paragraphs.indices,
            )
            val paragraph = document.paragraphs[index].text
            val firstLine = row.rawText.substringBefore('\n')
            assertTrue(
                label + " offset=" + offset + " 应落在包含「" + firstLine + "」的段落，实际是「" + paragraph.take(80) + "」",
                paragraph.contains(firstLine),
            )
        }
    }

    private fun checkpoint(store: FakeSearchIndexStore, docType: String, bookId: Long): SearchIndexCheckpoint {
        val raw = store.stateValue(SearchIndexCheckpoint.key(docType, bookId))
        assertNotNull(docType + " checkpoint 必须写入", raw)
        val decoded = SearchIndexCheckpoint.decode(raw)
        assertNotNull("checkpoint 必须可解码: " + raw, decoded)
        return decoded!!
    }

    // ---------------------------------------------------------------- TXT / Markdown

    @Test
    fun decodesUtf16LeBomTxtAndKeepsOffsets() {
        // Windows 记事本「Unicode」保存：UTF-16LE + BOM + CRLF。BOM 不能进索引，CRLF 要按空行分段。
        val body = "第一段 UTF16TOKEN\r\n\r\n第二段正文"
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val file = bytesFile("-utf16.txt", bom + body.toByteArray(Charsets.UTF_16LE))
        val store = FakeSearchIndexStore()

        val result = indexText(store, txt(), 61L, file) as SearchIndexResult.Indexed

        assertEquals("text", result.docType)
        assertEquals(2, result.documentCount)
        val rows = store.rows(61L, "text").sortedBy { textOffset(it.locator) }
        assertEquals(listOf("第一段 UTF16TOKEN", "第二段正文"), rows.map { it.rawText })
        assertFalse("BOM 不能进正文", rows[0].rawText.startsWith("\uFEFF"))
        assertEquals(0, textOffset(rows[0].locator))
        assertTrue("第二段偏移必须递增", textOffset(rows[1].locator) > textOffset(rows[0].locator))
        assertFtsSearchable(rows, "UTF16TOKEN")
        assertLocatorsMatchReaderParagraphs(
            rows,
            TextDocumentParser.parse(TextFileDecoder.decode(file.readBytes()).text, markdown = false),
            "utf16",
        )
        val stored = checkpoint(store, "text", 61L)
        assertEquals(1, stored.algorithm)
        assertEquals(2, stored.documentCount)
        assertEquals(file.length(), stored.sourceSize)
        assertEquals(64, stored.textHash.length)
    }

    @Test
    fun decodesGb18030TxtAfterUtf8Fails() {
        // 老中文 TXT 常见 GBK/GB18030；字节序列不是合法 UTF-8，必须走编码回退而不是变成乱码。
        val file = bytesFile("-gbk.txt", "中文正文 GBKTOKEN 结束".toByteArray(Charset.forName("GB18030")))
        val store = FakeSearchIndexStore()

        val decoded = TextFileDecoder.decode(file.readBytes())
        assertTrue("应回退到 GB18030，实际 " + decoded.charsetName, decoded.charsetName.contains("GB", ignoreCase = true))

        val result = indexText(store, txt(), 62L, file) as SearchIndexResult.Indexed
        val rows = store.rows(62L, "text")
        assertEquals(1, result.documentCount)
        assertTrue("GB18030 必须解成中文: " + rows.map { it.rawText }, rows.any { it.rawText.contains("中文正文") })
        assertFtsSearchable(rows, "GBKTOKEN")
        assertFtsSearchable(rows, "中文正文")
    }

    @Test
    fun bomOnlyTxtHasNoIndexableText() {
        val file = bytesFile("-bom-only.txt", byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
        val store = FakeSearchIndexStore()

        assertFalse("只有 BOM 不算二进制", isProbablyBinary(file.readBytes()))
        val error = runCatching { indexText(store, txt(), 63L, file) }.exceptionOrNull()

        assertTrue("只有 BOM 必须显式失败", error is SearchIndexException)
        assertTrue(error!!.message.orEmpty().contains("no indexable text"))
        assertTrue(store.rows(63L, "text").isEmpty())
        assertNull(store.stateValue(SearchIndexCheckpoint.key("text", 63L)))
    }

    @Test
    fun markdownFixtureKeepsFenceTextAndSharesTextDocType() {
        // 用 unicode 转义写围栏，避免源码里出现反引号干扰外层模板。
        val fence = "\u0060\u0060\u0060"
        val markdown = "# 第一章 MDHEAD\n\n正文 MDTOKEN 段落。\n\n" + fence + "\n代码块 MDCODE\n" + fence
        val file = textFile("-notes.md", markdown)
        val store = FakeSearchIndexStore()

        val result = indexText(store, markdown(), 64L, file) as SearchIndexResult.Indexed

        assertEquals("Markdown 与 TXT 共用 docType", "text", result.docType)
        val rows = store.rows(64L, "text")
        assertTrue(rows.any { it.rawText.contains("MDHEAD") })
        assertTrue(rows.any { it.rawText.contains("MDTOKEN") })
        assertTrue("围栏代码块也是正文", rows.any { it.rawText.contains("MDCODE") })
        assertFtsSearchable(rows, "MDTOKEN")
        assertLocatorsMatchReaderParagraphs(
            rows,
            TextDocumentParser.parse(TextFileDecoder.decode(file.readBytes()).text, markdown = true),
            "markdown",
        )
        assertEquals("index:text:64", SearchIndexCheckpoint.key("text", 64L))
    }

    // ---------------------------------------------------------------- FB2

    @Test
    fun fb2FixtureDropsNamedBodyAndKeepsInlineEmphasis() {
        val fb2 = """
            <?xml version="1.0" encoding="utf-8"?>
            <FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0"
                         xmlns:l="http://www.w3.org/1999/xlink">
              <description>
                <title-info><book-title>元数据书名不该进索引</book-title></title-info>
              </description>
              <body>
                <title><p>正文标题</p></title>
                <section>
                  <title><p>第一章 FB2HEAD</p></title>
                  <p>开头<emphasis>强调 FB2EM</emphasis>结尾</p>
                  <image l:href="#pic"/>
                  <section>
                    <title><p>子节</p></title>
                    <p>嵌套段落 FB2NESTED</p>
                  </section>
                </section>
              </body>
              <body name="notes"><section><p>注释体 HIDDENNOTES</p></section></body>
              <binary id="pic" content-type="image/png">aGVsbG8=</binary>
            </FictionBook>
        """.trimIndent()
        val file = textFile("-book.fb2", fb2)
        val store = FakeSearchIndexStore()

        val result = indexText(store, Fb2SearchDocumentSource, 65L, file) as SearchIndexResult.Indexed

        assertEquals("fb2", result.docType)
        val rows = store.rows(65L, "fb2")
        val texts = rows.map { it.rawText }
        assertTrue(texts.any { it.contains("FB2HEAD") })
        assertTrue("emphasis 里的文字属于正文: " + texts, texts.any { it.contains("FB2EM") })
        assertTrue(texts.any { it.contains("FB2NESTED") })
        assertTrue("description 不是正文", texts.none { it.contains("元数据书名") })
        assertTrue("命名 body 不是正文", texts.none { it.contains("HIDDENNOTES") })
        assertTrue("空文本的图片段不能生成搜索文档", rows.all { it.rawText.isNotBlank() })
        assertFtsSearchable(rows, "FB2EM")
        assertFtsSearchable(rows, "第一章")

        val parsed = Fb2Parser.parse(TextFileDecoder.decode(file.readBytes()).text)
        assertTrue("fixture 必须真的解析出图片段", parsed.paragraphs.any { it.image != null })
        val readerDocument = TextDocumentParser.fromParagraphs(
            parsed.paragraphs.map { TextParagraph(it.text, it.headingLevel, it.image) },
        )
        assertLocatorsMatchReaderParagraphs(rows, readerDocument, "fb2")
        assertEquals("index:fb2:65", SearchIndexCheckpoint.key("fb2", 65L))
    }

    // ---------------------------------------------------------------- HTML

    @Test
    fun htmlFixtureStripsHeadScriptStyleAndKeepsEntitiesAndPre() {
        val html = """
            <!DOCTYPE html>
            <html>
              <head>
                <title>页面标题 HTMLTITLE</title>
                <style>.x { color: red }</style>
                <script>var HTMLSCRIPT = 1;</script>
              </head>
              <body>
                <h1>大标题 HTMLH1</h1>
                <p>正文 &amp; 实体 HTMLTOKEN</p>
                <pre>预格式第一行
            预格式第二行</pre>
                <div>div 段落 <span>行内</span></div>
              </body>
            </html>
        """.trimIndent()
        val file = textFile("-page.html", html)
        val store = FakeSearchIndexStore()

        val result = indexText(store, HtmlSearchDocumentSource, 66L, file) as SearchIndexResult.Indexed

        assertEquals("html", result.docType)
        val rows = store.rows(66L, "html")
        val texts = rows.map { it.rawText }
        assertTrue(texts.any { it.contains("HTMLH1") })
        assertTrue("实体必须解码: " + texts, texts.any { it.contains("正文 & 实体 HTMLTOKEN") })
        assertTrue(texts.any { it == "预格式第一行" })
        assertTrue(texts.any { it == "预格式第二行" })
        assertTrue(texts.any { it.contains("div 段落 行内") })
        assertTrue("title 不是正文", texts.none { it.contains("HTMLTITLE") })
        assertTrue("script 不是正文", texts.none { it.contains("HTMLSCRIPT") })
        assertTrue("style 不是正文", texts.none { it.contains("color: red") })
        assertFtsSearchable(rows, "HTMLTOKEN")
        assertLocatorsMatchReaderParagraphs(
            rows,
            TextDocumentParser.fromParagraphs(HtmlTextExtractor.extract(html, baseDir = file.parentFile)),
            "html",
        )
        assertEquals("index:html:66", SearchIndexCheckpoint.key("html", 66L))
    }

    // ---------------------------------------------------------------- 删除 / 重新导入 / 算法升级

    @Test
    fun deleteThenReimportRebuildsTheIndex() {
        val file = textFile("-reimport.txt", "删除前正文 REIMPTOKEN")
        val other = textFile("-other.txt", "另一本 OTHERTOKEN")
        val store = FakeSearchIndexStore()
        indexText(store, txt(), 71L, file)
        indexText(store, txt(), 72L, other)
        assertEquals(1, store.rows(71L, "text").size)
        assertEquals(2, store.replaceCount)

        store.deleteBook(71L)

        assertTrue("删书要带走 search_documents", store.rows(71L, "text").isEmpty())
        assertNull("删书要带走全部 docType 的 checkpoint", store.stateValue(SearchIndexCheckpoint.key("text", 71L)))
        assertTrue("别的书不受影响", store.rows(72L, "text").any { it.rawText.contains("OTHERTOKEN") })
        assertNotNull(store.stateValue(SearchIndexCheckpoint.key("text", 72L)))

        val result = indexText(store, txt(), 71L, file)

        assertTrue("重新导入必须重建而不是复用旧 checkpoint", result is SearchIndexResult.Indexed)
        assertEquals(1, store.rows(71L, "text").size)
        assertEquals(3, store.replaceCount)
        assertNotNull(store.stateValue(SearchIndexCheckpoint.key("text", 71L)))
    }

    @Test
    fun algorithmBumpForcesRebuildOnNextTrigger() {
        val file = textFile("-bump.txt", "算法升级要重建 VBUMPTOKEN")
        val store = FakeSearchIndexStore()
        indexText(store, txt(), 73L, file)
        val key = SearchIndexCheckpoint.key("text", 73L)
        val before = checkpoint(store, "text", 73L)

        // 模拟旧版本写下的 checkpoint：文件没动，但 algorithm 不匹配。
        store.putRawState(key, before.copy(algorithm = before.algorithm + 1).encode())

        val result = indexText(store, txt(), 73L, file)

        assertTrue("算法版本不一致必须重建", result is SearchIndexResult.Indexed)
        assertEquals(2, store.replaceCount)
        assertEquals(1, checkpoint(store, "text", 73L).algorithm)
    }

    // ---------------------------------------------------------------- PDF（真字节 + 注入文本源）

    @Test
    fun pdfFixtureIsStructurallyValid() {
        val bytes = MinimalPdfFixture.bytes("R8PDFTOKEN")

        assertWellFormedPdf(bytes)
    }

    @Test
    fun pdfIndexesPagesThroughInjectedTextSourceAndClosesHandles() {
        val file = bytesFile("-doc.pdf", MinimalPdfFixture.bytes("R8PDFTOKEN"))
        val store = FakeSearchIndexStore()
        val document = FakePdfDocument(listOf("R8PDFTOKEN 第一 章", null))

        val indexer = PdfSearchIndexer(
            store = store,
            clock = { 2_000L },
            limits = PdfIndexLimits(maxPages = 16, maxChars = 100_000),
            opener = PdfSearchTextOpener { target ->
                assertEquals("文本源必须拿到真实文件", file.absolutePath, target.absolutePath)
                assertTrue(
                    "传给文本源的文件必须是 PDF",
                    String(target.readBytes(), Charsets.ISO_8859_1).startsWith("%PDF-1.4"),
                )
                PdfTextSource.open(opener = { document }, cacheLimit = 1)
            },
        )

        val result = runBlocking { indexer.index(81L, file) } as SearchIndexResult.Indexed

        assertEquals("pdf", result.docType)
        assertEquals(1, result.documentCount)
        assertEquals(2, result.unitCount)
        assertEquals("无文本层的页要计入 skippedUnits", 1, result.skippedUnits)
        assertFalse(result.truncated)
        val rows = store.rows(81L, "pdf")
        assertEquals(1, rows.size)
        val locator = ReaderLocator.decode(rows[0].locator)
        assertTrue("PDF locator 必须是页码", locator is ReaderLocator.Pdf)
        assertEquals(0, (locator as ReaderLocator.Pdf).page)
        assertEquals("CJK 之间的空格要被清洗掉", "R8PDFTOKEN 第一章", rows[0].rawText)
        assertFtsSearchable(rows, "R8PDFTOKEN")
        assertFtsSearchable(rows, "第一章")
        val stored = checkpoint(store, "pdf", 81L)
        assertEquals(1, stored.algorithm)
        assertEquals(1, stored.documentCount)
        assertEquals(2, stored.unitCount)
        assertNull(stored.unavailable)
        assertTrue("文档句柄必须关闭", document.closed)
        assertEquals("每个打开过的页句柄都要关闭", listOf(0, 1), document.closedPages.sorted())
    }

    @Test
    fun encryptedPdfWritesNegativeCheckpointAndIsNotReopened() {
        val file = bytesFile("-locked.pdf", MinimalPdfFixture.bytes("R8PDFTOKEN"))
        val store = FakeSearchIndexStore()
        var opens = 0
        val indexer = PdfSearchIndexer(
            store = store,
            clock = { 3_000L },
            opener = PdfSearchTextOpener {
                opens++
                PdfTextOpenResult.Failure(PdfTextFailureReason.ENCRYPTED, "requires password")
            },
        )

        val first = runBlocking { indexer.index(82L, file) }

        assertTrue(first is SearchIndexResult.Unavailable)
        assertEquals(SearchIndexUnavailableReason.ENCRYPTED, (first as SearchIndexResult.Unavailable).reason)
        assertEquals("加密要写负缓存", SearchIndexUnavailableReason.ENCRYPTED, checkpoint(store, "pdf", 82L).unavailable)
        assertTrue(store.rows(82L, "pdf").isEmpty())

        val second = runBlocking { indexer.index(82L, file) }

        assertTrue(second is SearchIndexResult.Unavailable)
        assertEquals(SearchIndexUnavailableReason.ENCRYPTED, (second as SearchIndexResult.Unavailable).reason)
        val detail = (second as SearchIndexResult.Unavailable).detail.orEmpty()
        assertTrue("第二次必须命中负缓存，不再打开 PDF: " + detail, detail.startsWith("cached checkpoint"))
        assertEquals("打开次数不能增长", 1, opens)
    }

    // ---------------------------------------------------------------- 格式识别

    @Test
    fun formatRecognitionCoversEveryIndexedFixture() {
        assertEquals(SearchIndexFormat.Txt, SearchIndexFormat.fromFileName("r8-fixture.txt"))
        assertEquals(SearchIndexFormat.Markdown, SearchIndexFormat.fromFileName("r8-fixture.md"))
        assertEquals(SearchIndexFormat.Fb2, SearchIndexFormat.fromFileName("r8-fixture.fb2"))
        assertEquals(SearchIndexFormat.Html, SearchIndexFormat.fromFileName("r8-fixture.html"))
        assertEquals(SearchIndexFormat.Html, SearchIndexFormat.fromFileName("r8-fixture.xhtml"))
        assertEquals(SearchIndexFormat.Pdf, SearchIndexFormat.fromFileName("r8-fixture.pdf"))
        assertEquals(SearchIndexFormat.Epub, SearchIndexFormat.fromFileName("r8-fixture.epub"))
        assertEquals(SearchIndexFormat.Mobi, SearchIndexFormat.fromFileName("r8-fixture.mobi"))
        // .azw 与 .mobi 同一 PalmDOC 容器；.azw3 是 KF8，单独一个 docType。
        assertEquals(SearchIndexFormat.Mobi, SearchIndexFormat.fromFileName("r8-fixture.azw"))
        assertEquals(SearchIndexFormat.Azw3, SearchIndexFormat.fromFileName("r8-fixture.azw3"))
        assertEquals(SearchIndexFormat.Docx, SearchIndexFormat.fromFileName("r8-fixture.docx"))
        // 漫画只有页图像、没有文本层：不建索引，也就不能被认成任何文本格式。
        assertNull(SearchIndexFormat.fromFileName("r8-fixture.cbz"))
        assertNull(SearchIndexFormat.fromFileName("r8-fixture.cbr"))
        assertEquals("text", SearchIndexFormat.Markdown.docType)
        assertEquals("text", SearchIndexFormat.Txt.docType)
    }

    // ---------------------------------------------------------------- 工具

    /**
     * 检查最小 PDF 的结构自洽：startxref 指向 xref 表，xref 表里每个 n 条目的偏移
     * 都真的落在对应 "N 0 obj" 上。fixture 一旦写错偏移，PDFium 会直接报损坏，
     * 所以这条断言是后面所有 PDF 结论的前提。
     */
    private fun assertWellFormedPdf(bytes: ByteArray) {
        val text = String(bytes, Charsets.ISO_8859_1)
        assertTrue("PDF 头不对", text.startsWith("%PDF-1.4"))
        assertTrue("PDF 必须正常结束", text.trimEnd().endsWith("%%EOF"))
        val startxref = Regex("startxref\\s+(\\d+)").find(text)
        assertNotNull("缺少 startxref", startxref)
        val xrefOffset = startxref!!.groupValues[1].toInt()
        assertTrue("startxref 必须指向 xref 表", text.startsWith("xref", xrefOffset))
        val objects = Regex("(?m)^(\\d+) 0 obj$").findAll(text).toList()
        assertEquals("对象数量", 5, objects.size)
        objects.forEach { match ->
            val offset = match.range.first
            val entry = offset.toString().padStart(10, '0') + " 00000 n"
            assertTrue("xref 缺少对象 " + match.groupValues[1] + " 的偏移 " + offset, text.contains(entry))
        }
        assertTrue("trailer 必须引用 catalog", text.contains("/Root 1 0 R"))
    }

    /** 手工构造的最小合法 PDF：1 页、Helvetica、内容流里写一行 ASCII token。 */
    private object MinimalPdfFixture {

        fun bytes(token: String): ByteArray {
            val out = ByteArrayOutputStream()
            val offsets = IntArray(6)
            fun write(value: String) {
                out.write(value.toByteArray(Charsets.US_ASCII))
            }
            write("%PDF-1.4\n")
            offsets[1] = out.size()
            write("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
            offsets[2] = out.size()
            write("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")
            offsets[3] = out.size()
            write(
                "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] " +
                    "/Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>\nendobj\n",
            )
            offsets[4] = out.size()
            write("4 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n")
            val stream = "BT /F1 18 Tf 72 720 Td (" + token + ") Tj ET\n"
            offsets[5] = out.size()
            write("5 0 obj\n<< /Length " + stream.toByteArray(Charsets.US_ASCII).size + " >>\nstream\n")
            write(stream)
            write("endstream\nendobj\n")
            val xref = out.size()
            write("xref\n0 6\n0000000000 65535 f \n")
            for (index in 1..5) {
                write(offsets[index].toString().padStart(10, '0') + " 00000 n \n")
            }
            write("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n" + xref + "\n%%EOF\n")
            return out.toByteArray()
        }
    }

    private class FakePdfDocument(private val pages: List<String?>) : PdfTextDocumentHandle {

        var closed = false
        val closedPages = ArrayList<Int>()

        override val pageCount: Int get() = pages.size

        override fun openPage(pageIndex: Int): PdfTextPageHandle =
            FakePdfPage(pages[pageIndex].orEmpty()) { closedPages += pageIndex }

        override fun close() {
            closed = true
        }
    }

    private class FakePdfPage(
        private val text: String,
        private val onClose: () -> Unit,
    ) : PdfTextPageHandle {

        override val widthPoints: Int get() = 612
        override val heightPoints: Int get() = 792
        override val cropBox: PdfBox? get() = null
        override val rotationDegrees: Int get() = 0

        override fun openTextPage(): PdfTextTextHandle = FakePdfText(text)

        override fun close() {
            onClose()
        }
    }

    private class FakePdfText(private val text: String) : PdfTextTextHandle {

        override val charCount: Int get() = text.length

        override fun charAt(index: Int): Char = text[index]

        override fun charBox(index: Int): PdfBox? = null

        override fun text(): String = text

        override fun close() = Unit
    }
}

package app.particlebook.android.reader.search

import app.particlebook.android.data.SearchTokenizer
import app.particlebook.android.reader.ReaderLocator
import app.particlebook.android.reader.text.TextDocumentParser
import app.particlebook.android.reader.text.TextParagraph
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TXT / Markdown / FB2 / HTML 的索引器（纯 JVM，无 Android / 无 PDFium）。
 *
 * 覆盖的是「格式 → 文档行 → checkpoint」这条链上真正会坏的地方：编码、分段、
 * 字符偏移、格式隔离、空/二进制/超大文件的降级，以及文字没变时的重复写抑制。
 */
class TextSearchIndexerTest {

    private val temp = ArrayList<File>()

    @After
    fun cleanup() {
        temp.forEach { it.delete() }
    }

    private fun file(name: String, bytes: ByteArray): File {
        val file = File.createTempFile("pb-search-", "-" + name)
        file.writeBytes(bytes)
        temp += file
        return file
    }

    private fun file(name: String, text: String): File = file(name, text.toByteArray(Charsets.UTF_8))

    private fun txt(): SearchDocumentSource = PlainTextSearchDocumentSource(markdown = false)

    private fun index(
        store: FakeSearchIndexStore,
        source: SearchDocumentSource,
        bookId: Long,
        file: File,
        now: Long = 1_000L,
    ): SearchIndexResult = runBlocking { TextSearchIndexer(store, source) { now }.index(bookId, file) }

    private fun offsetOf(locator: String): Int {
        val decoded = ReaderLocator.decode(locator)
        return (decoded as? ReaderLocator.Text)?.offset ?: -1
    }

    private fun rowsByOffset(store: FakeSearchIndexStore, bookId: Long, docType: String) =
        store.rows(bookId, docType).sortedBy { offsetOf(it.locator) }

    @Test
    fun indexesUtf8BomTextWithParagraphLocators() {
        // 中文 TXT 常见「带 BOM 的 UTF-8 + CRLF」：BOM 不能进索引，CRLF 要折成段落分隔。
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val body = "第一段正文\r\n\r\n第二段正文".toByteArray(Charsets.UTF_8)
        val file = file("bom.txt", bom + body)
        val store = FakeSearchIndexStore()

        val result = index(store, txt(), 7L, file) as SearchIndexResult.Indexed

        assertEquals("text", result.docType)
        assertEquals(2, result.documentCount)
        assertEquals(2, result.unitCount)
        assertFalse(result.truncated)
        val rows = rowsByOffset(store, 7L, "text")
        assertEquals(listOf("第一段正文", "第二段正文"), rows.map { it.rawText })
        assertEquals(0, offsetOf(rows[0].locator))
        assertTrue("第二段偏移必须递增", offsetOf(rows[1].locator) > offsetOf(rows[0].locator))
        // 落库文本交给分词层：索引器只负责 rawText，命中行由 SearchTokenizer 生成。
        assertEquals(SearchTokenizer.indexText(rows[0].rawText), rows[0].indexedText)
        assertFalse("BOM 不能被当成正文", rows[0].rawText.startsWith("\uFEFF"))
    }

    @Test
    fun writesTextDocTypeCheckpoint() {
        val file = file("checkpoint.txt", "甲\r\n\r\n乙\r\n\r\n丙")
        val store = FakeSearchIndexStore()

        index(store, txt(), 8L, file)

        val key = SearchIndexCheckpoint.key("text", 8L)
        assertEquals("index:text:8", key)
        val checkpoint = SearchIndexCheckpoint.decode(store.stateValue(key))
        assertNotNull(checkpoint)
        assertEquals(1, checkpoint!!.algorithm)
        assertEquals(3, checkpoint.documentCount)
        assertEquals(3, checkpoint.unitCount)
        assertEquals(file.length(), checkpoint.sourceSize)
        assertNull(checkpoint.unavailable)
        assertNull("别的格式不能有这本的 checkpoint", store.stateValue(SearchIndexCheckpoint.key("epub", 8L)))
    }

    @Test
    fun skipsUnchangedSourceWithoutRereading() {
        val file = file("same.txt", "内容固定")
        val store = FakeSearchIndexStore()

        index(store, txt(), 3L, file)
        val second = index(store, txt(), 3L, file)

        assertTrue(second is SearchIndexResult.Skipped)
        assertEquals(SearchIndexSkipReason.SOURCE_UNCHANGED, (second as SearchIndexResult.Skipped).reason)
        assertEquals(1, store.replaceCount)
        assertEquals("size/mtime 快路径不该写 state", 0, store.stateWriteCount)
    }

    @Test
    fun refreshesFingerprintWhenOnlyTheFileMoved() {
        val original = file("a.txt", "内容不变")
        val store = FakeSearchIndexStore()
        index(store, txt(), 3L, original)

        val copy = file("b.txt", "内容不变")
        assertTrue(copy.setLastModified(original.lastModified() + 5_000L))

        val second = index(store, txt(), 3L, copy)

        assertTrue(second is SearchIndexResult.Skipped)
        assertEquals(SearchIndexSkipReason.TEXT_UNCHANGED, (second as SearchIndexResult.Skipped).reason)
        assertEquals("文本没变不该重写文档行", 1, store.replaceCount)
        assertEquals("但要刷新指纹，避免每轮都重抽", 1, store.stateWriteCount)
        val checkpoint = SearchIndexCheckpoint.decode(store.stateValue(SearchIndexCheckpoint.key("text", 3L)))
        assertEquals(copy.lastModified(), checkpoint!!.sourceMtime)
    }

    @Test
    fun emptyFileKeepsThePreviousIndex() {
        val file = file("empty.txt", "先有内容")
        val store = FakeSearchIndexStore()
        index(store, txt(), 5L, file)
        val key = SearchIndexCheckpoint.key("text", 5L)
        val snapshot = store.snapshot(5L, "text")
        val state = store.stateValue(key)

        file.writeBytes(ByteArray(0))
        val error = runCatching { index(store, txt(), 5L, file) }.exceptionOrNull()

        assertTrue("空文件必须显式失败而不是提交空批", error is SearchIndexException)
        assertTrue(error!!.message.orEmpty().contains("no indexable text"))
        assertEquals(snapshot, store.snapshot(5L, "text"))
        assertEquals(state, store.stateValue(key))
        assertEquals(1, store.replaceCount)
    }

    @Test
    fun rejectsBinaryFile() {
        val payload = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(64) { it.toByte() }
        val file = file("app.txt", payload)
        val store = FakeSearchIndexStore()

        val error = runCatching { index(store, txt(), 9L, file) }.exceptionOrNull()

        assertTrue(error is SearchIndexException)
        assertTrue(error!!.message.orEmpty().contains("binary"))
        assertTrue(store.rows(9L, "text").isEmpty())
        assertNull(store.stateValue(SearchIndexCheckpoint.key("text", 9L)))
    }

    @Test
    fun rejectsOversizedFileBeforeDecoding() {
        val file = file("big.txt", "0123456789".repeat(10))
        val store = FakeSearchIndexStore()
        val source = PlainTextSearchDocumentSource(markdown = false, maxFileBytes = 32L)

        val error = runCatching { index(store, source, 10L, file) }.exceptionOrNull()

        assertTrue(error is SearchIndexException)
        assertTrue(error!!.message.orEmpty().contains("too large"))
        assertNull(store.stateValue(SearchIndexCheckpoint.key("text", 10L)))
    }

    @Test
    fun indexesFb2BodyOnly() {
        val fb2 = """<?xml version="1.0" encoding="utf-8"?>
            <FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
              <description><title-info><book-title>书籍元数据不该进索引</book-title></title-info></description>
              <body>
                <section><title><p>第一章</p></title><p>正文甲</p><p>正文乙</p></section>
              </body>
            </FictionBook>""".trimIndent()
        val file = file("book.fb2", fb2)
        val store = FakeSearchIndexStore()

        val result = index(store, Fb2SearchDocumentSource, 11L, file) as SearchIndexResult.Indexed

        assertEquals("fb2", result.docType)
        assertTrue(result.documentCount >= 3)
        val texts = store.rows(11L, "fb2").map { it.rawText }
        assertTrue(texts.any { it.contains("正文甲") })
        assertTrue(texts.any { it.contains("正文乙") })
        assertTrue(texts.any { it.contains("第一章") })
        assertTrue("description 不属于正文", texts.none { it.contains("书籍元数据") })
        assertTrue(store.rows(11L, "fb2").all { ReaderLocator.decode(it.locator) is ReaderLocator.Text })
    }

    @Test
    fun brokenFb2FailsLoudlyAndKeepsOldIndex() {
        val file = file("bad.fb2", "<FictionBook><body><p>未闭合")
        val store = FakeSearchIndexStore()

        val error = runCatching { index(store, Fb2SearchDocumentSource, 12L, file) }.exceptionOrNull()

        assertTrue("解析失败要能分类成索引异常", error is SearchIndexException)
        // 解析器抛 Fb2ParseException 时是 "invalid fb2: …"；即使实现改成「静默返回空文档」，
        // 这里也会是 "no indexable text in <文件>…"——两条路径都必须带 fb2 上下文。
        assertTrue(error!!.message.orEmpty().contains("fb2"))
        assertTrue(store.rows(12L, "fb2").isEmpty())
        assertNull(store.stateValue(SearchIndexCheckpoint.key("fb2", 12L)))
    }

    @Test
    fun indexesHtmlWithoutScriptStyleOrEntities() {
        val html = """<html><head><style>.a{color:red}</style><script>var secret=1;</script></head>
            <body><h1>标题</h1><p>正文 &amp; 实体</p><p>另一段</p></body></html>""".trimIndent()
        val file = file("page.html", html)
        val store = FakeSearchIndexStore()

        val result = index(store, HtmlSearchDocumentSource, 13L, file) as SearchIndexResult.Indexed

        assertEquals("html", result.docType)
        val texts = store.rows(13L, "html").map { it.rawText }
        assertTrue(texts.any { it.contains("正文 & 实体") })
        assertTrue(texts.any { it.contains("另一段") })
        assertTrue("样式不是正文", texts.none { it.contains("color:red") })
        assertTrue("脚本不是正文", texts.none { it.contains("secret") })
        assertEquals("index:html:13", SearchIndexCheckpoint.key("html", 13L))
    }

    @Test
    fun markdownSharesTextDocTypeAndKeepsLineBreaks() {
        val file = file("notes.md", "# 标题\n\n第一行\n第二行")
        val store = FakeSearchIndexStore()

        val result = index(store, PlainTextSearchDocumentSource(markdown = true), 14L, file) as SearchIndexResult.Indexed

        assertEquals("text", result.docType)
        assertEquals("index:text:14", SearchIndexCheckpoint.key("text", 14L))
        val texts = store.rows(14L, "text").map { it.rawText }
        assertTrue(texts.any { it.contains("标题") })
        assertTrue("Markdown 段落内换行要保留", texts.any { it.contains("第一行") && it.contains("\n") })
    }

    @Test
    fun groupsParagraphsWhenDocumentLimitIsExceeded() {
        val document = TextDocumentParser.fromParagraphs((0 until 5).map { TextParagraph("段落" + it) })

        val extracted = SearchTextDocuments.build("text", document, maxDocuments = 2)

        assertEquals(2, extracted.documents.size)
        assertEquals(5, extracted.unitCount)
        assertEquals(0, extracted.skippedUnits)
        assertTrue("合并即视为不完整", extracted.truncated)
        assertEquals(
            listOf("段落0\n段落1\n段落2", "段落3\n段落4"),
            extracted.documents.map { it.rawText },
        )
        val offsets = extracted.documents.map { offsetOf(it.locator) }
        assertEquals(listOf(0, 9), offsets)
        assertTrue(extracted.warnings.any { it.contains("DOCUMENT_LIMIT") })
    }
}

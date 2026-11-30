package app.particlebook.android.reader.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchIndexFormatTest {

    @Test
    fun mapsBookFormatRawValues() {
        assertEquals(SearchIndexFormat.Epub, SearchIndexFormat.fromRaw("epub"))
        assertEquals(SearchIndexFormat.Pdf, SearchIndexFormat.fromRaw("pdf"))
        assertEquals(SearchIndexFormat.Txt, SearchIndexFormat.fromRaw("txt"))
        assertEquals(SearchIndexFormat.Txt, SearchIndexFormat.fromRaw("text"))
        assertEquals(SearchIndexFormat.Markdown, SearchIndexFormat.fromRaw("md"))
        assertEquals(SearchIndexFormat.Markdown, SearchIndexFormat.fromRaw("markdown"))
        assertEquals(SearchIndexFormat.Fb2, SearchIndexFormat.fromRaw("fb2"))
        assertEquals(SearchIndexFormat.Html, SearchIndexFormat.fromRaw("html"))
        assertEquals(SearchIndexFormat.Html, SearchIndexFormat.fromRaw("htm"))
        assertEquals(SearchIndexFormat.Html, SearchIndexFormat.fromRaw("XHTML"))
        assertEquals(SearchIndexFormat.Mobi, SearchIndexFormat.fromRaw("mobi"))
        assertEquals(SearchIndexFormat.Mobi, SearchIndexFormat.fromRaw("azw"))
        assertEquals(SearchIndexFormat.Azw3, SearchIndexFormat.fromRaw("azw3"))
        assertEquals(SearchIndexFormat.Docx, SearchIndexFormat.fromRaw("docx"))
        assertEquals(SearchIndexFormat.Pdf, SearchIndexFormat.fromRaw("  PDF  "))
        assertNull("unsupported 没有生产索引器", SearchIndexFormat.fromRaw("unsupported"))
        assertNull(SearchIndexFormat.fromRaw(null))
        // 漫画只有页图像、没有文本层：不建索引，回填也不会把它们排进队列。
        assertNull(SearchIndexFormat.fromRaw("cbz"))
        assertNull(SearchIndexFormat.fromRaw("cbr"))
    }

    @Test
    fun detectsFormatFromFileName() {
        assertEquals(SearchIndexFormat.Txt, SearchIndexFormat.fromFileName("小说.TXT"))
        assertEquals(SearchIndexFormat.Markdown, SearchIndexFormat.fromFileName("notes.md"))
        assertEquals(SearchIndexFormat.Fb2, SearchIndexFormat.fromFileName("book.fb2"))
        assertEquals(SearchIndexFormat.Html, SearchIndexFormat.fromFileName("index.xhtml"))
        assertEquals(SearchIndexFormat.Pdf, SearchIndexFormat.fromFileName("a.pdf"))
        assertEquals(SearchIndexFormat.Epub, SearchIndexFormat.fromFileName("a.epub"))
        assertEquals(SearchIndexFormat.Mobi, SearchIndexFormat.fromFileName("a.mobi"))
        assertEquals(SearchIndexFormat.Mobi, SearchIndexFormat.fromFileName("a.azw"))
        assertEquals(SearchIndexFormat.Azw3, SearchIndexFormat.fromFileName("a.azw3"))
        assertEquals(SearchIndexFormat.Docx, SearchIndexFormat.fromFileName("a.docx"))
        assertNull(SearchIndexFormat.fromFileName("a.cbz"))
        assertNull(SearchIndexFormat.fromFileName("a.cbr"))
        assertNull(SearchIndexFormat.fromFileName("noextension"))
        assertNull(SearchIndexFormat.fromFileName(""))
    }

    @Test
    fun docTypesMatchTheLocatorEachFormatWrites() {
        assertEquals("epub", SearchIndexFormat.Epub.docType)
        assertEquals("pdf", SearchIndexFormat.Pdf.docType)
        // TXT / Markdown 都落 ReaderLocator.Text：共用 docType，索引本身按书隔离。
        assertEquals("text", SearchIndexFormat.Txt.docType)
        assertEquals("text", SearchIndexFormat.Markdown.docType)
        assertEquals("fb2", SearchIndexFormat.Fb2.docType)
        assertEquals("html", SearchIndexFormat.Html.docType)
        // 新格式各自单列：抽取器不同，某一族的规则变化不该让别族的索引失效。
        assertEquals("mobi", SearchIndexFormat.Mobi.docType)
        assertEquals("azw3", SearchIndexFormat.Azw3.docType)
        assertEquals("docx", SearchIndexFormat.Docx.docType)
        // text 恰好由 Txt / Markdown 两个成员共用：多一个成员会让 checkpoint 键串到别的抽取器上。
        val textOwners = SearchIndexFormat.entries.filter { it.docType == "text" }
        assertEquals(listOf(SearchIndexFormat.Txt, SearchIndexFormat.Markdown), textOwners)
        // 其余 docType 两两不同：共用同一个键时，升级一族的算法号会把另一族的索引一起作废。
        val distinctDocTypes = SearchIndexFormat.entries.filter { it.docType != "text" }.map { it.docType }
        assertEquals("除 text 外 docType 不能重复", distinctDocTypes.size, distinctDocTypes.distinct().size)
    }

    @Test
    fun everyIndexedFormatHasAPositiveAlgorithmVersion() {
        SearchIndexFormat.entries.forEach { format ->
            assertTrue(format.label, format.algorithmVersion > 0)
        }
    }
}

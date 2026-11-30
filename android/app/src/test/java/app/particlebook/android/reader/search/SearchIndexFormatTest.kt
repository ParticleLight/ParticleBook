package app.particlebook.android.reader.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertEquals(SearchIndexFormat.Pdf, SearchIndexFormat.fromRaw("  PDF  "))
        assertNull("unsupported 没有生产索引器", SearchIndexFormat.fromRaw("unsupported"))
        assertNull(SearchIndexFormat.fromRaw(null))
        assertNull(SearchIndexFormat.fromRaw("docx"))
    }

    @Test
    fun detectsFormatFromFileName() {
        assertEquals(SearchIndexFormat.Txt, SearchIndexFormat.fromFileName("小说.TXT"))
        assertEquals(SearchIndexFormat.Markdown, SearchIndexFormat.fromFileName("notes.md"))
        assertEquals(SearchIndexFormat.Fb2, SearchIndexFormat.fromFileName("book.fb2"))
        assertEquals(SearchIndexFormat.Html, SearchIndexFormat.fromFileName("index.xhtml"))
        assertEquals(SearchIndexFormat.Pdf, SearchIndexFormat.fromFileName("a.pdf"))
        assertEquals(SearchIndexFormat.Epub, SearchIndexFormat.fromFileName("a.epub"))
        assertNull(SearchIndexFormat.fromFileName("a.docx"))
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
    }
}

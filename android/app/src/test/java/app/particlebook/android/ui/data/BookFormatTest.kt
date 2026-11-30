package app.particlebook.android.ui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookFormatTest {
    @Test
    fun fromRawRecognizesSupportedFormats() {
        assertEquals(BookFormat.Pdf, BookFormat.fromRaw("pdf"))
        assertEquals(BookFormat.Pdf, BookFormat.fromRaw("PDF"))
        assertEquals(BookFormat.Epub, BookFormat.fromRaw("epub"))
        assertEquals(BookFormat.Epub, BookFormat.fromRaw("EPUB"))
        assertEquals(BookFormat.Text, BookFormat.fromRaw("txt"))
        assertEquals(BookFormat.Text, BookFormat.fromRaw("TXT"))
        assertEquals(BookFormat.Text, BookFormat.fromRaw("text"))
        assertEquals(BookFormat.Markdown, BookFormat.fromRaw("md"))
        assertEquals(BookFormat.Markdown, BookFormat.fromRaw("Markdown"))
        assertEquals(BookFormat.Fb2, BookFormat.fromRaw("fb2"))
        assertEquals(BookFormat.Fb2, BookFormat.fromRaw("FB2"))
        assertEquals(BookFormat.Html, BookFormat.fromRaw("html"))
        assertEquals(BookFormat.Html, BookFormat.fromRaw("HTM"))
        assertEquals(BookFormat.Html, BookFormat.fromRaw("xhtml"))
        assertEquals(BookFormat.Mobi, BookFormat.fromRaw("mobi"))
        assertEquals(BookFormat.Mobi, BookFormat.fromRaw("MOBI"))
        assertEquals(BookFormat.Azw3, BookFormat.fromRaw("azw3"))
        assertEquals(BookFormat.Docx, BookFormat.fromRaw("docx"))
        assertEquals(BookFormat.Cbz, BookFormat.fromRaw("cbz"))
        assertEquals(BookFormat.Cbr, BookFormat.fromRaw("cbr"))
    }

    @Test
    fun azwSharesTheMobiContainerWhileAzw3IsItsOwnFormat() {
        // .azw 是 MOBI（PalmDOC）的旧扩展名：同一解析器、同一容器，所以折成 Mobi。
        // .azw3 是 KF8，段落来自 zip 内的 XHTML，必须单独成成员，否则搜索 docType 与失效范围会混。
        assertEquals(BookFormat.Mobi, BookFormat.fromRaw("azw"))
        assertEquals(BookFormat.Mobi, BookFormat.fromRaw("AZW"))
        assertEquals(BookFormat.Azw3, BookFormat.fromRaw("azw3"))
        assertEquals(BookFormat.Azw3, BookFormat.fromRaw("AZW3"))
    }

    @Test
    fun fromRawDoesNotDefaultUnknownToEpub() {
        assertEquals(BookFormat.Unsupported, BookFormat.fromRaw("lit"))
        assertEquals(BookFormat.Unsupported, BookFormat.fromRaw("azw4"))
        assertEquals(BookFormat.Unsupported, BookFormat.fromRaw(""))
        assertEquals(BookFormat.Unsupported, BookFormat.fromRaw(null))
    }

    @Test
    fun everyFormatExceptUnsupportedIsReadable() {
        assertTrue(BookFormat.Epub.isReadable)
        assertTrue(BookFormat.Pdf.isReadable)
        assertTrue(BookFormat.Text.isReadable)
        assertTrue(BookFormat.Markdown.isReadable)
        assertTrue(BookFormat.Fb2.isReadable)
        assertTrue(BookFormat.Html.isReadable)
        assertTrue(BookFormat.Mobi.isReadable)
        assertTrue(BookFormat.Azw3.isReadable)
        assertTrue(BookFormat.Docx.isReadable)
        assertTrue(BookFormat.Cbz.isReadable)
        assertTrue(BookFormat.Cbr.isReadable)
        assertFalse(BookFormat.Unsupported.isReadable)
    }

    @Test
    fun textLikeCoversEveryParagraphStreamFormat() {
        assertTrue(BookFormat.Text.isTextLike)
        assertTrue(BookFormat.Markdown.isTextLike)
        assertTrue(BookFormat.Fb2.isTextLike)
        assertTrue(BookFormat.Html.isTextLike)
        assertTrue(BookFormat.Mobi.isTextLike)
        assertTrue(BookFormat.Azw3.isTextLike)
        assertTrue(BookFormat.Docx.isTextLike)
        // 固定版式与漫画都不走段落流。
        assertFalse(BookFormat.Epub.isTextLike)
        assertFalse(BookFormat.Pdf.isTextLike)
        assertFalse(BookFormat.Cbz.isTextLike)
        assertFalse(BookFormat.Cbr.isTextLike)
        assertFalse(BookFormat.Unsupported.isTextLike)
    }

    @Test
    fun isComicOnlyForCbzAndCbr() {
        assertTrue(BookFormat.Cbz.isComic)
        assertTrue(BookFormat.Cbr.isComic)
        // Unsupported 也不走文本阅读器，但它进的是「不支持」提示页，不能算漫画。
        assertFalse(BookFormat.Unsupported.isComic)
        BookFormat.entries.filter { it != BookFormat.Cbz && it != BookFormat.Cbr }.forEach { format ->
            assertFalse(format.toString(), format.isComic)
        }
    }

    @Test
    fun rawRoundTripsThroughFromRaw() {
        BookFormat.entries.forEach { format ->
            assertEquals(format, BookFormat.fromRaw(format.raw))
        }
    }

    @Test
    fun importMimeTypesCoversEveryReadableFormatAndTheAliasesSafActuallyReports() {
        val mimes = BookFormat.importMimeTypes()
        BookFormat.entries.filter { it.isReadable }.forEach { format ->
            assertTrue("缺少 " + format.label + " 的 MIME", format.mime in mimes)
        }
        // 各家 provider 对同一扩展名的报法不统一：这些别名不列出来，用户在选择器里就看不到自己的书。
        listOf(
            "application/octet-stream",
            "application/xhtml+xml",
            "application/xml",
            "text/xml",
            "text/x-markdown",
            "application/zip",
            "application/vnd.rar",
            "application/x-rar-compressed",
        ).forEach { alias -> assertTrue("缺少别名 $alias", alias in mimes) }
        assertEquals("不能有重复项", mimes.size, mimes.distinct().size)
    }

    @Test
    fun nativeReadableFormatsIsDerivedFromTheEnum() {
        val sentence = nativeReadableFormats()
        BookFormat.entries.filter { it.isReadable }.forEach { format ->
            assertTrue("缺少 " + format.readableName, format.readableName in sentence)
        }
        // 徽章用短名 MD，散文里必须写 Markdown —— 两套名字都保留，避免用户看到「支持 MD」。
        assertTrue(sentence.contains("Markdown"))
        assertFalse("不支持页不该把「不支持」列进支持清单", sentence.contains(BookFormat.Unsupported.readableName))
    }
}

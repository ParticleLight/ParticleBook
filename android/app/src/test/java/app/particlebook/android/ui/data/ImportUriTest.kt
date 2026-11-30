package app.particlebook.android.ui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * VIEW 入站的两个纯函数边界：Manifest 已声明的 MIME 别名，以及没有 provider DISPLAY_NAME 时的 URI 文件名回退。
 * 这里不碰 Uri/ContentResolver，避免 JVM 单测落到 not mocked。
 */
class ImportUriTest {
    @Test
    fun bookFormatForImportMapsManifestMimeAliases() {
        assertEquals(BookFormat.Markdown, bookFormatForImport("book", "text/x-markdown"))
        assertEquals(BookFormat.Fb2, bookFormatForImport("book", "application/fb2"))
        assertEquals(BookFormat.Html, bookFormatForImport("book", "application/xhtml+xml"))
    }

    @Test
    fun bookFormatForImportKeepsStandardMimeFallback() {
        assertEquals(BookFormat.Epub, bookFormatForImport("未命名", "application/epub+zip"))
        assertEquals(BookFormat.Pdf, bookFormatForImport("未命名", "application/pdf"))
        assertEquals(BookFormat.Fb2, bookFormatForImport("未命名", "application/x-fictionbook+xml"))
        assertEquals(BookFormat.Html, bookFormatForImport("未命名", "text/html"))
        assertEquals(BookFormat.Markdown, bookFormatForImport("未命名", "text/markdown"))
        assertEquals(BookFormat.Text, bookFormatForImport("未命名", "text/plain"))
    }

    @Test
    fun bookFormatForImportKeepsExtensionPriorityWithinSameFamily() {
        assertEquals(BookFormat.Markdown, bookFormatForImport("book.md", "text/plain"))
        assertEquals(BookFormat.Text, bookFormatForImport("book.txt", "text/plain"))
        assertEquals(BookFormat.Html, bookFormatForImport("book.xhtml", "text/plain"))
        assertEquals(BookFormat.Fb2, bookFormatForImport("book.fb2", "text/plain"))
    }

    @Test
    fun bookFormatForImportRejectsUnknownTypes() {
        assertEquals(BookFormat.Unsupported, bookFormatForImport("book.azw3", null))
        assertEquals(BookFormat.Unsupported, bookFormatForImport("未命名", null))
        assertEquals(BookFormat.Unsupported, bookFormatForImport("未命名", "application/octet-stream"))
    }

    @Test
    fun fallbackDisplayNameFromFileUriDecodesPercentEscapes() {
        assertEquals(
            "My Book.epub",
            fallbackDisplayNameFromUri("file:///storage/emulated/0/Download/My%20Book.epub"),
        )
        assertEquals(
            "中文.epub",
            fallbackDisplayNameFromUri("file:///storage/emulated/0/Download/%E4%B8%AD%E6%96%87.epub"),
        )
        assertEquals("C++.epub", fallbackDisplayNameFromUri("file:///storage/emulated/0/Download/C%2B%2B.epub"))
    }

    @Test
    fun fallbackDisplayNameFromContentUriUsesLastPathSegment() {
        assertEquals(
            "Book.epub",
            fallbackDisplayNameFromUri("content://com.android.providers.downloads.documents/document/Book.epub"),
        )
        assertEquals(
            "Book.epub",
            fallbackDisplayNameFromUri(
                "content://com.android.externalstorage.documents/document/primary%3ADownload%2FBook.epub",
            ),
        )
        assertEquals(
            "Book.epub",
            fallbackDisplayNameFromUri("content://com.example.provider/document/Book.epub?token=1#frag"),
        )
    }

    @Test
    fun fallbackDisplayNameRejectsNumericContentIds() {
        assertNull(fallbackDisplayNameFromUri("content://com.android.providers.downloads.documents/document/1234"))
        assertNull(fallbackDisplayNameFromUri("file:///storage/emulated/0/Download/1234"))
        assertNull(fallbackDisplayNameFromUri("content://com.example.provider/document/%31%32%33"))
    }

    @Test
    fun fallbackDisplayNameRejectsUnusableValues() {
        assertNull(fallbackDisplayNameFromUri(null))
        assertNull(fallbackDisplayNameFromUri(""))
        assertNull(fallbackDisplayNameFromUri("content://com.example.provider"))
        assertNull(fallbackDisplayNameFromUri("content://com.example.provider/"))
        assertNull(fallbackDisplayNameFromUri("file://"))
        assertNull(fallbackDisplayNameFromUri("file:///storage/emulated/0/Download/%2E%2E"))
        assertNull(fallbackDisplayNameFromUri("file:///storage/emulated/0/Download/%E0%A4%A"))
    }

    @Test
    fun resolveDisplayNamePrefersProviderValue() {
        assertEquals(
            "Provider.epub",
            resolveDisplayName("Provider.epub", "file:///storage/emulated/0/Download/Uri.epub"),
        )
    }

    @Test
    fun resolveDisplayNameFallsBackWhenProviderValueIsMissing() {
        assertEquals(
            "Uri.epub",
            resolveDisplayName(null, "file:///storage/emulated/0/Download/Uri.epub"),
        )
        assertEquals(
            "Uri.epub",
            resolveDisplayName("   ", "file:///storage/emulated/0/Download/Uri.epub"),
        )
        assertEquals(
            "Uri.epub",
            resolveDisplayName("未命名", "file:///storage/emulated/0/Download/Uri.epub"),
        )
    }

    @Test
    fun resolveDisplayNameReturnsNullWhenNoReadableFallbackExists() {
        assertNull(
            resolveDisplayName(
                null,
                "content://com.android.providers.downloads.documents/document/1234",
            ),
        )
        assertNull(
            resolveDisplayName(
                "未命名",
                "content://com.android.providers.downloads.documents/document/1234",
            ),
        )
    }
}

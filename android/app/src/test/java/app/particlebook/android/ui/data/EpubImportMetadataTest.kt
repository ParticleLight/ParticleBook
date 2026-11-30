package app.particlebook.android.ui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubImportMetadataTest {
    @Test
    fun readsTitleAndAuthorFromOpfInsteadOfCopyFileName() {
        val file = epub(
            title = "山中的书",
            author = "测试作者",
        )
        try {
            val metadata = readImportedEpubMetadata(file)
            assertEquals("山中的书", metadata?.title)
            assertEquals("测试作者", metadata?.author)
        } finally {
            file.delete()
        }
    }

    @Test
    fun acceptsUppercaseExtension() {
        val file = epub("Title", "Author", extension = "EPUB")
        try {
            assertEquals("Title", readImportedEpubMetadata(file)?.title)
        } finally {
            file.delete()
        }
    }

    @Test
    fun nonEpubDoesNotAttemptToParse() {
        val file = File.createTempFile("not-an-epub", ".txt")
        try {
            file.writeText("<html>not a zip</html>")
            assertNull(readImportedEpubMetadata(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun importTitleKeepsRealOpfTitle() {
        assertEquals("山中的书", importTitleFor("山中的书", "import-123.epub"))
    }

    @Test
    fun importTitleFallsBackForBlankMetadataTitle() {
        assertEquals("my book", importTitleFor("   ", "my book.epub"))
    }

    @Test
    fun importTitleFallsBackForParserPlaceholder() {
        assertEquals("my book", importTitleFor("未命名", "my book.epub"))
    }

    @Test
    fun importTitleFallsBackWhenMetadataIsMissing() {
        assertEquals("my book", importTitleFor(null, "my book.epub"))
    }

    @Test
    fun importTitleKeepsDotsInFileName() {
        assertEquals("my.book", importTitleFor("未命名", "my.book.epub"))
    }

    @Test
    fun importTitleKeepsRealTitleContainingPlaceholderWord() {
        assertEquals("未命名之书", importTitleFor("未命名之书", "fallback.epub"))
    }

    private fun epub(title: String, author: String, extension: String = "epub"): File {
        val file = File.createTempFile("epub-metadata", "." + extension)
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("META-INF/container.xml"))
            zip.write(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
                """.trimIndent().toByteArray()
            )
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zip.write(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:uuid:test</dc:identifier>
                    <dc:title>$title</dc:title>
                    <dc:creator>$author</dc:creator>
                    <dc:language>zh</dc:language>
                  </metadata>
                  <manifest>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="ch1"/>
                  </spine>
                </package>
                """.trimIndent().toByteArray()
            )
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("OEBPS/ch1.xhtml"))
            zip.write("<html><body><p>body</p></body></html>".toByteArray())
            zip.closeEntry()
        }
        return file
    }
}

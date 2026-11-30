package app.particlebook.android.reader.docx

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 解压预算：docx 是外部文件，一个声明 100 MB 的 document.xml 或一万个小部件都能把进程送走。
 * 这里钉住三条边界——单部件上限、总量上限、图片读取失败只返回 null。
 */
internal class DocxArchiveTest {

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun partLookupIsCaseInsensitive() {
        val file = parts("Word/Document.xml" to "x".toByteArray())

        DocxArchive.open(file).use { archive ->
            assertTrue(archive.hasEntry("word/document.xml"))
            assertEquals("Word/Document.xml", archive.entryName("word/document.xml"))
        }
    }

    @Test
    fun missingPartYieldsNull() {
        val file = parts("word/document.xml" to "x".toByteArray())

        DocxArchive.open(file).use { archive ->
            assertNull(archive.openPart("word/styles.xml"))
            assertNull(archive.readPartBytes("word/styles.xml", 1024))
            assertNull(archive.entryName("word/styles.xml"))
        }
    }

    @Test
    fun openPartReadsWholePart() {
        val payload = "hello docx".toByteArray()

        DocxArchive.open(parts("word/document.xml" to payload)).use { archive ->
            val read = archive.openPart("word/document.xml")!!.use { it.readBytes() }
            assertArrayEquals(payload, read)
        }
    }

    @Test
    fun partBudgetStopsTheStreamMidway() {
        val file = parts("word/document.xml" to ByteArray(4096))

        DocxArchive.open(file).use { archive ->
            val error = assertThrows(DocxLimitExceededException::class.java) {
                archive.openPart("word/document.xml", maxBytes = 1024)!!.use { it.readBytes() }
            }
            assertTrue(error.message!!.contains("1024"))
        }
    }

    @Test
    fun totalBudgetIsSharedAcrossParts() {
        val file = parts(
            "word/document.xml" to ByteArray(600),
            "word/styles.xml" to ByteArray(600),
        )

        DocxArchive.open(file, totalBudgetBytes = 700).use { archive ->
            archive.openPart("word/document.xml")!!.use { it.readBytes() }
            assertThrows(DocxLimitExceededException::class.java) {
                archive.openPart("word/styles.xml")!!.use { it.readBytes() }
            }
        }
    }

    @Test
    fun oversizedImagePartYieldsNullWithoutConsumingBudget() {
        val file = parts(
            "word/document.xml" to ByteArray(64),
            "word/media/big.png" to ByteArray(4096),
            "word/media/small.png" to byteArrayOf(1, 2, 3),
        )

        DocxArchive.open(file).use { archive ->
            assertNull(archive.readPartBytes("word/media/big.png", 1024))
            assertArrayEquals(byteArrayOf(1, 2, 3), archive.readPartBytes("word/media/small.png", 1024))
        }
    }

    @Test
    fun imagePartIsNotReadWhenBudgetIsGone() {
        val file = parts(
            "word/document.xml" to ByteArray(40),
            "word/media/small.png" to byteArrayOf(1, 2, 3),
        )

        DocxArchive.open(file, totalBudgetBytes = 41).use { archive ->
            // 正文先吃掉 40 字节，剩下的 1 字节不够这张 3 字节的图。
            archive.openPart("word/document.xml")!!.use { it.readBytes() }
            assertNull(archive.readPartBytes("word/media/small.png", 1024))
        }
    }

    @Test
    fun missingFileIsReportedAsDocxParseException() {
        val error = assertThrows(DocxParseException::class.java) {
            DocxArchive.open(File(temporary.root, "absent.docx"))
        }

        assertTrue(error.message!!.startsWith("DOCX_PARSE: "))
    }

    @Test
    fun nonZipFileIsReportedAsDocxParseException() {
        val file = File(temporary.root, "not-a-zip.docx")
        file.writeText("plain text")

        val error = assertThrows(DocxParseException::class.java) { DocxArchive.open(file) }
        assertTrue(error.message!!.startsWith("DOCX_PARSE: "))
    }

    private fun parts(vararg entries: Pair<String, ByteArray>): File {
        val map = LinkedHashMap<String, ByteArray>()
        for ((name, bytes) in entries) map[name] = bytes
        return DocxFixtures.fileOfParts(temporary.root, map)
    }
}

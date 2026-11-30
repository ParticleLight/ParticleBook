package app.particlebook.android.reader.comic

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 容器识别：文件头优先、扩展名兜底。
 *
 * 资源站把 CBZ 存成 .cbr（或反之）是常态，只信扩展名会把能读的包判成坏包。
 * 这里同时钉住 RAR5 的提前拦截 —— junrar 抛的异常没有 message，用户只能靠我们这句文案知道该转格式。
 */
internal class ComicMagicTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private val zipHead = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
    private val rar4Head = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)
    private val rar5Head = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00)

    @Test
    fun zipSignaturesAreDetected() {
        assertEquals(ComicContainer.Zip, ComicMagic.sniff(zipHead, "a.cbz"))
        assertEquals(ComicContainer.Zip, ComicMagic.sniff(byteArrayOf(0x50, 0x4B, 0x05, 0x06), "a.cbz"))
        assertEquals(ComicContainer.Zip, ComicMagic.sniff(byteArrayOf(0x50, 0x4B, 0x07, 0x08), "a.cbz"))
        // 只有两个魔数字节的极短文件也算 ZIP：后面的错误交给 ZipFile 报。
        assertEquals(ComicContainer.Zip, ComicMagic.sniff(byteArrayOf(0x50, 0x4B), "a.cbz"))
        // PK 开头但签名不认识（截断/损坏的 zip）：签名判不出来就退回扩展名，
        // 仍走 ZIP 让 ZipFile 报「结构损坏」——比「不是可识别的漫画包」更接近真相。
        assertEquals(ComicContainer.Zip, ComicMagic.sniff(byteArrayOf(0x50, 0x4B, 0x01, 0x02), "a.cbz"))
        // 扩展名也说不出所以然时才是 Unknown。
        assertEquals(ComicContainer.Unknown, ComicMagic.sniff(byteArrayOf(0x50, 0x4B, 0x01, 0x02), "a.txt"))
    }

    @Test
    fun rarVersionsAreDistinguishedByMarkHeader() {
        assertEquals(ComicContainer.Rar, ComicMagic.sniff(rar4Head, "a.cbr"))
        assertEquals(ComicContainer.Rar5, ComicMagic.sniff(rar5Head, "a.cbr"))
    }

    @Test
    fun extensionIsOnlyAFallback() {
        val junk = byteArrayOf(1, 2, 3, 4)
        assertEquals(ComicContainer.Zip, ComicMagic.sniff(junk, "a.cbz"))
        assertEquals(ComicContainer.Zip, ComicMagic.sniff(junk, "a.ZIP"))
        assertEquals(ComicContainer.Rar, ComicMagic.sniff(junk, "a.cbr"))
        assertEquals(ComicContainer.Rar, ComicMagic.sniff(junk, "a.rar"))
        assertEquals(ComicContainer.Unknown, ComicMagic.sniff(junk, "a.txt"))
        assertEquals(ComicContainer.Unknown, ComicMagic.sniff(junk, "no-extension"))
    }

    @Test
    fun magicWinsOverMisleadingExtension() {
        val file = write("mismatch.cbr", zipHead + ByteArray(16))
        assertEquals(ComicContainer.Zip, ComicMagic.detect(file))
    }

    @Test
    fun rar5IsRejectedWithActionableMessage() {
        val file = write("rar5.cbr", rar5Head + ByteArray(64))
        val error = assertThrows(ComicParseException::class.java) { ComicArchiveFactory.open(file) }
        val message = error.message.orEmpty()
        assertTrue(message, message.contains("COMIC_PARSE"))
        assertTrue(message, message.contains("RAR5"))
    }

    @Test
    fun corruptRarFailsWithParseError() {
        val file = write("broken.cbr", rar4Head + ByteArray(64))
        val error = assertThrows(ComicParseException::class.java) { ComicArchiveFactory.open(file) }
        assertTrue(error.message.orEmpty().startsWith("COMIC_PARSE"))
    }

    @Test
    fun missingFileFailsBeforeDetection() {
        val missing = File(temporary.root, "nope.cbz")
        val error = assertThrows(ComicParseException::class.java) { ComicArchiveFactory.open(missing) }
        assertTrue(error.message.orEmpty().contains("不存在"))
    }

    private fun write(name: String, bytes: ByteArray): File {
        val file = File(temporary.root, name)
        file.writeBytes(bytes)
        return file
    }
}

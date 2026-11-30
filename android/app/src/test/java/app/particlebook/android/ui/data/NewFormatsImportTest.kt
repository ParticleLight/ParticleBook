package app.particlebook.android.ui.data

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * task-4：新格式（MOBI / AZW3 / DOCX / CBZ / CBR）的导入识别与内容兜底。
 *
 * 这些函数都是不碰 Android Context 的纯函数，所以直接 JVM 单测：文件用临时目录里的真实字节造，
 * 断言的是「扩展名优先、MIME 兜底、无扩展名看内容」这三条规则，而不是某个私有实现的细节。
 */
class NewFormatsImportTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pb-new-formats-").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun formatByExtensionMapsNewFormats() {
        assertEquals(BookFormat.Mobi, formatByExtension("mobi"))
        // .azw 是同一 PalmDOC 容器的旧扩展名，折成 Mobi；.azw3 才是 KF8。
        assertEquals(BookFormat.Mobi, formatByExtension("azw"))
        assertEquals(BookFormat.Azw3, formatByExtension("azw3"))
        assertEquals(BookFormat.Docx, formatByExtension("docx"))
        assertEquals(BookFormat.Cbz, formatByExtension("cbz"))
        assertEquals(BookFormat.Cbr, formatByExtension("cbr"))
        // 大小写不敏感（SAF 的 DISPLAY_NAME 什么大小写都有）。
        assertEquals(BookFormat.Azw3, formatByExtension("AZW3"))
        assertEquals(BookFormat.Docx, formatByExtension("DOCX"))
        // 不认识就返回 null，让调用方继续看 MIME / 文件内容。
        assertNull(formatByExtension("lit"))
        assertNull(formatByExtension(""))
    }

    @Test
    fun sanitizeCopyExtensionCoversNewFormats() {
        assertEquals("mobi", sanitizeCopyExtension("", BookFormat.Mobi))
        assertEquals("azw3", sanitizeCopyExtension("", BookFormat.Azw3))
        assertEquals("docx", sanitizeCopyExtension("", BookFormat.Docx))
        assertEquals("cbz", sanitizeCopyExtension("", BookFormat.Cbz))
        assertEquals("cbr", sanitizeCopyExtension("", BookFormat.Cbr))
        // 原名扩展名可用时优先用它（.azw 的书不该被改写成 .mobi，用户会以为文件被换掉了）。
        assertEquals("azw", sanitizeCopyExtension("azw", BookFormat.Mobi))
    }

    @Test
    fun looksLikeMobiReadsPalmDbTypeAndCreator() {
        assertTrue(looksLikeMobi(palmDoc("book.mobi", "BOOKMOBI")))
        // TEXtREAd 是未压缩的 PalmDOC：同样是 MOBI 家族。
        assertTrue(looksLikeMobi(palmDoc("plain.mobi", "TEXtREAd")))
        assertFalse(looksLikeMobi(write("text.mobi", "这不是 MOBI".toByteArray(Charsets.UTF_8))))
        // 短于 78 字节的头连记录数都读不到，必须直接否掉而不是越界读。
        assertFalse(looksLikeMobi(write("short.mobi", "BOOKMOBI".toByteArray(Charsets.UTF_8))))
    }

    @Test
    fun libraryIsRarMatchesOnlyTheFixedSignature() {
        assertTrue(libraryIsRar(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)))
        // 第 6 字节是版本号位：0x07 以外不是 RAR4，也不是 RAR5（RAR5 是 0x01 0x00 的独立头）。
        assertFalse(libraryIsRar(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x08, 0x00)))
        assertFalse(libraryIsRar(byteArrayOf(0x50, 0x4B, 0x03, 0x04)))
        assertFalse(libraryIsRar(ByteArray(0)))
    }

    @Test
    fun sniffBookFormatChecksNewExtensionsAgainstTheirContainer() {
        assertEquals(BookFormat.Cbz, sniffBookFormat(zip("comic.cbz", listOf("001.jpg", "002.jpg"))))
        assertEquals(BookFormat.Cbr, sniffBookFormat(write("comic.cbr", RAR_HEADER)))
        assertEquals(BookFormat.Docx, sniffBookFormat(zip("paper.docx", listOf("word/document.xml"))))
        assertEquals(BookFormat.Mobi, sniffBookFormat(palmDoc("book.mobi", "BOOKMOBI")))
        assertEquals(BookFormat.Azw3, sniffBookFormat(palmDoc("book.azw3", "BOOKMOBI")))

        // 扩展名与容器对不上时否掉：错后缀的残包不能进书架，否则打开必失败。
        // （.cbz 只认 zip 头，内部到底是漫画还是 DOCX 由阅读器开包时再判。）
        assertNull(sniffBookFormat(write("comic.cbr", ZIP_HEADER)))
        assertNull(sniffBookFormat(write("paper.docx", RAR_HEADER)))
        assertNull(sniffBookFormat(write("book.mobi", "纯文本".toByteArray(Charsets.UTF_8))))
    }

    @Test
    fun detectBookFormatFallsBackToContentWhenTheNameHasNoExtension() {
        // 真缺陷：无扩展名的 TXT 以前会被标成 Unsupported，导入后打不开。
        assertEquals(BookFormat.Text, detectBookFormat(write("未命名-1", "第一章\n正文。".toByteArray(Charsets.UTF_8))))
        assertEquals(
            BookFormat.Fb2,
            detectBookFormat(
                write("未命名-2", "<?xml version=\"1.0\"?><FictionBook><body/></FictionBook>".toByteArray(Charsets.UTF_8)),
            ),
        )
        assertEquals(
            BookFormat.Html,
            detectBookFormat(write("未命名-3", "<!doctype html><html><body>正文</body></html>".toByteArray(Charsets.UTF_8))),
        )
        assertEquals(BookFormat.Mobi, detectBookFormat(palmDoc("未命名-4", "BOOKMOBI")))
        assertEquals(BookFormat.Cbr, detectBookFormat(write("未命名-5", RAR_HEADER)))
        // zip 三种书共用容器，按内部结构分：word/document.xml → DOCX，图片包 → CBZ，EPUB 容器 → EPUB。
        assertEquals(BookFormat.Docx, detectBookFormat(zip("未命名-6", listOf("word/document.xml", "[Content_Types].xml"))))
        assertEquals(BookFormat.Cbz, detectBookFormat(zip("未命名-7", listOf("001.jpg", "002.png", "ComicInfo.xml"))))
        assertEquals(BookFormat.Epub, detectBookFormat(zip("未命名-8", listOf("META-INF/container.xml"))))
        assertEquals(BookFormat.Pdf, detectBookFormat(write("未命名-9", "%PDF-1.7".toByteArray(Charsets.UTF_8))))
    }

    @Test
    fun detectBookFormatKeepsMediaBinariesUnsupported() {
        // 图片 / 音频 / 7z 不是书：不能因为「认不出」就被猜成某种文本或 EPUB。
        assertEquals(BookFormat.Unsupported, detectBookFormat(write("photo", JPEG_HEADER)))
        assertEquals(BookFormat.Unsupported, detectBookFormat(write("cover.png", PNG_HEADER)))
        assertEquals(BookFormat.Unsupported, detectBookFormat(write("song", ID3_HEADER)))
        assertEquals(BookFormat.Unsupported, detectBookFormat(write("pack", SEVEN_ZIP_HEADER)))
        // 二进制（含 NUL）不是纯文本。
        assertEquals(BookFormat.Unsupported, detectBookFormat(write("blob", byteArrayOf(0x00, 0x01, 0x02))))
    }

    @Test
    fun detectBookFormatStillTrustsAReadableExtension() {
        // 扩展名优先：内容一时读不出来（0 字节）也按扩展名落格式，交给完整性校验去判损坏。
        assertEquals(BookFormat.Cbz, detectBookFormat(write("empty.cbz", ByteArray(0))))
        assertEquals(BookFormat.Azw3, detectBookFormat(write("empty.azw3", ByteArray(0))))
        assertEquals(BookFormat.Docx, detectBookFormat(write("PAPER.DOCX", ByteArray(0))))
    }

    @Test
    fun classifyImportedFileValidatesTheKindleRecordTable() {
        assertEquals(ImportedFileIntegrity.COMPLETE, classifyImportedFile(palmDoc("good.mobi", "BOOKMOBI")))
        // 记录偏移越过文件末尾 = 截断包：能像 ZIP 一样判 CORRUPT，而不是只比签名。
        assertEquals(ImportedFileIntegrity.CORRUPT, classifyImportedFile(palmDoc("cut.mobi", "BOOKMOBI", brokenOffsets = true)))
        // RAR 没有便宜的尾部校验，只承认签名可用，永不判 CORRUPT（否则会误删旧副本）。
        assertEquals(ImportedFileIntegrity.COMPLETE, classifyImportedFile(write("comic.cbr", RAR_HEADER)))
    }

    @Test
    fun retargetUnknownExtensionRenamesOnlyTheUnknownCopies() {
        // 复制时只能补 .bin：内容其实是纯文本，改名成 .txt 才能在冷启孤儿扫描里被认回来。
        val text = write("import-1-abcd.bin", "第一章\n正文。".toByteArray(Charsets.UTF_8))
        val renamed = retargetUnknownExtension(text, BookFormat.Unsupported)
        assertEquals("import-1-abcd.txt", renamed.name)
        assertTrue(renamed.isFile)
        assertFalse(text.exists())

        // 已经认出格式的副本不动（改名会破坏书架里已保存的 filePath）。
        val known = write("import-2-abcd.pdf", "%PDF-1.7".toByteArray(Charsets.UTF_8))
        assertEquals(known, retargetUnknownExtension(known, BookFormat.Pdf))

        // 内容也认不出就保留 .bin。
        val blob = write("import-3-abcd.bin", byteArrayOf(0x00, 0x01, 0x02))
        assertEquals(blob, retargetUnknownExtension(blob, BookFormat.Unsupported))
    }

    @Test
    fun isRecoverableLibraryFileAcceptsNewExtensions() {
        assertTrue(isRecoverableLibraryFile(zip("comic.cbz", listOf("001.jpg"))))
        assertTrue(isRecoverableLibraryFile(write("comic.cbr", RAR_HEADER)))
        assertTrue(isRecoverableLibraryFile(palmDoc("book.mobi", "BOOKMOBI")))
        assertTrue(isRecoverableLibraryFile(zip("paper.docx", listOf("word/document.xml"))))
        // 扩展名在表里但内容不符 → 不登记，避免把残包扫成书。
        assertFalse(isRecoverableLibraryFile(write("fake.cbr", ZIP_HEADER)))
    }

    private fun write(name: String, bytes: ByteArray): File = File(root, name).apply { writeBytes(bytes) }

    private fun zip(name: String, entries: List<String>): File {
        val file = File(root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { entry ->
                zip.putNextEntry(ZipEntry(entry))
                zip.write("x".toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }

    /**
     * 造一个结构合法的 PalmDB：78 字节头 + 每条 8 字节的记录表 + 数据。
     *
     * [brokenOffsets] 让记录偏移越过文件末尾，用来覆盖「截断包 → CORRUPT」这条分支。
     */
    private fun palmDoc(name: String, creator: String, brokenOffsets: Boolean = false): File {
        val records = 2
        val tableStart = PALM_HEADER_BYTES
        val dataStart = tableStart + records * 8
        val payload = ByteArray(16)
        val size = dataStart + payload.size
        val offsets = if (brokenOffsets) listOf(size + 8, size + 16) else listOf(dataStart, dataStart + 8)
        val bytes = ByteArray(size)
        creator.toByteArray(Charsets.US_ASCII).copyInto(bytes, 60)
        bytes[76] = 0
        bytes[77] = records.toByte()
        offsets.forEachIndexed { index, offset ->
            val base = tableStart + index * 8
            bytes[base] = (offset ushr 24).toByte()
            bytes[base + 1] = (offset ushr 16).toByte()
            bytes[base + 2] = (offset ushr 8).toByte()
            bytes[base + 3] = offset.toByte()
        }
        payload.copyInto(bytes, dataStart)
        return write(name, bytes)
    }

    private companion object {
        const val PALM_HEADER_BYTES = 78
        val RAR_HEADER = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00, 0x01)
        val ZIP_HEADER = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00)
        val JPEG_HEADER = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val PNG_HEADER = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val ID3_HEADER = byteArrayOf(0x49, 0x44, 0x33, 0x04, 0x00, 0x00)
        val SEVEN_ZIP_HEADER = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
    }
}

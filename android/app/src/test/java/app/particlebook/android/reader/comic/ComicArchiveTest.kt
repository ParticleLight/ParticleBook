package app.particlebook.android.reader.comic

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * CBZ 打开、索引与页读取。
 *
 * 用 ZipOutputStream 现场造包，覆盖四类真实世界问题：自然排序、垃圾条目、压缩炸弹（超大单页）、
 * 坏包/空包。全部断言在 [ComicArchive] 契约层，不碰 Android（BitmapFactory 在 UI 层）。
 */
internal class ComicArchiveTest {

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun pagesAreSortedNaturally() {
        val file = cbz(
            "natural.cbz",
            listOf(
                "page10.jpg" to bytes("10"),
                "page2.jpg" to bytes("2"),
                "page1.jpg" to bytes("1"),
            ),
        )

        ComicArchiveFactory.open(file).use { comic ->
            assertEquals(3, comic.archive.pageCount)
            assertEquals("page1.jpg", comic.archive.pageName(0))
            assertEquals("page2.jpg", comic.archive.pageName(1))
            assertEquals("page10.jpg", comic.archive.pageName(2))
        }
    }

    @Test
    fun junkEntriesAreIgnored() {
        val file = cbz(
            "junk.cbz",
            listOf(
                "ComicInfo.xml" to bytes("<ComicInfo><Title>T</Title></ComicInfo>"),
                "__MACOSX/._page1.jpg" to bytes("x"),
                ".hidden.jpg" to bytes("x"),
                "Thumbs.db" to bytes("x"),
                "notes.txt" to bytes("x"),
                "chapter/" to ByteArray(0),
                "chapter/page1.jpg" to bytes("p1"),
            ),
        )

        ComicArchiveFactory.open(file).use { comic ->
            assertEquals(1, comic.archive.pageCount)
            assertEquals("chapter/page1.jpg", comic.archive.pageName(0))
        }
    }

    @Test
    fun pageBytesAreReadOnDemand() {
        val payload = ByteArray(4096) { (it % 251).toByte() }
        val file = cbz("bytes.cbz", listOf("p1.jpg" to payload))

        ComicArchiveFactory.open(file).use { comic ->
            assertArrayEquals(payload, comic.archive.pageBytes(0))
        }
    }

    @Test
    fun outOfRangeIndexReturnsNull() {
        val file = cbz("range.cbz", listOf("p1.jpg" to bytes("1")))

        ComicArchiveFactory.open(file).use { comic ->
            assertNull(comic.archive.pageBytes(-1))
            assertNull(comic.archive.pageBytes(1))
            assertEquals("", comic.archive.pageName(99))
        }
    }

    @Test
    fun oversizedPageIsFilteredOut() {
        // 33 MB 的零字节页：DEFLATED 下压缩包很小，但声明尺寸超过单页上限，必须不进索引。
        val oversize = ByteArray(ComicArchive.MAX_PAGE_BYTES + 1024)
        val file = cbz(
            "bomb.cbz",
            listOf(
                "p1.jpg" to bytes("small"),
                "p2.jpg" to oversize,
            ),
            method = ZipEntry.DEFLATED,
        )

        ComicArchiveFactory.open(file).use { comic ->
            assertEquals(1, comic.archive.pageCount)
            assertEquals("p1.jpg", comic.archive.pageName(0))
        }
    }

    @Test
    fun emptyEntryIsFilteredOut() {
        val file = cbz(
            "empty-entry.cbz",
            listOf(
                "p0.jpg" to ByteArray(0),
                "p1.jpg" to bytes("1"),
            ),
        )

        ComicArchiveFactory.open(file).use { comic ->
            assertEquals(1, comic.archive.pageCount)
        }
    }

    @Test
    fun pageCountIsCapped() {
        val entries = (1..ComicEntries.MAX_PAGES + 3).map { index -> "p" + index + ".jpg" to bytes("x") }
        val file = cbz("many.cbz", entries)

        ComicArchiveFactory.open(file).use { comic ->
            assertEquals(ComicEntries.MAX_PAGES, comic.archive.pageCount)
            assertEquals("p1.jpg", comic.archive.pageName(0))
            assertEquals("p" + ComicEntries.MAX_PAGES + ".jpg", comic.archive.pageName(ComicEntries.MAX_PAGES - 1))
        }
    }

    @Test
    fun comicInfoTitleWinsOverFileName() {
        val file = cbz(
            "fallback-name.cbz",
            listOf(
                "ComicInfo.xml" to bytes("<ComicInfo><Title>作者指定标题</Title></ComicInfo>"),
                "p1.jpg" to bytes("1"),
            ),
        )

        ComicArchiveFactory.open(file).use { comic ->
            assertEquals("作者指定标题", comic.title)
        }
    }

    @Test
    fun titleIsNullWhenArchiveHasNoComicInfo() {
        // 文件名不是书名：导入副本名（import-<时间戳>-<随机>）会被书架书名顶掉，见 ComicBook.title 注释。
        val file = cbz("import-1796026810050-811f8713.cbz", listOf("p1.jpg" to bytes("1")))

        ComicArchiveFactory.open(file).use { comic ->
            assertNull(comic.title)
        }
    }

    @Test
    fun brokenComicInfoYieldsNullTitle() {
        val file = cbz(
            "broken-info.cbz",
            listOf(
                "ComicInfo.xml" to bytes("<ComicInfo><Title>unclosed"),
                "p1.jpg" to bytes("1"),
            ),
        )

        ComicArchiveFactory.open(file).use { comic ->
            // 元数据坏掉就当没有元数据：宁可用书架书名，也不要拿副本文件名充数。
            assertNull(comic.title)
        }
    }

    @Test
    fun rootComicInfoWinsOverNestedOne() {
        val file = cbz(
            "two-info.cbz",
            listOf(
                "chapter/ComicInfo.xml" to bytes("<ComicInfo><Title>Nested</Title></ComicInfo>"),
                "ComicInfo.xml" to bytes("<ComicInfo><Title>Root</Title></ComicInfo>"),
                "p1.jpg" to bytes("1"),
            ),
        )

        ComicArchiveFactory.open(file).use { comic ->
            assertEquals("Root", comic.title)
        }
    }

    @Test
    fun archiveWithoutImagesFails() {
        val file = cbz("no-pages.cbz", listOf("notes.txt" to bytes("hi")))

        val error = assertThrows(ComicParseException::class.java) { ComicArchiveFactory.open(file) }
        assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("没有可显示的图片页"))
    }

    @Test
    fun truncatedArchiveFails() {
        val good = cbz("truncated.cbz", listOf("p1.jpg" to ByteArray(2048)))
        val truncated = File(temporary.root, "truncated-broken.cbz")
        val bytes = good.readBytes()
        truncated.writeBytes(bytes.copyOf(bytes.size / 2))

        val error = assertThrows(ComicParseException::class.java) { ComicArchiveFactory.open(truncated) }
        assertTrue(error.message.orEmpty(), error.message.orEmpty().startsWith("COMIC_PARSE"))
    }

    @Test
    fun plainZipExtensionStillOpens() {
        // 用户手里常是 .zip 改名的 CBZ：扩展名不该成为拒绝理由。
        val file = cbz("plain.zip", listOf("p1.png" to bytes("png")))

        ComicArchiveFactory.open(file).use { comic ->
            assertEquals(1, comic.archive.pageCount)
        }
    }

    @Test
    fun closedArchiveReleasesPagesButKeepsMetadata() {
        val file = cbz("close.cbz", listOf("p1.jpg" to bytes("1")))
        val comic = ComicArchiveFactory.open(file)
        comic.close()
        // 关闭后再读页应安全失败（返回 null），而不是抛异常把界面带走。
        assertNull(comic.archive.pageBytes(0))
    }

    private fun bytes(text: String): ByteArray = text.toByteArray()

    private fun cbz(
        name: String,
        entries: List<Pair<String, ByteArray>>,
        method: Int = ZipEntry.DEFLATED,
    ): File {
        val file = File(temporary.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (entryName, payload) ->
                val entry = ZipEntry(entryName).apply { this.method = method }
                zip.putNextEntry(entry)
                if (!entryName.endsWith("/")) zip.write(payload)
                zip.closeEntry()
            }
        }
        return file
    }
}

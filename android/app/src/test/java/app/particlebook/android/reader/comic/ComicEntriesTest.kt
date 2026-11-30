package app.particlebook.android.reader.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 条目筛选与自然排序：漫画包的可读性 90% 取决于这两步。
 *
 * 排序用 substring/转 Int 的实现迟早会在 "第 1000000000 页" 或 "page02" 上翻车，
 * 这里把「数字段按长度比、前导 0 跳过、大小写不敏感、相同则交给稳定排序」逐条钉住。
 */
internal class ComicEntriesTest {

    @Test
    fun pageEntryAcceptsImageExtensionsOnly() {
        assertTrue(ComicEntries.isPageEntry("page1.jpg"))
        assertTrue(ComicEntries.isPageEntry("chapter/Page2.JPEG"))
        assertTrue(ComicEntries.isPageEntry("a/b/c/PAGE3.PNG"))
        assertTrue(ComicEntries.isPageEntry("p4.webp"))
        assertTrue(ComicEntries.isPageEntry("p5.gif"))
        assertTrue(ComicEntries.isPageEntry("p6.bmp"))

        assertFalse(ComicEntries.isPageEntry("notes.txt"))
        assertFalse(ComicEntries.isPageEntry("ComicInfo.xml"))
        assertFalse(ComicEntries.isPageEntry("page.jpg.txt"))
        assertFalse(ComicEntries.isPageEntry("page."))
        assertFalse(ComicEntries.isPageEntry("jpg"))
    }

    @Test
    fun directoryHiddenAndJunkEntriesAreRejected() {
        assertFalse("目录项没有扩展名", ComicEntries.isPageEntry("chapter/"))
        assertFalse("隐藏文件", ComicEntries.isPageEntry(".hidden.jpg"))
        assertFalse("隐藏目录里的图", ComicEntries.isPageEntry(".git/p1.jpg"))
        assertFalse("macOS 元数据目录", ComicEntries.isPageEntry("__MACOSX/._page1.jpg"))
        assertFalse("macOS 元数据目录大小写不敏感", ComicEntries.isPageEntry("__macosx/page1.jpg"))
        assertFalse("Windows 缩略图库", ComicEntries.isPageEntry("Thumbs.db"))
        assertFalse("Windows 缩略图库大小写不敏感", ComicEntries.isPageEntry("thumbs.db"))
    }

    @Test
    fun windowsStylePathsAreTreatedAsNestedPaths() {
        // RAR 允许反斜杠路径，按 '/' 切段后 __MACOSX 仍然要被拦掉。
        assertFalse(ComicEntries.isPageEntry("__MACOSX\\page1.jpg"))
        assertTrue(ComicEntries.isPageEntry("chapter\\page1.jpg"))
    }

    @Test
    fun naturalOrderComparesNumberSegmentsByValue() {
        assertTrue(ComicEntries.compareNatural("page2.jpg", "page10.jpg") < 0)
        assertTrue(ComicEntries.compareNatural("page10.jpg", "page2.jpg") > 0)
        assertEquals(0, ComicEntries.compareNatural("page2.jpg", "page02.jpg"))
        assertTrue("前导 0 不影响数值比较", ComicEntries.compareNatural("page02.jpg", "page10.jpg") < 0)
    }

    @Test
    fun naturalOrderIsCaseInsensitive() {
        assertEquals(0, ComicEntries.compareNatural("Page1.JPG", "page1.jpg"))
        assertTrue(ComicEntries.compareNatural("Chapter2/page1.jpg", "chapter10/page1.jpg") < 0)
    }

    @Test
    fun naturalOrderHandlesHugeNumericSegmentsWithoutOverflow() {
        // 转 Int 会在这里溢出成负数；按长度先比可以避免。
        assertTrue(ComicEntries.compareNatural("page0000000001.jpg", "page9999999999.jpg") < 0)
    }

    @Test
    fun stableSortKeepsOriginalOrderForEqualNames() {
        // 同号重名（chapter1/page2 与 chapter1/page02）比较结果为 0，稳定排序必须保持原始顺序。
        val names = listOf("c1/page02.jpg", "c1/page2.jpg", "c1/page10.jpg")
        val sorted = names.sortedWith(ComicEntries.NATURAL_ORDER)
        assertEquals(listOf("c1/page02.jpg", "c1/page2.jpg", "c1/page10.jpg"), sorted)
    }
}

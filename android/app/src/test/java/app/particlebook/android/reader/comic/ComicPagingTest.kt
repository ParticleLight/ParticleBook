package app.particlebook.android.reader.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 分页纯逻辑：恢复页、页码文案、进度比例。
 *
 * 页码 0 基 / 1 基的错位是最难在真机上发现的 bug（要翻到最后一页才看得出来），
 * 也是这里覆盖最密的一类断言；进度口径与 ProgressSnapshot 必须逐位一致，否则书架 Hero 与阅读器对不上。
 */
internal class ComicPagingTest {

    @Test
    fun restorePageFallsBackToFirstPage() {
        assertEquals(0, ComicPaging.restorePage(null, 120))
        assertEquals(0, ComicPaging.restorePage(0, 120))
        assertEquals(7, ComicPaging.restorePage(7, 120))
    }

    @Test
    fun restorePageClampsOutOfRangeValues() {
        // 重新打包后页数变少、或旧版本记录的页码越界，都不能让 Pager 崩在 initialPage 上。
        assertEquals(119, ComicPaging.restorePage(999, 120))
        assertEquals(0, ComicPaging.restorePage(-3, 120))
        assertEquals(0, ComicPaging.restorePage(5, 0))
    }

    @Test
    fun labelIsOneBased() {
        assertEquals("1 / 120", ComicPaging.label(0, 120))
        assertEquals("3 / 120", ComicPaging.label(2, 120))
        assertEquals("120 / 120", ComicPaging.label(119, 120))
    }

    @Test
    fun labelClampsAndHandlesEmptyBook() {
        assertEquals("3 / 3", ComicPaging.label(500, 3))
        assertEquals("1 / 3", ComicPaging.label(-1, 3))
        assertEquals("0 / 0", ComicPaging.label(0, 0))
    }

    @Test
    fun fractionMatchesProgressSnapshotSemantics() {
        assertEquals(0.01f, ComicPaging.fraction(0, 100), 1e-6f)
        assertEquals(0.5f, ComicPaging.fraction(49, 100), 1e-6f)
        assertEquals(1f, ComicPaging.fraction(99, 100), 1e-6f)
        assertEquals(1f, ComicPaging.fraction(0, 1), 1e-6f)
        assertEquals(1f, ComicPaging.fraction(0, 0), 1e-6f)
    }

}

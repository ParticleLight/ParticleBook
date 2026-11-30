package app.particlebook.android.ui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * task-4：漫画进度换算（纯 JVM，不起 Robolectric）。
 *
 * [comicProgressPercent] 是 [ReadingProgress.saveComicProgress] 唯一会算错的部分：
 * 页码 → 百分比要在「首尾都可达」和「单页不除零」之间取平衡，边界全部钉在这里。
 */
class ComicProgressTest {

    private fun assertPercent(expected: Float, index: Int, pages: Int) {
        assertEquals("index=" + index + ", pages=" + pages, expected, comicProgressPercent(index, pages), 0.0001f)
    }

    @Test
    fun firstAndLastPageHitTheEndsExactly() {
        // 10 页：0 → 0%，9 → 100%。中间不留 1/10 的缝，否则书架永远显示不到读完。
        assertPercent(0f, 0, 10)
        assertPercent(1f, 9, 10)
        assertPercent(0.5f, 5, 11)
    }

    @Test
    fun intermediatePagesAreLinear() {
        assertPercent(1f / 3f, 1, 4)
        assertPercent(2f / 3f, 2, 4)
        // 单调不减：翻页不能出现百分比倒退（Hero 进度条会来回跳）。
        var previous = -1f
        for (page in 0 until 40) {
            val current = comicProgressPercent(page, 40)
            assertTrue("page " + page + " 倒退：" + previous + " → " + current, current >= previous)
            previous = current
        }
    }

    @Test
    fun singlePageComicStaysAtZeroInsteadOfDividingByZero() {
        // pages - 1 == 0 时 index / 0 是 NaN，进度条会画不出来。
        assertPercent(0f, 0, 1)
        assertPercent(0f, 5, 1)
        assertPercent(0f, 0, 0)
        assertPercent(0f, 3, -1)
    }

    @Test
    fun outOfRangePagesAreClamped() {
        // 阅读器可能在最后一页卸载时多报一页，或恢复时读到脏页码：夹住而不是溢出到 >100%。
        assertPercent(1f, 99, 10)
        assertPercent(0f, -7, 10)
    }
}

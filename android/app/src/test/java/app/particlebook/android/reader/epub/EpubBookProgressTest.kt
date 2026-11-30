package app.particlebook.android.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubBookProgressTest {

    @Test
    fun pageEndFractionReachesOneOnlyAtExactEndpoint() {
        assertEquals(0.25, EpubBookProgress.readFraction(0, 2, 0, 2)!!, 0.0)
        assertEquals(0.5, EpubBookProgress.readFraction(0, 2, 1, 2)!!, 0.0)
        assertEquals(0.75, EpubBookProgress.readFraction(1, 2, 0, 2)!!, 0.0)
        assertEquals(1.0, EpubBookProgress.readFraction(1, 2, 1, 2)!!, 0.0)

        assertEquals(1.0, EpubBookProgress.readFraction(0, 1, 0, 1)!!, 0.0)
        assertEquals(0.01, EpubBookProgress.readFraction(0, 1, 0, 100)!!, 1e-12)
        assertEquals(0.99, EpubBookProgress.readFraction(0, 1, 98, 100)!!, 1e-12)
        assertTrue(EpubBookProgress.readFraction(0, 1, 98, 100)!! < 1.0)
        assertEquals(1.0, EpubBookProgress.readFraction(0, 1, 99, 100)!!, 0.0)
    }

    @Test
    fun hundredSinglePageChaptersReach99PercentAtChapter99() {
        // D2.4 夹具形状：100 个主线章、每章 1 页。第 99 章末页恰好 0.99，仍在读；
        // 第 100 章末页才是 1.0。不能只有「单章 100 页」的几何。
        val penultimate = EpubBookProgress.readFraction(98, 100, 0, 1)!!
        assertEquals(0.99, penultimate, 1e-12)
        assertEquals(99, EpubBookProgress.wholePercent(penultimate))
        assertTrue(penultimate < 1.0)
        assertEquals(1.0, EpubBookProgress.readFraction(99, 100, 0, 1)!!, 0.0)
    }

    @Test
    fun invalidChapterOrPageReturnsNull() {
        assertNull(EpubBookProgress.readFraction(0, 0, 0, 1))
        assertNull(EpubBookProgress.readFraction(0, 1, 0, -1))
        assertNull(EpubBookProgress.readFraction(-1, 1, 0, 1))
        assertNull(EpubBookProgress.readFraction(1, 1, 0, 1))
        assertNull(EpubBookProgress.readFraction(0, 1, -1, 1))
        assertNull(EpubBookProgress.readFraction(0, 1, 1, 1))
    }

    @Test
    fun emptyChapterCountsAsChapterStartUnlessItEndsTheBook() {
        // 空章没有页可读：末章直接算整本读完，其它章取该章起点，中间的空章绝不能冒充 100%。
        assertEquals(1.0, EpubBookProgress.readFraction(0, 1, 0, 0)!!, 0.0)
        assertEquals(1.0, EpubBookProgress.readFraction(2, 3, 0, 0)!!, 0.0)
        assertEquals(0.0, EpubBookProgress.readFraction(0, 3, 0, 0)!!, 0.0)
        assertEquals(1.0 / 3.0, EpubBookProgress.readFraction(1, 3, 0, 0)!!, 1e-12)
        assertTrue(EpubBookProgress.readFraction(1, 3, 0, 0)!! < 1.0)
        // 空章没有页号，pageIndex 被忽略（调用方可能带着旧页号进来）。
        assertEquals(1.0 / 3.0, EpubBookProgress.readFraction(1, 3, 7, 0)!!, 1e-12)
        assertEquals(1.0, EpubBookProgress.readFraction(2, 3, 7, 0)!!, 0.0)
    }

    @Test
    fun largeInputsDoNotRoundNonEndpointToCompleted() {
        val chapterCount = Int.MAX_VALUE
        val lastButOneChapter = EpubBookProgress.readFraction(chapterCount - 2, chapterCount, 0, 1)!!
        assertTrue(lastButOneChapter < 1.0)
        assertEquals(1.0, EpubBookProgress.readFraction(chapterCount - 1, chapterCount, 0, 1)!!, 0.0)
    }

    @Test
    fun wholePercentOnlyExactOneIsHundred() {
        assertNull(EpubBookProgress.wholePercent(null))
        assertNull(EpubBookProgress.wholePercent(Double.NaN))
        assertNull(EpubBookProgress.wholePercent(Double.POSITIVE_INFINITY))
        assertNull(EpubBookProgress.wholePercent(-0.001))
        assertNull(EpubBookProgress.wholePercent(1.001))

        assertEquals(0, EpubBookProgress.wholePercent(0.0))
        assertEquals(50, EpubBookProgress.wholePercent(0.5))
        assertEquals(1, EpubBookProgress.wholePercent(0.019))
        assertEquals(99, EpubBookProgress.wholePercent(0.999))
        assertEquals(99, EpubBookProgress.wholePercent(Math.nextDown(1.0)))
        assertEquals(100, EpubBookProgress.wholePercent(1.0))
    }

    @Test
    fun wholePercentCompensatesBinaryMultiplicationAtIntegerBoundaries() {
        // 0.29 * 100.0 = 28.999999999999996；显示层不能因此少 1。
        assertEquals(29, EpubBookProgress.wholePercent(0.29))
        assertEquals(57, EpubBookProgress.wholePercent(0.57))
        assertEquals(58, EpubBookProgress.wholePercent(0.58))
        assertEquals(29, EpubBookProgress.wholePercent(29.0 / 100.0))
        // 真正的 28.x 仍向下取整，epsilon 不能把 28.499… 抬成 29。
        assertEquals(28, EpubBookProgress.wholePercent(0.284999999))
        assertEquals(99, EpubBookProgress.wholePercent(0.994999999))
    }

    @Test
    fun legacyFloatAppearanceDoesNotRoundNonEndpointToOne() {
        assertEquals(0f, EpubBookProgress.legacyPercent(null), 0f)
        assertEquals(1f, EpubBookProgress.legacyPercent(1.0), 0f)
        assertTrue(EpubBookProgress.legacyPercent(Math.nextDown(1.0)) < 1f)
    }
}

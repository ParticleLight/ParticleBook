package app.particlebook.android.reader.pdf.perf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 预取策略的纯函数边界。审计口径见 docs/ui-verify-20261129-gap/P1-PERF-04-05-06.md：
 * 窗口必须只有「当前页 + 1」，预算必须是堆上限的 1/16（旧实现是 1/8）。
 */
class PdfPagePrefetchPolicyTest {
    private val mb = 1024L * 1024L
    private val budget = 32 * 1024 * 1024

    private fun targets(currentPage: Int, pageCount: Int) =
        PdfPagePrefetchPolicy.prefetchTargets(currentPage, pageCount, budget)

    @Test fun firstScreenOnlyPrefetchesThePageRightAfterTheFirstOne() {
        assertEquals(listOf(1), targets(0, 10))
    }

    @Test fun turningForwardMovesTheWindowByExactlyOnePage() {
        assertEquals(listOf(4), targets(3, 10))
        assertEquals(listOf(10), targets(9, 11))
    }

    @Test fun lastPageHasNothingToPrefetch() {
        assertEquals(emptyList<Int>(), targets(9, 10))
    }

    @Test fun singlePageDocumentNeverPrefetches() {
        assertEquals(emptyList<Int>(), targets(0, 1))
    }

    @Test fun emptyDocumentNeverPrefetches() {
        assertEquals(emptyList<Int>(), targets(0, 0))
        assertEquals(emptyList<Int>(), targets(0, -3))
    }

    @Test fun outOfRangeCurrentPageNeverPrefetches() {
        assertEquals(emptyList<Int>(), targets(-1, 10))
        assertEquals(emptyList<Int>(), targets(10, 10))
        assertEquals(emptyList<Int>(), targets(Int.MAX_VALUE, 10))
    }

    @Test fun twoPageDocumentPrefetchesTheSecondPageOnce() {
        assertEquals(listOf(1), targets(0, 2))
    }

    @Test fun zeroBudgetNeverPrefetchesEvenWhenTheWindowWouldBeOpen() {
        // 堆上限未知时预算为 0：位图插进缓存立刻被淘汰，预取只是白渲染一页。
        assertEquals(emptyList<Int>(), PdfPagePrefetchPolicy.prefetchTargets(0, 10, 0))
        assertEquals(emptyList<Int>(), PdfPagePrefetchPolicy.prefetchTargets(5, 10, -1))
        assertEquals(emptyList<Int>(), PdfPagePrefetchPolicy.prefetchTargets(0, 10, -512))
        // 预算只要不是 0，窗口就照常打开。
        assertEquals(listOf(6), PdfPagePrefetchPolicy.prefetchTargets(5, 10, 1))
    }

    @Test fun windowHoldsAtMostOnePageAndNeverTheCurrentOne() {
        for (pageCount in 1..12) {
            for (current in -2..pageCount + 1) {
                for (bytes in listOf(0, 1, budget)) {
                    val window = PdfPagePrefetchPolicy.prefetchTargets(current, pageCount, bytes)
                    assertTrue("window too wide: $current/$pageCount@$bytes -> $window", window.size <= 1)
                    assertTrue("window leaks current page", current !in window)
                    assertTrue("window out of range", window.all { it in 0 until pageCount })
                    assertTrue("window must look forward only", window.all { it > current })
                    if (bytes == 0) assertTrue("zero budget must stay empty", window.isEmpty())
                }
            }
        }
    }

    // ---- 预算 ----

    @Test fun budgetIsOneSixteenthOfTheHeap() {
        assertEquals(4 * mb, PdfPagePrefetchPolicy.cacheLimitBytes(64 * mb).toLong())
        assertEquals(16 * mb, PdfPagePrefetchPolicy.cacheLimitBytes(256 * mb).toLong())
        assertEquals(32 * mb, PdfPagePrefetchPolicy.cacheLimitBytes(512 * mb).toLong())
    }

    @Test fun budgetIsStrictlyTighterThanTheOldEighthOnRealisticHeaps() {
        for (heapMb in listOf(96L, 128L, 192L, 256L, 384L, 512L)) {
            val heap = heapMb * mb
            val tightened = PdfPagePrefetchPolicy.cacheLimitBytes(heap).toLong()
            val legacy = minOf(48 * mb, heap / 8)
            assertEquals("heap ${heapMb}MB must land at 1/16", heap / 16, tightened)
            assertTrue("heap ${heapMb}MB not tightened: $tightened vs $legacy", tightened < legacy)
        }
    }

    @Test fun budgetStopsAtTheFortyEightMegabyteCap() {
        // 768MB 的 1/16 正好等于 48MB 上限，再大的堆也只给 48MB。
        assertEquals(48 * mb, PdfPagePrefetchPolicy.cacheLimitBytes(768 * mb).toLong())
        assertEquals(48 * mb, PdfPagePrefetchPolicy.cacheLimitBytes(1024 * mb).toLong())
        assertEquals(48 * mb, PdfPagePrefetchPolicy.cacheLimitBytes(64 * 1024 * mb).toLong())
        assertEquals(48 * mb, PdfPagePrefetchPolicy.cacheLimitBytes(Long.MAX_VALUE).toLong())
    }

    @Test fun budgetJustBelowTheCapKeepsTheWholeSixteenth() {
        assertEquals((767 * mb) / 16, PdfPagePrefetchPolicy.cacheLimitBytes(767 * mb).toLong())
    }

    @Test fun budgetFloorDividesDownwards() {
        assertEquals((255 * mb) / 16, PdfPagePrefetchPolicy.cacheLimitBytes(255 * mb).toLong())
        assertEquals((255 * mb + 1) / 16, PdfPagePrefetchPolicy.cacheLimitBytes(255 * mb + 1).toLong())
    }

    @Test fun unknownOrEmptyHeapYieldsNoResidentBudget() {
        assertEquals(0, PdfPagePrefetchPolicy.cacheLimitBytes(0))
        assertEquals(0, PdfPagePrefetchPolicy.cacheLimitBytes(-1))
        assertEquals(0, PdfPagePrefetchPolicy.cacheLimitBytes(Long.MIN_VALUE))
    }

    @Test fun budgetAlwaysFitsInAnInt() {
        assertTrue(PdfPagePrefetchPolicy.cacheLimitBytes(Long.MAX_VALUE) > 0)
        assertTrue(PdfPagePrefetchPolicy.cacheLimitBytes(Long.MAX_VALUE) <= 48 * 1024 * 1024)
    }
}

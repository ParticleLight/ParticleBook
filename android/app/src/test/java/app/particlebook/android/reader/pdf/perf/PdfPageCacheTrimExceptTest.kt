package app.particlebook.android.reader.pdf.perf

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 预取页的回收口径：退到后台 / 离开阅读屏时只留当前页，其余位图立刻归还；
 * 正在绘制（有租约）的页照旧不动。
 */
class PdfPageCacheTrimExceptTest {
    private class Resource { var recycles = 0 }

    private fun cache(limit: Int = 1 shl 20) =
        PdfPageCache<Resource>(limit, { 8 }, { resource -> resource.recycles++ })

    private suspend fun fill(cache: PdfPageCache<Resource>, vararg pages: Int) {
        for (page in pages) {
            cache.read(page) { queued ->
                queued(page.toLong())
                PdfPageCache.Page(Resource(), page.toLong())
            }
        }
    }

    @Test fun trimsEveryPrefetchedPageButKeepsTheVisibleOne() = runBlocking {
        val cache = cache()
        fill(cache, 0, 1, 2)
        assertEquals(3 to 24L, cache.snapshot())

        cache.trimExcept(1)

        assertEquals(1 to 8L, cache.snapshot())
        // 当前页仍是 HIT：回到前台不用重绘，也就不会又渲染一页约 11.7MB 的位图。
        val kept = cache.read(1) { error("the visible page must survive trimExcept") }
        assertEquals(PdfCacheResult.HIT, kept.cache)
    }

    @Test fun prefetchedPagesAreRecycledExactlyOnce() = runBlocking {
        val cache = cache()
        val resources = List(3) { Resource() }
        for ((page, resource) in resources.withIndex()) {
            cache.read(page) { queued ->
                queued(page.toLong())
                PdfPageCache.Page(resource, page.toLong())
            }
        }

        cache.trimExcept(2)

        assertEquals(1, resources[0].recycles)
        assertEquals(1, resources[1].recycles)
        assertEquals(0, resources[2].recycles)

        // 当前页换了：上一页这时才不再是保留页。
        cache.trimExcept(0)
        assertEquals(1, resources[2].recycles)

        // 已经不在缓存里的页不会被回收第二次。
        cache.trimExcept(0)
        assertEquals(1, resources[2].recycles)
        assertEquals(1, resources[0].recycles)
    }

    @Test fun leasedPagesSurviveEvenWhenTheyAreNotTheKeptOne() = runBlocking {
        val cache = cache()
        fill(cache, 0, 1, 2)
        cache.acquire(2)

        cache.trimExcept(0)
        assertEquals(2 to 16L, cache.snapshot())

        cache.release(2)
        // 租约释放后下一轮 trim 才轮到它。
        cache.trimExcept(0)
        assertEquals(1 to 8L, cache.snapshot())
    }

    @Test fun keepingAPageThatIsNotCachedStillDropsEveryResidentPage() = runBlocking {
        val cache = cache()
        fill(cache, 0, 1)

        cache.trimExcept(7)

        assertEquals(0 to 0L, cache.snapshot())
    }

    @Test fun trimmingAnEmptyCacheIsANoOp() {
        val cache = cache()
        cache.trimExcept(0)
        assertEquals(0 to 0L, cache.snapshot())
    }

    @Test fun keptPageStillCountsAgainstTheByteBudget() = runBlocking {
        // 预算只够一页：预取页一进来就把保留页挤掉，总字节不会被 trimExcept 撑破。
        val cache = cache(limit = 8)
        fill(cache, 0)
        cache.trimExcept(0)
        fill(cache, 1)
        assertEquals(1 to 8L, cache.snapshot())
    }
}

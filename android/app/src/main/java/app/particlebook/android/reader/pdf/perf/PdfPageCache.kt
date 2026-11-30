package app.particlebook.android.reader.pdf.perf

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 页预取策略：缓存字节预算与预取窗口都收在这里，纯计算、不碰 Android，可直接 JVM 测。
 *
 * 审计口径（`docs/ui-verify-20261129-gap/P1-PERF-04-05-06.md`）：一页 1440 宽的 A4 位图约 11.7MB，
 * 旧实现空闲时预取 `currentPage ± 1` 两页 ≈ 23MiB 常驻，正好对上 06b 五轮的 PSS 增量
 * （+23.772 / +23.031 / +23.049 / +23.565 / +22.996 MiB）。所以窗口收成「只有后一页」，
 * 预算从 `maxMemory / 8` 收到 `maxMemory / 16`：前者砍掉一半常驻位图，后者把最坏情况再压一档。
 *
 * 两条都是上限而不是目标值：缓存照旧按 LRU 淘汰，策略只保证不会超出。
 */
internal object PdfPagePrefetchPolicy {
    /** 单页按 1440 宽 A4 估 ~11.7MB，48MB 约 4 页：当前页 + 预取页 + 一次翻页过渡足够。 */
    const val CACHE_BYTE_CAP = 48L * 1024L * 1024L

    /** 缓存上限 = 堆上限 / 16；审计前是 /8，512MB 堆上会留到 48MB 上限。 */
    const val BUDGET_DIVISOR = 16L

    /** 位图缓存字节上限；堆上限未知（≤0）时给 0，缓存只做直读、不留常驻。 */
    fun cacheLimitBytes(maxMemoryBytes: Long): Int {
        if (maxMemoryBytes <= 0L) return 0
        return minOf(CACHE_BYTE_CAP, maxMemoryBytes / BUDGET_DIVISOR).toInt()
    }

    /**
     * 空闲预取窗口：只有 `currentPage + 1`。
     *
     * 上一页靠翻页前留下的位图自然命中，不值得为它常驻 11.7MB；末页 / 单页 / 越界一律空表。
     * [budgetBytes] 为 0（堆上限未知）时同样空表：位图插进缓存就会被淘汰，预取只是白渲染一页。
     */
    fun prefetchTargets(currentPage: Int, pageCount: Int, budgetBytes: Int): List<Int> {
        if (budgetBytes <= 0) return emptyList()
        if (pageCount <= 1 || currentPage !in 0 until pageCount) return emptyList()
        val next = currentPage + 1
        return if (next < pageCount) listOf(next) else emptyList()
    }
}

/** Byte LRU with a per-page render gate. An existing lease pins the page even while it loads. */
internal class PdfPageCache<T : Any>(
    private val byteLimit: Int,
    private val sizeOf: (T) -> Long,
    private val recycle: (T) -> Unit,
    private val stat: (Int, Long) -> Unit = { _, _ -> },
    private val evicted: (Int) -> Unit = {},
) {
    data class Page<T>(val bitmap: T, val producer: Long)
    data class Read<T>(val page: Page<T>, val cache: PdfCacheResult)
    private class Slot {
        val mutex = Mutex()
        var users = 0
        var producer: Long? = null
    }

    private val lock = Any()
    private val pages = LinkedHashMap<Int, Page<T>>(8, 0.75f, true)
    private val leases = mutableMapOf<Int, Int>()
    private val slots = mutableMapOf<Int, Slot>()
    private var bytes = 0L
    private var renders = 0
    private var closed = false
    private val drained = CompletableDeferred<Unit>()

    fun acquire(page: Int): Boolean = synchronized(lock) {
        if (closed) return false
        leases[page] = (leases[page] ?: 0) + 1
        true
    }

    fun release(page: Int) = synchronized(lock) {
        val count = leases[page] ?: return@synchronized
        if (count == 1) leases.remove(page) else leases[page] = count - 1
        evictLocked(force = closed)
        checkDrainedLocked()
    }

    suspend fun read(page: Int, render: suspend (onQueued: (Long) -> Unit) -> Page<T>): Read<T> {
        val slot: Slot
        val joinedProducer: Long?
        synchronized(lock) {
            requireOpenLocked()
            pages[page]?.let { return Read(it, PdfCacheResult.HIT) }
            slot = slots.getOrPut(page) { Slot() }
            slot.users++
            joinedProducer = slot.producer
        }
        try {
            return slot.mutex.withLock {
                synchronized(lock) {
                    requireOpenLocked()
                    pages[page]?.let {
                        val disposition = if (joinedProducer == it.producer) PdfCacheResult.JOIN else PdfCacheResult.HIT
                        return@withLock Read(it, disposition)
                    }
                }
                // Source handoff completed. Until insertion succeeds this caller owns the bitmap.
                val result = render { synchronized(lock) { slot.producer = it } }
                var published = false
                try {
                    currentCoroutineContext().ensureActive()
                    synchronized(lock) {
                        requireOpenLocked()
                        val size = sizeOf(result.bitmap)
                        pages[page] = result
                        bytes += size
                        published = true
                        renders++
                        evictLocked()
                        if (renders % 10 == 0) stat(pages.size, bytes)
                        Read(result, PdfCacheResult.MISS)
                    }
                } finally {
                    synchronized(lock) { slot.producer = null }
                    if (!published) recycle(result.bitmap)
                }
            }
        } finally {
            synchronized(lock) {
                if (--slot.users == 0) slots.remove(page)
                checkDrainedLocked()
            }
        }
    }

    fun trim() = synchronized(lock) {
        evictLocked(force = true)
        stat(pages.size, bytes)
    }

    /**
     * 只留 [page]：退到后台 / 离开阅读屏时把预取页立刻归还，当前页留着，回来不重绘。
     * 租约内的页照旧不动——正在绘制的那一页不能回收。
     */
    fun trimExcept(page: Int) = synchronized(lock) {
        evictLocked(force = true, except = page)
        stat(pages.size, bytes)
    }

    fun beginClose() = synchronized(lock) {
        if (!closed) {
            closed = true
            evictLocked(force = true)
            checkDrainedLocked()
        }
        drained
    }

    fun snapshot(): Pair<Int, Long> = synchronized(lock) { pages.size to bytes }

    private fun requireOpenLocked() {
        if (closed) throw PdfSessionClosed()
    }

    private fun checkDrainedLocked() {
        if (closed && leases.isEmpty() && slots.isEmpty() && drained.complete(Unit)) stat(pages.size, bytes)
    }

    private fun evictLocked(force: Boolean = false, except: Int? = null) {
        var removed = false
        val iterator = pages.entries.iterator()
        while (iterator.hasNext() && (force || bytes > byteLimit)) {
            val (page, resource) = iterator.next()
            if (page == except) continue
            if (leases.containsKey(page)) continue
            iterator.remove()
            bytes -= sizeOf(resource.bitmap)
            recycle(resource.bitmap)
            evicted(page)
            removed = true
        }
        if (removed) stat(pages.size, bytes)
    }
}

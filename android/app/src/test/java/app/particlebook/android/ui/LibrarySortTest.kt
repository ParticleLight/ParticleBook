package app.particlebook.android.ui

import app.particlebook.android.ui.data.Book
import app.particlebook.android.ui.data.BookFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 书架排序与「最近添加」可见性。
 *
 * 直接打生产实现（同 module 的 test 源集可见 internal），不复制排序契约：
 * - RecentRead 按 readTimes 降序，未读（0 / 缺省）沉底，同时间 id 降序；
 * - AddedAt 按 Book.addedAt 的真实时间降序，ISO / epoch 都接受，非法值回落 id；
 * - 搜索 / 格式 / 阅读状态过滤仍先于排序执行，语义不变；
 * - showRecentSection 只在有候选且非搜索/筛选态时为 true。
 */
class LibrarySortTest {

    private fun book(
        id: Long,
        title: String = "book-$id",
        format: BookFormat = BookFormat.Epub,
        addedAt: String? = "2026-11-20T00:00:00Z",
    ) = Book(
        id = id,
        title = title,
        author = "作者$id",
        format = format,
        filePath = "/tmp/book-$id.${format.raw}",
        fileSize = 1024L * id,
        addedAt = addedAt,
    )

    private fun ids(books: List<Book>) = books.map { it.id }

    // ------------------------------------------------------------ RecentRead

    @Test
    fun recentReadPutsRecentlyReadOldBookFirst() {
        // 1 号是旧书，但最后一次阅读时间最新：不能因为 id 小而沉底。
        val books = listOf(book(1), book(2), book(3))
        val visible = filterBooks(
            books = books,
            query = "",
            sort = LibrarySort.RecentRead,
            filter = FormatFilter.All,
            readTimes = mapOf(1L to 900L, 2L to 200L, 3L to 500L),
        )

        assertEquals(listOf(1L, 3L, 2L), ids(visible))
    }

    @Test
    fun recentReadPutsUnreadBooksLast() {
        // 2 号没有进度时间（map 缺省）；已读的 3 / 1 必须排在它前面。
        val books = listOf(book(1), book(2), book(3))
        val visible = filterBooks(
            books = books,
            query = "",
            sort = LibrarySort.RecentRead,
            filter = FormatFilter.All,
            readTimes = mapOf(1L to 100L, 3L to 200L),
        )

        assertEquals(listOf(3L, 1L, 2L), ids(visible))
    }

    @Test
    fun recentReadTieBreaksByIdDescending() {
        val books = listOf(book(1), book(2), book(3))
        val visible = filterBooks(
            books = books,
            query = "",
            sort = LibrarySort.RecentRead,
            filter = FormatFilter.All,
            readTimes = mapOf(1L to 500L, 2L to 500L, 3L to 500L),
        )

        assertEquals(listOf(3L, 2L, 1L), ids(visible))
    }

    @Test
    fun recentReadWithoutReadTimesFallsBackToIdDescending() {
        // 旧调用方不传 readTimes 时保持原有稳定顺序，不因新参数改变默认行为。
        val books = listOf(book(1), book(2), book(3))

        val visible = filterBooks(books, "", LibrarySort.RecentRead, FormatFilter.All)

        assertEquals(listOf(3L, 2L, 1L), ids(visible))
    }

    // ------------------------------------------------------------ AddedAt

    @Test
    fun addedAtSortsByTimestampNotById() {
        // id 顺序 3,2,1；addedAt 顺序 1(22日), 3(21日), 2(20日)，故意相反。
        val books = listOf(
            book(1, addedAt = "2026-11-22T00:00:00Z"),
            book(2, addedAt = "2026-11-20T00:00:00Z"),
            book(3, addedAt = "2026-11-21T00:00:00Z"),
        )
        val visible = filterBooks(books, "", LibrarySort.AddedAt, FormatFilter.All)

        assertEquals(listOf(1L, 3L, 2L), ids(visible))
    }

    @Test
    fun addedAtAcceptsEpochStrings() {
        // 历史索引 / 迁移数据可能把 addedAt 存成 epoch 毫秒字符串。
        val books = listOf(
            book(1, addedAt = "1700000000000"),
            book(2, addedAt = "1700000002000"),
            book(3, addedAt = "1700000001000"),
        )
        val visible = filterBooks(books, "", LibrarySort.AddedAt, FormatFilter.All)

        assertEquals(listOf(2L, 3L, 1L), ids(visible))
    }

    @Test
    fun addedAtInvalidOrMissingFallsBackToId() {
        // 空 / 非法 addedAt 统一按 0 处理，再由 id 降序兜底；合法时间优先。
        val books = listOf(
            book(1, addedAt = "not-a-timestamp"),
            book(2, addedAt = null),
            book(3, addedAt = "2026-11-20T00:00:00Z"),
        )
        val visible = filterBooks(books, "", LibrarySort.AddedAt, FormatFilter.All)

        assertEquals(listOf(3L, 2L, 1L), ids(visible))
    }

    // ------------------------------------------------------------ 过滤语义

    @Test
    fun recentReadKeepsQueryFormatAndStatusFilters() {
        // readTimes 只负责排序，不能把被格式 / 状态 / 关键词筛掉的书带回来。
        val books = listOf(
            book(1, title = "book one", format = BookFormat.Epub),
            book(2, title = "book two", format = BookFormat.Pdf),
            book(3, title = "book three", format = BookFormat.Epub),
        )
        val visible = filterBooks(
            books = books,
            query = "book",
            sort = LibrarySort.RecentRead,
            filter = FormatFilter.Pdf,
            readStatuses = mapOf(
                1L to ReadingStatus.Reading,
                2L to ReadingStatus.Unread,
                3L to ReadingStatus.Reading,
            ),
            statusFilter = ReadStatusFilter.Unread,
            readTimes = mapOf(1L to 900L, 2L to 100L, 3L to 500L),
        )

        assertEquals(listOf(2L), ids(visible))
    }

    // ------------------------------------------------------------ 最近添加可见性

    @Test
    fun showRecentSectionHidesFilteredResultsAndRestoresWhenCleared() {
        assertTrue(showRecentSection(recentCount = 3, resultsFiltered = false))
        assertFalse(showRecentSection(recentCount = 3, resultsFiltered = true))
        assertFalse(showRecentSection(recentCount = 0, resultsFiltered = false))
        // 同一批候选，清除筛选/搜索后恢复。
        assertTrue(showRecentSection(recentCount = 3, resultsFiltered = false))
    }

    // ------------------------------------------------------------ 最近添加横滑

    @Test
    fun recentAddedBooksComparesParsedTimeNotRawStrings() {
        // 字典序把 "999999999999"（2001-09-09）排到 "2026-…" 之后（'9' > '2'），真实时间相反。
        val books = listOf(
            book(1, addedAt = "999999999999"),
            book(2, addedAt = "2026-11-20T00:00:00Z"),
            book(3, addedAt = "1700000000000"),
        )

        assertEquals(listOf(2L, 3L, 1L), ids(recentAddedBooks(books)))
    }

    @Test
    fun recentAddedBooksPutsMissingOrInvalidTimestampsLast() {
        val books = listOf(
            book(1, addedAt = null),
            book(2, addedAt = "nope"),
            book(3, addedAt = "2024-01-02T03:04:05Z"),
            book(4, addedAt = ""),
        )

        // 合法时间优先；0 值之间仍按 id 降序，结果完全确定。
        assertEquals(listOf(3L, 4L, 2L, 1L), ids(recentAddedBooks(books)))
    }

    @Test
    fun recentAddedBooksTieBreaksByIdDescending() {
        val books = listOf(
            book(1, addedAt = "2026-11-20T00:00:00Z"),
            book(2, addedAt = "2026-11-20T00:00:00Z"),
            book(3, addedAt = "2026-11-19T00:00:00Z"),
        )

        assertEquals(listOf(2L, 1L, 3L), ids(recentAddedBooks(books)))
    }

    @Test
    fun recentAddedBooksKeepsOnlyNewestEight() {
        // 1 号最旧、10 号最新：截断必须发生在排序之后，不能按原顺序取前 8 本。
        val books = (1..10).map { id ->
            book(id.toLong(), addedAt = "2026-11-" + id.toString().padStart(2, '0') + "T00:00:00Z")
        }

        val recent = recentAddedBooks(books)

        assertEquals(8, recent.size)
        assertEquals(listOf(10L, 9L, 8L, 7L, 6L, 5L, 4L, 3L), ids(recent))
    }

    @Test
    fun recentAddedBooksHonoursExplicitLimitAndEmptyInput() {
        val books = listOf(
            book(1, addedAt = "2026-01-01T00:00:00Z"),
            book(2, addedAt = "2026-01-02T00:00:00Z"),
        )

        assertEquals(listOf(2L), ids(recentAddedBooks(books, limit = 1)))
        assertEquals(emptyList<Long>(), ids(recentAddedBooks(emptyList())))
        assertEquals(emptyList<Long>(), ids(recentAddedBooks(books, limit = 0)))
    }
}

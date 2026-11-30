package app.particlebook.android.ui

import app.particlebook.android.data.ProgressSnapshot
import app.particlebook.android.reader.ReaderLocator
import app.particlebook.android.ui.data.Book
import app.particlebook.android.ui.data.BookFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 书架「按阅读状态筛选」（LibraryScreen.kt 的 [ReadStatusFilter] / [ReadingStatus] /
 * [readingStatusOf] / [filterBooks]）。
 *
 * 直接打生产实现（同 module 的 test 源集可见 internal），不在测试里复制映射或过滤规则：
 * 状态判定、完成优先级、与格式/查询的叠加顺序改动会立刻在这里红。
 *
 * 契约：
 * - 映射优先级 null → 未读；isFinished() → 已读完；hasProgress() → 在读；否则未读。
 * - 已读完必须压过在读（读到最后一页时两者同时为真）。
 * - filterBooks 的 readStatuses / statusFilter 有默认值，旧四参调用行为不变。
 * - 未知 bookId 按未读。
 */
class LibraryReadStatusTest {

    private fun book(
        id: Long,
        title: String = "book-$id",
        author: String? = "作者$id",
        format: BookFormat = BookFormat.Epub,
        tags: List<String> = emptyList(),
    ) = Book(
        id = id,
        title = title,
        author = author,
        format = format,
        filePath = "/tmp/book-$id.epub",
        fileSize = 1024L * id,
        addedAt = "2026-11-2$id",
        tags = tags,
    )

    private fun ids(books: List<Book>) = books.map { it.id }

    /** 没有任何进度的快照：page / totalPages 都为 null，hasProgress() 与 isFinished() 同时为假。 */
    private fun blank(id: Long) = ProgressSnapshot(bookId = id)

    /** PDF 进度：page 0 基；page = total - 1 时 fraction = 1.0（读完）。 */
    // 注意：TEXT/PDF 的 isFinished() 仍是旧 Hero 口径 >= 0.99，所以 page = total - 2 也已经算读完。
    private fun pdf(id: Long, page: Int, total: Int = 100) = ProgressSnapshot(
        bookId = id,
        locatorJson = ReaderLocator.Pdf(page).encode(),
        page = page,
        totalPages = total,
        updatedAt = 1_700_000_000_000L + id,
    )

    /** EPUB 进度：完成判定只看 bookFraction，严格 1.0 才算读完。 */
    private fun epub(id: Long, fraction: Double?, page: Int = 0, total: Int = 3) = ProgressSnapshot(
        bookId = id,
        locatorJson = ReaderLocator.Epub("chap-1.xhtml", 0).encode(),
        page = page,
        totalPages = total,
        bookFraction = fraction,
        updatedAt = 1_700_000_000_000L + id,
    )

    // ------------------------------------------------------------ 快照 → 状态

    @Test
    fun nullSnapshotIsUnread(): Unit {
        assertEquals(ReadingStatus.Unread, readingStatusOf(null))
    }

    @Test
    fun blankProgressIsUnread(): Unit {
        val snapshot = blank(1)

        assertFalse(snapshot.hasProgress())
        assertFalse(snapshot.isFinished())
        assertEquals(ReadingStatus.Unread, readingStatusOf(snapshot))
    }

    @Test
    fun inProgressPdfIsReading(): Unit {
        val snapshot = pdf(1, page = 10, total = 100)

        assertTrue(snapshot.hasProgress())
        assertFalse(snapshot.isFinished())
        assertEquals(ReadingStatus.Reading, readingStatusOf(snapshot))
    }

    @Test
    fun finishedPdfIsFinished(): Unit {
        val snapshot = pdf(1, page = 99, total = 100)

        assertTrue(snapshot.isFinished())
        assertEquals(ReadingStatus.Finished, readingStatusOf(snapshot))
    }

    @Test
    fun pdfPenultimatePageIsFinishedUnderLegacyThreshold(): Unit {
        val snapshot = pdf(1, page = 98, total = 100)

        assertEquals(0.99f, snapshot.fraction())
        assertEquals("已读 99%", snapshot.percentLabel())
        assertTrue(snapshot.isFinished())
        assertEquals(ReadingStatus.Finished, readingStatusOf(snapshot))
    }

    @Test
    fun pdfThirdFromLastPageIsStillReading(): Unit {
        val snapshot = pdf(1, page = 97, total = 100)

        assertEquals(0.98f, snapshot.fraction())
        assertFalse(snapshot.isFinished())
        assertEquals(ReadingStatus.Reading, readingStatusOf(snapshot))
    }

    @Test
    fun finishedWinsOverReadingWhenBothPredicatesAreTrue(): Unit {
        // 读到最后一页时 hasProgress() 与 isFinished() 同时为真；先判在读会让读完的书永远留在「在读」。
        val snapshot = pdf(7, page = 99, total = 100)

        assertTrue(snapshot.hasProgress())
        assertTrue(snapshot.isFinished())
        assertEquals(ReadingStatus.Finished, readingStatusOf(snapshot))
    }

    @Test
    fun finishedEpubFractionIsFinished(): Unit {
        val snapshot = epub(1, fraction = 1.0)

        assertTrue(snapshot.isFinished())
        assertEquals(ReadingStatus.Finished, readingStatusOf(snapshot))
    }

    @Test
    fun epubFractionJustBelowOneIsStillReading(): Unit {
        // EPUB 只认严格 1.0：0.99 不算读完，和 Hero 的完成口径一致。
        val snapshot = epub(1, fraction = 0.99)

        assertFalse(snapshot.isFinished())
        assertTrue(snapshot.hasProgress())
        assertEquals(ReadingStatus.Reading, readingStatusOf(snapshot))
    }

    @Test
    fun fractionOnlyEpubStaysReadingInsteadOfUnread(): Unit {
        // 旧行/坏行可能只有 bookFraction、没有 page/total：卡面已经显示「已读 50%」，
        // 状态不能落回未读；这是筛选层对既有 label 语义的兜底，不改变 hasProgress()。
        val snapshot = ProgressSnapshot(
            bookId = 1,
            locatorJson = ReaderLocator.Epub("chap-1.xhtml", 0).encode(),
            bookFraction = 0.5,
        )

        assertFalse(snapshot.hasProgress())
        assertFalse(snapshot.isFinished())
        assertEquals(ReadingStatus.Reading, readingStatusOf(snapshot))
    }

    @Test
    fun fractionOnlyNonEpubIsStillUnread(): Unit {
        // 非 EPUB 的 bookFraction 本来就不参与完成/进度判定；没有 page/total 时不能凭 fraction 进「在读」。
        val snapshot = ProgressSnapshot(bookId = 2, bookFraction = 1.0)

        assertFalse(snapshot.isEpub())
        assertFalse(snapshot.hasProgress())
        assertFalse(snapshot.isFinished())
        assertEquals(ReadingStatus.Unread, readingStatusOf(snapshot))
    }

    @Test
    fun statusFilterAcceptsOnlyItsOwnStatus(): Unit {
        assertTrue(ReadStatusFilter.All.accepts(ReadingStatus.Unread))
        assertTrue(ReadStatusFilter.All.accepts(ReadingStatus.Reading))
        assertTrue(ReadStatusFilter.All.accepts(ReadingStatus.Finished))
        assertTrue(ReadStatusFilter.Unread.accepts(ReadingStatus.Unread))
        assertFalse(ReadStatusFilter.Unread.accepts(ReadingStatus.Reading))
        assertFalse(ReadStatusFilter.Unread.accepts(ReadingStatus.Finished))
        assertTrue(ReadStatusFilter.Reading.accepts(ReadingStatus.Reading))
        assertFalse(ReadStatusFilter.Reading.accepts(ReadingStatus.Unread))
        assertTrue(ReadStatusFilter.Finished.accepts(ReadingStatus.Finished))
        assertFalse(ReadStatusFilter.Finished.accepts(ReadingStatus.Reading))
    }

    // ------------------------------------------------------------ 筛选行为

    @Test
    fun allFilterKeepsEveryBookRegardlessOfStatus(): Unit {
        val books = listOf(book(1), book(2), book(3), book(4))
        val statuses = mapOf(
            1L to ReadingStatus.Reading,
            2L to ReadingStatus.Finished,
            3L to ReadingStatus.Unread,
            4L to ReadingStatus.Finished,
        )

        val visible = filterBooks(
            books = books,
            query = "",
            sort = LibrarySort.RecentRead,
            filter = FormatFilter.All,
            readStatuses = statuses,
            statusFilter = ReadStatusFilter.All,
        )

        assertEquals(listOf(4L, 3L, 2L, 1L), ids(visible))
    }

    @Test
    fun unreadFilterKeepsOnlyBooksWithoutProgress(): Unit {
        val books = listOf(book(1), book(2), book(3), book(4))
        val statuses = mapOf(
            1L to ReadingStatus.Reading,
            2L to ReadingStatus.Finished,
            3L to ReadingStatus.Unread,
            4L to ReadingStatus.Unread,
        )

        val visible = filterBooks(books, "", LibrarySort.RecentRead, FormatFilter.All, statuses, ReadStatusFilter.Unread)

        assertEquals(listOf(4L, 3L), ids(visible))
    }

    @Test
    fun readingFilterKeepsOnlyInProgressBooks(): Unit {
        val books = listOf(book(1), book(2), book(3))
        val statuses = mapOf(
            1L to ReadingStatus.Reading,
            2L to ReadingStatus.Finished,
            3L to ReadingStatus.Unread,
        )

        val visible = filterBooks(books, "", LibrarySort.RecentRead, FormatFilter.All, statuses, ReadStatusFilter.Reading)

        assertEquals(listOf(1L), ids(visible))
    }

    @Test
    fun finishedFilterKeepsOnlyFinishedBooks(): Unit {
        val books = listOf(book(1), book(2), book(3), book(4))
        val statuses = mapOf(
            1L to ReadingStatus.Reading,
            2L to ReadingStatus.Finished,
            3L to ReadingStatus.Unread,
            4L to ReadingStatus.Finished,
        )

        val visible = filterBooks(books, "", LibrarySort.RecentRead, FormatFilter.All, statuses, ReadStatusFilter.Finished)

        assertEquals(listOf(4L, 2L), ids(visible))
    }

    @Test
    fun unknownBookIdCountsAsUnread(): Unit {
        // 3 号书不在 map 里（进度快照还没到 / 刚导入）：按未读，不按在读、不消失。
        val books = listOf(book(1), book(2), book(3))
        val statuses = mapOf(
            1L to ReadingStatus.Reading,
            2L to ReadingStatus.Finished,
        )

        val unread = filterBooks(books, "", LibrarySort.RecentRead, FormatFilter.All, statuses, ReadStatusFilter.Unread)
        val reading = filterBooks(books, "", LibrarySort.RecentRead, FormatFilter.All, statuses, ReadStatusFilter.Reading)
        val finished = filterBooks(books, "", LibrarySort.RecentRead, FormatFilter.All, statuses, ReadStatusFilter.Finished)

        assertEquals(listOf(3L), ids(unread))
        assertEquals(listOf(1L), ids(reading))
        assertEquals(listOf(2L), ids(finished))
    }

    @Test
    fun statusFilterComposesWithFormatFilter(): Unit {
        val books = listOf(
            book(1, format = BookFormat.Epub),
            book(2, format = BookFormat.Pdf),
            book(3, format = BookFormat.Pdf),
        )
        val statuses = mapOf(
            1L to ReadingStatus.Reading,
            2L to ReadingStatus.Reading,
            3L to ReadingStatus.Unread,
        )

        val visible = filterBooks(books, "", LibrarySort.RecentRead, FormatFilter.Pdf, statuses, ReadStatusFilter.Reading)

        assertEquals(listOf(2L), ids(visible))
    }

    @Test
    fun statusFilterComposesWithQueryFilter(): Unit {
        val books = listOf(
            book(1, title = "Android Internals"),
            book(2, title = "Android Cookbook"),
            book(3, title = "Kotlin in Action"),
        )
        val statuses = mapOf(
            1L to ReadingStatus.Reading,
            2L to ReadingStatus.Finished,
            3L to ReadingStatus.Reading,
        )

        val visible = filterBooks(books, "ANDROID", LibrarySort.RecentRead, FormatFilter.All, statuses, ReadStatusFilter.Reading)

        assertEquals(listOf(1L), ids(visible))
    }

    @Test
    fun statusFilterComposesWithFormatQueryAndSort(): Unit {
        val books = listOf(
            book(1, title = "Kotlin Deep Dive", format = BookFormat.Pdf),
            book(2, title = "Kotlin in Action", format = BookFormat.Pdf),
            book(3, title = "Kotlin Notes", format = BookFormat.Epub),
            book(4, title = "Rust Book", format = BookFormat.Pdf),
            book(5, title = "Kotlin Recipes", format = BookFormat.Pdf),
        )
        val statuses = mapOf(
            1L to ReadingStatus.Reading,
            2L to ReadingStatus.Finished,
            3L to ReadingStatus.Reading,
            4L to ReadingStatus.Reading,
            5L to ReadingStatus.Reading,
        )

        val visible = filterBooks(
            books = books,
            query = "kotlin",
            sort = LibrarySort.Title,
            filter = FormatFilter.Pdf,
            readStatuses = statuses,
            statusFilter = ReadStatusFilter.Reading,
        )

        // 格式（去 3）→ 查询（去 4）→ 状态（去 2 已读完）→ 书名升序。
        assertEquals(listOf(1L, 5L), ids(visible))
    }

    @Test
    fun emptyShelfStaysEmptyForEveryStatusFilter(): Unit {
        ReadStatusFilter.entries.forEach { statusFilter ->
            val visible = filterBooks(
                books = emptyList(),
                query = "",
                sort = LibrarySort.Title,
                filter = FormatFilter.All,
                readStatuses = emptyMap(),
                statusFilter = statusFilter,
            )
            assertEquals(emptyList<Long>(), ids(visible))
        }
    }

    // ------------------------------------------------------------ 默认参数兼容

    @Test
    fun finishedEpubWithoutPageOrTotalIsStillFinished(): Unit {
        // 空末章合成页会写 fraction=1.0 但可能没有 page/total；完成判定必须先于 hasProgress()。
        val snapshot = ProgressSnapshot(
            bookId = 1,
            locatorJson = ReaderLocator.Epub("empty-last.xhtml", 0).encode(),
            bookFraction = 1.0,
        )

        assertFalse(snapshot.hasProgress())
        assertTrue(snapshot.isFinished())
        assertEquals(ReadingStatus.Finished, readingStatusOf(snapshot))
    }

    @Test
    fun epubLocatorWithoutAnyPageOrFractionStillCountsAsReading(): Unit {
        // 卡面 percentLabel 对任何 EPUB 行都显示「阅读中」；筛选不能把它归到未读。
        val snapshot = ProgressSnapshot(
            bookId = 1,
            locatorJson = ReaderLocator.Epub("chap-1.xhtml", 0).encode(),
        )

        assertFalse(snapshot.hasProgress())
        assertFalse(snapshot.isFinished())
        assertEquals(ReadingStatus.Reading, readingStatusOf(snapshot))
    }

    @Test
    fun fractionZeroEpubIsReadingNotUnread(): Unit {
        // 0.0 是合法的「在读」值（从章首打开并保存），不是缺失数据。
        val snapshot = ProgressSnapshot(
            bookId = 1,
            locatorJson = ReaderLocator.Epub("chap-1.xhtml", 0).encode(),
            bookFraction = 0.0,
        )

        assertEquals(ReadingStatus.Reading, readingStatusOf(snapshot))
    }

    @Test
    fun pdfPenultimatePageCountsAsFinishedByLegacyNinetyNinePercentRule(): Unit {
        // 既有完成口径：page >= total*0.99（100 页的第 98 页，0 基）即已读完。
        val snapshot = pdf(1, page = 98, total = 100)

        assertTrue(snapshot.isFinished())
        assertEquals(ReadingStatus.Finished, readingStatusOf(snapshot))
    }

    @Test
    fun countReadingSharesTheSameMappingAsTheFilter(): Unit {
        val statuses = listOf(
            ReadingStatus.Finished,
            ReadingStatus.Reading,
            ReadingStatus.Unread,
            ReadingStatus.Reading,
        )

        assertEquals(2, countReading(statuses))
        assertEquals(0, countReading(emptyList()))
    }

    @Test
    fun countReadingIsDerivedFromRealSnapshotsNotFromHandWrittenStatuses(): Unit {
        // 计数必须与筛选共用 readingStatusOf，而不是另一套 hasProgress 判定。
        val snapshots = listOf(
            ProgressSnapshot(bookId = 1, locatorJson = ReaderLocator.Epub("last.xhtml", 0).encode(), bookFraction = 1.0),
            pdf(2, page = 10, total = 100),
            blank(3),
            ProgressSnapshot(bookId = 4, locatorJson = ReaderLocator.Epub("only-fraction.xhtml", 0).encode(), bookFraction = 0.5),
        )

        assertEquals(2, countReading(snapshots.map(::readingStatusOf)))
    }

    @Test
    fun enumSaverRoundTripsAndFallsBackForRetiredConstants(): Unit {
        val saver = enumSaver(ReadStatusFilter.All)

        assertEquals(ReadStatusFilter.Reading, saver.restore("Reading"))
        // 常量改名/删除后不能抛异常，必须回到明确默认值。
        assertEquals(ReadStatusFilter.All, saver.restore("RetiredFilter"))
    }

    @Test
    fun activeFilterLabelListsOnlyEnabledDimensionsInFixedOrder(): Unit {
        assertEquals("", activeFilterLabelFor(FormatFilter.All, ReadStatusFilter.All))
        assertEquals("格式：PDF", activeFilterLabelFor(FormatFilter.Pdf, ReadStatusFilter.All))
        assertEquals("状态：未读", activeFilterLabelFor(FormatFilter.All, ReadStatusFilter.Unread))
        assertEquals(
            "格式：PDF · 状态：未读",
            activeFilterLabelFor(FormatFilter.Pdf, ReadStatusFilter.Unread),
        )
    }

    @Test
    fun resultsTitleAndSelectAllLabelFollowFilterState(): Unit {
        assertEquals("全部书籍", resultsTitleFor("", filterActive = false))
        assertEquals("筛选结果", resultsTitleFor("", filterActive = true))
        assertEquals("搜索结果", resultsTitleFor("kotlin", filterActive = false))
        assertEquals("搜索结果", resultsTitleFor("kotlin", filterActive = true))
        assertEquals("全选书架，共3本", selectAllLabelFor(3, resultsFiltered = false))
        assertEquals("全选当前结果，共3本", selectAllLabelFor(3, resultsFiltered = true))
    }

    @Test
    fun headingCountsFollowVisibleResultsWhenFilteredOrSearched(): Unit {
        // 全局 18 本 / 7 本在读；筛选未读 10 本 / 0 本在读：
        // 标题必须说 10/0，不能继续写全局 18/7。
        assertEquals(
            ShelfHeadingCounts(books = 10, reading = 0),
            shelfHeadingCountsFor(
                totalBooks = 18,
                totalReading = 7,
                visibleBooks = 10,
                visibleReading = 0,
                resultsFiltered = true,
            ),
        )
        // 搜索同样按结果计数。
        assertEquals(
            ShelfHeadingCounts(books = 2, reading = 1),
            shelfHeadingCountsFor(18, 7, 2, 1, resultsFiltered = true),
        )
    }

    @Test
    fun headingCountsStayGlobalWhenNothingIsFiltered(): Unit {
        assertEquals(
            ShelfHeadingCounts(books = 18, reading = 7),
            shelfHeadingCountsFor(
                totalBooks = 18,
                totalReading = 7,
                visibleBooks = 18,
                visibleReading = 7,
                resultsFiltered = false,
            ),
        )
        // 即使调用方误传了不同的 visible 值，未筛选时也不应改变大标题口径。
        assertEquals(
            ShelfHeadingCounts(books = 18, reading = 7),
            shelfHeadingCountsFor(18, 7, 0, 0, resultsFiltered = false),
        )
    }

    @Test
    fun filterBarOnlyShowsForNonEmptyFilteredResultsOutsideSelection(): Unit {
        assertFalse(showFilterBarFor(filterActive = false, selectionMode = false, visibleCount = 10))
        assertTrue(showFilterBarFor(filterActive = true, selectionMode = false, visibleCount = 10))
        // 多选顶栏是上下文模式，筛选条让位；空结果由 NoMatches 自带清除入口。
        assertFalse(showFilterBarFor(filterActive = true, selectionMode = true, visibleCount = 10))
        assertFalse(showFilterBarFor(filterActive = true, selectionMode = false, visibleCount = 0))
    }

    @Test
    fun noMatchesActionLabelNamesOnlyWhatTheButtonWillClear(): Unit {
        assertEquals("清除筛选", noMatchesActionLabelFor("", filterActive = false))
        assertEquals("清除筛选", noMatchesActionLabelFor("", filterActive = true))
        assertEquals("清除关键词", noMatchesActionLabelFor("kotlin", filterActive = false))
        assertEquals("清除筛选和关键词", noMatchesActionLabelFor("kotlin", filterActive = true))
        assertEquals("换个筛选条件", noMatchesMessageFor("", filterActive = true))
        assertEquals("换个关键词", noMatchesMessageFor("kotlin", filterActive = false))
        assertEquals("换个关键词或筛选条件", noMatchesMessageFor("kotlin", filterActive = true))
    }

    @Test
    fun legacyFourArgumentCallKeepsPreviousBehaviour(): Unit {
        val books = listOf(
            book(1, title = "Beta"),
            book(2, title = "Alpha"),
            book(3, title = "Gamma"),
        )
        val statuses = mapOf(
            1L to ReadingStatus.Finished,
            2L to ReadingStatus.Reading,
        )

        val legacy = filterBooks(books, "", LibrarySort.Title, FormatFilter.All)
        val explicitDefaults = filterBooks(
            books = books,
            query = "",
            sort = LibrarySort.Title,
            filter = FormatFilter.All,
            readStatuses = emptyMap(),
            statusFilter = ReadStatusFilter.All,
        )

        // 旧四参调用：不筛状态，书名升序，行为与 v6 之前完全一致。
        assertEquals(listOf(2L, 1L, 3L), ids(legacy))
        assertEquals(ids(explicitDefaults), ids(legacy))

        // 传入状态映射但保持默认 All 时也不收窄 —— 默认值不能偷偷变成「只留未读」。
        val allWithStatuses = filterBooks(books, "", LibrarySort.Title, FormatFilter.All, statuses, ReadStatusFilter.All)
        assertEquals(ids(legacy), ids(allWithStatuses))

        // 只有显式给状态筛选才收窄。
        val finishedOnly = filterBooks(books, "", LibrarySort.Title, FormatFilter.All, statuses, ReadStatusFilter.Finished)
        assertEquals(listOf(1L), ids(finishedOnly))
    }
}

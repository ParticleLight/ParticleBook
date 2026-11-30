package app.particlebook.android.ui

import app.particlebook.android.reader.ReaderLocator
import app.particlebook.android.reader.epub.layout.EpubChapterLayout
import app.particlebook.android.reader.epub.layout.EpubLayoutConfig
import app.particlebook.android.reader.epub.layout.Page
import app.particlebook.android.reader.epub.layout.PageSlice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubReaderScreenTest {

    private val config = EpubLayoutConfig(viewportWidthPx = 320, viewportHeightPx = 640)

    private fun layout(vararg pages: List<PageSlice>): EpubChapterLayout =
        EpubChapterLayout(
            chapterHref = "OEBPS/ch1.xhtml",
            chapterTitle = "第一章",
            config = config,
            measuredBlocks = emptyList(),
            pages = pages.mapIndexed { index, slices -> Page(index, slices, 100) },
        )

    private fun visible(
        chapter: String = "OEBPS/ch1.xhtml",
        page: Int = 0,
        pages: Int = 2,
        bookFraction: Double? = null,
    ) = EpubVisibleProgress(
        ReaderLocator.Epub(chapter, page * 3, page * 40),
        page,
        pages,
        bookFraction,
    )

    @Test
    fun locatorInSameChapterRestoresBlockPage() {
        val book = layout(
            listOf(PageSlice(blockIndex = 0, lineStart = 0, lineEnd = 2, topPx = 0, heightPx = 40)),
            listOf(PageSlice(blockIndex = 1, lineStart = 0, lineEnd = 3, topPx = 0, heightPx = 60)),
        )
        val locator = ReaderLocator.Epub("OEBPS/ch1.xhtml", blockIndex = 1, charOffset = 0)
        assertEquals(1, initialPageFor(locator, book, fallbackPage = 0))
    }

    @Test
    fun locatorFromAnotherChapterFallsBackAndClamps() {
        val book = layout(
            listOf(PageSlice(blockIndex = 0, lineStart = 0, lineEnd = 1, topPx = 0, heightPx = 20)),
            listOf(PageSlice(blockIndex = 1, lineStart = 0, lineEnd = 1, topPx = 0, heightPx = 20)),
        )
        val locator = ReaderLocator.Epub("OEBPS/ch2.xhtml", blockIndex = 9, charOffset = 0)
        assertEquals(1, initialPageFor(locator, book, fallbackPage = 7))
    }

    @Test
    fun missingLocatorUsesClampedFallback() {
        val book = layout(
            listOf(PageSlice(blockIndex = 0, lineStart = 0, lineEnd = 1, topPx = 0, heightPx = 20)),
        )
        assertEquals(0, initialPageFor(null, book, fallbackPage = -3))
        val locator = ReaderLocator.Epub("OEBPS/ch1.xhtml", blockIndex = 42, charOffset = 0)
        assertEquals(0, initialPageFor(locator, book, fallbackPage = 0))
    }

    @Test
    fun emptyChapterHasOneSyntheticPage() {
        assertEquals(1, progressPageCount(0))
        assertEquals(1, progressPageCount(1))
        assertEquals(12, progressPageCount(12))
    }

    @Test
    fun bottomBarAcceptsSyntheticPageButRejectsStaleCounts() {
        // 0 页章：显示与保存都用合成页 1 / 1。
        assertTrue(bottomBarPageMatches(displayedPages = 1, displayedPage = 0, layoutPageCount = 0, pageIndex = 0))
        // 0 页却报 0 页（旧快照）或页码不对：底栏不能出现。
        assertFalse(bottomBarPageMatches(displayedPages = 0, displayedPage = 0, layoutPageCount = 0, pageIndex = 0))
        assertFalse(bottomBarPageMatches(displayedPages = 1, displayedPage = 1, layoutPageCount = 0, pageIndex = 0))
        // 布局已经换成 2 页，显示还停在合成页：陈旧计数不放行。
        assertFalse(bottomBarPageMatches(displayedPages = 1, displayedPage = 0, layoutPageCount = 2, pageIndex = 0))
        // 正常章不受影响。
        assertTrue(bottomBarPageMatches(displayedPages = 2, displayedPage = 1, layoutPageCount = 2, pageIndex = 1))
    }

    @Test
    fun emptyChapterRestoresToSyntheticFirstPage() {
        val empty = layout()
        assertEquals(0, empty.pageCount)
        assertEquals(0, initialPageFor(ReaderLocator.Epub("OEBPS/ch1.xhtml", 2, 40), empty, fallbackPage = 5))
        assertEquals(0, initialPageFor(null, empty, fallbackPage = 5))
    }

    @Test
    fun sameConfigNeedsNoLocatorAnchor() {
        assertFalse(needsLocatorAnchor(null, config))
        assertFalse(needsLocatorAnchor(config, config))
    }

    @Test
    fun viewportSizeChangeNeedsLocatorAnchor() {
        // 旋转 / 分屏 / 折叠屏展开始终走 config，但只改视口尺寸；旧页号在这些情况下同样失效。
        assertTrue(needsLocatorAnchor(config, config.copy(viewportWidthPx = 480)))
        assertTrue(needsLocatorAnchor(config, config.copy(viewportHeightPx = 800)))
        // 字号、行高仍走同一条锚点路径，不再单独分支。
        assertTrue(needsLocatorAnchor(config, config.copy(baseTextSizeSp = 21f)))
        assertTrue(needsLocatorAnchor(config, config.copy(lineHeightMultiplier = 1.8f)))
    }

    @Test
    fun reflowPrefersRepaginatedAnchorPage() {
        // 重排前那一页的 locator 落在新布局第 3 页：请求里带的页码不再可信，以锚点为准。
        assertEquals(
            3,
            reflowTargetPage(
                anchorPage = 3,
                requestLocatorPage = 5,
                requestPresent = true,
                requestPage = 7,
                currentPageIndex = 1,
                pageCount = 9,
            ),
        )
    }

    @Test
    fun reflowFallsBackThroughRequestThenCurrentPage() {
        // 没有锚点：章节请求的 locator 命中页优先。
        assertEquals(
            5,
            reflowTargetPage(null, 5, requestPresent = true, requestPage = 2, currentPageIndex = 0, pageCount = 9),
        )
        // 纯重排（无章节请求）：保留 controller 的当前页。
        assertEquals(
            4,
            reflowTargetPage(null, null, requestPresent = false, requestPage = null, currentPageIndex = 4, pageCount = 9),
        )
        // 章节请求只带章：落末页，「上一页」跨章回退的语义。
        assertEquals(
            8,
            reflowTargetPage(null, null, requestPresent = true, requestPage = null, currentPageIndex = 4, pageCount = 9),
        )
        // 空章没有页可用：clamp 到 0，不能出现 -1。
        assertEquals(
            0,
            reflowTargetPage(null, null, requestPresent = true, requestPage = null, currentPageIndex = 4, pageCount = 0),
        )
        // 请求明确给了页码：照用。
        assertEquals(
            6,
            reflowTargetPage(null, null, requestPresent = true, requestPage = 6, currentPageIndex = 4, pageCount = 9),
        )
    }

    @Test
    fun layoutDeliveredForCurrentChapterIsAccepted() {
        // spine = [ch1, ch2, ch1]：第 2 章复用了第 0 章的 href，按 href 反查只会得到 0。
        // 判据取 controller 的章号，这类复用章照样能写进度。
        assertTrue(acceptLayoutChapter(controllerChapter = 2, chapterIndex = 2, layoutIsCurrent = true))
    }

    @Test
    fun otherChapterOrStaleLayoutIsRejected() {
        assertFalse(acceptLayoutChapter(controllerChapter = 0, chapterIndex = 2, layoutIsCurrent = true))
        // 换章前那次排版的交付：章号可能一致，但布局已不是 controller 现在持有的那一份。
        assertFalse(acceptLayoutChapter(controllerChapter = 2, chapterIndex = 2, layoutIsCurrent = false))
    }

    @Test
    fun viewportReflowKeepsRawGuardUntilUserGesture() {
        // 存下的原文无法解析时保留原文；旋转/改字号引发的自动重排不能顺手把兜底位置写进库。
        val guarded = EpubProgressState.restored("broken-locator", null)
        assertTrue(guarded.preserveSavedRaw)
        val repaginated = layout(
            listOf(PageSlice(blockIndex = 0, lineStart = 0, lineEnd = 1, topPx = 0, heightPx = 20)),
            listOf(PageSlice(blockIndex = 0, lineStart = 1, lineEnd = 2, topPx = 0, heightPx = 20)),
        )
        val automatic = guarded
            .initialLayoutApplied(repaginated, requestedLocator = null, userInitiated = false)
            .pageShown(visible(page = 1, pages = 2), userInitiated = false)
        assertTrue(automatic.preserveSavedRaw)
        assertNull(automatic.writable)
    }

    @Test
    fun progressLabelKeepsPercentAndPageOnOneLine() {
        // 单行档文案：比例向下取整（只有 1.0 才是 100），页码从 1 数起。
        assertEquals("全书约80% · 1 / 1", progressLabelText(0.8, 0, 1))
        assertEquals("全书约100% · 3 / 3", progressLabelText(1.0, 2, 3))
        // 比例不可用时仍要说明「这是全书进度」，只把数字换成破折号。
        assertEquals("全书— · 2 / 7", progressLabelText(null, 1, 7))
    }

    @Test
    fun progressHalvesAreSlicedFromTheSameText() {
        // 拆行档只是把同一份文案切成两半：不许出现单行说「全书」、拆行只剩数字的口径分裂。
        assertEquals("全书约40%", progressPercentText(0.4))
        assertEquals("1 / 1", progressPageText(0, 1))
        assertEquals(
            progressLabelText(0.4, 0, 1),
            progressPercentText(0.4) + " · " + progressPageText(0, 1),
        )
    }

    @Test
    fun progressBarGoesCompactFromOneAndAHalfScale() {
        // 1.5 是仓库既有的大字号改布局档位（FindScreen.discoverEntryLayoutFor）。
        // 1.5 以下单行放得下；2.0 倍时单行约 196dp、360dp 机型只剩 184dp，
        // 不拆行就一定截断，而截掉的正好是页码。
        assertEquals(ReaderProgressBarMode.Inline, readerProgressBarMode(1f))
        assertEquals(ReaderProgressBarMode.Inline, readerProgressBarMode(1.3f))
        assertEquals(ReaderProgressBarMode.Inline, readerProgressBarMode(1.49f))
        assertEquals(ReaderProgressBarMode.Compact, readerProgressBarMode(1.5f))
        assertEquals(ReaderProgressBarMode.Compact, readerProgressBarMode(2f))
    }

    @Test
    fun compactBarDropsOnlyTheDuplicateAnnotationShortcut() {
        // 顶栏已经有同一个「标注」入口；紧凑档让出这一格换整行宽度，不是去掉功能。
        assertTrue(bottomBarShowsAnnotationShortcut(ReaderProgressBarMode.Inline))
        assertFalse(bottomBarShowsAnnotationShortcut(ReaderProgressBarMode.Compact))
    }

    @Test
    fun progressLabelIsOneSentenceForReadAloud() {
        // 读屏把这句整段念出来：两段信息必须在同一条串里，不能夹换行被人为拆开。
        val label = progressLabelText(0.8, 3, 12)
        assertFalse(label.contains("\n"))
        assertTrue(label.contains("全书约80%"))
        assertTrue(label.contains("4 / 12"))
    }

    @Test
    fun topBarGoesCompactFromOneAndAHalfScale() {
        // 与底栏同一个分界：1.5 以下五个动作的单行栏放得下书名；
        // 2.0 时两个文字按钮把书名压到 1 个字母，按钮字形也被 88dp 顶栏裁断。
        assertFalse(readerTopBarCompact(1f))
        assertFalse(readerTopBarCompact(1.49f))
        assertTrue(readerTopBarCompact(1.5f))
        assertTrue(readerTopBarCompact(2f))
    }

    @Test
    fun compactTopBarMovesOnlySecondaryActionsIntoOverflow() {
        // 阅读设置仍留在栏上：大字号用户最常调字号。书签和标注低频，进菜单。
        assertEquals(emptyList<String>(), readerTopBarOverflowLabels(1f))
        assertEquals(listOf("添加书签", "标注"), readerTopBarOverflowLabels(1.5f))
        assertEquals(listOf("添加书签", "标注"), readerTopBarOverflowLabels(2f))
    }

    @Test
    fun everyTopBarActionIsReachableExactlyOnce() {
        // 搬进菜单不等于减少功能：两档的动作清单必须逐项相同且数量相同。
        val inline = readerTopBarActionLabels(1f)
        val compact = readerTopBarActionLabels(2f)
        // 字面量而不是拿常量跟自己比：改 READER_TOP_BAR_ACTION_LABELS 时这里必须同步，
        // 与下一行的常量比较形成交叉校验。
        assertEquals(listOf("目录", "阅读设置", "朗读", "添加书签", "标注"), inline)
        assertEquals(READER_TOP_BAR_ACTION_LABELS, compact)
        assertEquals(inline.size, inline.toSet().size)
        assertEquals(inline.toSet(), compact.toSet())
    }

    @Test
    fun topBarAndBottomBarShareOneLargeFontThreshold() {
        assertEquals(READER_PROGRESS_BAR_COMPACT_FONT_SCALE, READER_TOP_BAR_COMPACT_FONT_SCALE)
    }
}

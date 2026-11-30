package app.particlebook.android.ui

import app.particlebook.android.data.ProgressSnapshot
import app.particlebook.android.reader.ReaderLocator
import app.particlebook.android.reader.epub.EpubBlock
import app.particlebook.android.reader.epub.EpubCharLineMetrics
import app.particlebook.android.reader.epub.layout.EpubChapterLayout
import app.particlebook.android.reader.epub.layout.EpubLayoutConfig
import app.particlebook.android.reader.epub.layout.MeasuredBlock
import app.particlebook.android.reader.epub.layout.Page
import app.particlebook.android.reader.epub.layout.PageSlice
import app.particlebook.android.reader.epub.render.EpubPageIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubProgressStateTest {
    private fun visible(
        chapter: String = "chapter0.xhtml",
        page: Int = 2,
        pages: Int = 12,
        bookFraction: Double? = null,
    ) = EpubVisibleProgress(
        ReaderLocator.Epub(chapter, page * 3, page * 40),
        page,
        pages,
        bookFraction,
    )

    private fun restore(raw: String?, page: Int? = 2, chapter: Int? = 0): EpubProgressRestore =
        EpubProgressRestore.from(raw, ReaderLocator.decode(raw), page) { chapter }

    private fun restoreLayout(): EpubChapterLayout {
        val lines = object : EpubCharLineMetrics {
            override val lineCount = 2
            override fun lineTop(line: Int) = line * 20
            override fun lineBottom(line: Int) = (line + 1) * 20
            override fun lineBaseline(line: Int) = line * 20 + 15
            override fun lineStart(line: Int) = line * 4
            override fun lineEnd(line: Int) = (line + 1) * 4
        }
        return EpubChapterLayout(
            chapterHref = "chapter0.xhtml",
            chapterTitle = null,
            config = EpubLayoutConfig(320, 640),
            measuredBlocks = listOf(MeasuredBlock(7, EpubBlock.Paragraph("abcdefgh"), 40, lines = lines)),
            pages = (0..1).map { page ->
                Page(page, listOf(PageSlice(7, page, page + 1, 0, 20)), 20)
            },
        )
    }

    private fun missingBlockFallback(): EpubProgressState {
        val saved = ReaderLocator.Epub("chapter0.xhtml", Int.MAX_VALUE)
        val restored = restore(saved.encode(), page = 0)
        assertFalse(restored.state.preserveSavedRaw) // href 已解析，须等真实布局作第二阶段核验。
        return restored.state.initialLayoutApplied(restoreLayout(), restored.locator, false)
            .pageShown(visible(page = 0, pages = 2), false)
    }

    @Test fun noSavedRowAllowsFirstLaidOutPage() {
        val restored = EpubProgressRestore.from(null, null, null) { error("no href to resolve") }
        assertEquals(0, restored.chapterIndex)
        assertNull(restored.page)
        assertNull(restored.locator)
        assertNull(restored.state.writable)
        val shown = visible(page = 0)
        assertEquals(shown, restored.state.pageShown(shown, false).writable)
    }

    @Test fun explicitlyEmptyRawSurvivesFallbackAndRepeatedExitReads() {
        val restored = restore("")
        assertEquals(0, restored.chapterIndex)
        assertEquals(2, restored.page)
        assertNull(restored.locator)
        val state = restored.state.pageShown(visible(), false)
        assertTrue(state.preserveSavedRaw)
        repeat(3) { assertNull(state.writable) } // 自动保存、Back 与 ON_STOP 共用此门禁。
    }

    @Test fun malformedRawFallsBackToSavedPageWithoutBecomingWritable() {
        listOf("epub|***|1|2", "pdf|nan|0|0", "pdf|NaN|0|0", "v999|epub|bad", "   ").forEach { raw ->
            val restored = restore(raw, page = 4)
            assertEquals(raw, 0, restored.chapterIndex)
            assertEquals(raw, 4, restored.page)
            assertNull(raw, restored.locator)
            assertNull(raw, restored.state.pageShown(visible(page = 4), false).writable)
        }
    }

    @Test fun savedOtherFormatIsNotAcceptedAsEpubRestoration() {
        val raw = ReaderLocator.Pdf(8).encode()
        val restored = restore(raw, page = 8)
        assertNull(restored.locator)
        assertEquals(0, restored.chapterIndex)
        assertEquals(8, restored.page)
        assertTrue(restored.state.preserveSavedRaw)
    }

    @Test fun missingHrefPreservesValidRawAndUsesChapterZeroSavedPage() {
        val saved = ReaderLocator.Epub("removed.xhtml", 9, 14)
        val restored = restore(saved.encode(), page = 3, chapter = null)
        assertEquals(0, restored.chapterIndex)
        assertEquals(3, restored.page)
        assertNull(restored.locator)
        assertNull(restored.state.pageShown(visible(page = 3), false).writable)
    }

    @Test fun externalLocatorAfterMissingHrefTakesOverOnlyAfterFirstTargetPageIsShown() {
        val layout = restoreLayout()
        val saved = ReaderLocator.Epub("removed.xhtml", 9, 14)
        val restored = restore(saved.encode(), page = 1, chapter = null)
        val target = ReaderLocator.Epub(layout.chapterHref, 7, 2)
        val page = requireNotNull(EpubPageIndex.pageForLocator(layout, target))
        val shown = EpubVisibleProgress(
            requireNotNull(EpubPageIndex.locatorForPage(layout, page)), page, layout.pageCount,
        )
        assertNull(restored.locator)
        assertTrue(restored.state.preserveSavedRaw)
        assertNull(restored.state.writable)

        val laidOut = restored.state.initialLayoutApplied(layout, target, true)
        assertTrue(laidOut.preserveSavedRaw)
        assertNull(laidOut.displayed)
        assertNull(laidOut.writable)

        val displayed = laidOut.pageShown(shown, true)
        assertFalse(displayed.preserveSavedRaw)
        assertEquals(shown, displayed.writable)
        assertEquals(target.copy(charOffset = 0), displayed.writable?.locator)
    }

    @Test fun passiveLayoutAfterMissingHrefKeepsRawEvenForResolvableTarget() {
        val layout = restoreLayout()
        val saved = ReaderLocator.Epub("removed.xhtml", 9, 14)
        val restored = restore(saved.encode(), page = 1, chapter = null)
        val target = ReaderLocator.Epub(layout.chapterHref, 7, 2)
        val page = requireNotNull(EpubPageIndex.pageForLocator(layout, target))
        val shown = EpubVisibleProgress(
            requireNotNull(EpubPageIndex.locatorForPage(layout, page)), page, layout.pageCount,
        )

        val state = restored.state.initialLayoutApplied(layout, target, false).pageShown(shown, false)
        assertEquals(shown, state.displayed)
        assertTrue(state.preserveSavedRaw)
        assertNull(state.writable)
    }

    @Test fun validHrefRestoresResolvedChapterAndLocator() {
        val saved = ReaderLocator.Epub("chapter7.xhtml#anchor", 9, 14)
        val restored = EpubProgressRestore.from(saved.encode(), saved, 4) { href ->
            assertEquals(saved.chapterHref, href)
            7
        }
        assertEquals(7, restored.chapterIndex)
        assertEquals(4, restored.page)
        assertEquals(saved, restored.locator)
        assertFalse(restored.state.preserveSavedRaw)
        val shown = visible("chapter7.xhtml", 4)
        assertEquals(shown, restored.state.pageShown(shown, false).writable)
    }

    @Test fun automaticRepaginationDoesNotReleaseFailedRestoration() {
        val state = restore("").state.pageShown(visible(page = 2), false)
            .pageShown(visible(page = 1, pages = 9), false)
        assertEquals(1, state.displayed?.page)
        assertTrue(state.preserveSavedRaw)
        assertNull(state.writable)
    }

    @Test fun userNoOpAtSamePageKeepsDiagnosticRaw() {
        val shown = visible()
        val state = restore("").state.pageShown(shown, false).pageShown(shown, true)
        assertTrue(state.preserveSavedRaw)
        assertNull(state.writable)
    }

    @Test fun userAnchorWithinSameVisiblePageKeepsDiagnosticRaw() {
        val shown = visible()
        val samePage = shown.copy(locator = shown.locator.copy(charOffset = 120))
        val state = restore("").state.pageShown(shown, false).pageShown(samePage, true)
        assertNull(state.writable)
    }

    @Test fun actualUserTurnReleasesGuardAtNewLaidOutPage() {
        val next = visible(page = 3)
        val state = restore("").state.pageShown(visible(), false).pageShown(next, true)
        assertFalse(state.preserveSavedRaw)
        assertEquals(next, state.writable)
    }

    @Test fun actualUserChapterNavigationReleasesGuard() {
        val target = visible("chapter1.xhtml", page = 0)
        val state = restore("").state.pageShown(visible(), false).pageShown(target, true)
        assertEquals(target, state.writable)
    }

    @Test fun explicitUserNavigationBeforeFirstLayoutCanEstablishPosition() {
        val target = visible("chapter1.xhtml", page = 0)
        assertEquals(target, restore("").state.pageShown(target, true).writable)
    }

    @Test fun pendingOrEmptyTargetDoesNotReplaceVisibleBackSnapshot() {
        val shown = visible()
        val state = EpubProgressState().pageShown(shown, false)
        val notLaidOut = visible("chapter1.xhtml", page = 0, pages = 0)
        assertSame(state, state.pageShown(notLaidOut, true))
        assertEquals(shown, state.writable)
        val applied = state.pageShown(notLaidOut.copy(pages = 6), true)
        assertEquals("chapter1.xhtml", applied.writable?.locator?.chapterHref)
        assertEquals(shown, state.writable)
    }

    @Test fun pendingOrInvalidTargetDoesNotReleaseDiagnosticGuard() {
        val state = restore("").state.pageShown(visible(), false)
        listOf(visible(page = -1), visible(page = 12), visible(page = 0, pages = 0)).forEach { target ->
            assertSame(state, state.pageShown(target, true))
            assertNull(state.writable)
        }
    }

    @Test fun validHrefButMissingBlockPreservesRawAfterFallbackAndExitReads() {
        val saved = ReaderLocator.Epub("chapter0.xhtml", Int.MAX_VALUE)
        assertNull(EpubPageIndex.pageForLocator(restoreLayout(), saved))
        val state = missingBlockFallback()
        assertTrue(state.preserveSavedRaw)
        assertEquals(0, state.displayed?.page)
        repeat(3) { assertNull(state.writable) } // 自动保存、Back、ON_STOP 均沿用同一门禁。
    }

    @Test fun userNoOpAfterMissingBlockFallbackDoesNotReleaseRaw() {
        val state = missingBlockFallback().pageShown(visible(page = 0, pages = 2), true)
        assertTrue(state.preserveSavedRaw)
        assertNull(state.writable)
    }

    @Test fun automaticReflowAfterMissingBlockFallbackDoesNotReleaseRaw() {
        val state = missingBlockFallback().initialLayoutApplied(restoreLayout(), null, false)
            .pageShown(visible(page = 1, pages = 2), false)
        assertTrue(state.preserveSavedRaw)
        assertEquals(1, state.displayed?.page)
        assertNull(state.writable)
    }

    @Test fun actualUserTurnAfterMissingBlockFallbackReleasesRaw() {
        val next = visible(page = 1, pages = 2)
        val state = missingBlockFallback().pageShown(next, true)
        assertFalse(state.preserveSavedRaw)
        assertEquals(next, state.writable)
    }

    @Test fun validMappedBlockUsesOriginalIndexAndNormalAutomaticSave() {
        val saved = ReaderLocator.Epub("chapter0.xhtml", 7, 4)
        val restored = restore(saved.encode(), page = 0)
        val layout = restoreLayout()
        assertEquals(1, EpubPageIndex.pageForLocator(layout, saved))
        val state = restored.state.initialLayoutApplied(layout, restored.locator, false)
        assertSame(restored.state, state)
        val shown = visible(page = 1, pages = 2)
        assertEquals(shown, state.pageShown(shown, false).writable)
    }

    @Test fun oversizedOffsetCanDisplayLastLineButPreservesRaw() {
        val saved = ReaderLocator.Epub("chapter0.xhtml", 7, Int.MAX_VALUE)
        val restored = restore(saved.encode(), page = 0)
        val layout = restoreLayout()
        assertEquals(1, EpubPageIndex.pageForLocator(layout, saved)) // 原显示策略仍可近似到末行。
        val state = restored.state.initialLayoutApplied(layout, restored.locator, false)
            .pageShown(visible(page = 1, pages = 2), false)
        assertTrue(state.preserveSavedRaw)
        assertNull(state.writable)
        assertNull(state.pageShown(visible(page = 1, pages = 2), true).writable)
        assertEquals(0, state.pageShown(visible(page = 0, pages = 2), true).writable?.page)
    }

    @Test fun offsetAtTextEndRemainsAValidRestoration() {
        val saved = ReaderLocator.Epub("chapter0.xhtml", 7, 8)
        val restored = restore(saved.encode(), page = 0)
        val state = restored.state.initialLayoutApplied(restoreLayout(), restored.locator, false)
        assertSame(restored.state, state)
        assertFalse(state.preserveSavedRaw)
    }

    @Test fun explicitUserRequestRetainsExistingApproximateNavigationRules() {
        val saved = ReaderLocator.Epub("chapter0.xhtml", Int.MAX_VALUE)
        val restored = restore(saved.encode(), page = 0)
        val state = restored.state.initialLayoutApplied(restoreLayout(), restored.locator, true)
        assertSame(restored.state, state)
        assertFalse(state.preserveSavedRaw)
    }

    @Test fun measuredBlockWithoutVisibleSliceStillFailsInitialRestoration() {
        val saved = ReaderLocator.Epub("chapter0.xhtml", 7)
        val restored = restore(saved.encode(), page = 0)
        val layout = restoreLayout().let { it.copy(pages = listOf(it.pages[0].copy(slices = emptyList()))) }
        val state = restored.state.initialLayoutApplied(layout, restored.locator, false)
            .pageShown(visible(page = 0, pages = 1), false)
        assertTrue(state.preserveSavedRaw)
        assertNull(state.writable)
    }

    @Test fun laterAutomaticLayoutDoesNotReinstateReleasedGuard() {
        val moved = restore("").state.pageShown(visible(), false).pageShown(visible(page = 3), true)
        val repaginated = visible(page = 4, pages = 15)
        assertEquals(repaginated, moved.pageShown(repaginated, false).writable)
    }

    @Test fun visibleSnapshotCarriesBookFractionWithLocator() {
        assertNull(visible(page = 2, pages = 12).bookFraction)
        val shown = visible(page = 2, pages = 12, bookFraction = 0.375)
        val writable = EpubProgressState().pageShown(shown, false).writable!!
        assertEquals(shown.locator, writable.locator)
        assertEquals(0.375, writable.bookFraction!!, 0.0)
    }

    @Test fun rawGuardKeepsDisplayedBookFractionWithItsLocator() {
        val old = visible(page = 2, pages = 12, bookFraction = 0.25)
        val state = EpubProgressState.restored("broken", null).pageShown(old, false)
        assertTrue(state.preserveSavedRaw)
        assertNull(state.writable)
        assertEquals(old.locator, state.displayed!!.locator)
        assertEquals(0.25, state.displayed!!.bookFraction!!, 0.0)

        val next = visible("chapter1.xhtml", page = 0, pages = 1, bookFraction = 0.5)
        val released = state.pageShown(next, true)
        assertFalse(released.preserveSavedRaw)
        assertEquals(next.locator, released.writable!!.locator)
        assertEquals(0.5, released.writable!!.bookFraction!!, 0.0)
    }

    @Test fun pendingTargetPageKeepsPreviousBookFractionSnapshot() {
        val old = visible(page = 2, pages = 12, bookFraction = 0.25)
        val state = EpubProgressState().pageShown(old, false)
        val pending = visible("chapter1.xhtml", page = 0, pages = 0, bookFraction = 0.75)
        assertSame(state, state.pageShown(pending, true))
        val invalidPage = visible("chapter1.xhtml", page = 12, pages = 12, bookFraction = 0.75)
        assertSame(state, state.pageShown(invalidPage, true))
        assertEquals(old.locator, state.displayed!!.locator)
        assertEquals(0.25, state.displayed!!.bookFraction!!, 0.0)
    }

    @Test fun savedBookEndKeepsFractionWhileAutomaticReflowMovesPosition() {
        val opened = EpubProgressState.restored("saved", ReaderLocator.Epub("chapter0.xhtml", 2, 80), 1.0)
        assertTrue(opened.bookEnded)
        val repaginated = visible(page = 5, pages = 20, bookFraction = 0.42)
        val reflowed = opened.pageShown(repaginated, false)
        assertTrue(reflowed.bookEnded)
        assertEquals(1.0, reflowed.writable!!.bookFraction!!, 0.0)
        // 位置必须跟着新布局走，钉住的只有「整本已读完」这件事。
        assertEquals(repaginated.locator, reflowed.writable!!.locator)
        assertEquals(5, reflowed.writable!!.page)
    }

    @Test fun finishingThisSessionSurvivesLaterAutomaticReflow() {
        val opened = EpubProgressState.restored("saved", ReaderLocator.Epub("chapter0.xhtml", 2, 80), 0.5)
        assertFalse(opened.bookEnded)
        val finished = opened.pageShown(visible(page = 11, pages = 12, bookFraction = 1.0), true)
        assertTrue(finished.bookEnded)
        assertEquals(1.0, finished.writable!!.bookFraction!!, 0.0)
        // 当次读完后再改字号：位置跟着重排，比例不能被章内页数算回 0.93。
        val reflowed = finished.pageShown(visible(page = 14, pages = 19, bookFraction = 0.93), false)
        assertTrue(reflowed.bookEnded)
        assertEquals(1.0, reflowed.writable!!.bookFraction!!, 0.0)
        assertEquals(14, reflowed.writable!!.page)
    }

    @Test fun userBacktrackReleasesBookEndAndAutomaticReflowDoesNotRestoreIt() {
        val finished = EpubProgressState(bookEnded = true)
            .pageShown(visible(page = 10, pages = 12, bookFraction = 1.0), true)
        assertTrue(finished.bookEnded)
        val back = finished.pageShown(visible(page = 3, pages = 12, bookFraction = 0.25), true)
        assertFalse(back.bookEnded)
        assertEquals(0.25, back.writable!!.bookFraction!!, 0.0)
        // 回读之后的自动重排不许把端点复活。
        val reflowed = back.pageShown(visible(page = 4, pages = 14, bookFraction = 0.3), false)
        assertFalse(reflowed.bookEnded)
        assertEquals(0.3, reflowed.writable!!.bookFraction!!, 0.0)
    }

    @Test fun savedPartialProgressIsNotPinned() {
        val opened = EpubProgressState.restored("saved", ReaderLocator.Epub("chapter0.xhtml", 1, 10), 0.5)
        assertFalse(opened.bookEnded)
        val reflowed = opened.pageShown(visible(bookFraction = 0.55), false)
        assertEquals(0.55, reflowed.writable!!.bookFraction!!, 0.0)
    }

    @Test fun savedBookEndKeepsBrokenLocatorGuardAndShowsRealPosition() {
        val opened = EpubProgressState.restored("broken-locator", null, 1.0)
        assertTrue(opened.bookEnded)
        assertTrue(opened.preserveSavedRaw)
        val fallback = opened.pageShown(visible(page = 0, pages = 3, bookFraction = 0.05), false)
        assertTrue(fallback.preserveSavedRaw)
        assertNull(fallback.writable)
        // 兜底位置照实显示，不冒充 100%。
        assertEquals(0.05, fallback.displayed!!.bookFraction!!, 0.0)
        // 用户第一次真正移动位置：按当前位置落库，不被已读完的旧端点绑住。
        val adopted = fallback.pageShown(visible(page = 1, pages = 3, bookFraction = 0.4), true)
        assertFalse(adopted.preserveSavedRaw)
        assertFalse(adopted.bookEnded)
        assertEquals(0.4, adopted.writable!!.bookFraction!!, 0.0)
    }

    @Test fun explicitJumpAwayFromSavedEndDropsTheEndpoint() {
        val opened = EpubProgressState.restored("saved", ReaderLocator.Epub("chapter0.xhtml", 2, 80), 1.0)
        val jumped = opened.pageShown(visible("chapter3.xhtml", page = 0, pages = 4, bookFraction = 0.12), true)
        assertFalse(jumped.bookEnded)
        assertEquals(0.12, jumped.writable!!.bookFraction!!, 0.0)
        val reflowed = jumped.pageShown(visible("chapter3.xhtml", page = 0, pages = 6, bookFraction = 0.1), false)
        assertFalse(reflowed.bookEnded)
        assertEquals(0.1, reflowed.writable!!.bookFraction!!, 0.0)
    }

    @Test fun rereadingToTheEndPinsAgain() {
        val back = EpubProgressState.restored("saved", ReaderLocator.Epub("chapter0.xhtml", 2, 80), 1.0)
            .pageShown(visible(page = 0, pages = 12, bookFraction = 0.0), true)
        assertFalse(back.bookEnded)
        val finished = back.pageShown(visible(page = 11, pages = 12, bookFraction = 1.0), true)
        assertTrue(finished.bookEnded)
        val reflowed = finished.pageShown(visible(page = 8, pages = 16, bookFraction = 0.95), false)
        assertEquals(1.0, reflowed.writable!!.bookFraction!!, 0.0)
    }

    @Test fun restoreCarriesSavedBookFractionIntoTheState() {
        val locator = ReaderLocator.Epub("chapter0.xhtml", 0, 0)
        val ended = EpubProgressRestore.from(locator.encode(), locator, savedPage = 3, savedBookFraction = 1.0) { 0 }
        assertTrue(ended.state.bookEnded)
        val partial = EpubProgressRestore.from(locator.encode(), locator, savedPage = 3, savedBookFraction = 0.6) { 0 }
        assertFalse(partial.state.bookEnded)
        val missing = EpubProgressRestore.from(locator.encode(), locator, savedPage = 3) { 0 }
        assertFalse(missing.state.bookEnded)
    }

    @Test fun forwardTurnFromPinnedEndKeepsTheEndpoint() {
        // 读完经自动重排停在非末页：1.0 已落库，当页真实比例只有 0.42。
        val pinned = EpubProgressState.restored("saved", ReaderLocator.Epub("chapter0.xhtml", 2, 80), 1.0)
            .pageShown(visible(page = 5, pages = 12, bookFraction = 0.42), false)
        assertTrue(pinned.bookEnded)
        assertEquals(1.0, pinned.writable!!.bookFraction!!, 0.0)
        // 同章向前是继续读，不是回读：端点与 1.0 都必须留住。
        val forward = pinned.pageShown(visible(page = 6, pages = 12, bookFraction = 0.5), true)
        assertTrue(forward.bookEnded)
        assertEquals(6, forward.writable!!.page)
        assertEquals(1.0, forward.writable!!.bookFraction!!, 0.0)
        // 再退回才取消。
        val back = forward.pageShown(visible(page = 4, pages = 12, bookFraction = 0.33), true)
        assertFalse(back.bookEnded)
        assertEquals(0.33, back.writable!!.bookFraction!!, 0.0)
    }

    @Test fun syntheticEmptyChapterPageIsSavableAndEndsTheBook() {
        // 0 页末章在 UI 合成 1 页：page=0/pages=1 必须能落库，并且算读完。
        val state = EpubProgressState()
            .pageShown(visible(page = 0, pages = 1, bookFraction = 1.0), userInitiated = true)
        assertTrue(state.bookEnded)
        assertEquals(1, state.writable!!.pages)
        assertEquals(0, state.writable!!.page)
        assertEquals(1.0, state.writable!!.bookFraction!!, 0.0)
    }

    @Test fun openingDirectlyIntoEmptyChapterKeepsSavedRawGuard() {
        // 直接打开 0 页末章（旧位置落在该章、旧 book_fraction=0.9）：布局里没有任何块，
        // 恢复无法核验 locator → 既有守卫保留数据库原文，不冒充已保存。
        // 这就是「重开空末章不会自动保存/不刷新最近阅读」的当前语义，不是本轮缺口。
        val saved = ReaderLocator.Epub("chapter-last.xhtml", 0, 0)
        val restored = EpubProgressRestore.from(
            rawLocator = saved.encode(),
            savedLocator = saved,
            savedPage = 0,
            savedBookFraction = 0.9,
        ) { 2 }
        assertFalse(restored.state.preserveSavedRaw) // 第一阶段只要求 href 能解析。
        val empty = EpubChapterLayout(
            chapterHref = "chapter-last.xhtml",
            chapterTitle = null,
            config = EpubLayoutConfig(320, 640),
            measuredBlocks = emptyList(),
            pages = emptyList(),
        )
        val state = restored.state.initialLayoutApplied(empty, restored.locator, userInitiated = false)
        assertTrue(state.preserveSavedRaw)
        assertNull(state.writable)

        // 位置照实显示：末章 0 页 = 1.0（既不是旧值 0.9，也不是未落库的「阅读中」），但写不出去。
        val shown = state.pageShown(
            EpubVisibleProgress(requireNotNull(restored.locator), page = 0, pages = 1, bookFraction = 1.0),
            userInitiated = false,
        )
        assertNull(shown.writable)
        assertTrue(shown.preserveSavedRaw)
        assertTrue(shown.bookEnded)
        assertEquals(1, shown.displayed!!.pages)
    }

    @Test fun navigatingIntoEmptyLastChapterWritesSyntheticEnd() {
        // 正文路径：读者停在第二章第一页（0.5），点「下一页」跨进 0 页末章。
        val reading = EpubProgressState()
            .pageShown(visible("ch2.xhtml", page = 0, pages = 2, bookFraction = 0.5), userInitiated = true)
        assertEquals("ch2.xhtml", reading.displayed!!.locator.chapterHref)
        assertFalse(reading.bookEnded)

        // 排版空末章并交付：userInitiated=true 时 initialLayoutApplied 原样返回，不动守卫。
        val empty = EpubChapterLayout(
            chapterHref = "ch3.xhtml",
            chapterTitle = null,
            config = EpubLayoutConfig(320, 640),
            measuredBlocks = emptyList(),
            pages = emptyList(),
        )
        val laidOut = reading.initialLayoutApplied(empty, requestedLocator = null, userInitiated = true)
        assertSame(reading, laidOut)

        // UI 合成页（page=0/pages=1）配 0 页末章的真实比例 1.0：必须落库，而不是只显示。
        val written = laidOut.pageShown(
            EpubVisibleProgress(ReaderLocator.Epub("ch3.xhtml", 0, 0), page = 0, pages = 1, bookFraction = 1.0),
            userInitiated = true,
        )
        assertFalse(written.preserveSavedRaw)
        assertTrue(written.bookEnded)
        val writable = requireNotNull(written.writable)
        assertEquals(1.0, writable.bookFraction!!, 0.0)
        assertEquals(0, writable.page)
        assertEquals(1, writable.pages)
        assertEquals("ch3.xhtml", writable.locator.chapterHref)
    }

    @Test fun syntheticOnePageSnapshotCountsAsFinishedOnTheShelf() {
        // 落库形态：page=0 / total=1 / book_fraction=1.0（0 页末章的合成页）。
        // total<=1 的旧口径只用于 TEXT/PDF；EPUB 必须由 bookFraction 决定完成态。
        val snapshot = ProgressSnapshot(
            bookId = 1L,
            locatorJson = ReaderLocator.Epub("chapter2.xhtml", 0, 0).encode(),
            page = 0,
            totalPages = 1,
            percent = 0.0,
            bookFraction = 1.0,
        )
        assertTrue(snapshot.hasProgress())
        assertTrue(snapshot.isFinished())
        assertEquals("已读 100%", snapshot.percentLabel())
    }

    @Test fun zeroPageProgressIsStillRejected() {
        // 合成页是 UI 的责任（pages=1）；真拿 0 页进来仍然不能覆盖已有进度。
        val state = EpubProgressState().pageShown(visible(page = 0, pages = 0, bookFraction = 1.0), true)
        assertNull(state.displayed)
        assertFalse(state.bookEnded)
        assertNull(state.writable)
    }

    @Test fun samePageTapKeepsTheEndpoint() {
        val pinned = EpubProgressState.restored("saved", ReaderLocator.Epub("chapter0.xhtml", 2, 80), 1.0)
            .pageShown(visible(page = 5, pages = 12, bookFraction = 0.42), false)
        // 正文/底栏的原地点击：页码没变，同样属于继续读。
        val tapped = pinned.pageShown(visible(page = 5, pages = 12, bookFraction = 0.4), true)
        assertTrue(tapped.bookEnded)
        assertEquals(5, tapped.writable!!.page)
        assertEquals(1.0, tapped.writable!!.bookFraction!!, 0.0)
    }
}

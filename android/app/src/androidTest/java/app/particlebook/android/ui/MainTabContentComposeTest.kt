package app.particlebook.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Android draw/PixelCopy still runs while the Compose animation clock is frozen. */
@RunWith(AndroidJUnit4::class)
class MainTabContentComposeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun ordinarySwitchesPaintEveryFrameAndMirrorInRtl() {
        val pager = installPager()
        for (direction in LayoutDirection.entries) {
            pager.setDirection(direction)
            pager.select(1)
            var sawMovingFrame = false
            pager.settle(1) { frame ->
                val leaving = frame.pages[0]?.let {
                    Rect(max(it.left, frame.viewport.left), max(it.top, frame.viewport.top),
                        min(it.right, frame.viewport.right), min(it.bottom, frame.viewport.bottom))
                }
                if (leaving != null && leaving.width > 1f && leaving.width < frame.viewport.width - 1f) {
                    sawMovingFrame = true
                    val delta = leaving.center.x - frame.viewport.center.x
                    assertTrue(frame.description, if (direction == LayoutDirection.Ltr) delta < 0f else delta > 0f)
                }
            }
            assertTrue("No actual moving frame observed in $direction", sawMovingFrame)
            for (target in listOf(2, 0, 2, 0)) {
                pager.select(target)
                pager.settle(target)
            }
        }
    }

    @Test
    fun rapidRetargetReversalAndReducedMotionKeepPaintingLatestPage() {
        val pager = installPager()
        for (direction in LayoutDirection.entries) {
            pager.setDirection(direction)
            pager.select(1)
            repeat(4) { pager.step() }
            val interrupted = pager.capture()
            assertTrue("Retarget must interrupt an actual slide:\n${interrupted.description}",
                !interrupted.pixels.isSolid(PAGE_COLORS[0]) && !interrupted.pixels.isSolid(PAGE_COLORS[1]))
            pager.select(2)
            repeat(2) { pager.step() }
            pager.select(0)
            pager.settle(0)
            pager.select(1)
            repeat(4) { pager.step() }
            pager.select(0)
            pager.settle(0)

            pager.select(2)
            repeat(4) { pager.step() }
            val beforeSnap = pager.capture()
            assertTrue("reduceMotion must interrupt an unfinished slide:\n${beforeSnap.description}",
                !beforeSnap.pixels.isSolid(PAGE_COLORS[2]))
            val beforeReduction = compose.mainClock.currentTime
            compose.runOnIdle { pager.reduced.value = true }
            // One recomposition frame plus one effect/layout frame; no spring-duration wait.
            repeat(2) { pager.step() }
            pager.capture().pixels.assertSolid(PAGE_COLORS[2])
            assertEquals(32L, compose.mainClock.currentTime - beforeReduction)
            pager.select(2) // An equal assignment must not start another transition.
            repeat(3) { pager.step().pixels.assertSolid(PAGE_COLORS[2]) }
            compose.runOnIdle { pager.reduced.value = false }
            repeat(2) { pager.step().pixels.assertSolid(PAGE_COLORS[2]) }
            pager.select(0)
            pager.settle(0)
        }
    }

    @Test
    fun saveableTextAndScrollSurviveActualPagerPageDisposal() {
        val target = mutableStateOf(0)
        val probe = PageProbe()
        freezeClock()
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            Box(Modifier.size(240.dp, 320.dp)) {
                MainTabContent(target.value, holder, reduceMotion = true) { StatePage(it, probe) }
            }
        }
        commitFrames()
        val original = compose.runOnIdle { probe.identities.getValue(0) }
        for (page in 0..2) {
            compose.runOnIdle { target.value = page }
            commitFrames()
            compose.onNodeWithTag("input-$page").performTextReplacement("query-$page")
            compose.onNodeWithTag("list-$page").performScrollToIndex(10 + page)
            commitFrames()
            assertSavedPage(page, probe)
        }
        compose.runOnIdle { assertTrue("Page 0 never left composition", probe.disposals[0] > 0) }
        for (page in 0..2) {
            compose.runOnIdle { target.value = page }
            commitFrames()
            assertSavedPage(page, probe)
        }
        compose.runOnIdle { target.value = 0 }
        commitFrames()
        compose.runOnIdle { assertNotSame("Expected a restored composition", original, probe.identities[0]) }
    }

    @Test
    fun realAppShellMovesRememberedContentBetweenRailAndCapsule() {
        val landscape = mutableStateOf(false)
        val probe = PageProbe()
        freezeClock()
        compose.setContent {
            MaterialTheme {
                val snackbar = remember { SnackbarHostState() }
                Box(Modifier.size(300.dp, 400.dp)) {
                    AppShell(
                        compactLandscape = landscape.value, tabIndex = 0, reduceMotion = true,
                        onTabSelected = {}, snackbarHostState = snackbar, selectionMode = false,
                        canDelete = false, onDelete = {}, onBookInfo = null,
                    ) { StatePage(it, probe) }
                }
            }
        }
        commitFrames()
        compose.onNodeWithTag("input-0").performTextReplacement("query-0")
        compose.onNodeWithTag("list-0").performScrollToIndex(10)
        commitFrames()
        val identity = compose.runOnIdle { probe.identities.getValue(0) }
        val disposals = compose.runOnIdle { probe.disposals[0] }
        for (value in listOf(true, false, true, false)) {
            compose.runOnIdle { landscape.value = value }
            commitFrames()
            assertSavedPage(0, probe)
            compose.runOnIdle {
                assertSame("AppShell rebuilt page when landscape=$value", identity, probe.identities[0])
                assertEquals("Page disposed during layout migration", disposals, probe.disposals[0])
            }
        }
    }

    @Test
    fun shownStaggeredCardRestoresWithoutReplayingItsEntrance() {
        val card = installCard()
        var opaque = false
        for (frame in 0 until MAX_FRAMES) {
            nextFrame()
            if (capturePixels(CARD_VIEWPORT, "initial entrance").isSolid(Color.Green)) {
                opaque = true
                break
            }
        }
        assertTrue("StaggeredAppear never became opaque", opaque)
        card.dispose()
        compose.runOnIdle { card.shown.value = true }
        nextFrame()
        repeat(4) {
            capturePixels(CARD_VIEWPORT, "restored shown card").assertSolid(Color.Green)
            nextFrame()
        }
    }

    @Test
    fun cardDisposedDuringDelayRestoresOpaqueWhenEntranceIsDisabled() {
        val card = installCard()
        for (reduceOnRestore in listOf(true, false)) {
            // Each path must restore its own saved appeared=false, never the first path's true.
            compose.runOnIdle {
                card.stateKey.value = "pending-$reduceOnRestore"
                card.index.value = 7
                card.reduced.value = false
                card.shown.value = true
            }
            val start = compose.mainClock.currentTime
            repeat(3) { nextFrame() }
            assertTrue(compose.mainClock.currentTime - start < Motion.staggerDelay(7))
            capturePixels(CARD_VIEWPORT, "inside initial delay").assertSolid(GAP_COLOR)
            card.dispose()
            val beforeRestore = compose.mainClock.currentTime
            compose.runOnIdle {
                card.reduced.value = reduceOnRestore
                card.index.value = if (reduceOnRestore) 7 else 8
                card.shown.value = true
            }
            val label = "restore reduced=$reduceOnRestore index=${card.index.value}"
            nextFrame()
            capturePixels(CARD_VIEWPORT, label).assertSolid(Color.Green)
            assertEquals(16L, compose.mainClock.currentTime - beforeRestore)
            repeat(3) {
                nextFrame()
                capturePixels(CARD_VIEWPORT, label).assertSolid(Color.Green)
            }
            card.dispose()
        }
    }

    private fun freezeClock() { compose.mainClock.autoAdvance = false }

    private fun nextFrame() {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle() // Android draw is driven by Choreographer, not MainTestClock.
    }

    private fun commitFrames() { repeat(4) { nextFrame() } }

    private fun installPager(): PagerFixture {
        val fixture = PagerFixture()
        freezeClock()
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            CompositionLocalProvider(LocalLayoutDirection provides fixture.direction.value) {
                Box(Modifier.size(240.dp, 320.dp).background(GAP_COLOR).testTag(VIEWPORT)) {
                    MainTabContent(fixture.target.value, holder, fixture.reduced.value) { page ->
                        Box(Modifier.fillMaxSize().background(PAGE_COLORS[page]).testTag("page-$page"))
                    }
                }
            }
        }
        fixture.capture() // Include the first committed draw, before any animation frames.
        return fixture
    }

    private inner class PagerFixture {
        val target = mutableStateOf(0)
        val reduced = mutableStateOf(false)
        val direction = mutableStateOf(LayoutDirection.Ltr)
        private val recent = ArrayDeque<String>()

        fun select(page: Int) { compose.runOnIdle { target.value = page } }

        fun setDirection(value: LayoutDirection) {
            compose.runOnIdle { direction.value = value }
            repeat(2) { step() }
        }

        fun step(): Frame { nextFrame(); return capture() }

        fun capture(): Frame {
            compose.waitForIdle()
            val viewport = compose.onNodeWithTag(VIEWPORT).fetchSemanticsNode().boundsInRoot
            val pages = (0..2).mapNotNull { page ->
                compose.onAllNodesWithTag("page-$page", useUnmergedTree = true)
                    .fetchSemanticsNodes().singleOrNull()?.boundsInRoot?.let { page to it }
            }.toMap()
            val label = "t=${compose.mainClock.currentTime} target=${target.value} reduced=${reduced.value} ${direction.value} viewport=$viewport pages=$pages"
            recent.addLast(label)
            if (recent.size > 12) recent.removeFirst()
            val trace = recent.joinToString("\n")
            val pixels = capturePixels(VIEWPORT, trace)
            val frame = Frame(viewport, pages, pixels, trace)
            frame.assertCovered()
            return frame
        }

        fun settle(page: Int, observe: (Frame) -> Unit = {}) {
            var solidFrames = 0
            repeat(MAX_FRAMES) { index ->
                val frame = step()
                observe(frame)
                solidFrames = if (frame.pixels.isSolid(PAGE_COLORS[page])) solidFrames + 1 else 0
                if (index >= 3 && solidFrames >= 3) return
            }
            fail("Page $page did not settle in $MAX_FRAMES frames:\n${recent.joinToString("\n")}")
        }
    }

    private data class Frame(
        val viewport: Rect, val pages: Map<Int, Rect>, val pixels: Pixels, val description: String,
    ) {
        fun assertCovered() {
            assertTrue(description, viewport.width > 0f && viewport.height > 0f)
            val visible = pages.values.map {
                Rect(max(it.left, viewport.left), max(it.top, viewport.top),
                    min(it.right, viewport.right), min(it.bottom, viewport.bottom))
            }.filter { it.width > 0f && it.height > 0f }.sortedBy { it.left }
            var edge = viewport.left
            for (rect in visible) {
                assertTrue(description, rect.top <= viewport.top + 0.5f && rect.bottom >= viewport.bottom - 0.5f)
                assertTrue("Bounds gap before $rect:\n$description", rect.left <= edge + 0.5f)
                edge = max(edge, rect.right)
            }
            assertTrue("Bounds do not fill viewport:\n$description", edge >= viewport.right - 0.5f)
            // Opaque RGB primaries (including blends at a seam) sum to 255; magenta sums to 510.
            val gap = pixels.argb.indexOfFirst {
                (it ushr 24) != 255 || abs(((it shr 16) and 255) + ((it shr 8) and 255) + (it and 255) - 255) > 6
            }
            assertTrue("Unpainted/translucent pixel ${pixels.location(gap)}:\n$description", gap < 0)
        }
    }

    private fun capturePixels(tag: String, description: String): Pixels {
        compose.waitForIdle()
        val before = compose.mainClock.currentTime
        val image = compose.onNodeWithTag(tag, useUnmergedTree = true).captureToImage()
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        assertEquals("Capture advanced animation time: $description", before, compose.mainClock.currentTime)
        return Pixels(image.width, pixels, "t=$before $description")
    }

    private data class Pixels(val width: Int, val argb: IntArray, val description: String) {
        fun isSolid(color: Color): Boolean {
            val expected = color.toArgb()
            return argb.all { matches(it, expected) }
        }
        fun assertSolid(color: Color) {
            val expected = color.toArgb()
            val mismatch = argb.indexOfFirst { !matches(it, expected) }
            assertTrue("Expected $color; mismatch ${location(mismatch)}: $description", mismatch < 0)
        }
        fun location(index: Int): String = if (index < 0) "none" else "(${index % width},${index / width}) argb=${argb[index].toUInt().toString(16)}"
        private fun matches(actual: Int, expected: Int): Boolean =
            abs((actual ushr 24) - (expected ushr 24)) <= 2 &&
                abs(((actual ushr 16) and 255) - ((expected ushr 16) and 255)) <= 2 &&
                abs(((actual ushr 8) and 255) - ((expected ushr 8) and 255)) <= 2 &&
                abs((actual and 255) - (expected and 255)) <= 2
    }

    private class PageProbe {
        val disposals = IntArray(3)
        val identities = mutableMapOf<Int, Any>()
        val lists = mutableMapOf<Int, LazyListState>()
    }

    @Composable
    private fun StatePage(page: Int, probe: PageProbe) {
        var text by rememberSaveable { mutableStateOf("") }
        val list = rememberLazyListState()
        val identity = remember { Any() }
        DisposableEffect(Unit) { onDispose { probe.disposals[page]++ } }
        SideEffect { probe.identities[page] = identity; probe.lists[page] = list }
        Column(Modifier.fillMaxSize()) {
            BasicTextField(text, { text = it }, Modifier.fillMaxWidth().height(48.dp).testTag("input-$page"))
            LazyColumn(state = list, modifier = Modifier.fillMaxWidth().weight(1f).testTag("list-$page")) {
                items(count = 40, key = { it }) { BasicText("$page:$it", Modifier.height(48.dp)) }
            }
        }
    }

    private fun assertSavedPage(page: Int, probe: PageProbe) {
        compose.onNodeWithTag("input-$page").assertTextEquals("query-$page")
        compose.runOnIdle {
            val list = probe.lists.getValue(page)
            assertEquals("Page $page lost scroll index", 10 + page, list.firstVisibleItemIndex)
            assertEquals("Page $page lost scroll offset", 0, list.firstVisibleItemScrollOffset)
        }
    }

    private fun installCard(): CardFixture {
        val card = CardFixture()
        freezeClock()
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            Box(Modifier.size(96.dp).background(GAP_COLOR).testTag(CARD_VIEWPORT)) {
                if (card.shown.value) {
                    holder.SaveableStateProvider(card.stateKey.value) {
                        DisposableEffect(Unit) { onDispose { card.disposals++ } }
                        StaggeredAppear(index = card.index.value, reduceMotion = card.reduced.value) {
                            Box(Modifier.fillMaxSize().background(Color.Green))
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        return card
    }

    private inner class CardFixture {
        val shown = mutableStateOf(true)
        val reduced = mutableStateOf(false)
        val index = mutableStateOf(7)
        val stateKey = mutableStateOf("card")
        var disposals = 0
        fun dispose() {
            val before = compose.runOnIdle { disposals }
            compose.runOnIdle { shown.value = false }
            nextFrame()
            capturePixels(CARD_VIEWPORT, "disposed card").assertSolid(GAP_COLOR)
            compose.runOnIdle { assertEquals(before + 1, disposals) }
        }
    }

    private companion object {
        const val MAX_FRAMES = 120
        const val VIEWPORT = "main-tab-viewport"
        const val CARD_VIEWPORT = "staggered-card-viewport"
        val GAP_COLOR = Color.Magenta
        val PAGE_COLORS = listOf(Color.Red, Color.Green, Color.Blue)
    }
}

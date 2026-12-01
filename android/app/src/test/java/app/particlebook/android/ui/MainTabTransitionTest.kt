package app.particlebook.android.ui

import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainTabTransitionTest {
    @Test
    fun stateKeysAreStableAndDistinctPerTab() {
        assertEquals(listOf("main-tab-0", "main-tab-1", "main-tab-2"), (0..2).map(::mainTabStateKey))
        assertEquals(3, (0..2).map(::mainTabStateKey).toSet().size)
    }

    @Test
    fun fullPageScrollSpringSettlesWithoutOvershootFromRest() {
        val spec = mainTabSlideSpec()
        assertEquals(1f, spec.dampingRatio, 0f)
        assertEquals(Motion.product.spatialDefault.stiffness, spec.stiffness, 0f)
        for (width in listOf(320, 1080, 1440, 2560)) {
            for (sign in listOf(-1, 1)) {
                val target = sign * width.toFloat()
                val animation = TargetBasedAnimation(
                    animationSpec = spec,
                    typeConverter = Float.VectorConverter,
                    initialValue = 0f,
                    targetValue = target,
                )
                var time = 0L
                var previousDistance = width.toFloat()
                while (time <= animation.durationNanos + 16_000_000L) {
                    val position = animation.getValueFromNanos(time)
                    assertTrue("scroll overshot at $time", position * sign in -0.01f..(width + 0.01f))
                    val distance = abs(target - position)
                    assertTrue("scroll bounced at $time", distance <= previousDistance + 0.01f)
                    previousDistance = distance
                    time += 4_000_000L
                }
                assertEquals(target, animation.getValueFromNanos(animation.durationNanos), 0.01f)
            }
        }
    }

    // 布线守卫；真实 Compose 的中断、页面覆盖及旋转状态另由设备验收覆盖。
    @Test
    fun appShellMovesOnePageCompositionBetweenBothLayouts() {
        val appRoot = source("AppRoot.kt")
        assertEquals(1, Regex("\\bMainTabContent\\(").findAll(appRoot).count())
        assertEquals(2, Regex("movableMainTabContent\\(\\)").findAll(appRoot).count())
        assertTrue(appRoot.contains("movableContentOf"))
        assertTrue(appRoot.contains("rememberUpdatedState(content)"))
        assertFalse(appRoot.contains("app-shell-content"))
    }

    @Test
    fun pagerOwnsOffsetsAndReducedMotionUsesImmediateScroll() {
        val container = source("MainTabContent.kt")
        assertTrue(container.contains("HorizontalPager("))
        assertTrue(container.contains("userScrollEnabled = false"))
        assertTrue(container.contains("key = ::mainTabStateKey"))
        assertTrue(container.contains("SaveableStateProvider(mainTabStateKey(tab))"))
        assertTrue(container.contains("LaunchedEffect(tabIndex, reduceMotion)"))
        assertTrue(container.contains("if (reduceMotion)"))
        assertTrue(container.contains("pagerState.scrollToPage(tabIndex)"))
        assertTrue(container.contains("pagerState.animateScrollToPage(tabIndex, animationSpec = mainTabSlideSpec())"))
        assertFalse(container.contains("AnimatedContent"))
    }

    @Test
    fun destinationStateHasRootOwnersAndDoesNotReopenTheKeyboard() {
        val appRoot = source("AppRoot.kt")
        val discover = source("FindScreen.kt")
        assertTrue(appRoot.contains("viewModel = zlibSearchViewModel"))
        assertFalse(discover.contains("ZlibSearchViewModel(scope,"))
        assertTrue(discover.contains("displayedResultId != current.resultId"))
        assertTrue(source("LibraryScreen.kt").contains("if (searchActive && !selectionMode)"))
    }

    private fun source(name: String): String {
        val relative = "src/main/java/app/particlebook/android/ui/" + name
        var directory: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val current = directory ?: return@repeat
            val candidates = listOf(File(current, relative), File(current, "app/" + relative), File(current, "android/app/" + relative))
            candidates.firstOrNull(File::isFile)?.let { return it.readText() }
            directory = current.parentFile
        }
        error("Cannot locate $relative")
    }
}

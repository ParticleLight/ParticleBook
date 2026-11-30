package app.particlebook.android.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 顶栏背景的接线守卫：纯函数只能证明取色规则，证明不了 LibraryScreen 真的用了它。
 *
 * 这里只盯两个容易回归的点：
 * 1. ShelfTopBar 的 containerColor 仍必须由 shelfTopBarScrim 生成，不能回到 Color.Transparent；
 * 2. 滚动阈值必须走命名常量，不能再出现裸 24。
 */
class ShelfTopBarWiringTest {

    private fun source(relative: String): String {
        val candidates = ArrayList<File>()
        candidates += File(relative)
        candidates += File("app/" + relative)
        var dir: File? = File(System.getProperty("user.dir") ?: "").absoluteFile
        repeat(6) {
            val current = dir
            if (current != null) {
                candidates += File(current, "android/app/" + relative)
                candidates += File(current, "app/" + relative)
                candidates += File(current, relative)
                dir = current.parentFile
            }
        }
        val found = candidates.firstOrNull { it.isFile }
        assumeTrue(
            "找不到 " + relative + "（工作目录=" + System.getProperty("user.dir") + "），跳过结构守卫",
            found != null,
        )
        return found!!.readText()
    }

    private fun libraryScreen(): String =
        source("src/main/java/app/particlebook/android/ui/LibraryScreen.kt")

    @Test
    fun filterBarUsesTheSameScrimAlpha() {
        val source = libraryScreen()
        val topBar = source.substringAfter("topBar = {").substringBefore(") { innerPadding ->")

        assertTrue(
            "筛选条必须复用同一组 0↔86% 透明度，不能自己再切透明黑",
            topBar.contains("filterBarScrimAlpha"),
        )
        assertTrue(
            "搜索/横屏态必须显式使用不透明 surface，不能沿用 0.86 半透明",
            topBar.contains("searchActive -> MaterialTheme.colorScheme.surface") &&
                topBar.contains("compactLandscape -> MaterialTheme.colorScheme.surface"),
        )
    }

    @Test
    fun shelfTopBarContainerIsNotTransparentBlack() {
        val block = libraryScreen()
            .substringAfter("private fun ShelfTopBar(")
            .substringBefore("private fun ContextualTopBar")

        assertFalse(
            "ShelfTopBar 内不能出现 Color.Transparent：透明黑的 RGB 会在 M3 动画中变成灰黑",
            block.contains("Color.Transparent"),
        )
        assertTrue(
            "ShelfTopBar 的 containerColor 必须由 shelfTopBarScrim 生成",
            block.contains("shelfTopBarScrim(collapsed = collapsed"),
        )
    }

    @Test
    fun collapseThresholdUsesNamedHelper() {
        val source = libraryScreen()

        assertTrue(
            "滚动阈值必须走 shelfTopBarCollapsed，不能在 UI 里重写比较",
            source.contains("shelfTopBarCollapsed("),
        )
        assertFalse(
            "不能再出现裸 > 24，阈值只留一处定义",
            source.contains("firstVisibleItemScrollOffset > 24"),
        )
    }
}

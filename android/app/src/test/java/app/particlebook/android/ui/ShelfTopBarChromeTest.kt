package app.particlebook.android.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 书架顶栏滚动色的回归：透明端必须是「surface RGB + alpha 0」，不能是 Color.Transparent。
 *
 * M3 的 TopAppBar（实测 1.3.1 / 1.4.0 / 1.5.0 均有）会对 containerColor 做 animateColorAsState；
 * 透明黑的 RGB 是 (0,0,0)，插值中段会把顶栏压成灰黑色。这里用颜色不变量而不是模拟插值，
 * 避免绑死 Compose 内部色彩空间。
 */
class ShelfTopBarChromeTest {

    private val lightSurface = ParticleBookLightScheme.surface
    private val lightSurfaceDim = ParticleBookLightScheme.surfaceDim
    private val darkSurface = ParticleBookDarkScheme.surface
    private val darkSurfaceDim = ParticleBookDarkScheme.surfaceDim

    @Test
    fun expandedScrimKeepsSurfaceRgb() {
        val scrim = shelfTopBarScrim(collapsed = false, surface = lightSurface)

        assertEquals(lightSurface.red, scrim.red, 0f)
        assertEquals(lightSurface.green, scrim.green, 0f)
        assertEquals(lightSurface.blue, scrim.blue, 0f)
        assertEquals(0f, scrim.alpha, 0f)
    }

    @Test
    fun collapsedScrimKeepsSurfaceRgb() {
        val scrim = shelfTopBarScrim(collapsed = true, surface = lightSurface)

        assertEquals(lightSurface.red, scrim.red, 0f)
        assertEquals(lightSurface.green, scrim.green, 0f)
        assertEquals(lightSurface.blue, scrim.blue, 0f)
        // Color 的 alpha 以 8 bit 存储，0.86 会落到 219/255 ≈ 0.8588；容差按 1 个色阶给。
        assertEquals(SHELF_TOP_BAR_COLLAPSED_ALPHA, scrim.alpha, 1f / 255f)
    }

    @Test
    fun scrimRgbHoldsForLightAndDarkSchemes() {
        listOf(lightSurface, darkSurface).forEach { surface ->
            listOf(false, true).forEach { collapsed ->
                val scrim = shelfTopBarScrim(collapsed = collapsed, surface = surface)
                assertEquals(surface.red, scrim.red, 0f)
                assertEquals(surface.green, scrim.green, 0f)
                assertEquals(surface.blue, scrim.blue, 0f)
            }
        }
    }

    @Test
    fun collapsedScrimCompositesToExpectedPaperColor() {
        assertRgbNear(
            expected = Color(0xFFF9F5EE),
            actual = compositeOver(
                top = shelfTopBarScrim(collapsed = true, surface = lightSurface),
                bottom = lightSurfaceDim,
            ),
        )
        assertRgbNear(
            expected = Color(0xFF15120D),
            actual = compositeOver(
                top = shelfTopBarScrim(collapsed = true, surface = darkSurface),
                bottom = darkSurfaceDim,
            ),
        )
    }

    @Test
    fun collapseBoundaryIsTwentyFourDp() {
        assertFalse(shelfTopBarCollapsed(firstVisibleItemIndex = 0, firstVisibleItemScrollOffset = 24))
        assertTrue(shelfTopBarCollapsed(firstVisibleItemIndex = 0, firstVisibleItemScrollOffset = 25))
        assertTrue(shelfTopBarCollapsed(firstVisibleItemIndex = 1, firstVisibleItemScrollOffset = 0))
    }

    @Test
    fun expandedScrimIsInvisibleButNotTransparentBlack() {
        val scrim = shelfTopBarScrim(collapsed = false, surface = lightSurface)

        assertTrue("alpha 必须为 0，展开态才能透出底部渐变", scrim.alpha == 0f)
        assertFalse("RGB 不能是 Color.Transparent 的纯黑", scrim.red == 0f && scrim.green == 0f && scrim.blue == 0f)
    }

    /** 与 Compose 的 StraightAlpha 合成一致：top 先乘 alpha，再叠在 bottom 上。 */
    private fun compositeOver(top: Color, bottom: Color): Color {
        val alpha = top.alpha
        return Color(
            red = top.red * alpha + bottom.red * (1f - alpha),
            green = top.green * alpha + bottom.green * (1f - alpha),
            blue = top.blue * alpha + bottom.blue * (1f - alpha),
            alpha = 1f,
        )
    }

    private fun assertRgbNear(expected: Color, actual: Color) {
        assertEquals("red", expected.red * 255f, actual.red * 255f, 1f)
        assertEquals("green", expected.green * 255f, actual.green * 255f, 1f)
        assertEquals("blue", expected.blue * 255f, actual.blue * 255f, 1f)
    }
}

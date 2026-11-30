package app.particlebook.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Test

/** 底栏选中胶囊的颜色分支：浅色加深、深色保持，避免主题切换时文字对比度掉下去。 */
class NavIndicatorColorTest {
    @Test
    fun light_container_mixes_toward_primary() {
        val actual = navIndicatorColor(
            containerColor = Color(0xFFDCE6FF),
            primaryColor = Color(0xFF2563EB),
        )
        assertEquals(Color(0xFF9BBBFB), actual)
    }

    @Test
    fun dark_container_stays_unchanged() {
        val container = Color(0xFF00429B)
        val actual = navIndicatorColor(
            containerColor = container,
            primaryColor = Color(0xFFB0C6FF),
        )
        assertEquals(container, actual)
    }

    @Test
    fun dark_container_does_not_gain_luminance() {
        val container = Color(0xFF00429B)
        val actual = navIndicatorColor(
            containerColor = container,
            primaryColor = Color(0xFFB0C6FF),
        )
        assertEquals(container.luminance(), actual.luminance(), 0.0f)
    }
}

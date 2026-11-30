package app.particlebook.android.reader.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解码采样：既要不糊（解码后不小于视口），又要不 OOM（解码后不超过像素预算）。
 *
 * 只允许 2 的幂，因为 BitmapFactory 会把非 2 的幂向下取整到 2 的幂 —— 自己算准，
 * 才能保证「算出来的倍数」就是「实际解出来的倍数」。
 */
internal class ComicPageSamplingTest {

    @Test
    fun smallImageIsNotUpsampled() {
        assertEquals(1, ComicPageSampling.sampleSize(300, 400, 1080, 2400))
    }

    @Test
    fun largePageIsDownsampledToViewportResolution() {
        // 4000×6000 的扫描页在 1080×2400 屏上：降到 2000×3000 仍大于视口，再降就糊。
        assertEquals(2, ComicPageSampling.sampleSize(4000, 6000, 1080, 2400))
    }

    @Test
    fun pixelBudgetForcesExtraDownsampling() {
        // 视口下限只要求 2 倍，但 1 MP 的预算逼着继续降到 8 倍（500×750 = 375k 像素）。
        assertEquals(8, ComicPageSampling.sampleSize(4000, 6000, 1080, 2400, maxDecodePixels = 1_000_000))
    }

    @Test
    fun sampleSizeIsAlwaysPowerOfTwo() {
        val viewports = listOf(360 to 640, 1080 to 2400, 1600 to 2560, 2560 to 1600)
        val images = listOf(1200 to 1800, 2480 to 3508, 4000 to 6000, 8000 to 12000)
        for ((width, height) in images) {
            for ((viewportWidth, viewportHeight) in viewports) {
                val sample = ComicPageSampling.sampleSize(width, height, viewportWidth, viewportHeight)
                assertTrue("sample=$sample", sample > 0 && sample and (sample - 1) == 0)
            }
        }
    }

    @Test
    fun decodedSizeUsesIntegerDivisionLikeBitmapFactory() {
        assertEquals(2000, ComicPageSampling.decodedWidth(4000, 2))
        assertEquals(3000, ComicPageSampling.decodedHeight(6000, 2))
        assertEquals(4000, ComicPageSampling.decodedWidth(4000, 1))
    }

    @Test
    fun decodedPixelsDoNotOverflowInt() {
        // 50000×50000 = 2.5e9，超过 Int 上限；用 Long 才能让预算判断生效。
        assertEquals(2_500_000_000L, ComicPageSampling.decodedPixels(50000, 50000, 1))
        assertTrue(ComicPageSampling.decodedPixels(50000, 50000, 1) > Int.MAX_VALUE)
    }

    @Test
    fun invalidDimensionsFallBackToNoSampling() {
        assertEquals(1, ComicPageSampling.sampleSize(0, 6000, 1080, 2400))
        assertEquals(1, ComicPageSampling.sampleSize(4000, -1, 1080, 2400))
        assertEquals(1, ComicPageSampling.sampleSize(4000, 6000, 0, 2400))
    }
}

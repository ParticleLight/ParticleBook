package app.particlebook.android.reader.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 缩放/平移数学：锚点、边界、回弹与双击。
 *
 * 手势回调里只剩转发，所有边界都压在这里验证：捏到 0.5 要阻尼回弹、拖过头只跟 35%、
 * 双击要以点中的位置为中心（否则用户双击右下角，内容会往左上角跑）。
 */
internal class ComicZoomMathTest {

    private val fit = ComicFitSize(width = 1000f, height = 1000f)

    @Test
    fun fittedSizeContainsWholePage() {
        val portrait = ComicZoomMath.fittedSize(1000, 2000, 1000f, 1000f)
        assertEquals(500f, portrait.width, 1e-3f)
        assertEquals(1000f, portrait.height, 1e-3f)

        val landscape = ComicZoomMath.fittedSize(2000, 1000, 1000f, 1000f)
        assertEquals(1000f, landscape.width, 1e-3f)
        assertEquals(500f, landscape.height, 1e-3f)
    }

    @Test
    fun invalidImageFallsBackToViewport() {
        val size = ComicZoomMath.fittedSize(0, 0, 1080f, 2400f)
        assertEquals(1080f, size.width, 1e-3f)
        assertEquals(2400f, size.height, 1e-3f)
    }

    @Test
    fun maxOffsetIsZeroWhenContentFitsAxis() {
        assertEquals(0f, ComicZoomMath.maxOffset(contentSize = 500f, viewportSize = 1000f, scale = 2f), 1e-3f)
        assertEquals(500f, ComicZoomMath.maxOffset(contentSize = 1000f, viewportSize = 1000f, scale = 2f), 1e-3f)
    }

    @Test
    fun pinchAtCenterKeepsContentCentered() {
        val next = ComicZoomMath.transform(
            current = ComicZoom.None,
            zoomChange = 2f,
            panX = 0f,
            panY = 0f,
            centroidX = 500f,
            centroidY = 500f,
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            fit = fit,
        )

        assertEquals(2f, next.scale, 1e-3f)
        assertEquals(0f, next.offsetX, 1e-3f)
        assertEquals(0f, next.offsetY, 1e-3f)
    }

    @Test
    fun pinchOffCenterKeepsPointUnderFingers() {
        // 质心在 (750, 250)：被按住的那个内容点必须留在原地。
        val next = ComicZoomMath.transform(
            current = ComicZoom.None,
            zoomChange = 2f,
            panX = 0f,
            panY = 0f,
            centroidX = 750f,
            centroidY = 250f,
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            fit = fit,
        )

        assertEquals(-250f, next.offsetX, 1e-3f)
        assertEquals(250f, next.offsetY, 1e-3f)
    }

    @Test
    fun dragOffsetsAreClampedWithRubberBand() {
        val dragged = ComicZoomMath.transform(
            current = ComicZoom(scale = 2f),
            zoomChange = 1f,
            panX = 100f,
            panY = 0f,
            centroidX = 500f,
            centroidY = 500f,
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            fit = fit,
        )
        assertEquals(100f, dragged.offsetX, 1e-3f)

        // 超出上限 500 的部分只跟 35%：500 + (900 - 500) * 0.35 = 640。
        val overdrawn = ComicZoomMath.transform(
            current = ComicZoom(scale = 2f),
            zoomChange = 1f,
            panX = 900f,
            panY = 0f,
            centroidX = 500f,
            centroidY = 500f,
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            fit = fit,
        )
        assertEquals(640f, overdrawn.offsetX, 1e-3f)
    }

    @Test
    fun zoomingBelowOneIsDamped() {
        val next = ComicZoomMath.transform(
            current = ComicZoom.None,
            zoomChange = 0.5f,
            panX = 0f,
            panY = 0f,
            centroidX = 500f,
            centroidY = 500f,
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            fit = fit,
        )

        // 1 - (1 - 0.5) * 0.35 = 0.825：手指能拉出一点缝，但不至于把内容缩成一团。
        assertEquals(0.825f, next.scale, 1e-3f)
        assertFalse("越界不算放大态", next.isZoomed)
        assertEquals(ComicZoom.None, ComicZoomMath.settle(next, 1000f, 1000f, fit))
    }

    @Test
    fun zoomingAboveMaxIsCappedBySoftLimit() {
        val next = ComicZoomMath.transform(
            current = ComicZoom.None,
            zoomChange = 10f,
            panX = 0f,
            panY = 0f,
            centroidX = 500f,
            centroidY = 500f,
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            fit = fit,
        )
        assertEquals(4f * 1.06f, next.scale, 1e-3f)
    }

    @Test
    fun doubleTapZoomsAroundTapPoint() {
        val next = ComicZoomMath.doubleTap(
            current = ComicZoom.None,
            tapX = 750f,
            tapY = 250f,
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            fit = fit,
        )
        assertEquals(ComicZoom.DOUBLE_TAP_SCALE, next.scale, 1e-3f)
        assertEquals(-250f, next.offsetX, 1e-3f)
        assertEquals(250f, next.offsetY, 1e-3f)
    }

    @Test
    fun doubleTapWhenZoomedReturnsToNone() {
        val next = ComicZoomMath.doubleTap(
            current = ComicZoom(scale = 2f, offsetX = 100f, offsetY = 100f),
            tapX = 100f,
            tapY = 100f,
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            fit = fit,
        )
        assertEquals(ComicZoom.None, next)
    }

    @Test
    fun settleClampsScaleAndOffsets() {
        val settled = ComicZoomMath.settle(
            current = ComicZoom(scale = 9f, offsetX = 9999f, offsetY = -9999f),
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            fit = fit,
        )
        assertEquals(ComicZoom.MAX_SCALE, settled.scale, 1e-3f)
        assertEquals(1500f, settled.offsetX, 1e-3f)
        assertEquals(-1500f, settled.offsetY, 1e-3f)
    }

    @Test
    fun settleCollapsesZoomedOutStateToNone() {
        assertEquals(ComicZoom.None, ComicZoomMath.settle(ComicZoom(scale = 0.9f), 1000f, 1000f, fit))
    }

    @Test
    fun lerpInterpolatesScaleAndOffsets() {
        val mid = ComicZoomMath.lerp(ComicZoom.None, ComicZoom(scale = 2f, offsetX = 100f, offsetY = 50f), 0.5f)
        assertEquals(1.5f, mid.scale, 1e-3f)
        assertEquals(50f, mid.offsetX, 1e-3f)
        assertEquals(25f, mid.offsetY, 1e-3f)
    }

    @Test
    fun lerpReturnsEndpointsVerbatim() {
        val target = ComicZoom(scale = 2f, offsetX = 10f, offsetY = 20f)
        assertEquals(ComicZoom.None, ComicZoomMath.lerp(ComicZoom.None, target, 0f))
        assertEquals(target, ComicZoomMath.lerp(ComicZoom.None, target, 1f))
    }

    @Test
    fun isSettledUsesTolerance() {
        assertTrue(ComicZoomMath.isSettled(ComicZoom(scale = 1.0005f), ComicZoom(scale = 1f)))
        assertFalse(ComicZoomMath.isSettled(ComicZoom(scale = 2f), ComicZoom(scale = 1f)))
        assertFalse(ComicZoomMath.isSettled(ComicZoom(offsetX = 4f), ComicZoom.None))
    }

    @Test
    fun zoomedFlagIgnoresFloatNoise() {
        assertFalse("1.0000001 不该算放大，否则单指拖动会被吞掉", ComicZoom(scale = 1.0000001f).isZoomed)
        assertTrue(ComicZoom(scale = ComicZoom.DOUBLE_TAP_SCALE).isZoomed)
    }
}

package app.particlebook.android.reader.comic

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 漫画页的缩放/平移状态。
 *
 * offset 是**内容中心相对视口中心的位移**（像素），不是内容左上角的绝对坐标。
 * 这样「越界回弹」「双击以点击点为中心放大」两件事都变成「围绕视口中心算一个允许范围」，
 * 不必处理内容在视口内的对齐分支。
 */
internal data class ComicZoom(
    val scale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
) {

    /** 是否处于放大态：Pager 要据此关闭翻页手势，否则拖动会被翻页抢走。 */
    val isZoomed: Boolean get() = scale > MIN_SCALE + ZOOMED_EPSILON

    companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 4f
        const val DOUBLE_TAP_SCALE = 2f

        /** 浮点误差容差：1.0000001 不该被当成「已放大」，否则单指拖动会被吞掉、翻不动页。 */
        const val ZOOMED_EPSILON = 0.01f

        val None = ComicZoom()
    }
}

/** 内容按 contain 适配视口之后的尺寸（像素）。 */
internal data class ComicFitSize(val width: Float, val height: Float)

/**
 * 缩放相关的纯计算。
 *
 * 全部做成纯函数（当前状态 + 手势量 → 新状态）的原因：手势回调里只该有转发，
 * 而边界条件（缩到 0.9 要回弹、拖过头要橡皮筋、双击点保持不动）都是可以逐个穷举测试的数学问题。
 * 动画由调用方用 [lerp] 驱动，这里不持有任何 Android 依赖，JVM 单测可直接覆盖。
 */
internal object ComicZoomMath {

    /** 越界阻尼系数：手指把内容拖出边界时只跟 35% 的位移，松手再 [settle] 弹回。 */
    const val RUBBER_BAND = 0.35f

    private const val MAX_SCALE_SOFT = ComicZoom.MAX_SCALE * 1.06f

    /** 缩放越界时的硬下限/上限：再极端的捏合也不让内容飞出屏幕。 */
    private const val MIN_SCALE_SOFT = 0.5f

    /**
     * contain 适配：整页完整可见，宽或高总有一边贴住视口。
     * 不用 cover（裁切）：看漫画的默认诉求是先看全页，要细节用户会自己放大。
     */
    fun fittedSize(imageWidth: Int, imageHeight: Int, viewportWidth: Float, viewportHeight: Float): ComicFitSize {
        if (imageWidth <= 0 || imageHeight <= 0 || viewportWidth <= 0f || viewportHeight <= 0f) {
            return ComicFitSize(max(viewportWidth, 0f), max(viewportHeight, 0f))
        }
        val scale = min(viewportWidth / imageWidth, viewportHeight / imageHeight)
        return ComicFitSize(imageWidth * scale, imageHeight * scale)
    }

    /**
     * 某轴允许的最大位移：内容超出视口部分的一半，再大就会露出空白。
     * 该轴内容小于视口时返回 0 —— 所以 1x 时 offset 必然是 0，不需要额外约束。
     */
    fun maxOffset(contentSize: Float, viewportSize: Float, scale: Float): Float {
        val scaled = contentSize * scale
        return max(0f, (scaled - viewportSize) / 2f)
    }

    /**
     * 双指缩放 + 拖动合成一步。
     *
     * 缩放以 [centroidX]/[centroidY]（相对视口左上角，像素）为锚点：手指按住的内容点保持不动。
     * 设 c 为质心相对视口中心的坐标、k 为缩放比，锚定公式就是 offset' = c + (offset - c) * k + pan。
     */
    fun transform(
        current: ComicZoom,
        zoomChange: Float,
        panX: Float,
        panY: Float,
        centroidX: Float,
        centroidY: Float,
        viewportWidth: Float,
        viewportHeight: Float,
        fit: ComicFitSize,
    ): ComicZoom {
        val rawScale = if (zoomChange.isFinite() && zoomChange > 0f) current.scale * zoomChange else current.scale
        val newScale = dampedScale(rawScale, current.scale)
        val ratio = if (current.scale > 0f) newScale / current.scale else 1f
        val centerX = centroidX - viewportWidth / 2f
        val centerY = centroidY - viewportHeight / 2f
        val anchoredX = centerX + (current.offsetX - centerX) * ratio + panX
        val anchoredY = centerY + (current.offsetY - centerY) * ratio + panY
        return ComicZoom(
            scale = newScale,
            offsetX = rubberOffset(anchoredX, maxOffset(fit.width, viewportWidth, newScale)),
            offsetY = rubberOffset(anchoredY, maxOffset(fit.height, viewportHeight, newScale)),
        )
    }

    /**
     * 双击：未放大 → 放大到 [ComicZoom.DOUBLE_TAP_SCALE] 并让点击点居中；已放大 → 回到 1x。
     *
     * 回到 1x 时 offset 一并归零：1x 下内容不超出视口，留着旧位移只会让页偏在一角。
     */
    fun doubleTap(
        current: ComicZoom,
        tapX: Float,
        tapY: Float,
        viewportWidth: Float,
        viewportHeight: Float,
        fit: ComicFitSize,
    ): ComicZoom {
        if (current.isZoomed) return ComicZoom.None
        val target = ComicZoom.DOUBLE_TAP_SCALE
        val centerX = tapX - viewportWidth / 2f
        val centerY = tapY - viewportHeight / 2f
        // 让被点的内容点落到视口中心：把 offset' = c + (0 - c) * k 展开即 offset = -c * (k - 1)。
        val limitX = maxOffset(fit.width, viewportWidth, target)
        val limitY = maxOffset(fit.height, viewportHeight, target)
        return ComicZoom(
            scale = target,
            offsetX = (-centerX * (target - 1f)).coerceIn(-limitX, limitX),
            offsetY = (-centerY * (target - 1f)).coerceIn(-limitY, limitY),
        )
    }

    /** 松手后的目标态：缩放夹回 [ComicZoom.MIN_SCALE]..[ComicZoom.MAX_SCALE]，位移严格贴边。 */
    fun settle(current: ComicZoom, viewportWidth: Float, viewportHeight: Float, fit: ComicFitSize): ComicZoom {
        val scale = current.scale.coerceIn(ComicZoom.MIN_SCALE, ComicZoom.MAX_SCALE)
        if (scale <= ComicZoom.MIN_SCALE) return ComicZoom.None
        val limitX = maxOffset(fit.width, viewportWidth, scale)
        val limitY = maxOffset(fit.height, viewportHeight, scale)
        return ComicZoom(
            scale = scale,
            offsetX = current.offsetX.coerceIn(-limitX, limitX),
            offsetY = current.offsetY.coerceIn(-limitY, limitY),
        )
    }

    /** 回弹/双击动画的插值；scale 与位移同时插值，视觉上就是边放大边滑到位。 */
    fun lerp(from: ComicZoom, to: ComicZoom, fraction: Float): ComicZoom {
        val t = fraction.coerceIn(0f, 1f)
        if (t >= 1f) return to
        if (t <= 0f) return from
        return ComicZoom(
            scale = from.scale + (to.scale - from.scale) * t,
            offsetX = from.offsetX + (to.offsetX - from.offsetX) * t,
            offsetY = from.offsetY + (to.offsetY - from.offsetY) * t,
        )
    }

    /** 是否已经贴住目标态：到位判定统一放在这里，动画循环据此停止，避免无限 recompose。 */
    fun isSettled(current: ComicZoom, target: ComicZoom): Boolean =
        abs(current.scale - target.scale) < SCALE_EPSILON &&
            abs(current.offsetX - target.offsetX) < OFFSET_EPSILON &&
            abs(current.offsetY - target.offsetY) < OFFSET_EPSILON

    private const val SCALE_EPSILON = 1e-3f
    private const val OFFSET_EPSILON = 0.5f

    /**
     * 缩放越界阻尼：捏到 0.9 只显示 0.965、捏到 4.5 只显示 4.03 —— 有手感但不会失控。
     * 越界值本身再夹一层硬边界，防止极端手势把内容瞬间甩出屏幕。
     */
    private fun dampedScale(rawScale: Float, fallback: Float): Float {
        if (!rawScale.isFinite()) return fallback
        val damped = when {
            rawScale < ComicZoom.MIN_SCALE ->
                ComicZoom.MIN_SCALE - (ComicZoom.MIN_SCALE - rawScale) * RUBBER_BAND
            rawScale > ComicZoom.MAX_SCALE ->
                ComicZoom.MAX_SCALE + (rawScale - ComicZoom.MAX_SCALE) * RUBBER_BAND
            else -> rawScale
        }
        return damped.coerceIn(MIN_SCALE_SOFT, MAX_SCALE_SOFT)
    }

    /** 位移越界阻尼：超出 boundary 的部分只跟 [RUBBER_BAND]。 */
    private fun rubberOffset(offset: Float, limit: Float): Float {
        if (!offset.isFinite()) return 0f
        if (offset > limit) return limit + (offset - limit) * RUBBER_BAND
        if (offset < -limit) return -limit + (offset + limit) * RUBBER_BAND
        return offset
    }
}

package app.particlebook.android.reader.comic

/**
 * 解码采样计算。
 *
 * 漫画页动辄 3000×4500（13 MP，ARGB_8888 约 54 MB），直接整张贴进 Image 会同时撑爆
 * 堆和 GPU 纹理上限。BitmapFactory 的 inSampleSize 是**在解码阶段就丢像素**的唯一办法，
 * 所以采样倍数必须按「屏幕要多少」算，而不是按「图有多大」算：
 *
 * 1. 先按视口降采样，直到再降一档就会比视口还小（再降就是糊）；
 * 2. 再按像素预算继续降（视口很大而图更大的极端情况，例如横屏平板看竖版扫描页）。
 *
 * 只返回 2 的幂：BitmapFactory 对非 2 的幂会向下取整到 2 的幂，自己算准能保证「算出来的就是解出来的」。
 * 不放大：图本身比视口小就返回 1，靠 Image 的 ContentScale 撑满，比先放大再解码省内存。
 */
internal object ComicPageSampling {

    /** 单页解码后的像素预算：6 MP ≈ 24 MB ARGB_8888，足够覆盖 2K 屏，也在中端机堆容量的安全区。 */
    const val DEFAULT_MAX_DECODE_PIXELS: Int = 6_000_000

    private const val MAX_SAMPLE = 32

    fun sampleSize(
        imageWidth: Int,
        imageHeight: Int,
        viewportWidth: Int,
        viewportHeight: Int,
        maxDecodePixels: Int = DEFAULT_MAX_DECODE_PIXELS,
    ): Int {
        if (imageWidth <= 0 || imageHeight <= 0) return 1
        if (viewportWidth <= 0 || viewportHeight <= 0) return 1
        var sample = 1
        // 阶段一：视口分辨率下限。两个方向都要够，否则漫画跨页（宽）或单页（高）总有一边糊。
        while (sample < MAX_SAMPLE &&
            imageWidth / (sample * 2) >= viewportWidth &&
            imageHeight / (sample * 2) >= viewportHeight
        ) {
            sample *= 2
        }
        // 阶段二：像素预算。解码后的实际尺寸用整数除法，和 BitmapFactory 的口径一致。
        if (maxDecodePixels > 0) {
            while (sample < MAX_SAMPLE && decodedPixels(imageWidth, imageHeight, sample) > maxDecodePixels) {
                sample *= 2
            }
        }
        return sample
    }

    fun decodedWidth(imageWidth: Int, sample: Int): Int = if (sample <= 1) imageWidth else imageWidth / sample

    fun decodedHeight(imageHeight: Int, sample: Int): Int = if (sample <= 1) imageHeight else imageHeight / sample

    /** 用 Long 乘：30000×30000 的假图在 Int 上会溢出成负数，预算判断就失效了。 */
    fun decodedPixels(imageWidth: Int, imageHeight: Int, sample: Int): Long {
        val width = decodedWidth(imageWidth, sample).toLong()
        val height = decodedHeight(imageHeight, sample).toLong()
        return width * height
    }
}

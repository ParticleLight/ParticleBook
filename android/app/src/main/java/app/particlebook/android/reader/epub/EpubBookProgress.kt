package app.particlebook.android.reader.epub

/**
 * EPUB 全书进度的纯数学定义：章节等权，章内按「页末」计。
 *
 * [readFraction] 的 [chapterIndex]/[chapterCount] 是调用方映射后的主线章序号与主线章数，
 * 不是原始 spine 下标；非主线章的位置由 [EpubReaderController.bookFractionAt] 负责映射。
 * 因此本对象不读 EPUB、不依赖 Android，也不持有任何状态。
 *
 * 页末是刻意的：第 0 章第 0 页（P>1）读完时是 1/P/C，而不是 0；
 * 只有精确的末章末页返回 1.0，其余有效位置都被压到 1.0 以下的 Double 可表示值。
 */
object EpubBookProgress {

    /** 小于 1.0 的最大 Double；避免非末页因浮点舍入被当成“已读完”。 */
    private val BELOW_ONE: Double = Math.nextDown(1.0)

    /**
     * 返回 [0,1] 的全书位置；章节数为非正、章号越界、页数为负或页号越界时返回 null。
     *
     * 有效值 = (chapterIndex + (pageIndex + 1) / pageCount) / chapterCount。
     * 末章末页显式返回 1.0；所有其它有效位置严格小于 1.0。
     *
     * [pageCount] == 0 是「这一章没有可显示的页」：只有标题/分隔符，或整章没有可见正文。
     * 空章没有页号，[pageIndex] 被忽略，位置按章级裁决——末章直接算整本读完（1.0），
     * 其它章取该章起点 chapterIndex/chapterCount。这样 0 页的末章不会被永久挡在 99%，
     * 而中间的空章也不会把书误判成已读完。
     */
    fun readFraction(
        chapterIndex: Int,
        chapterCount: Int,
        pageIndex: Int,
        pageCount: Int,
    ): Double? {
        if (chapterCount <= 0) return null
        if (chapterIndex !in 0 until chapterCount) return null
        if (pageCount == 0) {
            if (chapterIndex == chapterCount - 1) return 1.0
            return (chapterIndex.toDouble() / chapterCount.toDouble()).coerceIn(0.0, BELOW_ONE)
        }
        if (pageCount < 0) return null
        if (pageIndex !in 0 until pageCount) return null
        if (chapterIndex == chapterCount - 1 && pageIndex == pageCount - 1) return 1.0

        val chapter = chapterIndex.toDouble()
        val pageProgress = (pageIndex.toDouble() + 1.0) / pageCount.toDouble()
        val raw = (chapter + pageProgress) / chapterCount.toDouble()
        return raw.coerceIn(0.0, BELOW_ONE)
    }

    /**
     * 把全书比例压成显示用整数百分比：[1.0] 才是 100，其它有限值向下取整且最多 99。
     * null、NaN、无穷和 [0,1] 之外的值返回 null。
     */
    fun wholePercent(fraction: Double?): Int? {
        if (fraction == null || !fraction.isFinite() || fraction < 0.0 || fraction > 1.0) {
            return null
        }
        if (fraction == 1.0) return 100
        // 0.29 * 100.0 在二进制 Double 里是 28.999999999999996；直接 toInt 会少 1。
        // 只吸收这种表示误差（约 1e-14），不把 28.499… 抬成 29，也不改变向下取整语义。
        val scaled = fraction * 100.0
        return Math.floor(scaled + PERCENT_EPSILON).toInt().coerceIn(0, 99)
    }

    /** 吸收 Double 乘法在整数边界上的表示误差；远小于 0.5 个百分比点。 */
    private const val PERCENT_EPSILON = 1e-9

    /**
     * 仅供旧的 Float 外观 API（EpubReaderController.percentAt、EpubPageIndex.percent）兼容。
     * 非 1.0 的值若转 Float 会舍入到 1.0f，则压到 1.0f 以下，避免旧入口提前显示 100%。
     * 新 UI/存储应直接使用 Double 的 [readFraction] 与 [wholePercent]。
     */
    internal fun legacyPercent(fraction: Double?): Float {
        if (fraction == null) return 0f
        val asFloat = fraction.toFloat()
        return if (fraction < 1.0 && asFloat >= 1.0f) Math.nextDown(1.0f) else asFloat
    }
}

package app.particlebook.android.reader.comic

/**
 * 漫画阅读器的分页纯逻辑：恢复页、页码文案、进度线比例。
 *
 * 抽成 object 而不是散在 Composable 里，是因为这三件事都能被 JVM 单测直接覆盖：
 * 进度口径错一位（0 基 vs 1 基）是最难在真机上发现的 bug，
 * 也是最容易在纯函数里一次测干净的。
 */
internal object ComicPaging {

    /**
     * 恢复上次读到的页。
     *
     * 输入的 [savedPage] 可能来自旧版本/别的包（包重新打包后页数变少），任何越界都必须夹回合法范围，
     * 否则 Pager 的 initialPage 越界会直接崩在合成期。
     */
    fun restorePage(savedPage: Int?, pageCount: Int): Int {
        if (pageCount <= 0) return 0
        if (savedPage == null) return 0
        return savedPage.coerceIn(0, pageCount - 1)
    }

    /** 顶栏页码文案：1 基，形如 "3 / 120"。 */
    fun label(pageIndex: Int, pageCount: Int): String {
        if (pageCount <= 0) return "0 / 0"
        val current = pageIndex.coerceIn(0, pageCount - 1)
        return (current + 1).toString() + " / " + pageCount
    }

    /**
     * 底部进度线用的比例（0f..1f），与 [app.particlebook.android.data.ProgressSnapshot.fraction] 同口径：
     * 第 0 页也有进度，最后一页满格。页数 <= 1 时返回 1f —— 单页书本身就是读完了。
     */
    fun fraction(pageIndex: Int, pageCount: Int): Float {
        if (pageCount <= 1) return 1f
        val current = pageIndex.coerceIn(0, pageCount - 1)
        return ((current + 1).toFloat() / pageCount.toFloat()).coerceIn(0f, 1f)
    }
}

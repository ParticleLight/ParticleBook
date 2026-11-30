package app.particlebook.android.ui

import app.particlebook.android.reader.ReaderLocator
import app.particlebook.android.reader.epub.EpubBlock
import app.particlebook.android.reader.epub.layout.EpubChapterLayout
import app.particlebook.android.reader.epub.render.EpubPageIndex

/** 已完成排版的可见页快照；切章请求排版期间仍保留上一张，避免保存尚未显示的目标。 */
internal data class EpubVisibleProgress(
    val locator: ReaderLocator.Epub,
    val page: Int,
    val pages: Int,
    /** 全书页末估算；null 表示旧数据/未知，绝不按章内 page/total 猜测。 */
    val bookFraction: Double? = null,
)

/**
 * 恢复失败时保留数据库原文；仅实际用户位置变化才允许新位置替换它。
 *
 * [bookEnded] 是「整本已到末页」的端点标记：自动重排（字号、旋转、分屏）只搬位置，
 * 不能把已经落库的 1.0 降成章内比例。只有「主动回读」才取消它：同章后退、换到别处
 * （href 变化）、恢复本就不可信（[preserveSavedRaw]）后的第一次真实移动，或没有上一页可比；
 * 同章向前翻页与原地点击都属于继续读，保持 1.0。
 */
internal data class EpubProgressState(
    val preserveSavedRaw: Boolean = false,
    val bookEnded: Boolean = false,
    val displayed: EpubVisibleProgress? = null,
) {
    val writable: EpubVisibleProgress?
        get() = displayed?.takeUnless { preserveSavedRaw }

    /** pageAt 可近似落到邻块/末行；首次恢复只有精确映射成功才允许自动覆盖原文。 */
    fun initialLayoutApplied(
        layout: EpubChapterLayout,
        requestedLocator: ReaderLocator.Epub?,
        userInitiated: Boolean,
    ): EpubProgressState {
        if (userInitiated || requestedLocator == null) return this
        val block = layout.measuredBlocks.firstOrNull { it.blockIndex == requestedLocator.blockIndex }?.block
        val textLength = when (block) {
            is EpubBlock.Paragraph -> block.text.length
            is EpubBlock.Heading -> block.text.length
            is EpubBlock.ListItem -> block.text.length
            is EpubBlock.Image -> block.alt?.length ?: 0
            is EpubBlock.Table -> block.rows.joinToString("\n") { it.joinToString(" ") }.length
            else -> 0
        }
        val restored = block != null && requestedLocator.charOffset in 0..textLength &&
            EpubPageIndex.pageForLocator(layout, requestedLocator) != null
        return if (restored) this else copy(preserveSavedRaw = true)
    }

    fun pageShown(progress: EpubVisibleProgress, userInitiated: Boolean): EpubProgressState {
        if (progress.pages <= 0 || progress.page !in 0 until progress.pages) return this
        val previous = displayed
        val changed = previous?.let {
            it.locator.chapterHref != progress.locator.chapterHref || it.page != progress.page
        } ?: true
        val guard = preserveSavedRaw && !(userInitiated && changed)
        val backward = previous != null &&
            previous.locator.chapterHref == progress.locator.chapterHref &&
            progress.page < previous.page
        val elsewhere = previous != null && previous.locator.chapterHref != progress.locator.chapterHref
        // 读完是端点：写进库的 1.0 只能被「主动回读」取消——同章后退、换到别处、恢复本就不可信
        // 后的第一次真实移动，或没有上一页可比。同章向前翻页 / 原地点击都是继续读，不取消。
        val release = userInitiated && (previous == null || preserveSavedRaw || backward || elsewhere)
        val ended = progress.bookFraction == 1.0 || (bookEnded && !release)
        val keepEnd = bookEnded && !guard && !release
        return copy(
            preserveSavedRaw = guard,
            bookEnded = ended,
            displayed = if (keepEnd) {
                // 重排与继续向前只搬位置，比例钉在 1.0；保留原文期间根本不写库，就不跟着冒充 100%。
                progress.copy(bookFraction = 1.0)
            } else {
                progress
            },
        )
    }

    companion object {
        fun restored(
            rawLocator: String?,
            restoredLocator: ReaderLocator.Epub?,
            savedBookFraction: Double? = null,
        ): EpubProgressState = EpubProgressState(
            preserveSavedRaw = rawLocator != null && restoredLocator == null,
            bookEnded = savedBookFraction == 1.0,
        )
    }
}

/** 先用有效 href 恢复章节，失败保留原文并继续用原章内页号在章 0 兜底。 */
internal data class EpubProgressRestore(
    val chapterIndex: Int,
    val locator: ReaderLocator.Epub?,
    val page: Int?,
    val state: EpubProgressState,
) {
    companion object {
        fun from(
            rawLocator: String?,
            savedLocator: ReaderLocator?,
            savedPage: Int?,
            savedBookFraction: Double? = null,
            chapterIndexForHref: (String) -> Int?,
        ): EpubProgressRestore {
            val epub = savedLocator as? ReaderLocator.Epub
            val chapter = epub?.let { chapterIndexForHref(it.chapterHref) }
            val restored = epub?.takeIf { chapter != null }
            return EpubProgressRestore(
                chapterIndex = chapter ?: 0,
                locator = restored,
                page = savedPage,
                state = EpubProgressState.restored(rawLocator, restored, savedBookFraction),
            )
        }
    }
}

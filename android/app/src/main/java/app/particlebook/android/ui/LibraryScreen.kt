package app.particlebook.android.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Sort
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.particlebook.android.data.ProgressSnapshot
import app.particlebook.android.data.StableKey
import app.particlebook.android.ui.cover.BookCover
import app.particlebook.android.ui.data.Book
import app.particlebook.android.ui.data.BookFormat
import app.particlebook.android.ui.data.LibraryStore
import app.particlebook.android.ui.data.ReadingProgress
import app.particlebook.android.ui.data.nativeReadableFormats
import app.particlebook.android.ui.shelf.ShelfList
import app.particlebook.android.ui.shelf.ShelfSelectionScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 排序方式；评分排序按 1..5 星降序，未评分条目沉底。 */
enum class LibrarySort(val label: String) {
    RecentRead("最近阅读"),
    AddedAt("添加时间"),
    Title("书名"),
    Author("作者"),
    Rating("评分"),
}

/**
 * 格式筛选（单项）。文本类两种格式各有筛选项，避免把 TXT 和 Markdown 混成一个「文本」。
 *
 * 只记「要不要按格式精确匹配」：All 视作不筛（含未支持格式），其余与 [BookFormat] 一一对应，
 * 标签直接从 [BookFormat.label] 派生 —— 否则「TXT」「MD」会在枚举和 BookFormat 各写一遍，
 * 改一处漏一处时筛选按钮和书籍徽章就会说两套话。
 */
enum class FormatFilter(val bookFormat: BookFormat?) {
    All(null),
    Epub(BookFormat.Epub),
    Pdf(BookFormat.Pdf),
    Text(BookFormat.Text),
    Markdown(BookFormat.Markdown),
    Fb2(BookFormat.Fb2),
    Html(BookFormat.Html),
    Mobi(BookFormat.Mobi),
    Azw3(BookFormat.Azw3),
    Docx(BookFormat.Docx),
    Cbz(BookFormat.Cbz),
    Cbr(BookFormat.Cbr),
    ;

    val label: String
        get() = bookFormat?.label ?: "全部"
}

/**
 * 阅读状态筛选（单项）。与 [FormatFilter] 同一层级：只决定「这本要不要显示」，不参与排序。
 *
 * 四个选项互斥，因此用单选 chip 而不是多选：书架同时要看「在读 + 已读完」是罕见诉求，
 * 真需要时用搜索叠加即可，不必为此把筛选模型升成集合。
 */
internal enum class ReadStatusFilter(val label: String) {
    All("全部"),
    Unread("未读"),
    Reading("在读"),
    Finished("已读完"),
}

/** 单本书的阅读状态；由进度快照即时派生，不落库、不新增持久化字段。 */
internal enum class ReadingStatus {
    Unread,
    Reading,
    Finished,
}

/**
 * 进度快照 → 书架阅读状态。
 *
 * 判定顺序是契约的一部分：**已读完优先于在读**。PDF/TXT 读到最后一页时 [ProgressSnapshot.hasProgress]
 * 仍为真，若先判在读，读完的书永远不会进「已读完」。EPUB 的完成判定只看严格 1.0 的 bookFraction
 * （[ProgressSnapshot.isFinished]），页码附近的 99% 不算读完，和阅读器 Hero 的口径一致。
 * 注意 Hero 仍用 hasProgress() 挑书：只有 fraction 的旧行会计入「在读」，但不会成为继续阅读候选。
 */
internal fun readingStatusOf(snapshot: ProgressSnapshot?): ReadingStatus = when {
    snapshot == null -> ReadingStatus.Unread
    snapshot.isFinished() -> ReadingStatus.Finished
    snapshot.hasProgress() -> ReadingStatus.Reading
    // 旧行/坏行可能只有 bookFraction、没有 page/total：卡面已经显示「已读 50%」，
    // 状态不能再落回未读；只对 EPUB 认这个兜底，非 EPUB 的 fraction 本来就不参与判定。
    snapshot.isEpub() -> ReadingStatus.Reading
    else -> ReadingStatus.Unread
}

/** 与三态筛选同源的「在读」计数；抽成纯函数，避免 Hero 统计再走一套判据。 */
internal fun countReading(statuses: Collection<ReadingStatus>): Int =
    statuses.count { it == ReadingStatus.Reading }

/** 生效筛选的展示文案；空串表示没有任何筛选，调用点据此决定是否渲染 chip。 */
internal fun activeFilterLabelFor(
    formatFilter: FormatFilter,
    readStatusFilter: ReadStatusFilter,
): String = listOfNotNull(
    formatFilter.takeIf { it != FormatFilter.All }?.let { "格式：" + it.label },
    readStatusFilter.takeIf { it != ReadStatusFilter.All }?.let { "状态：" + it.label },
).joinToString(" · ")

/** 空态动作文案：只写这次点击真正会清掉的东西，避免「清除筛选」实际连关键词一起清。 */
internal fun noMatchesMessageFor(query: String, filterActive: Boolean): String = when {
    query.isNotBlank() && filterActive -> "换个关键词或筛选条件"
    query.isNotBlank() -> "换个关键词"
    else -> "换个筛选条件"
}

internal fun noMatchesActionLabelFor(query: String, filterActive: Boolean): String = when {
    query.isNotBlank() && filterActive -> "清除筛选和关键词"
    query.isNotBlank() -> "清除关键词"
    else -> "清除筛选"
}

/** 搜索结果 / 筛选结果 / 全部书籍 的唯一文案源。 */
internal fun resultsTitleFor(query: String, filterActive: Boolean): String = when {
    query.isNotBlank() -> "搜索结果"
    filterActive -> "筛选结果"
    else -> "全部书籍"
}

/** 多选顶栏的「全选」读屏文案；必须带出当前结果数，否则读屏用户不知道会选多少本。 */
internal fun selectAllLabelFor(count: Int, resultsFiltered: Boolean): String =
    if (resultsFiltered) "全选当前结果，共${count}本" else "全选书架，共${count}本"

/** 大标题的 N/M：有搜索或筛选时与当前结果同源，避免标题写全局、列表写筛选。 */
internal data class ShelfHeadingCounts(val books: Int, val reading: Int)

internal fun shelfHeadingCountsFor(
    totalBooks: Int,
    totalReading: Int,
    visibleBooks: Int,
    visibleReading: Int,
    resultsFiltered: Boolean,
): ShelfHeadingCounts = if (resultsFiltered) {
    ShelfHeadingCounts(visibleBooks, visibleReading)
} else {
    ShelfHeadingCounts(totalBooks, totalReading)
}

/**
 * 生效筛选条是否占位：多选态与空结果都不占，空结果由 NoMatches 自带清除入口。
 * 搜索态不排除——筛选在搜索里仍生效，必须让用户看见当前条件。
 */
internal fun showFilterBarFor(
    filterActive: Boolean,
    selectionMode: Boolean,
    visibleCount: Int,
): Boolean = filterActive && !selectionMode && visibleCount > 0

/**
 * 枚举保存成 name：Bundle 只保证基础类型。
 * 已保存的常量被改名/删除时必须回退到明确默认值，不能抛异常拖垮首帧组合。
 */
internal inline fun <reified T : Enum<T>> enumSaver(fallback: T): Saver<T, String> =
    Saver(
        save = { it.name },
        restore = { name -> runCatching { enumValueOf<T>(name) }.getOrDefault(fallback) },
    )

/**
 * 书架的排序与筛选状态。由 [LibraryScreen] 的宿主（AppRoot）持有，横竖屏两套布局树
 * 切换时不会离开组合，因此筛选不会在旋转后回到默认值。
 */
@Stable
internal class LibraryFilterState internal constructor(
    val sortState: MutableState<LibrarySort>,
    val formatFilterState: MutableState<FormatFilter>,
    val readStatusFilterState: MutableState<ReadStatusFilter>,
    val sortSheetOpenState: MutableState<Boolean>,
)

@Composable
internal fun rememberLibraryFilterState(defaultSort: LibrarySort): LibraryFilterState {
    val sort = rememberSaveable(stateSaver = enumSaver(defaultSort)) { mutableStateOf(defaultSort) }
    val formatFilter = rememberSaveable(stateSaver = enumSaver(FormatFilter.All)) {
        mutableStateOf(FormatFilter.All)
    }
    val readStatusFilter = rememberSaveable(stateSaver = enumSaver(ReadStatusFilter.All)) {
        mutableStateOf(ReadStatusFilter.All)
    }
    // 面板开关不跨进程保存：冷启动不应自动弹出排序面板。
    val sortSheetOpen = remember { mutableStateOf(false) }
    return remember(sort, formatFilter, readStatusFilter, sortSheetOpen) {
        LibraryFilterState(sort, formatFilter, readStatusFilter, sortSheetOpen)
    }
}

/** 状态筛选是否接受某个状态；[ReadStatusFilter.All] 一律接受，其余只接受同名状态。 */
internal fun ReadStatusFilter.accepts(status: ReadingStatus): Boolean = when (this) {
    ReadStatusFilter.All -> true
    ReadStatusFilter.Unread -> status == ReadingStatus.Unread
    ReadStatusFilter.Reading -> status == ReadingStatus.Reading
    ReadStatusFilter.Finished -> status == ReadingStatus.Finished
}

/**
 * 书架（2026 观感版，§17.2.1）：
 * 透明顶栏 + 34sp Serif 大标题 + 继续阅读 Hero + 最近添加横滑 + 2 列 3:4 网格。
 * 排序/筛选收进 ModalBottomSheet；多选/搜索沿用 v3.1 交互，底部导航在 AppRoot（悬浮胶囊）。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun LibraryScreen(
    books: List<Book>,
    loading: Boolean,
    error: String?,
    selectionMode: Boolean,
    selectedIds: Set<Long>,
    onOpenBook: (Book) -> Unit,
    onEnterSelection: (Book) -> Unit,
    onToggleSelection: (Book) -> Unit,
    onReplaceSelection: (Set<Long>) -> Unit,
    onExitSelection: () -> Unit,
    onStartSelectionMode: () -> Unit,
    onImportClick: () -> Unit,
    // HTML 文件夹导入：目录选择和 HTML 入口由 AppRoot 的 importer 负责。
    onImportHtmlDirectory: () -> Unit,
    // 跨书全文搜索：入口在「更多操作」菜单，页面由 AppRoot 承载（索引来自 search_documents）。
    onCrossBookSearch: () -> Unit,
    onRetry: () -> Unit,
    // 「更多操作」里的阅读统计 / 下载历史：页面都在 AppRoot，书架只负责发意图。
    onReadingStatsClick: () -> Unit = {},
    onDownloadsClick: () -> Unit = {},
    // 排序/筛选状态由宿主持有：横竖屏切换时不会随布局树重建回到默认值。
    filterState: LibraryFilterState,
    // sheet 的「重置」回到设置里的默认排序，而不是硬编码最近阅读。
    defaultSort: LibrarySort,
    modifier: Modifier = Modifier,
    // 从阅读器返回时递增，用来重算 Hero 的「最近阅读」。
    progressEpoch: Int = 0,
) {
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    var searchActive by rememberSaveable { mutableStateOf(false) }
    var sort by filterState.sortState
    var formatFilter by filterState.formatFilterState
    var readStatusFilter by filterState.readStatusFilterState
    var sortSheetOpen by filterState.sortSheetOpenState
    var formatDialogOpen by rememberSaveable { mutableStateOf(false) }

    val configuration = LocalConfiguration.current
    // 手机横屏（宽 ≥600dp 且高 <480dp）：A2 几何不变 —— 列表 + 左侧 NavigationRail（AppRoot）。
    val compactLandscape =
        configuration.screenWidthDp >= 600 && configuration.screenHeightDp < 480
    // 竖屏 2 列（411dp 宽 → 186dp 卡片）；宽屏（平板）自适应 186dp。
    val gridColumns = if (configuration.screenWidthDp >= 600) {
        GridCells.Adaptive(186.dp)
    } else {
        GridCells.Fixed(2)
    }

    // 200% 字号：胶囊升到 72dp（上沿 132dp），列表底部留白同步加到 136dp。
    val largeFontScale = LocalDensity.current.fontScale >= 1.3f
    val shelfBottomInset = if (largeFontScale) Spacing.listBottomInsetLarge else Spacing.listBottomInset

    val haptics = LocalHapticFeedback.current
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()

    // 焦点只由搜索入口触发，恢复搜索草稿/切回书架时不自动弹出键盘。
    var searchFocusRequested by remember { mutableStateOf(false) }
    val openSearch: () -> Unit = {
        searchActive = true
        searchFocusRequested = true
    }
    LaunchedEffect(searchFocusRequested, searchActive, selectionMode) {
        if (searchFocusRequested) {
            if (searchActive && !selectionMode) focusRequester.requestFocus()
            searchFocusRequested = false
        }
    }

    // 阅读状态直接读书架已在用的进度快照（ReadingProgress.snapshots 的 value），不另建全局流：
    // 阅读器写入后经 progressEpoch 回到这里，与 Hero / 「N 本在读」同一份观察源。
    // 「全部」状态下不需要任何状态映射：省掉每次进度 tick 的整表重建，也避免 visible 因 map 变化重排。
    val readStatuses = remember(books, progressEpoch, readStatusFilter) {
        if (readStatusFilter == ReadStatusFilter.All) {
            emptyMap()
        } else {
            books.associate { book -> book.id to readingStatusOf(ReadingProgress.snapshot(book.id)) }
        }
    }
    // 「最近阅读」按进度的 updatedAt 排；放在这里与 Hero 共用同一个进度源。
    // 未读没有时间戳，由 filterBooks 统一按 0 处理并沉底。
    val readTimes = remember(books, progressEpoch) {
        books.associate { book -> book.id to ReadingProgress.lastReadAt(context, book.id) }
    }
    val visible = remember(books, query, sort, formatFilter, readStatusFilter, readStatuses, readTimes) {
        filterBooks(
            books = books,
            query = query,
            sort = sort,
            filter = formatFilter,
            readStatuses = readStatuses,
            statusFilter = readStatusFilter,
            readTimes = readTimes,
        )
    }
    val visibleIds = remember(visible) { ShelfSelectionScope.idsOf(visible) }
    LaunchedEffect(selectionMode, selectedIds, visibleIds) {
        if (selectionMode) {
            val retained = ShelfSelectionScope.retain(selectedIds, visibleIds)
            if (retained != selectedIds) onReplaceSelection(retained)
        }
    }
    val filterActive = formatFilter != FormatFilter.All || readStatusFilter != ReadStatusFilter.All
    // 生效筛选的展示文案：只拼已启用的项；两项都没启用时为空串（此时不显示 chip）。
    // 不能写成「格式：X · 状态：全部」——没筛的维度不该出现，否则用户会以为被筛过。
    val activeFilterLabel = activeFilterLabelFor(formatFilter, readStatusFilter)
    val resultsFiltered = query.isNotBlank() || filterActive
    val resultsTitle = resultsTitleFor(query, filterActive)
    val selectAllLabel = selectAllLabelFor(visibleIds.size, resultsFiltered)

    // Hero：有进度的书里挑最近读过的（last_read_<id>）；老数据没有时间戳时取第一本有进度的。
    val heroBook = remember(books, progressEpoch) {
        books.filter { ReadingProgress.hasProgress(context, it.id) }
            .maxByOrNull { ReadingProgress.lastReadAt(context, it.id) }
            ?: books.firstOrNull { ReadingProgress.hasProgress(context, it.id) }
    }
    // 筛选/搜索态下 Hero 也必须让位：否则选“未读”时顶部仍推荐一本在读/已读完的书，与结果自相矛盾。
    val showHero = heroBook != null && !selectionMode && !resultsFiltered
    // 标题的「M 本在读」必须与三态筛选共用同一判定：hasProgress() 对已读完的 PDF/TXT 仍为 true，
    // 直接拿它计数会出现「M 本在读」与「已读完」筛选同时命中同一本书的自相矛盾。
    val readingCount = remember(books, progressEpoch) {
        countReading(books.map { readingStatusOf(ReadingProgress.snapshot(it.id)) })
    }
    // D3.2：有搜索/筛选时 N/M 必须与当前结果同源；否则大标题写全局 18/7，
    // 下方却只列 10 本未读，读屏用户和视觉用户都会以为筛选没生效。
    val visibleReadingCount = remember(visible, progressEpoch, resultsFiltered) {
        if (resultsFiltered) {
            countReading(visible.map { readingStatusOf(ReadingProgress.snapshot(it.id)) })
        } else {
            readingCount
        }
    }
    val headingCounts = shelfHeadingCountsFor(
        totalBooks = books.size,
        totalReading = readingCount,
        visibleBooks = visible.size,
        visibleReading = visibleReadingCount,
        resultsFiltered = resultsFiltered,
    )
    val showFilterBar = showFilterBarFor(
        filterActive = filterActive,
        selectionMode = selectionMode,
        visibleCount = visible.size,
    )
    val recentBooks = remember(visible) { recentAddedBooks(visible) }
    val showRecent = showRecentSection(recentBooks.size, resultsFiltered)

    // D1：滚动位置记忆。两套布局各存一份（竖屏网格的 item 结构与横屏列表不同，不能共用索引）。
    val gridState: LazyGridState = rememberLazyGridState()
    val listState: LazyListState = rememberLazyListState()
    var restoring by remember { mutableStateOf(false) }

    LaunchedEffect(compactLandscape) {
        val target = if (compactLandscape) ShelfScrollMemory.listIndex else ShelfScrollMemory.gridIndex
        val targetOffset = if (compactLandscape) {
            ShelfScrollMemory.listOffset
        } else {
            ShelfScrollMemory.gridOffset
        }
        restoring = true
        try {
            if (compactLandscape) {
                listState.requestScrollToItem(target.coerceAtLeast(0), targetOffset)
            } else {
                gridState.requestScrollToItem(target.coerceAtLeast(0), targetOffset)
            }
            withFrameNanos { }
            withFrameNanos { }
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            throw cancellation
        } catch (ignored: Exception) {
            // 索引超出当前列表（例如刚删过书）时忽略，从当前位置开始即可。
        } finally {
            restoring = false
        }
    }

    LaunchedEffect(compactLandscape) {
        snapshotFlow {
            if (compactLandscape) {
                listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
            } else {
                gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
            }
        }.collect { (index, offset) ->
            if (restoring) return@collect
            if (compactLandscape) {
                ShelfScrollMemory.listIndex = index
                ShelfScrollMemory.listOffset = offset
            } else {
                ShelfScrollMemory.gridIndex = index
                ShelfScrollMemory.gridOffset = offset
            }
        }
    }

    // 筛选变化后回到列表顶部：过滤可能把当前 index 变得越界，且用户刚改了条件，继续停在旧位置没有意义。
    // 首帧不滚动（key 与初始值相同），避免覆盖上面的滚动位置恢复；restoring 期间也跳过。
    var lastShelfFilterKey by remember {
        mutableStateOf(formatFilter.name + "|" + readStatusFilter.name)
    }
    LaunchedEffect(formatFilter, readStatusFilter) {
        val key = formatFilter.name + "|" + readStatusFilter.name
        if (key == lastShelfFilterKey) return@LaunchedEffect
        if (restoring) return@LaunchedEffect
        lastShelfFilterKey = key
        // 两套布局各有一份滚动记忆；筛选改变后旧 index 已无意义，必须一起清零，
        // 否则横屏 30 行 → 竖屏筛选 → 再转横屏会恢复到越界位置。
        ShelfScrollMemory.listIndex = 0
        ShelfScrollMemory.listOffset = 0
        ShelfScrollMemory.gridIndex = 0
        ShelfScrollMemory.gridOffset = 0
        if (compactLandscape) {
            listState.scrollToItem(0)
        } else {
            gridState.scrollToItem(0)
        }
    }

    // 顶栏滚动状态：>24dp 后容器变 surface@86% 并淡入 16sp 标题（§17.2.1）。
    val scrolled = remember {
        derivedStateOf {
            shelfTopBarCollapsed(
                firstVisibleItemIndex = gridState.firstVisibleItemIndex,
                firstVisibleItemScrollOffset = gridState.firstVisibleItemScrollOffset,
            )
        }
    }
    // 筛选条与顶栏共用同一条 0↔86% 透明度曲线：顶栏由 M3 对 containerColor 做弹簧动画，
    // 筛选条自己驱动 alpha（只改 float，不经过 Color 插值），两者同帧、同 RGB、同终值。
    val filterBarScrimAlpha by animateFloatAsState(
        targetValue = if (scrolled.value) SHELF_TOP_BAR_COLLAPSED_ALPHA else 0f,
        animationSpec = Motion.enterFade<Float>(),
        label = "shelfFilterBarScrim",
    )

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            // §17.1.4：顶部 160dp 微渐变（surfaceDim → surface）画在 Scaffold 外层，顶栏透明叠在上面，
            // 避免顶栏与内容之间出现一条硬边（R2 / V1）。
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.surfaceDim,
                        MaterialTheme.colorScheme.surface,
                    ),
                ),
            ),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            Column {
                when {
                    selectionMode -> ContextualTopBar(
                        selectedCount = selectedIds.size,
                        onClose = onExitSelection,
                        onSelectAll = { onReplaceSelection(visibleIds) },
                        selectAllLabel = selectAllLabel,
                        selectAllEnabled = visibleIds.isNotEmpty(),
                    )

                    searchActive -> SearchTopBar(
                        query = query,
                        onQueryChange = { query = it },
                        onClose = {
                            searchActive = false
                            query = ""
                        },
                        focusRequester = focusRequester,
                        onSearch = { keyboard?.hide() },
                    )

                    compactLandscape -> TopAppBar(
                        // 横屏高度有限：单行 64dp 顶栏，不折叠（spec §2.1.8 / A2）。
                        // 显式使用同色，保证筛选条与顶栏之间没有色阶接缝。
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                        ),
                        title = { Text("书架", style = MaterialTheme.typography.titleLarge) },
                        actions = {
                            LibraryTopBarActions(
                                onSearchClick = openSearch,
                                onStartSelectionMode = onStartSelectionMode,
                                onRetry = onRetry,
                                onImportClick = onImportClick,
                                onImportHtmlDirectory = onImportHtmlDirectory,
                                onCrossBookSearch = onCrossBookSearch,
                                onReadingStatsClick = onReadingStatsClick,
                                onDownloadsClick = onDownloadsClick,
                                onFilterClick = { sortSheetOpen = true },
                            )
                        },
                    )

                    else -> ShelfTopBar(
                        collapsed = scrolled.value,
                        onFilterClick = { sortSheetOpen = true },
                        onSearchClick = openSearch,
                        onStartSelectionMode = onStartSelectionMode,
                        onRetry = onRetry,
                        onImportClick = onImportClick,
                        onImportHtmlDirectory = onImportHtmlDirectory,
                        onCrossBookSearch = onCrossBookSearch,
                        onReadingStatsClick = onReadingStatsClick,
                        onDownloadsClick = onDownloadsClick,
                    )
                }
                // D6.5：三态（竖屏 / 搜索 / 横屏）共用一条固定筛选条，不再埋进网格或段头。
                // 放 topBar 槽尾部：不随滚动移动，innerPadding 自动让内容从条下开始。
                if (showFilterBar) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .background(
                                when {
                                    // 搜索栏是不透明 surface，筛选条必须同色，不能沿用滚动后的半透明，
                                    // 否则会在搜索栏与渐变之间出现第三条色阶。
                                    searchActive -> MaterialTheme.colorScheme.surface
                                    compactLandscape -> MaterialTheme.colorScheme.surface
                                    // 正常竖屏：alpha 与顶栏同曲线，RGB 恒为 surface。
                                    else -> MaterialTheme.colorScheme.surface.copy(alpha = filterBarScrimAlpha)
                                },
                            )
                            .padding(horizontal = Spacing.screen),
                    ) {
                        FilterActiveChip(
                            label = activeFilterLabel,
                            onEdit = { sortSheetOpen = true },
                            onClear = {
                                formatFilter = FormatFilter.All
                                readStatusFilter = ReadStatusFilter.All
                            },
                            compact = compactLandscape,
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
                // spec §5.3：insets 只消费一次（外层 Scaffold 已置 0），避免 sheet/dialog 开合时内容跳动。
                .consumeWindowInsets(innerPadding),
        ) {
            when {
                loading && books.isEmpty() -> LibrarySkeleton()

                error != null && books.isEmpty() -> LibraryError(error, onRetry)

                books.isEmpty() -> EmptyLibrary(
                    onImport = onImportClick,
                    onFormats = { formatDialogOpen = true },
                )

                visible.isEmpty() -> NoMatches(
                    onClear = {
                        query = ""
                        formatFilter = FormatFilter.All
                        readStatusFilter = ReadStatusFilter.All
                    },
                    actionLabel = noMatchesActionLabelFor(query, filterActive),
                    message = noMatchesMessageFor(query, filterActive),
                )

                compactLandscape -> ShelfList(
                    books = visible,
                    headerTitle = resultsTitle,
                    headerCount = visible.size,
                    selectionMode = selectionMode,
                    selectedIds = selectedIds,
                    onOpenBook = onOpenBook,
                    onEnterSelection = onEnterSelection,
                    onToggleSelection = onToggleSelection,
                    state = listState,
                )

                else -> {
                    // 「全部书籍」段头在网格里的下标（用于「全部 →」跳转）。
                    val allBooksHeaderIndex = 1 +
                        (if (showHero) 1 else 0) +
                        (if (showRecent) 2 else 0)
                    LazyVerticalGrid(
                        columns = gridColumns,
                        state = gridState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = Spacing.screen,
                            end = Spacing.screen,
                            top = Spacing.xxs,
                            bottom = shelfBottomInset,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.gridColumn),
                        verticalArrangement = Arrangement.spacedBy(Spacing.md),
                    ) {
                        item(key = "shelf-title", span = { GridItemSpan(maxLineSpan) }) {
                            ShelfTitleBlock(
                                bookCount = headingCounts.books,
                                readingCount = headingCounts.reading,
                            )
                        }
                        if (showHero) {
                            item(key = "shelf-hero", span = { GridItemSpan(maxLineSpan) }) {
                                ShelfHeroCard(
                                    book = heroBook,
                                    onOpen = { onOpenBook(heroBook) },
                                    modifier = Modifier.padding(bottom = Spacing.xs),
                                )
                            }
                        }
                        if (showRecent) {
                            item(key = "recent-header", span = { GridItemSpan(maxLineSpan) }) {
                                SectionHeader(
                                    title = "最近添加",
                                    actionLabel = "全部",
                                    onAction = {
                                        scope.launch {
                                            gridState.animateScrollToItem(allBooksHeaderIndex)
                                        }
                                    },
                                )
                            }
                            item(key = "recent-row", span = { GridItemSpan(maxLineSpan) }) {
                                RecentBookRow(
                                    books = recentBooks,
                                    selectionMode = selectionMode,
                                    selectedIds = selectedIds,
                                    onOpenBook = onOpenBook,
                                    onToggleSelection = onToggleSelection,
                                    onEnterSelection = onEnterSelection,
                                )
                            }
                        }
                        item(key = "all-books-header", span = { GridItemSpan(maxLineSpan) }) {
                            SectionHeader(
                                title = if (resultsFiltered) {
                                    resultsTitle + " · " + visible.size + " 本"
                                } else {
                                    resultsTitle
                                },
                                modifier = Modifier.padding(top = Spacing.xs),
                            )
                        }
                        gridItemsIndexed(visible, key = { _, book -> book.id }) { index, book ->
                            StaggeredAppear(index = index) {
                                BookGridItem(
                                    book = book,
                                    onClick = {
                                        if (selectionMode) onToggleSelection(book) else onOpenBook(book)
                                    },
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        if (selectionMode) onToggleSelection(book) else onEnterSelection(book)
                                    },
                                    selectionMode = selectionMode,
                                    selected = book.id in selectedIds,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (sortSheetOpen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { sortSheetOpen = false },
            sheetState = sheetState,
            // spec §5.3：sheet 不接管 insets，底部由内容自己 navigationBarsPadding()。
            contentWindowInsets = { WindowInsets(0) },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(bottom = Spacing.md),
            ) {
                Text(
                    text = "排序与筛选",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = Spacing.screen, vertical = Spacing.xs),
                )
                Text(
                    text = "排序",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.screen, vertical = Spacing.xs),
                )
                Column(Modifier.selectableGroup()) {
                    LibrarySort.entries.forEach { option ->
                        val checked = sort == option
                        // 选中态用 secondaryContainer / onSecondaryContainer：容器与内容色成对，
                        // 不靠「文字变色」这种单通道暗示；RadioButton 只承担控件语义。
                        Surface(
                            color = if (checked) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                Color.Transparent
                            },
                            contentColor = if (checked) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.xs)
                                .selectable(
                                    selected = checked,
                                    role = Role.RadioButton,
                                    onClick = { sort = option },
                                ),
                        ) {
                            ListItem(
                                headlineContent = {
                                    Text(
                                        text = option.label,
                                        // ListItem 默认文字色来自 ColorScheme（不透传 Surface.contentColor），
                                        // 因此选中态显式给配对角色色。
                                        color = if (checked) {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                    )
                                },
                                leadingContent = {
                                    RadioButton(
                                        selected = checked,
                                        onClick = null,
                                        // 选中态由父行 Role.RadioButton 暴露；装饰按钮不再单独停靠。
                                        modifier = Modifier.clearAndSetSemantics { },
                                    )
                                },
                            )
                        }
                    }
                }
                Text(
                    text = "格式",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.screen, vertical = Spacing.xs),
                )
                // 格式项已有 12 个（全部 + 11 种可读格式）：窄屏 + 大字号时横向放不下，用 FlowRow 换行而不是压缩 chip。
                FlowRow(
                    modifier = Modifier
                        .padding(horizontal = Spacing.screen)
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs),
                ) {
                    FormatFilter.entries.forEach { option ->
                        FilterChip(
                            selected = formatFilter == option,
                            onClick = { formatFilter = option },
                            label = { Text(option.label) },
                            modifier = Modifier.semantics {
                                contentDescription = "格式：" + option.label
                            },
                        )
                    }
                }
                Text(
                    text = "阅读状态",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.screen, vertical = Spacing.xs),
                )
                // 四个状态互斥，与格式组同一套 FlowRow + FilterChip 几何：窄屏/大字号自动换行，
                // 不压缩 chip 的 32dp 高度，也不额外叠触控目标。
                FlowRow(
                    modifier = Modifier
                        .padding(horizontal = Spacing.screen)
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs),
                ) {
                    ReadStatusFilter.entries.forEach { option ->
                        FilterChip(
                            selected = readStatusFilter == option,
                            onClick = { readStatusFilter = option },
                            label = { Text(option.label) },
                            modifier = Modifier.semantics {
                                contentDescription = "状态：" + option.label
                            },
                        )
                    }
                }
                Spacer(Modifier.height(Spacing.sm))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.screen),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = {
                            sort = defaultSort
                            formatFilter = FormatFilter.All
                            readStatusFilter = ReadStatusFilter.All
                        },
                    ) { Text("重置") }
                    Spacer(Modifier.width(Spacing.xs))
                    FilledTonalButton(onClick = { sortSheetOpen = false }) { Text("完成") }
                }
            }
        }
    }

    if (formatDialogOpen) {
        AlertDialog(
            onDismissRequest = { formatDialogOpen = false },
            title = { Text("支持的格式") },
            text = {
                // 文案从 BookFormat 派生：新增格式时只改枚举，不再出现「枚举支持了、弹窗还说暂不支持」。
                Text("可原生阅读：" + nativeReadableFormats() + "。" + "其余格式仍可导入书架，打开时会说明缺少哪个解析器。")
            },
            confirmButton = {
                TextButton(onClick = { formatDialogOpen = false }) { Text("知道了") }
            },
        )
    }
}

// ---------------------------------------------------------------- 首页三段

/** 首屏前 8 项的 stagger 进入（§17.1.5）：延迟 35ms×index，淡入 + 上移 14dp；恢复可见项的入场状态。 */
@Composable
internal fun StaggeredAppear(
    index: Int,
    reduceMotion: Boolean = Motion.isReducedMotion(LocalContext.current),
    content: @Composable () -> Unit,
) {
    // 无障碍：系统移除动画时直接静态呈现，不做位移/淡入。
    val animate = index < 8 && !reduceMotion
    // LazyGrid 与主界面离屏后都可能回收组合；已入场的书卡恢复时直接呈现。
    var appeared by rememberSaveable { mutableStateOf(!animate) }
    LaunchedEffect(animate) {
        if (animate && !appeared) {
            delay(Motion.staggerDelay(index))
        }
        appeared = true
    }
    val visible = appeared || !animate
    val alpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = Motion.enterFade<Float>(),
        label = "staggerAlpha",
    )
    val shift by animateFloatAsState(
        targetValue = if (visible) 0f else 14f,
        animationSpec = Motion.enterSpatial<Float>(),
        label = "staggerShift",
    )
    Box(
        Modifier.graphicsLayer {
            this.alpha = if (animate) alpha else 1f
            translationY = if (animate) shift * density else 0f
        },
    ) {
        content()
    }
}

/** 大标题区块：34sp Serif「书架」+「N 本书 · M 本在读」。 */
@Composable
private fun ShelfTitleBlock(bookCount: Int, readingCount: Int) {
    Column(
        Modifier.padding(top = Spacing.xs, bottom = Spacing.xxs),
    ) {
        Text("书架", style = AppType.pageTitle)
        Spacer(Modifier.height(Spacing.xxs))
        Text(
            text = bookCount.toString() + " 本书 · " + readingCount + " 本在读",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Hero「继续阅读」卡（§17.2.1 / §17.3 #1）：380×176dp、圆角 24、
 * 模糊封面底 + 60% 深色渐变、延续进度条（tertiary 橙）与右侧 92×123 封面。
 * API < 31 时 blur 自动降级（仍是封面 + 深色遮罩，可读性不变）。
 */
@Composable
private fun ShelfHeroCard(
    book: Book,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val progress by bookProgressState(book.id)
    val fraction = progress?.fraction() ?: 0f
    val percentLabel = progress?.percentLabel() ?: ""
    // 完成态由已订阅的同一快照决定；稳定 Book 参数不会挡住进度刷新。
    val finished = progress?.isFinished() == true
    val chipLabel = if (finished) "已读完" else "继续阅读"
    val progressText = when {
        finished -> "已读完"
        percentLabel.isNotBlank() -> percentLabel
        book.format == BookFormat.Epub && progress?.hasProgress() == true -> "阅读中"
        else -> ""
    }
    val actionLabel = if (finished) "重新阅读" else "继续阅读"
    val ctaLabel = if (finished) "重新阅读" else "继续阅读 →"
    val heroTitle = mainTitleOf(book.title)
    val shape = MaterialTheme.shapes.extraLarge
    // V2：默认字号严格 176dp（462px），大字号才允许撑到 240dp，避免文字被裁同时又不能超验收高度。
    val largeFont = LocalDensity.current.fontScale >= 1.3f
    val heroHeight = if (largeFont) {
        // 大字号下内容更高：允许撑到 260dp，保证 48dp 按钮 + 单行标题都能放下。
        Modifier.heightIn(min = Spacing.heroHeight, max = 260.dp)
    } else {
        Modifier.height(Spacing.heroHeight)
    }
    // 遮罩恒为深色（压在封面上），所以内容色固定用白色：M3 没有 onScrim 角色，scrim 的配对内容色即白。
    // 遮罩本身走 colorScheme.scrim（「压暗」语义角色），不再写死 Color.Black。
    val scrim = MaterialTheme.colorScheme.scrim
    val onScrim = Color.White
    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(heroHeight)
            .clip(shape)
            .floatingShadow(shape)
            .clickable(onClick = onOpen)
            .semantics(mergeDescendants = true) {
                contentDescription = actionLabel + "《" + book.title + "》，" +
                    progressText.ifBlank { "未读" } + "，打开"
            },
    ) {
        // 模糊封面底（真实封面 / 程序化渐变都会作为底图）。
        Box(
            Modifier
                .matchParentSize()
                .adaptiveBlur(28.dp),
        ) {
            BookCover(
                book = book,
                modifier = Modifier.fillMaxSize(),
                shape = RectangleShape,
                compact = true,
            )
        }
        // 深色主题下模糊封面会发灰，再叠一层 scrim，保证 Hero 文字区仍是深底（V 验收 B3）。
        if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) {
            // 深色下模糊封面会泛灰白：45% scrim 压暗 + 10% surface 调色，让文字区回到深底。
            Box(
                Modifier
                    .matchParentSize()
                    .background(scrim.copy(alpha = 0.45f)),
            )
            Box(
                Modifier
                    .matchParentSize()
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.10f)),
            )
        }
        // 60% scrim 竖向渐变遮罩（保证白字对比度）。
        Box(
            Modifier
                .matchParentSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            scrim.copy(alpha = 0.30f),
                            scrim.copy(alpha = 0.68f),
                        ),
                    ),
                ),
        )
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(Spacing.md),
        ) {
            Column(Modifier.weight(1f)) {
                // 药丸标签：容器 + 配对内容色成对取自 tertiary 家族。
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                ) {
                    Text(
                        text = chipLabel,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xxs),
                    )
                }
                Spacer(Modifier.height(Spacing.xs))
                Text(
                    text = heroTitle,
                    style = AppType.heroTitle,
                    color = onScrim,
                    // 主标题通常一行；大字号（Hero 最长 260dp）允许两行，避免长标题被截。
                    maxLines = if (largeFont) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(Spacing.xs))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LinearWavyProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier
                            .weight(1f)
                            .height(4.dp)
                            .clip(CircleShape),
                        color = MaterialTheme.colorScheme.tertiary,
                        trackColor = onScrim.copy(alpha = 0.24f),
                    )
                    Spacer(Modifier.width(Spacing.xs))
                    Text(
                        text = progressText,
                        style = MaterialTheme.typography.labelSmall,
                        color = onScrim.copy(alpha = 0.9f),
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(Spacing.xs))
                FilledTonalButton(
                    onClick = onOpen,
                    // 触控与可读性下限：大字号下也不允许被挤成细条。
                    modifier = Modifier.heightIn(min = Spacing.minTouchTarget),
                    contentPadding = PaddingValues(horizontal = Spacing.md, vertical = Spacing.xs),
                ) {
                    Text(ctaLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.width(Spacing.sm))
            BookCover(
                book = book,
                modifier = Modifier
                    .width(Spacing.heroCoverWidth)
                    .height(Spacing.heroCoverHeight),
                shape = MaterialTheme.shapes.small,
            )
        }
    }
}

/**
 * 「最近添加」横滑（§17.3 #2）：卡 132dp 宽、封面 132×176、圆角 20，右侧自然露出下一张。
 *
 * 多选态下这张卡和网格卡是同一批书：点按必须切选中，而不是把书打开——
 * 否则用户在多选里点一张横滑卡就被踢进阅读器，已选框也白选了。
 */
@Composable
private fun RecentBookRow(
    books: List<Book>,
    onOpenBook: (Book) -> Unit,
    selectionMode: Boolean = false,
    selectedIds: Set<Long> = emptySet(),
    onToggleSelection: (Book) -> Unit = {},
    onEnterSelection: (Book) -> Unit = {},
) {
    val largeFont = LocalDensity.current.fontScale >= 1.3f
    val coverShape = MaterialTheme.shapes.large
    val haptics = LocalHapticFeedback.current
    LazyRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        lazyItems(books, key = { it.id }) { book ->
            val progress by bookProgressState(book.id)
            val selected = book.id in selectedIds
            Column(
                Modifier
                    .width(Spacing.recentCardWidth)
                    .combinedClickable(
                        onClick = {
                            if (selectionMode) onToggleSelection(book) else onOpenBook(book)
                        },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (selectionMode) onToggleSelection(book) else onEnterSelection(book)
                        },
                    )
                    .semantics(mergeDescendants = true) {
                        contentDescription = book.a11yLabel(
                            progress?.percentLabel() ?: "未读",
                            selectionMode,
                            selected,
                        )
                    },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    BookCover(
                        book = book,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(Spacing.recentCoverHeight),
                        shape = coverShape,
                    )
                    if (selectionMode) {
                        SelectionOverlay(selected = selected)
                    }
                }
                Spacer(Modifier.height(Spacing.xs))
                Text(
                    text = book.title,
                    style = AppType.bookTitle,
                    // 200% 字号允许两行，横滑卡不因放大而截断书名。
                    maxLines = if (largeFont) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = book.authorLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (largeFont) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 顶部透明栏：初始完全透明（大标题在内容里），滚动 >24dp 后 surface@86% + 16sp 标题淡入。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShelfTopBar(
    collapsed: Boolean,
    onFilterClick: () -> Unit,
    onSearchClick: () -> Unit,
    onStartSelectionMode: () -> Unit,
    onRetry: () -> Unit,
    onImportClick: () -> Unit,
    onImportHtmlDirectory: () -> Unit,
    onCrossBookSearch: () -> Unit,
    onReadingStatsClick: () -> Unit,
    onDownloadsClick: () -> Unit,
) {
    val surface = MaterialTheme.colorScheme.surface
    val titleAlpha by animateFloatAsState(
        targetValue = if (collapsed) 1f else 0f,
        animationSpec = Motion.enterFade<Float>(),
        label = "shelfTopBarTitle",
    )
    TopAppBar(
        title = {
            Text(
                text = "书架",
                style = AppType.topBarTitle,
                modifier = Modifier
                    .alpha(titleAlpha)
                    // 未收起时内容区已有可读大标题；透明标题不能再留一个屏幕外的同名停靠点。
                    .then(if (collapsed) Modifier else Modifier.clearAndSetSemantics { }),
            )
        },
        actions = {
            LibraryTopBarActions(
                onFilterClick = onFilterClick,
                onSearchClick = onSearchClick,
                onStartSelectionMode = onStartSelectionMode,
                onRetry = onRetry,
                onImportClick = onImportClick,
                onImportHtmlDirectory = onImportHtmlDirectory,
                onCrossBookSearch = onCrossBookSearch,
                onReadingStatsClick = onReadingStatsClick,
                onDownloadsClick = onDownloadsClick,
            )
        },
        // 两端都用 RGB=surface 的颜色，只让 alpha 在 0↔86% 间变化；不能再传透明黑，
        // 否则 M3 的颜色动画会在中段插值出灰黑色。
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = shelfTopBarScrim(collapsed = collapsed, surface = surface),
        ),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContextualTopBar(
    selectedCount: Int,
    onClose: () -> Unit,
    onSelectAll: () -> Unit,
    selectAllLabel: String,
    selectAllEnabled: Boolean,
) {
    TopAppBar(
        navigationIcon = {
            IconButton(
                onClick = onClose,
                modifier = Modifier.size(Spacing.minTouchTarget),
            ) {
                Icon(Icons.Filled.Close, contentDescription = "退出选择")
            }
        },
        title = {
            Text(
                text = "已选" + selectedCount + "本",
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        },
        actions = {
            IconButton(
                onClick = onSelectAll,
                enabled = selectAllEnabled,
                modifier = Modifier.size(Spacing.minTouchTarget),
            ) {
                Icon(Icons.Outlined.SelectAll, contentDescription = selectAllLabel)
            }
        },
    )
}

@Composable
private fun SearchTopBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit,
    focusRequester: FocusRequester,
    onSearch: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .height(64.dp)
                .padding(end = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "退出搜索")
            }
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                shape = CircleShape,
                placeholder = {
                    Text(
                        text = "搜索书名、作者、标签",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearch() }),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester),
            )
        }
    }
}

/**
 * 生效中的筛选 chip：点 chip 改条件，右侧独立 IconButton 清除。
 *
 * 清除动作不再塞进 chip 的 trailingIcon——18dp 图标可点等于触控目标不足 48dp；
 * 单独一个 IconButton 给足 [Spacing.minTouchTarget]，读屏标签固定为「清除筛选」。
 */
@Composable
internal fun FilterActiveChip(
    label: String,
    onEdit: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = if (compact) Spacing.xxs else Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // AssistChip 读作「格式：EPUB，按钮」，不会像 selected FilterChip 那样被读成复选框。
        // 大字号下长文案（格式 + 状态）必须换行并让出宽度，否则会把固定 48dp 的清除按钮挤掉；
        // 横屏可视高度只有 300dp 出头，compact 强制单行并减小底距。
        AssistChip(
            onClick = onEdit,
            modifier = Modifier
                .weight(1f, fill = false)
                .minimumInteractiveComponentSize()
                .semantics { liveRegion = LiveRegionMode.Polite },
            label = {
                Text(
                    label,
                    maxLines = if (compact) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            leadingIcon = {
                Icon(Icons.Filled.Check, contentDescription = null)
            },
        )
        IconButton(
            onClick = onClear,
            modifier = Modifier.size(Spacing.minTouchTarget),
        ) {
            Icon(Icons.Filled.Close, contentDescription = "清除筛选")
        }
    }
}

/** 顶栏动作：排序/筛选、搜索、更多；竖屏透明顶栏与横屏 64dp TopAppBar 共用。 */
@Composable
private fun LibraryTopBarActions(
    onSearchClick: () -> Unit,
    onStartSelectionMode: () -> Unit,
    onRetry: () -> Unit,
    onImportClick: () -> Unit,
    onImportHtmlDirectory: () -> Unit,
    onCrossBookSearch: () -> Unit,
    onReadingStatsClick: () -> Unit,
    onDownloadsClick: () -> Unit,
    onFilterClick: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    IconButton(onClick = onFilterClick) {
        Icon(Icons.Outlined.Sort, contentDescription = "排序与筛选")
    }
    IconButton(onClick = onSearchClick) {
        Icon(Icons.Outlined.Search, contentDescription = "搜索")
    }
    Box {
        IconButton(onClick = { menuOpen = true }) {
            Icon(Icons.Outlined.MoreVert, contentDescription = "更多操作")
        }
        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
        ) {
            DropdownMenuItem(
                text = { Text("导入本地文件") },
                onClick = {
                    menuOpen = false
                    onImportClick()
                },
            )
            DropdownMenuItem(
                text = { Text("导入 HTML 文件夹…") },
                onClick = {
                    menuOpen = false
                    onImportHtmlDirectory()
                },
            )
            DropdownMenuItem(
                text = { Text("全文搜索") },
                onClick = {
                    menuOpen = false
                    onCrossBookSearch()
                },
            )
            DropdownMenuItem(
                text = { Text("选择书籍") },
                onClick = {
                    menuOpen = false
                    onStartSelectionMode()
                },
            )
            DropdownMenuItem(
                text = { Text("刷新书架") },
                onClick = {
                    menuOpen = false
                    onRetry()
                },
            )
            DropdownMenuItem(
                text = { Text("阅读统计") },
                onClick = {
                    menuOpen = false
                    onReadingStatsClick()
                },
            )
            DropdownMenuItem(
                text = { Text("下载历史") },
                onClick = {
                    menuOpen = false
                    onDownloadsClick()
                },
            )
        }
    }
}

/**
 * 「最近添加」段是否可见：有候选，且当前不是搜索/筛选结果态。
 *
 * 段头、RecentBookRow、allBooksHeaderIndex 的 `+2` 偏移必须共用这个判断；
 * 否则隐藏段头后「全部 →」仍会多跳两项。
 */
internal fun showRecentSection(recentCount: Int, resultsFiltered: Boolean): Boolean =
    recentCount > 0 && !resultsFiltered

/** 「最近添加」横滑最多展示的本书。 */
internal const val RECENT_ADDED_LIMIT = 8

/**
 * 「最近添加」横滑的候选：按 [Book.addedAt] 的真实时间降序、同时间 id 降序，最多 [limit] 本。
 *
 * 与 [filterBooks] 的 AddedAt 分支共用 [StableKey.parseEpochMillis]，不能直接比原始字符串：
 * 索引里的 addedAt 既可能是 ISO、也可能是 epoch 毫秒（旧索引 / 夹具），字典序会把
 * `999999999999`（2001 年）排到 `2026-…` 前面。空 / 非法值按 0 处理，再由 id 兜底。
 *
 * internal 而非 private：横滑行是用户可见语义，单测直接打真实实现（见 LibrarySortTest）。
 */
internal fun recentAddedBooks(
    books: List<Book>,
    limit: Int = RECENT_ADDED_LIMIT,
): List<Book> = books
    .sortedWith(
        compareByDescending<Book> { StableKey.parseEpochMillis(it.addedAt) }
            .thenByDescending { it.id },
    )
    .take(limit.coerceAtLeast(0))

/**
 * 过滤 + 排序；空查询返回全部。
 *
 * internal 而非 private：评分排序与阅读状态筛选都是有用户可见语义的纯逻辑，单测直接打真实实现
 * （见 LibrarySortRatingTest / LibraryReadStatusTest），不再靠测试内复制契约。
 *
 * 过滤顺序：格式 → 查询 → 阅读状态，逐层收窄，互不覆盖；最后统一排序。
 * [readStatuses] / [statusFilter] 有默认值，旧的四参调用行为完全不变（全部状态）。
 * 未知 bookId（进度快照还没到、刚导入）按 [ReadingStatus.Unread]，与「没有进度的书」同一档。
 * [readTimes] 是「最近阅读」的 bookId → 最近一次进度时间；未读缺省 0，统一沉底。
 * 查询同时匹配书名、作者、身份 tags 与用户标签 [Book.userTags]。
 */
internal fun filterBooks(
    books: List<Book>,
    query: String,
    sort: LibrarySort,
    filter: FormatFilter,
    readStatuses: Map<Long, ReadingStatus> = emptyMap(),
    statusFilter: ReadStatusFilter = ReadStatusFilter.All,
    readTimes: Map<Long, Long> = emptyMap(),
): List<Book> {
    val keyword = query.trim().lowercase()
    val filtered = books.filter { book ->
        // All 不筛（未支持格式也留在书架上）；其余按格式精确相等，不做 isTextLike 之类的归并。
        val formatOk = filter.bookFormat == null || book.format == filter.bookFormat
        val queryOk = keyword.isEmpty() ||
            book.title.lowercase().contains(keyword) ||
            book.authorLabel.lowercase().contains(keyword) ||
            book.tags.any { it.lowercase().contains(keyword) } ||
            // 用户标签是用户自己写的分类（详情页可编辑），必须能搜到；否则「加了标签却搜不到」
            // 比没有标签更让人困惑。身份 tags 与 userTags 是两个字段，命中任一个都算。
            book.userTags.any { it.lowercase().contains(keyword) }
        val statusOk = statusFilter.accepts(readStatuses[book.id] ?: ReadingStatus.Unread)
        formatOk && queryOk && statusOk
    }
    return when (sort) {
        LibrarySort.RecentRead -> filtered.sortedWith(
            compareByDescending<Book> { readTimes[it.id] ?: 0L }.thenByDescending { it.id },
        )
        // addedAt 兼容 epoch 与 ISO（StableKey 已处理两种）；空/非法值按 0 处理，再按 id 稳定兜底。
        LibrarySort.AddedAt -> filtered.sortedWith(
            compareByDescending<Book> { StableKey.parseEpochMillis(it.addedAt) }.thenByDescending { it.id },
        )
        LibrarySort.Title -> filtered.sortedBy { it.title }
        LibrarySort.Author -> filtered.sortedBy { it.authorLabel }
        // 评分：5 星在前，未评分（null）沉底；同分按 id 倒序，保证列表稳定不抖。
        LibrarySort.Rating -> filtered.sortedWith(
            compareByDescending<Book> { it.rating ?: 0 }.thenByDescending { it.id },
        )
    }
}

/**
 * 详情页「保存元数据」的接线点：把书架数据源的写路径包成 [BookMetadataSaver]。
 *
 * 详情弹层由宿主渲染（书架多选底栏的「书籍信息」→ AppRoot 的 detailBookId），所以宿主接线只有一行：
 * BookDetailSheet(..., onSaveMetadata = libraryMetadataSaver(store))。
 * 语义固定在这里而不是散在 UI 里：返回 true ⇔ [LibraryStore.updateMetadata] 已把索引落盘；
 * 返回 null（未知 id / 空书名 / 写盘失败）一律按失败上报，详情页据此保留编辑态。
 */
internal fun libraryMetadataSaver(store: LibraryStore): BookMetadataSaver =
    { bookId, edit ->
        store.updateMetadata(bookId, edit.title, edit.author, edit.userTags) != null
    }

/**
 * 书架滚动位置记忆（进程级）。
 *
 * 两套布局（竖屏网格 / 横屏列表）的 item 结构不同，各存一份 index+offset；
 * 旋转时恢复「目标布局上次停留的位置」。
 */
private object ShelfScrollMemory {
    var gridIndex: Int = 0
    var gridOffset: Int = 0
    var listIndex: Int = 0
    var listOffset: Int = 0
}

/**
 * Hero 主标题：书名里第一个全角「（」/半角「(」/全角「：」/半角「:」之前的部分。
 * 例：「统计之美（第二册）」→「统计之美」；「Reading: A Very Short Introduction」→「Reading」。
 * 没有分隔符时返回完整书名；完整书名仍用于详情 dialog 与阅读器。
 */
private fun mainTitleOf(title: String): String {
    val cut = title.indexOfFirst { it == '（' || it == '(' || it == '：' || it == ':' }
    val base = if (cut > 0) title.substring(0, cut).trim() else title.trim()
    return base.ifEmpty { title }
}

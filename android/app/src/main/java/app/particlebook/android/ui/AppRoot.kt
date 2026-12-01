package app.particlebook.android.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.particlebook.android.data.LibraryRuntime
import app.particlebook.android.data.ReadingSessionRecorder
import app.particlebook.android.reader.ReaderLocator
import app.particlebook.android.reader.search.SearchIndexFormat
import app.particlebook.android.ui.about.AboutJson
import app.particlebook.android.ui.about.ChangelogScreen
import app.particlebook.android.ui.about.LicensesScreen
import app.particlebook.android.ui.data.BatchImportItem
import app.particlebook.android.ui.data.Book
import app.particlebook.android.ui.data.BookFormat
import app.particlebook.android.ui.data.DownloadLocation
import app.particlebook.android.ui.data.SearchIndexBackfill
import app.particlebook.android.ui.data.SearchIndexRequests
import app.particlebook.android.ui.data.LibraryCatalogBridge
import app.particlebook.android.ui.data.LibraryStore
import app.particlebook.android.ui.data.ReadingProgress
import app.particlebook.android.ui.data.summarizeBatchImport
import app.particlebook.android.ui.discover.BooklistDetailScreen
import app.particlebook.android.ui.discover.BooklistsScreen
import app.particlebook.android.ui.discover.CategoriesScreen
import app.particlebook.android.ui.discover.CategoryListScreen
import app.particlebook.android.ui.discover.DiscoverRepositoryProvider
import app.particlebook.android.ui.discover.PopularScreen
import app.particlebook.android.ui.shelf.ShelfSelectionScope
import app.particlebook.android.zlib.ZlibClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 导航三个等权目的地：书架 / Z-Library / 设置。阅读器是全屏任务页，不在这里。 */
private enum class TopLevel(
    val label: String,
    val icon: ImageVector,
    val selectedIcon: ImageVector,
) {
    Library(
        label = "书架",
        icon = Icons.AutoMirrored.Outlined.MenuBook,
        selectedIcon = Icons.AutoMirrored.Filled.MenuBook,
    ),
    Discover(
        label = "Z-Library",
        icon = Icons.Outlined.Explore,
        selectedIcon = Icons.Filled.Explore,
    ),
    Settings(
        label = "设置",
        icon = Icons.Outlined.Settings,
        selectedIcon = Icons.Filled.Settings,
    ),
}

/**
 * 轻量持久化：主题、字号、行高、默认排序。
 *
 * 字号/行高从 P1 起走 [SettingsStore]（A023-1 的 37 键 schema + 旧键迁移）；
 * 主题与排序仍留在旧 pb_mobile_ui，因为 AppThemeMode 有 System、LibrarySort 有 Rating，
 * 都不在桌面 37 键的枚举里，强行映射会丢值。旧键 font_size/line_height 首次 load 时
 * 由 SettingsSchema 自动迁移，不会丢用户设置。
 */
private class AppPreferences(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("pb_mobile_ui", Context.MODE_PRIVATE)
    private val settings by lazy {
        app.particlebook.android.settings.SettingsStore(
            app.particlebook.android.settings.SharedPreferencesSettingsStorage.from(appContext),
        )
    }

    var themeMode: AppThemeMode
        get() = runCatching {
            AppThemeMode.valueOf(
                prefs.getString(KEY_THEME, AppThemeMode.System.name) ?: AppThemeMode.System.name,
            )
        }.getOrDefault(AppThemeMode.System)
        set(value) {
            prefs.edit().putString(KEY_THEME, value.name).apply()
        }

    var fontSize: Int
        get() = runCatching { settings.getInt("fontSize") }.getOrDefault(18)
        set(value) {
            runCatching { settings.set("fontSize", value) }
        }

    /** 正文行高倍数（1.2..3.0，1 位小数）。 */
    var lineHeight: Float
        get() = runCatching { settings.getDouble("lineHeight").toFloat() }
            .getOrDefault(ReaderTypographySpec.DEFAULT_LINE_HEIGHT)
        set(value) {
            // 存十进制一位：Float 2.1f 直传 Double 会写成 2.0999999046325684，
            // 打开 shared_prefs 一看就像坏了。先四舍五入到 0.1 再用 Double 除法。
            val tenths = kotlin.math.round(value * 10f).toInt()
            runCatching { settings.set("lineHeight", tenths / 10.0) }
        }

    /** 书架默认排序，存 LibrarySort.name。 */
    var defaultSort: String
        get() = prefs.getString(KEY_DEFAULT_SORT, LibrarySort.RecentRead.name)
            ?: LibrarySort.RecentRead.name
        set(value) {
            prefs.edit().putString(KEY_DEFAULT_SORT, value).apply()
        }

    private companion object {
        const val KEY_THEME = "theme_mode"
        const val KEY_FONT_SIZE = "font_size"
        const val KEY_LINE_HEIGHT = "line_height"
        const val KEY_DEFAULT_SORT = "default_sort"
    }
}

private data class EpubOpenTiming(val bookId: Long, val startedAtNanos: Long)

/**
 * task-21：二级页导航条目。
 *
 * 旧实现把 detail 的 (hash, slug) 放在 AppRoot 全局状态里，栈内所有 detail 层共读同一份，
 * 于是「详情 A → 推荐 → 详情 B」后返回，底层 A 层也显示 B。现在 detail 条目自带参数，
 * 每层只读自己这一份，返回自然回到上一本书。
 *
 * 其余路由暂不携带参数（书单 href / 分类 id 仍走 AppRoot 级状态，等 search-ux 接阅读器路由时
 * 可按同一模式扩展）。
 */
internal data class NavEntry(
    val route: String,
    val hash: String? = null,
    val slug: String? = null,
)

/** 压栈：空白的 hash/slug 归一为 null，避免 detail 层出现空串参数。 */
internal fun List<NavEntry>.push(next: String, hash: String? = null, slug: String? = null): List<NavEntry> =
    this + NavEntry(
        route = next,
        hash = hash?.trim()?.takeIf { it.isNotEmpty() },
        slug = slug?.trim()?.takeIf { it.isNotEmpty() },
    )

/** 出栈；[expected] 非空时只在栈顶路由匹配时才执行（防迟到异步回调误弹），否则原样返回。 */
internal fun List<NavEntry>.pop(expected: String? = null): List<NavEntry> {
    if (isEmpty()) return this
    if (expected != null && last().route != expected) return this
    return dropLast(1)
}

/**
 * task-21：进程重建（rememberSaveable）时保留每层参数。
 * 扁平三元组 route/hash/slug 存字符串，不依赖 Bundle 之外的序列化；容量极小（栈深个位数）。
 */
internal val NavStackSaver: Saver<List<NavEntry>, Any> = listSaver(
    save = { entries -> entries.flatMap { listOf(it.route, it.hash.orEmpty(), it.slug.orEmpty()) } },
    restore = { saved ->
        saved.chunked(3)
            .filter { it.size == 3 }
            .map { parts ->
                NavEntry(
                    route = parts[0],
                    hash = parts[1].takeIf { value -> value.isNotEmpty() },
                    slug = parts[2].takeIf { value -> value.isNotEmpty() },
                )
            }
    },
)

/**
 * 系统「打开方式」URI 的消费判定：只有非空且 token 没消费过才导入。
 * 抽成纯函数，JVM 单测覆盖“重建不重复消费 / 新 intent 必消费”。
 */
internal fun shouldConsumeViewIntent(
    uri: String?,
    token: Long,
    lastConsumedToken: Long,
): Boolean = !uri.isNullOrBlank() && token != lastConsumedToken

/**
 * 批量导入失败行要展示的文件名：SAF provider 的 DISPLAY_NAME 优先（provider 可能改过名），
 * 取不到再退 URI 末段。查询走 ContentResolver，调用方负责放到 IO dispatcher。
 */
private fun importedFileLabel(context: Context, uri: Uri): String {
    // provider 查询可能抛（权限被撤、provider 崩）：显示名只是提示，绝不因此中断整批导入。
    val fromProvider = runCatching { DownloadLocation.displayName(context, uri) }.getOrNull()
    if (!fromProvider.isNullOrBlank()) return fromProvider
    return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "未知文件"
}

/**
 * App 根：竖屏 = 悬浮胶囊导航（书架 / 设置 / 导入）；手机横屏 = 左侧 NavigationRail（A2 几何不变）。
 * 打开书籍时全屏进入阅读器（不带导航），返回时刷新 Hero 的「最近阅读」。
 *
 * [viewIntentUri]/[viewIntentToken] 来自 Activity 的 ACTION_VIEW；两个参数都有默认值，
 * 旧的零参调用 `fun ParticleBookApp()`（预览 / 测试 / 旧入口）不用改。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ParticleBookApp(
    viewIntentUri: String? = null,
    viewIntentToken: Long = 0L,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val preferences = remember { AppPreferences(context) }
    var themeModeName by rememberSaveable { mutableStateOf(preferences.themeMode.name) }
    val themeMode = AppThemeMode.entries.firstOrNull { it.name == themeModeName } ?: AppThemeMode.System
    var tabIndex by rememberSaveable { mutableIntStateOf(0) }
    var openBookId by rememberSaveable { mutableLongStateOf(-1L) }
    // 刚 open、书架还没追上的书 id：导入提交（store 提交成功）到 store.books 里出现这本书之间有一帧以上
    // 的延迟，这段时间 openBook 仍是 null。没有这个 pending 标记，下面的仲裁会在同一帧把阅读器关掉
    // （ACTION_VIEW 首次打开一本新书就停在书架，第二次打开才正常）。它只活到书架追上或宽限期结束。
    var pendingOpenBookId by remember { mutableLongStateOf(-1L) }
    // 路由可以恢复，用户点击的计时只属于当前打开会话。
    var epubOpenTiming by remember { mutableStateOf<EpubOpenTiming?>(null) }
    var fontSize by rememberSaveable { mutableIntStateOf(preferences.fontSize) }
    var lineHeight by rememberSaveable { mutableFloatStateOf(preferences.lineHeight) }
    var defaultSortName by rememberSaveable { mutableStateOf(preferences.defaultSort) }
    // 书架显示时订阅进度快照；阅读期间暂停订阅，避免隐藏书架随每次翻页重组。
    var progressEpoch by remember { mutableIntStateOf(0) }
    var progressReadyBookIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var progressReady by remember { mutableStateOf(false) }
    var progressLoadFailed by remember { mutableStateOf(false) }
    var progressRetry by remember { mutableIntStateOf(0) }
    var readerGeneration by remember { mutableLongStateOf(0L) }
    // 系统 VIEW URI 已消费到哪个 token；rememberSaveable 保证旋转/重建后不会把同一份文件再导入一次。
    var consumedViewIntentToken by rememberSaveable { mutableLongStateOf(Long.MIN_VALUE) }
    // 全文搜索命中位置：随本次打开一起交给阅读器，关闭阅读器即清空（重开同一本书不回到命中处）。
    var pendingJumpLocator by remember { mutableStateOf<Pair<Long, String>?>(null) }
    // 全文搜索覆盖层：压在 tab 之上、阅读器之下；命中后随开书一起关闭。
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    // 阅读统计 / 关于组覆盖层：同一层级，互斥使用（设置页一次只会点开一个）。
    var statsOpen by rememberSaveable { mutableStateOf(false) }
    var changelogOpen by rememberSaveable { mutableStateOf(false) }
    var licensesOpen by rememberSaveable { mutableStateOf(false) }
    // 书源管理：与统计/关于三页同构的全屏覆盖层，持有自己的探测状态。
    var zlibSourcesOpen by rememberSaveable { mutableStateOf(false) }
    // 书籍详情弹层：只记 id，数据始终从 store.books 现取（评分改完立刻回显）。
    var detailBookId by rememberSaveable { mutableStateOf<Long?>(null) }
    val defaultSort = LibrarySort.entries.firstOrNull { it.name == defaultSortName }
        ?: LibrarySort.RecentRead
    // 排序/筛选挂在外壳之上：横竖屏切换只换布局树，不重建这份状态。
    val libraryFilterState = rememberLibraryFilterState(defaultSort)

    val store = remember { LibraryStore(context) }
    LaunchedEffect(Unit) { store.ensureLoaded() }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // Z-Library P1b：账号状态、全屏二级页（登录 / 详情 / 下载记录）、下载卡片。
    val appContext = context.applicationContext
    val accountViewModel = remember(scope, appContext) {
        ZlibAccountViewModel(scope, appContext)
    }
    // 请求与结果随外壳存活，离开 Z-Library 再回来不重查、不丢已加载页。
    val zlibSearchViewModel = remember(scope, appContext) {
        ZlibSearchViewModel(scope, ZlibClient.get(appContext))
    }
    // P1.5 发现面：数据源由 discover 包提供（zlib 落地前是“接入中”占位，不造假数据）。
    val discoverRepository = remember(appContext) { DiscoverRepositoryProvider.create(appContext) }
    // 跨书全文搜索：查的是 search_documents（已导入的 EPUB 会自动建索引；打开书也会补建）。
    val searchViewModel = remember(scope, appContext, store) {
        SearchViewModel(
            scope,
            { LibraryRuntime.repository(appContext) },
            shelfRows = { LibraryCatalogBridge.bookRows(store.books) },
        )
    }
    // 阅读统计：页码只在 ReadingProgress 的落库路径汇总，记录器订阅那一个观察点，
    // 三个阅读器都不用改。会话随「打开/关闭书」开始与结束，期间每 60s 落一段，
    // 进程被杀最多丢一分钟；写库一律离开主线程（仓库契约是同步的）。
    val sessionRecorder = remember(appContext) {
        ReadingSessionRecorder(repositoryProvider = { LibraryRuntime.repository(appContext) })
    }
    DisposableEffect(sessionRecorder) {
        ReadingProgress.pageObserver = { _, page -> sessionRecorder.onPageChanged(page) }
        onDispose {
            ReadingProgress.pageObserver = null
            sessionRecorder.cancel()
        }
    }
    val statsViewModel = remember(scope, appContext) {
        StatsViewModel(scope, { LibraryRuntime.repository(appContext) })
    }
    // 只在覆盖层打开时重算：VM 在应用启动时就构造过一次（那时还没有会话行），
    // 不刷新会一直显示打开应用那一刻的空态。
    LaunchedEffect(statsOpen) {
        if (statsOpen) statsViewModel.refresh()
    }
    LaunchedEffect(appContext) { ZlibDownloadManager.init(appContext) }
    // P1.5 §11.7：二级页返回栈。空 = 主 tab 外壳；push/pop 只增删栈顶，
    // 栈内页面全部保持组合（见下方渲染），因此返回不重建父页、滚动位置/已加载页/展开态都不丢。
    var navStack by rememberSaveable(stateSaver = NavStackSaver) {
        mutableStateOf<List<NavEntry>>(emptyList())
    }
    var booklistHref by rememberSaveable { mutableStateOf("") }
    var categoryId by rememberSaveable { mutableStateOf("") }
    var categorySlug by rememberSaveable { mutableStateOf("") }
    var categoryName by rememberSaveable { mutableStateOf("") }

    // U5：登录返程。登录页压栈时记录「来源栈顶」（空串 = 主 tab）并递增会话号；
    // 异步登录成功回调只在「会话未换代 + login 仍是栈顶」时弹栈，用户已手动返回或
    // 重新进入登录页时只更新账号状态、绝不覆盖当前导航。
    var loginSession by rememberSaveable { mutableLongStateOf(0L) }
    var loginReturnTo by rememberSaveable { mutableStateOf("") }

    /** [hash]/[slug] 仅 detail 路由使用（task-21）：参数跟着栈条目走，不落全局状态。 */
    fun pushRoute(next: String, hash: String? = null, slug: String? = null) {
        navStack = navStack.push(next, hash, slug)
    }

    /**
     * 出栈。
     *
     * [expected] 非空时只在栈顶等于该路由时才弹栈，防止“迟到”的异步回调误伤下层页面：
     * 例如登录请求未完成时用户先返回（login 已出栈、detail 变成栈顶），随后登录成功
     * 回调再 pop，就会把 detail 也弹掉。异步回调一律传 expected = "login"。
     */
    fun popRoute(expected: String? = null) {
        if (navStack.isEmpty()) return
        if (expected != null && navStack.last().route != expected) return
        val removed = navStack.last()
        navStack = navStack.pop(expected)
        // U5：登录页真正出栈（返回键/系统返回/成功回调）即作废返程快照。
        if (removed.route == "login") loginReturnTo = ""
    }

    /** 登录是模态任务页：压栈，成功后 pop 回来源页（详情/发现页/主 tab 都能原样恢复）。 */
    val openLogin: () -> Unit = {
        loginSession += 1L
        loginReturnTo = navStack.lastOrNull()?.route.orEmpty()
        pushRoute("login")
    }
    val books: List<Book> = store.books
    // 搜索层存续期间书架变化也要作废旧请求，避免已移除书籍的迟到命中重新出现。
    LaunchedEffect(searchOpen, books) {
        if (searchOpen) searchViewModel.updateQuery(searchViewModel.query)
    }
    val openBook = remember(books, openBookId) { books.firstOrNull { it.id == openBookId } }
    // 图片保存接收器挂在阅读器的**根层**：这里无条件注册，launcher 与 pending 快照就不会随
    // 查看器关闭 / 切图 / TextReaderScreen 子树重建而注销——进程被系统回收后返回也还能续上。
    // 文本阅读器不再自己 remember，只通过参数拿到同一个实例。
    val imageSaveAction = rememberTextImageSaveAction(openBook?.title.orEmpty())
    val annotationStore = remember(appContext) { LibraryRuntime.lazyAnnotationStore(appContext) }

    DisposableEffect(openBook?.id) {
        val book = openBook
        if (book != null) {
            sessionRecorder.start(book.id, ReadingProgress.savedPage(appContext, book.id))
        }
        onDispose {
            if (book != null) {
                scope.launch(Dispatchers.IO) { sessionRecorder.stop() }
            }
        }
    }
    LaunchedEffect(openBook?.id) {
        if (openBook == null) return@LaunchedEffect
        while (true) {
            delay(60_000L)
            withContext(Dispatchers.IO) { sessionRecorder.flushIfDue() }
        }
    }

    LaunchedEffect(books, store.loading, progressRetry) {
        if (store.loading) return@LaunchedEffect
        progressLoadFailed = false
        val initialized = ReadingProgress.initialize(appContext) { store.books }
        if (initialized) {
            progressReadyBookIds = books.map { it.id }.toSet()
            progressReady = true
        }
        progressLoadFailed = !initialized
    }
    LaunchedEffect(openBookId) {
        if (openBookId >= 0L) return@LaunchedEffect
        ReadingProgress.snapshots.collect { progressEpoch += 1 }
    }

    // 书架首载后回填一次多格式全文索引（导入过的旧书可能从没被打开过）。
    // 判定在纯函数 SearchIndexBackfill.plan 里：只挑有生产索引器、有 id、没有书级 checkpoint 的书；
    // 逐个交给 SearchIndexing 自己的串行队列，不阻塞首屏，也不在这里并发索引。
    var searchBackfillStarted by remember { mutableStateOf(false) }
    LaunchedEffect(store.loading, books) {
        if (store.loading || searchBackfillStarted || books.isEmpty()) return@LaunchedEffect
        searchBackfillStarted = true
        withContext(Dispatchers.IO) {
            val indexStore = runCatching { LibraryRuntime.searchIndexStore(appContext) }.getOrNull()
                ?: return@withContext
            val pending = SearchIndexBackfill.plan(books) { format, bookId ->
                // 单本查询失败按「没有 checkpoint」处理：宁可多请求一次，也不漏建索引。
                runCatching { SearchIndexBackfill.isIndexed(indexStore, format, bookId) }
                    .getOrDefault(false)
            }
            for (book in pending) {
                val format = SearchIndexBackfill.formatOf(book) ?: continue
                SearchIndexRequests.request(appContext, book, format)
            }
        }
    }

    // 多选状态只在会话内有效（书源本身也还没有持久化）。
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var deleteDialogOpen by remember { mutableStateOf(false) }

    fun openReader(book: Book, fromBookClick: Boolean) {
        readerGeneration += 1L
        epubOpenTiming = if (fromBookClick && book.format == BookFormat.Epub) {
            EpubOpenTiming(book.id, System.nanoTime())
        } else {
            null
        }
        openBookId = book.id
        // 记下这次 open 的 id：书架状态追上来之前不许被仲裁关掉。已在书架的书会在下一次重组里清掉。
        pendingOpenBookId = book.id
    }

    fun closeReader() {
        epubOpenTiming = null
        pendingJumpLocator = null
        openBookId = -1L
        pendingOpenBookId = -1L
    }

    /**
     * 多格式全文索引的触发口（导入成功 / 书架回填共用）：书级 checkpoint 已存在就不排队。
     *
     * 读一次 index_state 放到 IO；[SearchIndexing.request] 内部按书去重、并用 Semaphore(1)
     * 串行索引，所以这里不为每本书另开并发通道。checkpoint 读失败就照旧请求一次——索引器还会按
     * 文件 size/mtime 与算法版本判定，多请求一次是廉价的，漏建索引才不可接受。
     */
    fun requestIndexIfNeeded(book: Book) {
        if (book.id <= 0L || book.filePath.isBlank()) return
        val format = SearchIndexBackfill.formatOf(book) ?: return
        scope.launch(Dispatchers.IO) {
            val indexed = runCatching {
                SearchIndexBackfill.isIndexed(
                    LibraryRuntime.searchIndexStore(appContext),
                    format,
                    book.id,
                )
            }.getOrDefault(false)
            if (!indexed) {
                SearchIndexRequests.request(appContext, book, format)
            }
        }
    }

    /**
     * 系统「打开方式」的落点：用户明确点开某个文件，所以不管格式都直接进阅读器
     * （EPUB 也一样，这正是 VIEW intent 与书架点击的区别）。
     *
     * 选择器导入不走这里——批量结果由 [summarizeBatchImport] 决定提示与是否自动打开，
     * 两条路径的唯一共同动作是 [requestIndexIfNeeded]。
     *
     * 先切阅读器，再把提示投递到 composition scope。showSnackbar 会挂起到超时
     * （Short 约 4s），不能让它挡在 openReader 前面，否则 VIEW 打开要延迟数秒。
     */
    fun openSharedDocument(book: Book, alreadyInLibrary: Boolean) {
        // 导入即建索引：不打开书也能被跨书搜索命中（重复导入的书若还没 checkpoint 也补一次）。
        requestIndexIfNeeded(book)
        val message = if (alreadyInLibrary) {
            "已在书架：《" + book.title + "》"
        } else {
            "已导入《" + book.title + "》"
        }
        openReader(book, fromBookClick = false)
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    // ACTION_VIEW：token 只消费一次；重复点同一个文件会命中 LibraryStore 的 URI/内容指纹去重，不新增条目。
    // 等书架首载完成再导入，避免冷启动时把「空索引」状态当成书架现状，也确保打开时 book 已在 store.books 里。
    // 直接在 LaunchedEffect 里 import：新 token 会取消旧导入，避免两个 scope.launch 并发后旧结果把新书顶掉。
    LaunchedEffect(viewIntentUri, viewIntentToken, store.loading) {
        if (store.loading) return@LaunchedEffect
        if (!shouldConsumeViewIntent(viewIntentUri, viewIntentToken, consumedViewIntentToken)) {
            return@LaunchedEffect
        }
        consumedViewIntentToken = viewIntentToken
        val incomingUri = viewIntentUri ?: return@LaunchedEffect
        store.importDocument(Uri.parse(incomingUri))
            .onSuccess { outcome ->
                openSharedDocument(
                    book = outcome.book,
                    alreadyInLibrary = outcome.alreadyInLibrary,
                )
            }
            .onFailure { throwable ->
                snackbarHostState.showSnackbar("导入失败：" + (throwable.message ?: "未知错误"))
            }
    }

    // 阅读器与书架状态的仲裁（纯函数在文件末尾，JVM 单测覆盖）。
    //
    // 关键约束：openReader 可能在「书刚提交进 store、store.books 还没更新」的那一帧被调用（ACTION_VIEW
    // 首次导入、批量导入自动打开）。此时 openBook 仍是 null，如果直接按「书不在书架」关掉阅读器，用户
    // 会看到阅读器闪一下又回到书架。所以刚 open 的 id 先记成 pending，等书架追上；宽限期满还没出现才关
    // —— 书真的被删（pending 为 -1）时立刻关，不能为了这个修复把「删书后阅读器还开着」变成常态。
    LaunchedEffect(books, store.loading, openBookId) {
        val target = openBookId
        when (reconcileOpenBook(target, openBook != null, store.loading, pendingOpenBookId == target)) {
            OpenBookReconcile.Idle -> Unit
            OpenBookReconcile.Keep -> pendingOpenBookId = -1L
            OpenBookReconcile.Close -> closeReader()
            OpenBookReconcile.AwaitLibrary -> {
                delay(OpenBookSettleMillis)
                // 二次判定用同一个纯函数（settled = true 表示宽限期已过，pending 不再豁免）。
                val resolution = reconcileOpenBook(
                    openBookId = target,
                    inLibrary = books.any { it.id == target },
                    loading = store.loading,
                    pendingOpen = pendingOpenBookId == target,
                    settled = true,
                )
                // 期间切到别的书/关掉阅读器：这次仲裁已过期，交给新一轮 effect。
                if (openBookId != target) return@LaunchedEffect
                when (resolution) {
                    // 书架在延迟期间追上了（effect 会被 books 变化重启，这里只是兜底）。
                    OpenBookReconcile.Keep -> pendingOpenBookId = -1L
                    OpenBookReconcile.Close -> closeReader()
                    OpenBookReconcile.Idle, OpenBookReconcile.AwaitLibrary -> Unit
                }
            }
        }
    }

    fun exitSelection() {
        selectionMode = false
        selectedIds = emptySet()
        deleteDialogOpen = false
    }

    // 批量导入：多选后按选择顺序逐本调用 importDocument（不并发）。复制/判重/登记与取消回收仍在
    // LibraryStore 内部完成，所以中途取消只会丢掉「正在导入的那一本」的副本，不会留下半本书或孤儿文件。
    var batchImportRunning by remember { mutableStateOf(false) }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> ->
        // 取消选择返回空列表：什么都不导入，也不提示。
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            batchImportRunning = true
            val summary = try {
                // 失败行要文件名：provider 的 DISPLAY_NAME 优先，查询统一放 IO。
                val labels = withContext(Dispatchers.IO) { uris.map { importedFileLabel(context, it) } }
                val items = ArrayList<BatchImportItem>(uris.size)
                for (index in uris.indices) {
                    val label = labels[index]
                    // importDocument 正常以 Result 报错；provider 断开这类硬异常也按单本失败记账，
                    // 不能让第 3 个文件把后面 5 个一起带走。协程取消例外，必须继续往上抛。
                    val outcome = try {
                        store.importDocument(uris[index])
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        items += BatchImportItem.Failed(label, error.message ?: "未知错误")
                        continue
                    }
                    items += outcome.fold(
                        onSuccess = { imported ->
                            // 新书与「已在书架」都可能还没有 checkpoint：顺手补一次，索引本身仍是异步的。
                            requestIndexIfNeeded(imported.book)
                            if (imported.alreadyInLibrary) {
                                BatchImportItem.Duplicate(imported.book)
                            } else {
                                BatchImportItem.Added(imported.book)
                            }
                        },
                        // 单本失败只记一条：importDocument 已在取消/失败路径回收副本，后续文件继续导入。
                        onFailure = { throwable ->
                            BatchImportItem.Failed(label, throwable.message ?: "未知错误")
                        },
                    )
                }
                summarizeBatchImport(items)
            } finally {
                batchImportRunning = false
            }
            // 只有「全部成功且新增恰好 1 本 PDF」才自动打开；批量导入不连续弹阅读器。
            summary.autoOpenBook?.let { openReader(it, fromBookClick = false) }
            summary.message()?.let { snackbarHostState.showSnackbar(it) }
        }
    }
    val launchImport: () -> Unit = {
        // 导入进行中不再排第二个批次：顺序导入 + 单写者，重复进入只会让用户以为按钮没反应。
        if (!batchImportRunning) {
            // MIME 清单由 BookFormat 派生：加格式时只改枚举，这里不会再漏一个（漏了用户在系统选择器里就看不到自己的书）。
            importLauncher.launch(BookFormat.importMimeTypes().toTypedArray())
        }
    }
    val confirmDelete: () -> Unit = confirm@{
        val ids = ShelfSelectionScope.retain(selectedIds, ShelfSelectionScope.idsOf(books))
        deleteDialogOpen = false
        if (ids.isEmpty()) {
            exitSelection()
            return@confirm
        }
        scope.launch {
            store.removeBooks(ids)
                .onSuccess { removedCount ->
                    exitSelection()
                    snackbarHostState.showSnackbar("已删除 " + removedCount + " 本书")
                }
                .onFailure {
                    // 写索引失败：内存/磁盘都没变，保留选中态让用户可以直接重试。
                    snackbarHostState.showSnackbar("删除失败，请重试")
                }
        }
    }

    BackHandler(enabled = openBook == null && selectionMode) { exitSelection() }
    // 返回 = 弹栈：书单详情 → 书单列表 → 发现页 / 书架，父页状态原样保留。
    BackHandler(enabled = openBook == null && navStack.isNotEmpty()) { popRoute() }
    BackHandler(enabled = openBook == null && navStack.isEmpty() && !selectionMode && tabIndex != 0) {
        tabIndex = 0
    }

    val reduceMotion = Motion.isReducedMotion(LocalContext.current)

    ParticleBookTheme(mode = themeMode) {
        // 放在主题内：busy AlertDialog 与入口选择对话框才能用同一套 M3 配色。
        val importHtmlDirectory = rememberHtmlDirectoryImporter(
            store = store,
            snackbarHostState = snackbarHostState,
            onImported = { outcome ->
                val book = outcome.book
                if (outcome.alreadyInLibrary) {
                    scope.launch {
                        snackbarHostState.showSnackbar("已在书架：《" + book.title + "》")
                        openReader(book, fromBookClick = false)
                    }
                } else {
                    scope.launch {
                        snackbarHostState.showSnackbar(
                            "已导入《" + book.title + "》；文件夹资源已复制；仅显示正文与本地插图，CSS/字体不排版",
                        )
                    }
                }
            },
        )

        Box(modifier = Modifier.fillMaxSize()) {
        val configuration = LocalConfiguration.current
        // 914×411dp 的手机横屏命中；竖屏、以及高度 ≥480dp 的平板横屏都不命中。
        val compactLandscape =
            configuration.screenWidthDp >= 600 && configuration.screenHeightDp < 480

        // 主 tab 外壳始终保留；每个 tab 的内容由 MainTabContent 按独立状态槽保存，
        // 二级页与阅读器都是叠层，返回时书架/Z-Library/设置页的滚动位置、搜索词、选中态原样保留（§11.7）。
        AppShell(
            compactLandscape = compactLandscape,
            tabIndex = tabIndex,
            reduceMotion = reduceMotion,
            onTabSelected = { next ->
                if (next != tabIndex) {
                    focusManager.clearFocus(force = true)
                    keyboard?.hide()
                    tabIndex = next
                }
            },
            snackbarHostState = snackbarHostState,
            selectionMode = selectionMode,
            canDelete = selectedIds.isNotEmpty(),
            onDelete = { if (selectedIds.isNotEmpty()) deleteDialogOpen = true },
            onBookInfo = selectedIds.singleOrNull()?.let { id ->
                { detailBookId = id }
            },
        ) { tab ->
            when (tab) {
                0 -> LibraryScreen(
                    books = books,
                    loading = store.loading,
                    error = store.error,
                    selectionMode = selectionMode,
                    selectedIds = selectedIds,
                    onOpenBook = { book ->
                        openReader(book, fromBookClick = true)
                        exitSelection()
                    },
                    onEnterSelection = { book ->
                        selectionMode = true
                        selectedIds = setOf(book.id)
                    },
                    onToggleSelection = { book ->
                        val next = if (book.id in selectedIds) {
                            selectedIds - book.id
                        } else {
                            selectedIds + book.id
                        }
                        if (next.isEmpty()) {
                            exitSelection()
                        } else {
                            selectedIds = next
                        }
                    },
                    onReplaceSelection = { ids ->
                        val retained = ShelfSelectionScope.retain(ids, ShelfSelectionScope.idsOf(books))
                        if (retained.isEmpty()) {
                            exitSelection()
                        } else {
                            selectedIds = retained
                        }
                    },
                    onExitSelection = { exitSelection() },
                    onStartSelectionMode = {
                        selectionMode = true
                        selectedIds = emptySet()
                    },
                    onImportClick = launchImport,
                    onImportHtmlDirectory = importHtmlDirectory,
                    onCrossBookSearch = { searchOpen = true },
                    onReadingStatsClick = { statsOpen = true },
                    onDownloadsClick = {
                        // 下载历史是 Z-Library tab 的二级页：切过去再压栈，书架不留覆盖层。
                        tabIndex = 1
                        pushRoute("downloads")
                    },
                    onRetry = { scope.launch { store.reload() } },
                    filterState = libraryFilterState,
                    defaultSort = defaultSort,
                    progressEpoch = progressEpoch,
                )

                1 -> DiscoverScreen(
                    account = accountViewModel.account,
                    viewModel = zlibSearchViewModel,
                    onLoginClick = { openLogin() },
                    onLogout = { accountViewModel.logout() },
                    onDownloadsClick = { pushRoute("downloads") },
                    onOpenDetail = { hash, slug -> pushRoute("detail", hash, slug) },
                    onBooklistsClick = { pushRoute("booklists") },
                    onPopularClick = { pushRoute("popular") },
                    onCategoriesClick = { pushRoute("categories") },
                )

                else -> SettingsScreen(
                    themeMode = themeMode,
                    onThemeModeChange = { mode ->
                        themeModeName = mode.name
                        preferences.themeMode = mode
                    },
                    fontSize = fontSize,
                    onFontSizeChange = { size ->
                        fontSize = size
                        preferences.fontSize = size
                    },
                    lineHeight = lineHeight,
                    onLineHeightChange = { value ->
                        lineHeight = value
                        preferences.lineHeight = value
                    },
                    defaultSort = defaultSort,
                    onDefaultSortChange = { option ->
                        defaultSortName = option.name
                        preferences.defaultSort = option.name
                        // 书架状态常驻外壳：改默认排序后立即生效，而不是等下次冷启动。
                        libraryFilterState.sortState.value = option
                    },
                    onImportClick = launchImport,
                    onClearReadingRecords = {
                        scope.launch {
                            // 真清数据：progress 表 + reading_sessions 表（失败保留快照，可直接重试）。
                            val cleared = withContext(Dispatchers.IO) {
                                runCatching { ReadingProgress.clearAll(appContext) }.getOrDefault(false)
                            }
                            if (cleared) {
                                // 书架进度条与统计页都读同一批数据：清完立刻重算，别等下次打开。
                                progressEpoch += 1
                                statsViewModel.refresh()
                                snackbarHostState.showSnackbar("已清除所有阅读记录")
                            } else {
                                snackbarHostState.showSnackbar("清除失败，阅读记录未改动")
                            }
                        }
                    },
                    account = accountViewModel.account,
                    onLoginClick = { openLogin() },
                    onLogout = { accountViewModel.logout() },
                    onDownloadsClick = { pushRoute("downloads") },
                    onReadingStatsClick = { statsOpen = true },
                    onChangelogClick = { changelogOpen = true },
                    onLicensesClick = { licensesOpen = true },
                    onZlibSourcesClick = { zlibSourcesOpen = true },
                    onSettingsRestored = {
                        // 设置恢复只覆盖 37 个全局键；字号/行高在 AppRoot 里另有
                        // rememberSaveable 状态，必须从 SettingsStore 重新读取。
                        fontSize = preferences.fontSize
                        lineHeight = preferences.lineHeight
                    },
                )
            }
        }

        // P1.5 二级页：整条返回栈都保持组合（父页在栈里不会离开组合），最上层不透明背景截住输入。
        // 返回 = popRoute()，父页的 ViewModel / LazyListState / 展开态自然原样保留。
        for (index in navStack.indices) {
            val entry = navStack[index]
            val stackRoute = entry.route
            // P2（p15-code-audit §1）：只有栈顶是活跃层。非栈顶层仍然保持组合
            // （ViewModel / LazyListState / 已加载页原样保留），但被压成 0 约束：
            // 隐藏期间不做常规布局、不组合列表可见项，因此不会触发列表自动翻页、
            // 懒加载封面等由布局驱动的副作用。回到栈顶时恢复全屏约束。
            val isActiveLayer = index == navStack.lastIndex
            key(index, stackRoute) {
                Box(
                    modifier = Modifier
                        .then(if (isActiveLayer) Modifier.fillMaxSize() else Modifier.size(0.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .pointerInput(stackRoute) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent()
                                }
                            }
                        },
                ) {
                    when (stackRoute) {
                        "login" -> {
                            // U5：记下这一层登录页所属会话与来源快照，迟到成功回调不跨会话/跨导航。
                            val openSession = remember { loginSession }
                            val returnTo = remember { loginReturnTo }
                            ZlibLoginScreen(
                                viewModel = accountViewModel,
                                onBack = { popRoute() },
                                onLoginSuccess = {
                                    if (
                                        canCompleteLoginReturn(
                                            openSession,
                                            loginSession,
                                            navStack.map { it.route },
                                            returnTo,
                                        )
                                    ) {
                                        popRoute(expected = "login")
                                    } else {
                                        // 用户已返回/已重新登录：只保留账号状态更新，不动导航。
                                        loginReturnTo = ""
                                    }
                                },
                            )
                        }

                        "detail" -> {
                            // task-21：每层详情独立 ViewModel —— 共享 ViewModel 时，A 层隐藏期间
                            // 会被 B 层的加载结果覆盖，返回 A 仍显示 B。参数也从本层条目取。
                            val layerScope = rememberCoroutineScope()
                            val layerViewModel = remember(layerScope) {
                                ZlibDetailViewModel(layerScope, appContext)
                            }
                            ZlibDetailScreen(
                                viewModel = layerViewModel,
                                store = store,
                                hash = entry.hash.orEmpty(),
                                slug = entry.slug?.takeIf { it.isNotBlank() },
                                // task-58：账号状态从 Observable 的账号 ViewModel 传入，
                                // 登录/退出后详情层随重组立即刷新按钮，不再组合期同步读 prefs；
                                // accountKey 让换账号时重建在线阅读入口状态，不复用旧会话票据。
                                loggedIn = accountViewModel.account != null,
                                accountKey = accountViewModel.account?.email
                                    ?: accountViewModel.account?.name,
                                onBack = { popRoute() },
                                onOpenBook = { book -> openReader(book, fromBookClick = true) },
                                onRequireLogin = { openLogin() },
                                // A12 + task-21：推荐卡压入新的 detail 条目（带新 hash/slug），
                                // 返回时弹掉本层，自然回到上一本书。
                                onOpenDetail = { hash, slug -> pushRoute("detail", hash, slug) },
                            )
                        }

                        "downloads" -> ZlibDownloadsScreen(
                            store = store,
                            onBack = { popRoute() },
                            onOpenBook = { book -> openReader(book, fromBookClick = true) },
                            // D1 A-lite：默认下载目录无法被系统文件管理器直达，压入应用内文件列表页。
                            onOpenDownloadFolder = { pushRoute("downloadFolder") },
                        )

                        // D1 A-lite：应用内下载文件夹浏览器（默认目录）。SAF 自定义目录不经过这里。
                        "downloadFolder" -> ZlibDownloadFolderScreen(
                            store = store,
                            onBack = { popRoute() },
                            onOpenBook = { book -> openReader(book, fromBookClick = true) },
                            // 下载目录切换仍在设置页：清空二级栈回到主 tab，避免设置页被压在下载页下面。
                            onOpenSettings = {
                                navStack = emptyList()
                                tabIndex = 2
                            },
                        )

                        // P1.5 发现面（书单 / 榜单 / 分类）：返回回父页，不跳级、不重建。
                        "booklists" -> BooklistsScreen(
                            repository = discoverRepository,
                            onBack = { popRoute() },
                            onOpenBooklist = { href ->
                                booklistHref = href
                                pushRoute("booklist")
                            },
                        )

                        "booklist" -> BooklistDetailScreen(
                            repository = discoverRepository,
                            href = booklistHref,
                            onBack = { popRoute() },
                            onOpenBook = { hash, slug -> pushRoute("detail", hash, slug) },
                        )

                        "popular" -> PopularScreen(
                            repository = discoverRepository,
                            onBack = { popRoute() },
                            onOpenBook = { hash, slug -> pushRoute("detail", hash, slug) },
                        )

                        "categories" -> CategoriesScreen(
                            repository = discoverRepository,
                            onBack = { popRoute() },
                            onOpenCategory = { id, slug, name ->
                                categoryId = id
                                categorySlug = slug
                                categoryName = name
                                pushRoute("categoryList")
                            },
                        )

                        "categoryList" -> CategoryListScreen(
                            repository = discoverRepository,
                            categoryId = categoryId,
                            slug = categorySlug,
                            name = categoryName,
                            onBack = { popRoute() },
                            onOpenBook = { hash, slug -> pushRoute("detail", hash, slug) },
                        )

                        else -> Unit
                    }
                }
            }
        }

        // 全文搜索：全屏覆盖层。命中后把 locator 交给阅读器（pendingJumpLocator），
        // 搜索层自身不持有业务状态，关闭即清词，重开不会看到上一轮的残留结果。
        if (searchOpen) {
            val closeSearch: () -> Unit = {
                searchOpen = false
                searchViewModel.updateQuery("")
                searchViewModel.dispose()
            }
            BackHandler(onBack = closeSearch)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent()
                            }
                        }
                    },
            ) {
                SearchScreen(
                    state = searchViewModel.state,
                    onQueryChange = searchViewModel::updateQuery,
                    onBack = closeSearch,
                    onOpenHit = { hit ->
                        val target = books.firstOrNull { it.id == hit.bookId }
                        if (target == null) {
                            scope.launch { snackbarHostState.showSnackbar("这本书已经不在书架里") }
                        } else {
                            pendingJumpLocator = target.id to hit.locator
                            closeSearch()
                            openReader(target, fromBookClick = false)
                        }
                    },
                )
            }
        }

        // 阅读统计 / 更新日志 / 开源许可：三个全屏覆盖层，与搜索层同构（不透明背景 + 拦截输入 +
        // BackHandler），关闭即从组合移除，下次打开重新读资产与统计。
        if (statsOpen) {
            val closeStats: () -> Unit = { statsOpen = false }
            BackHandler(onBack = closeStats)
            FullScreenOverlay(onDismiss = closeStats) {
                StatsScreen(
                    state = statsViewModel.state,
                    onBack = closeStats,
                    onRetry = statsViewModel::refresh,
                )
            }
        }
        if (changelogOpen) {
            val closeChangelog: () -> Unit = { changelogOpen = false }
            val entries = remember(appContext) {
                AboutJson.parseChangelog(readAsset(appContext, "about/changelog.json"))
            }
            val versionName = remember(appContext) {
                runCatching {
                    appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
                }.getOrNull().orEmpty()
            }
            BackHandler(onBack = closeChangelog)
            FullScreenOverlay(onDismiss = closeChangelog) {
                ChangelogScreen(
                    entries = entries,
                    currentVersion = versionName,
                    onBack = closeChangelog,
                )
            }
        }
        if (licensesOpen) {
            val closeLicenses: () -> Unit = { licensesOpen = false }
            val entries = remember(appContext) {
                AboutJson.parseLicenses(readAsset(appContext, "about/licenses.json"))
            }
            BackHandler(onBack = closeLicenses)
            FullScreenOverlay(onDismiss = closeLicenses) {
                LicensesScreen(entries = entries, onBack = closeLicenses)
            }
        }

        if (zlibSourcesOpen) {
            val closeSources: () -> Unit = { zlibSourcesOpen = false }
            BackHandler(onBack = closeSources)
            FullScreenOverlay(onDismiss = closeSources) {
                ZlibSourcesScreen(onBack = closeSources)
            }
        }

        // 书籍详情：从书架多选底栏的「书籍信息」进入；只对当前 books 里的活条目渲染，
        // 删除或数据重载后自动消失（不额外维护副本）。
        val detailBook = detailBookId?.let { id -> books.firstOrNull { it.id == id } }
        if (detailBook != null) {
            val closeDetail: () -> Unit = { detailBookId = null }
            BackHandler(onBack = closeDetail)
            val progressLabel = remember(detailBook.id, progressEpoch) {
                ReadingProgress.percentLabel(appContext, detailBook.id)?.takeIf { it.isNotBlank() }
            }
            BookDetailSheet(
                book = detailBook,
                progressLabel = progressLabel,
                onRatingChange = { rating ->
                    // 写索引是 suspend + IO：评分失败只回滚到旧值（store 不提交内存），这里不伪造成功。
                    scope.launch { store.setRating(detailBook.id, rating) }
                },
                onDismiss = closeDetail,
                // 元数据编辑的写路径由书架数据源提供：返回 true 才算落盘，失败时详情页保留编辑态。
                onSaveMetadata = libraryMetadataSaver(store),
            )
        }

        // 阅读器：全屏覆盖层（主外壳 + 返回栈保持组合）。用 AnimatedContent 的 target 值兜住
        // 退出动画期间的最后一本书，避免退回书架时内容闪空。
        AnimatedContent(
            targetState = openBook,
            modifier = Modifier.fillMaxSize(),
            transitionSpec = {
                // 无障碍：系统移除动画时只做瞬时切换，不做缩放/位移。
                // 用 EnterTransition.None / ExitTransition.None 表达「零时长」，
                // 不写 tween(0)：时长字面量属于动效 token 的地盘（Motion.kt）。
                if (reduceMotion) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else if (targetState != null) {
                    // 书架 ↔ 阅读器：缩放 + 淡入淡出（SharedTransitionLayout 没有稳定 API，spec 允许的降级方案）。
                    (fadeIn(Motion.enterFade<Float>()) +
                        scaleIn(initialScale = 0.94f, animationSpec = Motion.enterSpatial<Float>()))
                        .togetherWith(fadeOut(Motion.exitFade<Float>()))
                } else {
                    fadeIn(Motion.enterFade<Float>())
                        .togetherWith(
                            fadeOut(Motion.exitFade<Float>()) +
                                scaleOut(targetScale = 0.96f, animationSpec = Motion.exitSpatial<Float>()),
                        )
                }
            },
            label = "shelfToReader",
        ) { readingBook ->
            if (readingBook != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface)
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent()
                                }
                            }
                        },
                ) {
                    if (progressReady && readingBook.id in progressReadyBookIds) {
                        ReaderScreen(
                            book = readingBook,
                            annotationStore = annotationStore,
                            initialLocator = pendingJumpLocator
                                ?.takeIf { it.first == readingBook.id }
                                ?.let { ReaderLocator.decode(it.second) },
                            openStartedAtNanos = epubOpenTiming?.takeIf { it.bookId == readingBook.id }?.startedAtNanos,
                            // 字号 / 行高：设置页与阅读器弹层改的是同一份偏好（SettingsStore 的
                            // fontSize / lineHeight 键），改完立刻作用于 EPUB 排版，不用重开书。
                            fontSizeSp = fontSize.toFloat(),
                            lineHeightMultiplier = lineHeight,
                            onFontSizeChange = { sp ->
                                val next = normalizeFontSize(sp).toInt()
                                if (next != fontSize) {
                                    fontSize = next
                                    preferences.fontSize = next
                                }
                            },
                            onLineHeightChange = { multiplier ->
                                val next = normalizeLineHeight(multiplier)
                                if (next != lineHeight) {
                                    lineHeight = next
                                    preferences.lineHeight = next
                                }
                            },
                            onBack = {
                                val closingGeneration = readerGeneration
                                scope.launch {
                                    val saved = ReadingProgress.flush()
                                    if (openBookId == readingBook.id && readerGeneration == closingGeneration) {
                                        closeReader()
                                        progressEpoch += 1
                                        if (!saved) {
                                            snackbarHostState.showSnackbar("阅读进度尚未保存，稍后自动重试")
                                        }
                                    }
                                }
                            },
                            imageSaveAction = imageSaveAction,
                        )
                    } else {
                        BackHandler { closeReader() }
                        Column(
                            modifier = Modifier.align(Alignment.Center).padding(Spacing.lg),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(Spacing.md),
                        ) {
                            if (progressLoadFailed) {
                                Text("阅读记录加载失败", style = MaterialTheme.typography.titleMedium)
                                Text("请重试以恢复上次的阅读位置", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                FilledTonalButton(onClick = { progressRetry += 1 }) { Text("重试") }
                            } else {
                                LoadingIndicator()
                                Text("正在恢复阅读位置…", style = MaterialTheme.typography.bodyMedium)
                            }
                            TextButton(onClick = { closeReader() }) { Text("返回书架") }
                        }
                    }
                }
            } else {
                Box(Modifier.fillMaxSize())
            }
        }

        // R5-d / P1c / U6：同一次下载失败只在一个位置表达，避免「页内错误 + 全局卡片」同屏。
        // §11.6 + U6 冻结：全局下载卡片只在主 tab（书架/发现/设置，navStack 为空）渲染。
        // 二级页（登录/详情/发现面/下载记录等）各自有内联状态；阅读器是全屏沉浸页也不渲染。
        // 主 tab 上最多显示 2 张卡片，其余收进「还有 N 个 · 查看全部」进下载记录页（U6）。
        if (navStack.isEmpty() && openBook == null) {
            // U7：下载任务订阅下移到卡片子树，根节点不再 collect tasks（150ms 进度更新
            // 只重组这里，不重建整个 AppShell / navStack / 阅读器树）。
            ZlibDownloadCardsHost(
                store = store,
                onLogin = openLogin,
                onViewAll = { pushRoute("downloads") },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        }
    }

    if (deleteDialogOpen && selectedIds.isNotEmpty()) {
        ParticleBookTheme(mode = themeMode) {
            AlertDialog(
                onDismissRequest = { deleteDialogOpen = false },
                title = { Text("删除 " + selectedIds.size + " 本书？") },
                text = { Text("会移除书架记录、应用内书籍副本、阅读进度和关联下载记录。导入源文件与已完成下载的原文件会保留。此操作不可撤销。") },
                confirmButton = {
                    TextButton(onClick = confirmDelete, enabled = selectedIds.isNotEmpty()) {
                        Text("删除", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { deleteDialogOpen = false }) { Text("取消") }
                },
            )
        }
    }
}

/**
 * U7：下载卡片宿主。任务流只在这个子树里 collect —— 进度刷新只重组本 composable，
 * 不再把下载列表作为 AppRoot 的参数，根节点的重组范围收敛到「卡片出现/消失」。
 */
@Composable
private fun ZlibDownloadCardsHost(
    store: LibraryStore,
    onLogin: () -> Unit,
    onViewAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tasks by ZlibDownloadManager.tasks.collectAsState()
    if (tasks.isEmpty()) return
    // P1c P2-5：token 是「距屏底总量」，与胶囊上沿（124/132dp）留 16/12dp；
    // 不再叠 navigationBarsPadding()（旧实现实际 176dp，与胶囊间距 52dp）。
    val bottomPadding = if (LocalDensity.current.fontScale >= 1.3f) {
        Spacing.listBottomInsetLarge + Spacing.sm
    } else {
        Spacing.listBottomInset + Spacing.sm
    }
    ZlibDownloadCardsOverlay(
        tasks = tasks,
        onCancel = { id -> ZlibDownloadManager.cancel(id) },
        onRetry = { id -> ZlibDownloadManager.retry(id, store) },
        onDismiss = { id -> ZlibDownloadManager.dismiss(id) },
        onDiscard = { id -> ZlibDownloadManager.discard(id) },
        onReimport = { id -> ZlibDownloadManager.reimport(id, store) },
        onLogin = onLogin,
        onViewAll = onViewAll,
        modifier = modifier.padding(bottom = bottomPadding),
    )
}

/**
 * 导航外壳：
 * - 竖屏：内容全屏 + 底部悬浮胶囊 [NavCapsule]（288×64dp 三等分 / 距底 insets+12dp）；
 * - 手机横屏：左侧 NavigationRail 80dp（A2 几何不变，无底部胶囊）。
 * 多选时底部换成 SelectionBar（横屏 rail 仍显示）。
 */
@Composable
internal fun AppShell(
    compactLandscape: Boolean,
    tabIndex: Int,
    reduceMotion: Boolean,
    onTabSelected: (Int) -> Unit,
    snackbarHostState: SnackbarHostState,
    selectionMode: Boolean,
    canDelete: Boolean,
    onDelete: () -> Unit,
    /** 单选时的「书籍信息」动作；多选或空选传 null（按钮禁用，不隐藏，避免底栏宽度跳动）。 */
    onBookInfo: (() -> Unit)?,
    content: @Composable (Int) -> Unit,
) {
    // 横竖屏走两套完全不同的布局树：contentStateHolder 让 rotate 后各 tab 的 rememberSaveable
    // 仍能恢复；MainTabContent 再按 tab 分槽，切 tab 时滚动/搜索/面板状态不会串页。
    // 排序与筛选已上提到 AppRoot，不依赖这里。
    val contentStateHolder = rememberSaveableStateHolder()
    val currentTab by rememberUpdatedState(tabIndex)
    val currentReduceMotion by rememberUpdatedState(reduceMotion)
    val currentContent by rememberUpdatedState(content)
    // 同一组合实例在 rail / 胶囊布局之间移动，保留 rememberSaveable 的子级位置键。
    val movableMainTabContent = remember(contentStateHolder) {
        movableContentOf {
            MainTabContent(
                tabIndex = currentTab,
                stateHolder = contentStateHolder,
                reduceMotion = currentReduceMotion,
                content = currentContent,
            )
        }
    }
    if (compactLandscape) {
        // 整个区域先避让右侧系统栏（横屏三键导航是右侧竖条）：顶栏 / FAB 都在这个 Row 里，
        // 这样 FAB 不会被导航条压住；insets 在这里被消费，子级不会重复加内边距。
        Row(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End)),
        ) {
            NavigationRail(modifier = Modifier.fillMaxHeight()) {
                TopLevel.entries.forEachIndexed { index, destination ->
                    NavigationRailItem(
                        selected = tabIndex == index,
                        onClick = { onTabSelected(index) },
                        icon = {
                            Icon(
                                imageVector = if (tabIndex == index) {
                                    destination.selectedIcon
                                } else {
                                    destination.icon
                                },
                                contentDescription = null,
                            )
                        },
                        label = {
                            Text(
                                text = destination.label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }
            Scaffold(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                // 横屏 rail 布局没有悬浮胶囊：Snackbar 只避让系统导航条 + 16dp。
                snackbarHost = { AppSnackbarHost(snackbarHostState, aboveCapsule = false) },
                bottomBar = {
                    if (selectionMode) SelectionBar(onDelete = onDelete, onBookInfo = onBookInfo, canDelete = canDelete)
                },
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = innerPadding.calculateBottomPadding()),
                ) {
                    movableMainTabContent()
                }
            }
        }
    } else {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.surface,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            // 竖屏主 tab 有悬浮胶囊：Snackbar 底边落在胶囊上沿 + 8dp（132/140dp，已含导航条）。
            snackbarHost = { AppSnackbarHost(snackbarHostState, aboveCapsule = true) },
            bottomBar = {
                if (selectionMode) SelectionBar(onDelete = onDelete, onBookInfo = onBookInfo, canDelete = canDelete)
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = innerPadding.calculateBottomPadding())
                    // 横屏时系统三键导航在屏幕右侧：只避让左右安全区，底部由胶囊自己处理。
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
                    ),
            ) {
                movableMainTabContent()
                if (!selectionMode) {
                    NavCapsule(
                        tabIndex = tabIndex,
                        onTabSelected = onTabSelected,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(bottom = Spacing.sm),
                    )
                }
            }
        }
    }
}

/**
 * 阅读器打开请求与书架状态之间的仲裁结果。
 *
 * 四种结果对应四种真实时序：书架还没首载完（[Idle]）、书已在书架（[Keep]）、刚 open 但书架状态
 * 还没追上（[AwaitLibrary]）、书确定不在书架（[Close]，被删或导入结果被并发移除）。
 */
internal enum class OpenBookReconcile {
    Idle,
    Keep,
    AwaitLibrary,
    Close,
}

/**
 * 判断「这次 openBookId 该不该继续打开阅读器」。
 *
 * 抽成纯函数是因为它要覆盖的正是导入与书架状态之间的**时序竞态**：ACTION_VIEW 首次打开一本新书时，
 * openReader 在 store 提交成功之后、store.books 更新之前执行，那一帧里书架里还没有这本书。
 * 旧实现直接按「不在书架」关掉阅读器，于是首次打开停在书架、第二次打开才正常。
 *
 * @param openBookId 当前请求打开的书籍 id（-1 表示没有）
 * @param inLibrary 书架当前是否已包含这本书
 * @param loading 书架是否还在首载
 * @param pendingOpen 这次 open 是否是刚发生、还在等书架追上
 * @param settled 宽限期是否已过：过了之后 pending 不再豁免，避免书永远不出现时停在加载页
 */
internal fun reconcileOpenBook(
    openBookId: Long,
    inLibrary: Boolean,
    loading: Boolean,
    pendingOpen: Boolean,
    settled: Boolean = false,
): OpenBookReconcile = when {
    // 首载没结束就下结论会把「还没读到索引」当成「书不存在」。
    loading || openBookId < 0L -> OpenBookReconcile.Idle
    inLibrary -> OpenBookReconcile.Keep
    pendingOpen && !settled -> OpenBookReconcile.AwaitLibrary
    else -> OpenBookReconcile.Close
}

/**
 * 等书架状态追上刚 open 的书的宽限期。
 *
 * 一帧通常就够（store 用状态流提交后立刻重组），但导入成功 → 书架列表更新要经过一次数据库读取与
 * 列表 diff；1s 在真机上足够宽，而书真的被删时这条路径根本不走（pending 为 -1，立即关）。
 */
private const val OpenBookSettleMillis = 1_000L

/** 选中胶囊在 primaryContainer 与 primary 之间的混合比例：比容器色深一档，仍保留 onPrimaryContainer 对比。 */
private const val NavIndicatorPrimaryMix = 0.35f

/** 深色容器判定阈值：低于此亮度不再混 primary，避免抬高底色、压低文字对比度。 */
private const val NavIndicatorDarkContainerLuminance = 0.5f

/**
 * 选中胶囊颜色：浅色容器向 primary 混一档；深色容器本身已足够深，保持原色。
 * 抽成纯函数，便于 JVM 测试覆盖两个主题分支。
 */
internal fun navIndicatorColor(containerColor: Color, primaryColor: Color): Color =
    if (containerColor.luminance() < NavIndicatorDarkContainerLuminance) {
        containerColor
    } else {
        lerp(containerColor, primaryColor, NavIndicatorPrimaryMix)
    }

/**
 * 悬浮胶囊底栏（§17.2.4 / R5）：288×64dp 三等分（88dp/项），无导入圆钮、无竖分隔。
 * full 圆角、surfaceContainerHigh@98% + 1dp outlineVariant 描边 + 柔和投影；选中项为浅色加深、深色保持容器色的药丸。
 */
@Composable
private fun NavCapsule(
    tabIndex: Int,
    onTabSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = CircleShape
    // 200% 字号：胶囊全宽（288dp 不够分），高 72dp（V7 允许）；图标在上、标签在下，避免「Z-Libr…」截断。
    val largeFont = LocalDensity.current.fontScale >= 1.3f
    val widthModifier = if (largeFont) {
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.md)
    } else {
        Modifier.width(Spacing.navCapsuleWidth)
    }
    // 72dp = 48dp 命中区 + 24dp 两行排布余量；64dp 是两行排布下的单项高度。
    val capsuleHeight = if (largeFont) Spacing.minTouchTarget + Spacing.lg else Spacing.navCapsuleHeight
    val itemHeight = if (largeFont) Spacing.minTouchTarget + Spacing.md else Spacing.minTouchTarget
    Surface(
        modifier = modifier
            .then(widthModifier)
            .height(capsuleHeight)
            .floatingShadow(shape),
        shape = shape,
        // P1-1：92% 半透明会让下方文字透出（对比 ≈1.9:1）→ 提到 98%，观感接近实底但仍带一点层次。
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.98f),
        // 描边走 outlineVariant：白色描边在浅色方案里等于隐形，深浅两套都要有轮廓。
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = Spacing.sm),
        ) {
            val itemWidth = maxWidth / TopLevel.entries.size.toFloat()
            // 选中胶囊比 primaryContainer 更深一档，但仍保留容器色的蓝调与 onPrimaryContainer 对比。
            // 深色方案的 primaryContainer 本身已经是最深的蓝，再混 primary 会抬高亮度、压低文字对比度，故保持原色。
            val indicatorColor = navIndicatorColor(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                primaryColor = MaterialTheme.colorScheme.primary,
            )
            // 胶囊在 RTL 下从右往左排；指示条用绝对 offset，负方向从 End 对齐往左滑。
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            val visualIndex = if (rtl) TopLevel.entries.lastIndex - tabIndex else tabIndex
            val indicatorOffset by animateDpAsState(
                targetValue = itemWidth * visualIndex * (if (rtl) -1f else 1f),
                animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                label = "navCapsuleIndicator",
            )
            Box(
                modifier = Modifier
                    .align(if (rtl) Alignment.CenterEnd else Alignment.CenterStart)
                    .offset(x = indicatorOffset)
                    .width(itemWidth)
                    .height(itemHeight)
                    .clip(CircleShape)
                    .background(indicatorColor),
            )
            Row(
                modifier = Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TopLevel.entries.forEachIndexed { index, destination ->
                    val selected = tabIndex == index
                    val contentColor = if (selected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    val itemModifier = Modifier
                        .weight(1f)
                        .height(itemHeight)
                        .clip(CircleShape)
                        .selectable(
                            selected = selected,
                            // 按下不叠系统 ripple/状态层：底栏只保留滑块位移动画。
                            interactionSource = null,
                            indication = null,
                            role = Role.Tab,
                            onClick = { onTabSelected(index) },
                        )
                        .padding(horizontal = 2.dp)
                    if (largeFont) {
                        Column(
                            modifier = itemModifier,
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = if (selected) destination.selectedIcon else destination.icon,
                                contentDescription = null,
                                tint = contentColor,
                                modifier = Modifier.size(24.dp),
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = destination.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColor,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    } else {
                        Row(
                            modifier = itemModifier,
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = if (selected) destination.selectedIcon else destination.icon,
                                contentDescription = null,
                                tint = contentColor,
                                modifier = Modifier.size(24.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = destination.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = contentColor,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 全屏覆盖层容器：不透明背景 + 吞掉所有指针事件。
 *
 * 只做「盖住 + 拦住」，不持有业务状态：统计 / 更新日志 / 开源许可三页共用，
 * 关闭即从组合移除，下次打开重新读资产与统计（与搜索层同构）。
 */
@Composable
private fun FullScreenOverlay(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .pointerInput(onDismiss) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent()
                    }
                }
            },
    ) {
        content()
    }
}

/** 读 assets 里的关于页数据；缺失或读失败返回空串，解析层按空表处理，页面走空态。 */
private fun readAsset(context: Context, path: String): String = runCatching {
    context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
}.getOrNull().orEmpty()

/**
 * 多选底栏，按 2026-11 的 docked toolbar 形态实现：baseline BottomAppBar 已废弃
 * （docs/android-port/m3/README.md §4），这里用 Surface + Row 保留同样的容器色调、
 * 最小触控高度与左右 16dp 内边距；窗口 insets 仍由外层 Scaffold 统一消费。
 *
 * 动作只有两个真功能：**书籍信息**（单选时可用，打开详情/评分弹层）与**删除**（主操作，
 * 放在行尾远离左侧拇指起点）。早前的「加入书柜 / 更多」是无对应模型的禁用占位，已移除。
 */
@Composable
private fun SelectionBar(onDelete: () -> Unit, onBookInfo: (() -> Unit)?, canDelete: Boolean) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // 关键：Scaffold 的 contentWindowInsets 为 0（仅供悬浮胶囊自己避让），底栏就必须自己
                // 躲系统导航条。少了这一行，整条 48dp 高的底栏会正好落在导航条底下 —— 看得见一点、
                // 点不到（真机 Pixel 3 XL 手势导航实测：节点 bounds 全 0，点击穿透到书架卡片）。
                .navigationBarsPadding()
                .heightIn(min = Spacing.minTouchTarget)
                .padding(horizontal = Spacing.md),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBookInfo ?: {}, enabled = onBookInfo != null) {
                Text("书籍信息")
            }
            TextButton(
                onClick = onDelete,
                enabled = canDelete,
                colors = androidx.compose.material3.ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                Text("删除")
            }
        }
    }
}

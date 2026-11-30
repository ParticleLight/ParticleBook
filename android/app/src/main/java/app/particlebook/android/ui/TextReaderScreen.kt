package app.particlebook.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.FormatSize
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.particlebook.android.reader.AnnotationStore
import app.particlebook.android.reader.ReaderAnnotation
import app.particlebook.android.reader.ReaderAnnotationType
import app.particlebook.android.reader.ReaderLocator
import app.particlebook.android.reader.export.AnnotationExportPlanner
import app.particlebook.android.reader.docx.DocxParser
import app.particlebook.android.reader.fb2.Fb2Parser
import app.particlebook.android.reader.html.HtmlTextExtractor
import app.particlebook.android.reader.mobi.MobiParser
import app.particlebook.android.reader.text.TextAnnotations
import app.particlebook.android.reader.text.TextDocument
import app.particlebook.android.reader.text.TextDocumentParser
import app.particlebook.android.reader.text.TextOutline
import app.particlebook.android.reader.text.TextImageCatalog
import app.particlebook.android.reader.text.TextSearchEngine
import app.particlebook.android.reader.text.TextSearchHit
import app.particlebook.android.reader.text.TextFileDecoder
import app.particlebook.android.reader.text.TextParagraph
import app.particlebook.android.reader.text.TextProgressJump
import app.particlebook.android.reader.text.TextProgressTarget
import app.particlebook.android.reader.text.TextSpeech
import app.particlebook.android.reader.tts.AndroidTtsSpeaker
import app.particlebook.android.reader.tts.TtsPlayback
import app.particlebook.android.reader.tts.TtsPlaybackState
import app.particlebook.android.reader.tts.TtsSentence
import app.particlebook.android.ui.data.Book
import app.particlebook.android.ui.data.BookFormat
import app.particlebook.android.ui.data.ReadingProgress
import app.particlebook.android.ui.data.nativeReadableFormats
import java.util.Locale
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * 纯文本 / Markdown 阅读器（滚动式）。
 *
 * 文本没有固定版式，硬做分页只会把排版交给一个假想的「页」，所以这里按段落流式渲染：
 * LazyColumn 一段一项，字号/行高直接吃全局排版设置，和 EPUB 用同一套 token。
 *
 * 进度口径：段落下标当 page、段落总数当 totalPages 写进 progress 表（见
 * [ReadingProgress.saveTextProgress]）。书架百分比、Hero「继续阅读」、阅读统计这些既有链路
 * 一行都不用改就能认这本书；恢复时 savedPage 直接就是段落下标。
 *
 * Markdown 目前只做「标题放大加粗」，其余标记按源码显示——完整富文本需要独立的解析与排版层，
 * 不在这一批范围内，宁可显示原文也不假装渲染。
 *
 * 搜索：整本已在内存里，[TextSearchEngine] 同步扫一遍喂给弹层；点结果只滚到段首，段内命中
 * 位置靠行内底色标出（精确滚到字符要等 TextLayoutResult 排版完成，收益不值这个复杂度）。
 */
@Composable
internal fun TextReaderScreen(
    book: Book,
    onBack: () -> Unit,
    annotationStore: AnnotationStore? = null,
    initialLocator: ReaderLocator? = null,
    fontSizeSp: Float = ReaderTypographySpec.DEFAULT_FONT_SIZE_SP,
    lineHeightMultiplier: Float = ReaderTypographySpec.DEFAULT_LINE_HEIGHT,
    onFontSizeChange: (Float) -> Unit = {},
    onLineHeightChange: (Float) -> Unit = {},
    /**
     * 图片保存接收器：**必须由上层（[ReaderScreen] → [ParticleBookApp]）传入**，本屏不再自己 remember。
     *
     * 原因见本轮真实复现：接收器原先注册在这里，长按保存时系统选择器把阅读器压到后台，
     * 进程被回收后重建的是「书架 → 阅读器 → 文本屏」这棵新树，本屏的 launcher 与 pending
     * token 都随旧树消失，picker 确认回来写的是 0 字节。把注册点上提到 AppRoot 根层后，
     * 同一棵根树持有 launcher → pending → 快照，重建也要走同一条恢复路径。
     *
     * null 表示宿主没有提供（例如预览 / 未来别的入口），此时保存按钮不出现、长按不触发。
     */
    imageSaveAction: TextImageSaveAction? = null,
) {
    ImmersiveSystemBars()
    val context = LocalContext.current
    // 首次入队前冻结原快照；保留未经旧 totalPages 夹取的原始 page。
    val savedProgress = remember(book.id, book.filePath) { ReadingProgress.snapshot(book.id) }

    var document by remember(book.filePath) { mutableStateOf<TextDocument?>(null) }
    var failure by remember(book.filePath) { mutableStateOf<TextOpenFailure?>(null) }
    var settingsOpen by remember { mutableStateOf(false) }
    var searchOpen by remember(book.filePath) { mutableStateOf(false) }
    var tocOpen by remember(book.filePath) { mutableStateOf(false) }
    // 图片查看器：-1 表示关着，其余是「图片在 catalog 里的下标」。用下标而不是 TextImage 本身，
    // 是因为同一张图可能在书里出现多次（每处都要单独算「第 n / 共 m 张」）。
    var imageIndex by remember(book.filePath) { mutableStateOf(-1) }
    // 标注：与 EPUB / PDF 同一条加载路径（打开读一次，增删改后 version++ 重读）。
    // 文本侧标在「整段」上（见 TextAnnotations 的 KDoc），所以只需要一个段号，不需要字符选区。
    var annotations by remember(book.filePath) { mutableStateOf<List<ReaderAnnotation>>(emptyList()) }
    var annotationsLoading by remember(book.filePath) { mutableStateOf(false) }
    var annotationsLoadFailed by remember(book.filePath) { mutableStateOf(false) }
    var annotationVersion by remember(book.filePath) { mutableIntStateOf(0) }
    var annotationsOpen by remember(book.filePath) { mutableStateOf(false) }
    // 导出弹层与标注侧栏互斥：两个 ModalBottomSheet 同时开着时，关掉上层会把下层一起带走。
    var exportOpen by remember(book.filePath) { mutableStateOf(false) }
    // 顶栏动作收纳在溢出菜单里：目录 + 朗读 + 标注 + 搜索 + 设置一起挤在 360dp 宽的
    // 标题栏上，会把书名压成省略号（ReaderTopBar 的 title 是 maxLines = 1）。
    var overflowOpen by remember { mutableStateOf(false) }
    // 长按命中的段落下标；-1 表示工具条没开。
    var annotationTarget by remember(book.filePath) { mutableIntStateOf(-1) }
    // 正在写笔记的段落下标；-1 表示输入框没开。
    var noteTargetIndex by remember(book.filePath) { mutableIntStateOf(-1) }
    // 侧栏里点「编辑笔记」时正在改的那一条（新建笔记走 noteTargetIndex，两条路径不同）。
    var noteDraft by remember(book.filePath) { mutableStateOf<ReaderAnnotation?>(null) }
    var pendingDelete by remember(book.filePath) { mutableStateOf<ReaderAnnotation?>(null) }
    var searchQuery by remember(book.filePath) { mutableStateOf("") }
    var activeHit by remember(book.filePath) { mutableStateOf<TextSearchHit?>(null) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    // 朗读：以「段」为单位推进。TtsPlayback 一次只装一段的句子；自然念完一段时它同步回调
    // 下面的续段 holder 接下一段——句子偏移始终是段内的，高亮不会跨段错位。
    // 接续发生在状态机收尾之前，所以段间不发布 Idle、不释放音频焦点；手动停止/暂停不受影响。
    var ttsState by remember(book.filePath) { mutableStateOf<TtsPlaybackState>(TtsPlaybackState.Idle) }
    var ttsSentence by remember(book.filePath) { mutableStateOf<TtsSentence?>(null) }
    var ttsRate by remember { mutableStateOf(1.0f) }
    // 正在朗读的段落下标；-1 表示没在朗读。
    var aloudParagraph by remember(book.filePath) { mutableIntStateOf(-1) }
    // 「续读」意图：只有它开着，自然段末才接下一段。用户主动停止时先关它再 stop()：
    // stop() 会推进代次并清掉引擎回调，迟到的 done 不再触发完成回调，续读意图也一并落空。
    var aloudFollowing by remember(book.filePath) { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val sleepTimer = rememberReaderSleepTimer(book.filePath)
    // 失焦回调要拿到 playback，而 playback 又需要 speaker：用持有者打破这个循环。
    // SideEffect 在组合提交后赋值，真正的音频焦点变化只会发生在更晚。
    val ttsPlaybackHolder = remember { mutableStateOf<TtsPlayback?>(null) }
    // 段末续读回调经 holder 交给 playback：playback 只在 speaker 变化时重建，直接把当帧
    // lambda 塞进构造器会捕获换书前的旧组合；SideEffect 每次提交后刷新，回调里再读
    // document / aloudParagraph 等状态。
    val naturalUnitFinishedHolder = remember { mutableStateOf<(() -> Unit)?>(null) }
    val ttsSpeaker = remember(context) {
        AndroidTtsSpeaker(context, onFocusLost = { ttsPlaybackHolder.value?.pause() })
    }
    val ttsPlayback = remember(ttsSpeaker) {
        TtsPlayback(
            speaker = ttsSpeaker,
            onStateChanged = { ttsState = it },
            onSentence = { ttsSentence = it },
            onUnitFinished = { naturalUnitFinishedHolder.value?.invoke() },
        )
    }
    SideEffect { ttsPlaybackHolder.value = ttsPlayback }
    DisposableEffect(ttsPlayback) {
        onDispose { ttsPlayback.shutdown() }
    }

    // 打开：按格式解析（文本类先解码，容器格式交给各自解析器）→ 统一段落模型，整块放 IO。
    // 失败只落到 failure 状态：解析器抛什么都不能穿到主线程，否则一本坏书就是一个崩溃。
    LaunchedEffect(book.filePath) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching { openDocument(File(book.filePath), book.format) }
        }
        loaded.onSuccess { document = it }
            .onFailure { failure = describeOpenFailure(book.title, book.format, it) }
    }

    val paragraphCount = document?.paragraphs?.size ?: 0

    // 普通打开优先段号：图片与后文可共享 offset，重新反查会跳过图片。
    val progressSession = remember(book.id, book.filePath, document, initialLocator) {
        document?.let { doc ->
            TextReaderProgressSession(
                document = doc,
                restore = TextProgressRestore.from(
                    document = doc,
                    rawLocator = savedProgress?.locatorJson,
                    savedLocator = savedProgress?.locator(),
                    savedParagraph = savedProgress?.page,
                    requestedLocator = initialLocator,
                ),
            )
        }
    }
    LaunchedEffect(progressSession) {
        val session = progressSession ?: return@LaunchedEffect
        if (session.document.paragraphs.isEmpty()) return@LaunchedEffect
        // 正文进入列表后才恢复；取消或离场时不在 finally 中打开保存闸门。
        snapshotFlow { listState.layoutInfo.totalItemsCount }
            .first { it == session.document.paragraphs.size }
        try {
            listState.scrollToItem(session.restore.paragraphIndex)
        } catch (cancelled: CancellationException) {
            // 用户拖动优先于初次 scroll；真离场仍取消，活会话等手势结束后确认实际显示。
            currentCoroutineContext().ensureActive()
            snapshotFlow { listState.isScrollInProgress }.first { !it }
        }
        snapshotFlow {
            val layout = listState.layoutInfo
            layout.totalItemsCount == session.document.paragraphs.size &&
                layout.visibleItemsInfo.any { it.index == listState.firstVisibleItemIndex }
        }.first { it }
        currentCoroutineContext().ensureActive()
        session.show(listState.firstVisibleItemIndex, userInitiated = false)
        session.restorationApplied = true
    }

    // 标注读取：与 PDF 面板同一套纪律 —— 失败要记下来，否则 0 条会冒充「这本书没有标注」。
    LaunchedEffect(annotationStore, book.id, annotationVersion) {
        val store = annotationStore
        if (store == null) {
            annotations = emptyList()
            annotationsLoadFailed = false
            annotationsLoading = false
            return@LaunchedEffect
        }
        // 不先清空：增删改后重读时保留页面上的旧底色，避免闪一下再出现。
        annotationsLoading = true
        try {
            annotations = withContext(Dispatchers.IO) { store.list(book.id) }
            annotationsLoadFailed = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            annotationsLoadFailed = true
            snackbarHostState.showSnackbar("读取标注失败：" + (error.message ?: "未知错误"))
        } finally {
            // runCatching 会吞掉取消，loading 就永远停在 true（侧栏一直转圈）。
            annotationsLoading = false
        }
    }

    /** 段落 → 该段的标注列表。只用于绘制与工具条状态，侧栏吃的是完整 annotations。 */
    val annotationsByParagraph = remember(document, annotations) {
        document?.let { TextAnnotations.byParagraph(it, annotations) } ?: emptyMap()
    }

    // 防抖、后台、返回与离场都只写已显示且通过恢复保护的同一份快照。
    val latestProgressSession by rememberUpdatedState(progressSession)
    val persistVisibleProgress: () -> Unit = remember(book.id, book.filePath, listState) {
        persist@{
            val session = latestProgressSession ?: return@persist
            if (!session.restorationApplied) return@persist
            session.show(
                listState.firstVisibleItemIndex,
                userInitiated = session.userGestureToken != null || session.navigationToken != null,
            )
            val writable = session.state.writable ?: return@persist
            ReadingProgress.saveTextProgress(
                context = context,
                bookId = book.id,
                locator = writable.locator,
                paragraph = writable.paragraph,
                paragraphs = writable.paragraphs,
            )
        }
    }

    // 五类明确导航集中标记来源；自动恢复、重排与朗读跟随不经过这里。
    fun navigateToParagraph(index: Int, animate: Boolean = true) {
        val session = progressSession ?: return
        if (!session.restorationApplied || index !in session.document.paragraphs.indices) return
        scope.launch {
            val token = Any()
            session.navigationToken = token
            try {
                if (animate) listState.animateScrollToItem(index) else listState.scrollToItem(index)
            } finally {
                // 前一次动画取消时，不能清掉后一次导航刚建立的来源。
                if (session.navigationToken === token) {
                    session.show(listState.firstVisibleItemIndex, userInitiated = true)
                    session.navigationToken = null
                }
            }
        }
    }

    fun acceptCurrentProgress() {
        val session = progressSession ?: return
        if (!session.restorationApplied) return
        session.show(listState.firstVisibleItemIndex, userInitiated = false)
        session.state = session.state.acceptDisplayed()
        persistVisibleProgress()
    }

    val restorationPreserved = progressSession?.let {
        it.restorationApplied && it.state.preserveSavedRaw
    } == true
    LaunchedEffect(progressSession, restorationPreserved) {
        if (restorationPreserved) {
            snackbarHostState.showSnackbar(
                message = "上次位置未能精确恢复，原进度已保留。移到新段落后更新，也可在更多菜单中使用当前阅读位置。",
                duration = SnackbarDuration.Long,
            )
        }
    }

    LaunchedEffect(progressSession) {
        val session = progressSession ?: return@LaunchedEffect
        snapshotFlow {
            if (session.restorationApplied) {
                Triple(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, listState.isScrollInProgress)
            } else null
        }.collectLatest { position ->
            if (position == null) return@collectLatest
            session.show(
                listState.firstVisibleItemIndex,
                userInitiated = session.userGestureToken != null || session.navigationToken != null,
            )
            delay(ProgressSaveDelayMillis)
            persistVisibleProgress()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, book.filePath) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) persistVisibleProgress()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(book.filePath) {
        onDispose { persistVisibleProgress() }
    }

    // 搜什么都要先停一下：整本 indexOf 是 O(n·m)，逐键在组合阶段同步跑会在长文本上直接卡住主线程。
    // 停停顿时间由 LaunchedEffect 的重启天然取消上一次查询，不需要额外的 Job 管理。
    var searchHits by remember(document) { mutableStateOf<List<TextSearchHit>>(emptyList()) }
    // 「是否还有更多命中」由引擎判定（内部多扫一条），不能拿 hits.size >= 上限去猜：
    // 命中数正好等于上限时并不存在第 201 条，猜出来的「显示前 200 处」是假话。
    var searchTruncated by remember(document) { mutableStateOf(false) }
    LaunchedEffect(document, searchQuery) {
        val doc = document
        if (doc == null || searchQuery.isBlank()) {
            searchHits = emptyList()
            searchTruncated = false
            return@LaunchedEffect
        }
        delay(SearchDebounceMillis)
        val result = withContext(Dispatchers.Default) { TextSearchEngine.searchDetailed(doc, searchQuery) }
        searchHits = result.hits
        searchTruncated = result.truncated
    }

    // 目录：只有带标题的文档才有（纯 TXT 通常没有），无标题时顶栏连入口都不出现。
    val outline = remember(document) {
        document?.let { TextOutline.build(it) } ?: emptyList()
    }

    // 插图列表：查看器要在书内前后翻，索引与正文共用同一次遍历结果。
    val images = remember(document) {
        document?.let { TextImageCatalog.images(it) } ?: emptyList()
    }

    // 当前段落：进度百分比、「目录里高亮哪一章」与朗读起点共用同一个可见位置。
    val visibleParagraph by remember { derivedStateOf { listState.firstVisibleItemIndex } }

    /** 这一段现在是否在屏幕里：在就别滚，省掉每段一次的无谓动画。 */
    fun isParagraphVisible(index: Int): Boolean {
        val items = listState.layoutInfo.visibleItemsInfo
        if (items.isEmpty()) return false
        return index >= items.first().index && index <= items.last().index
    }

    /**
     * 装载某一段；返回是否真的装载成功。
     *
     * [keepPaused] 为真时走 [TtsPlayback.load]，只换句子与光标、**不向引擎下发 speak**：
     * 暂停态跨段用 "start 后立刻 pause" 会先发出半个音节再被掐断，后台音乐也会被闪一次音频焦点。
     *
     * 引擎未就绪（装载返回 false）时状态机保持原状，界面不会出现"在播却没声音"；
     * 这时段号必须清回 -1——它同时喂给跟随滚动与"滚动即停"的判定，留着会把界面滚到一个没在念的段落。
     */
    fun playParagraph(index: Int, fromSentence: Int = 0, keepPaused: Boolean = false): Boolean {
        val doc = document ?: return false
        val paragraph = doc.paragraphs.getOrNull(index) ?: return false
        val sentences = TextSpeech.sentences(paragraph.text)
        if (sentences.isEmpty()) return false
        ttsPlayback.setRate(ttsRate)
        val loaded = if (keepPaused) {
            ttsPlayback.load(sentences, fromSentence, paused = true)
        } else {
            ttsPlayback.start(sentences, fromSentence)
        }
        if (!loaded) {
            aloudParagraph = -1
            return false
        }
        aloudParagraph = index
        return true
    }

    fun stopAloud() {
        sleepTimer.cancel()
        // 顺序是契约：先关「续读」再停引擎，用户意图先行；stop() 随后推进代次并清空
        // 引擎回调，迟到的 done 不会再把下一段接回来。
        aloudFollowing = false
        aloudParagraph = -1
        ttsPlayback.stop()
    }

    ReaderSleepTimerEffect(sleepTimer) {
        stopAloud()
        scope.launch { snackbarHostState.showSnackbar("朗读定时已结束") }
    }

    /**
     * 收起长按工具条。
     *
     * 工具条记的是「第几段」，它不会因为滚动而失效 —— 从目录或搜索结果跳到别处后，
     * 工具条仍停在屏幕上，此时点高亮/复制作用的是原来那一段，而用户看到的是完全不同的内容。
     * 所以每次主动改变阅读位置（目录、搜索、标注跳转、开始朗读）都要先收工具条。
     */
    fun dismissAnnotationTools() {
        annotationTarget = -1
    }

    /** 从当前可见段落起读；不可见文字（空段）向后找第一段。 */
    fun startAloud() {
        val doc = document
        if (doc == null || doc.paragraphs.isEmpty()) {
            scope.launch { snackbarHostState.showSnackbar("这本书没有可朗读的文字") }
            return
        }
        // 朗读控制条与标注工具条都在 BottomCenter，同时浮着会叠在一起。
        dismissAnnotationTools()
        val target = TextSpeech.firstSpeakableAtOrAfter(doc.paragraphs, visibleParagraph)
        if (target == null) {
            scope.launch { snackbarHostState.showSnackbar("这之后没有可朗读的文字") }
            return
        }
        aloudFollowing = true
        if (!playParagraph(target)) {
            aloudFollowing = false
            scope.launch { snackbarHostState.showSnackbar("系统朗读引擎不可用") }
        }
    }

    fun stepPreviousSentence() {
        val doc = document ?: return
        if (ttsState.sentenceIndex > 0) {
            ttsPlayback.previous()
            return
        }
        val previous = TextSpeech.previousSpeakable(doc.paragraphs, aloudParagraph) ?: return
        val lastSentence = TextSpeech.sentences(doc.paragraphs[previous].text).lastIndex
        playParagraph(
            index = previous,
            fromSentence = lastSentence,
            keepPaused = ttsState is TtsPlaybackState.Paused,
        )
    }

    fun stepNextSentence() {
        val doc = document ?: return
        if (ttsState.sentenceIndex < ttsState.sentenceTotal - 1) {
            ttsPlayback.next()
            return
        }
        val next = TextSpeech.nextSpeakable(doc.paragraphs, aloudParagraph)
        if (next == null) {
            stopAloud()
            scope.launch { snackbarHostState.showSnackbar("已经读到文件末尾") }
            return
        }
        if (!playParagraph(next, keepPaused = ttsState is TtsPlaybackState.Paused)) {
            // 装载失败还继续留着 aloudFollowing，下一次自动续段会从"再下一段"接着找，
            // 用户想听的那一段就被静默跳过了。
            stopAloud()
            scope.launch { snackbarHostState.showSnackbar("系统朗读引擎不可用") }
        }
    }

    fun notify(message: String) {
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    /**
     * 长按某段：先停朗读再开工具条。
     *
     * 底部一次只留一个浮条 —— 朗读控制条与标注工具条同时浮着会叠在一起，
     * 而且"正在念这一段"和"我要标这一段"本来就是两种意图，不该并存。
     */
    fun openAnnotationTools(index: Int) {
        stopAloud()
        annotationTarget = index
    }

    /**
     * 给这一段上色。已经有高亮就改色而不是再叠一条：同一段两条高亮在列表里分不出谁是谁，
     * 用户点第二个色点的意思显然是"换成这个颜色"。
     */
    fun applyHighlight(index: Int, colorKey: String) {
        val doc = document ?: return
        val store = annotationStore ?: run {
            notify("标注存储未就绪")
            return
        }
        val existing = annotations.firstOrNull {
            it.type == ReaderAnnotationType.HIGHLIGHT && TextAnnotations.paragraphOf(doc, it) == index
        }
        scope.launch {
            val now = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (existing == null) {
                        TextAnnotations.create(
                            bookId = book.id,
                            document = doc,
                            paragraphIndex = index,
                            type = ReaderAnnotationType.HIGHLIGHT,
                            color = colorKey,
                            now = now,
                        )?.let(store::add)
                    } else {
                        store.update(existing.copy(color = colorKey, updatedAt = now))
                    }
                }
            }
            result.onSuccess { saved ->
                // 与保存笔记同一口径：create 在段落没有可标注文字时返回 null，
                // 此时别报「已标为高亮」——重读一遍什么都不会出现。
                if (existing == null && saved == null) {
                    notify("这一段没有可标注的文字")
                } else {
                    annotationVersion += 1
                    notify(if (existing == null) "已标为高亮" else "已更换高亮颜色")
                }
            }.onFailure { notify("保存高亮失败：" + (it.message ?: "未知错误")) }
        }
    }

    /** 书签按段落记：同一段只留一条，再点一次取消。 */
    fun toggleBookmark(index: Int) {
        val doc = document ?: return
        val store = annotationStore ?: run {
            notify("标注存储未就绪")
            return
        }
        val existing = annotations.firstOrNull {
            it.type == ReaderAnnotationType.BOOKMARK && TextAnnotations.paragraphOf(doc, it) == index
        }
        scope.launch {
            val now = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (existing == null) {
                        TextAnnotations.create(
                            bookId = book.id,
                            document = doc,
                            paragraphIndex = index,
                            type = ReaderAnnotationType.BOOKMARK,
                            now = now,
                        )?.let(store::add)
                    } else {
                        store.remove(existing.id)
                    }
                }
            }
            result.onSuccess { saved ->
                annotationVersion += 1
                when {
                    existing != null -> notify("已取消书签")
                    saved == null -> notify("这一段没有可标记的文字")
                    else -> notify("已加书签")
                }
            }.onFailure { notify("书签保存失败：" + (it.message ?: "未知错误")) }
        }
    }

    fun saveNewNote(text: String) {
        val doc = document ?: return
        val store = annotationStore ?: run {
            notify("标注存储未就绪")
            return
        }
        val index = noteTargetIndex
        if (index < 0 || text.isBlank()) return
        scope.launch {
            val now = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    TextAnnotations.create(
                        bookId = book.id,
                        document = doc,
                        paragraphIndex = index,
                        type = ReaderAnnotationType.NOTE,
                        // 与 PDF 侧同一口径：笔记用调色板蓝色，和默认黄色高亮分开。
                        color = EpubAnnotationPalette.note.key,
                        note = text.trim(),
                        now = now,
                    )?.let(store::add)
                }
            }
            result.onSuccess { saved ->
                noteTargetIndex = -1
                if (saved == null) {
                    notify("这一段没有可标注的文字")
                } else {
                    annotationVersion += 1
                    notify("笔记已保存")
                }
            }.onFailure { notify("保存笔记失败：" + (it.message ?: "未知错误")) }
        }
    }

    /** 改已有的笔记：只改 note 与 updatedAt，locator/颜色/引文都不动（与 EPUB/PDF 同一约定）。 */
    fun updateNote(annotation: ReaderAnnotation, text: String) {
        val store = annotationStore ?: run {
            notify("标注存储未就绪")
            return
        }
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    store.update(annotationWithNote(annotation, text, System.currentTimeMillis()))
                }
            }
            result.onSuccess { updated ->
                if (updated == null) {
                    notify("标注不存在或已被删除")
                } else {
                    annotationVersion += 1
                    noteDraft = null
                    notify("笔记已更新")
                }
            }.onFailure { notify("更新笔记失败：" + (it.message ?: "未知错误")) }
        }
    }

    fun deleteAnnotation(annotation: ReaderAnnotation) {
        val store = annotationStore ?: run {
            notify("标注存储未就绪")
            return
        }
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { store.remove(annotation.id) } }
            result.onSuccess { removed ->
                pendingDelete = null
                if (removed) {
                    annotationVersion += 1
                    notify("已删除标注")
                } else {
                    notify("标注不存在")
                }
            }.onFailure { notify("删除标注失败：" + (it.message ?: "未知错误")) }
        }
    }

    /** 侧栏点一条：只按段落跳，段内定位交给底色。坏 locator 不猜位置。 */
    fun jumpToAnnotation(annotation: ReaderAnnotation) {
        annotationsOpen = false
        dismissAnnotationTools()
        val doc = document ?: return
        if (annotation.locatorError != null) {
            notify("位置不可用，无法跳转")
            return
        }
        // 空文档时 paragraphOf 恒返回 0（见 TextAnnotations.paragraphIndexOfOffset 的约定），
        // 直接交给 coerceIn(0, -1) 会抛 IllegalArgumentException —— 而且是在 launch 里抛，没人接。
        // 文件被外部改写/截断后重开就是这个状态：旧标注还在，正文一篇空白。
        if (doc.paragraphs.isEmpty()) {
            notify("这本书没有可定位的正文")
            return
        }
        val index = TextAnnotations.paragraphOf(doc, annotation)
        if (index == null || index !in doc.paragraphs.indices) {
            // 不用 coerceIn 夹到末段：夹取看起来像"跳成功了"，实际停在毫不相干的位置。
            notify("这条标注不在当前正文里")
            return
        }
        stopAloud()
        navigateToParagraph(index)
    }

    fun copyParagraph(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            notify("这台设备没有可用的剪贴板")
            return
        }
        runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText(book.title, text))
            notify("已复制这一段")
        }.onFailure { notify("复制失败：" + (it.message ?: "未知错误")) }
        annotationTarget = -1
    }

    // 上次读失败过就先重读再开侧栏：否则 0 条会冒充「这本书没有标注」。
    val openAnnotations: () -> Unit = {
        if (annotationsLoadFailed) annotationVersion += 1
        annotationsOpen = true
    }

    // 返回书架前先停读：退出动画里阅读器还要在组合里停留一小段，
    // 那段时间引擎仍在出声，用户已经看到书架了还能听见朗读尾巴。
    val leaveReader: () -> Unit = {
        stopAloud()
        persistVisibleProgress()
        onBack()
    }
    BackHandler(onBack = leaveReader)

    // 自然段末的同步续段：TtsPlayback 在末句 done 且仍 Playing 时调用本回调。
    // 这里必须同步 start 下一段——start 推进代次后状态机便跳过默认 stop，段间因此
    // 不发布 Idle、不释放音频焦点。回调本身不挂起：提示交给 scope，缺文档 / EOF /
    // 装载失败都 stopAloud 把计时、段号与焦点一起收干净。
    SideEffect {
        naturalUnitFinishedHolder.value = {
            if (aloudFollowing) {
                val index = aloudParagraph
                val doc = document
                if (index < 0 || doc == null) {
                    stopAloud()
                } else {
                    val next = TextSpeech.nextSpeakable(doc.paragraphs, index)
                    if (next == null) {
                        stopAloud()
                        scope.launch { snackbarHostState.showSnackbar("已经读到文件末尾") }
                    } else if (!playParagraph(next)) {
                        stopAloud()
                        scope.launch { snackbarHostState.showSnackbar("系统朗读引擎不可用") }
                    }
                }
            }
        }
    }

    // 念到屏幕外就把当前段滚进视野（已在视野里不动，免得每段抖一下）。
    LaunchedEffect(aloudParagraph) {
        if (aloudParagraph < 0) return@LaunchedEffect
        if (isParagraphVisible(aloudParagraph)) return@LaunchedEffect
        listState.animateScrollToItem(aloudParagraph)
    }

    // 用户一拖动就停读：屏幕上已经换了内容，继续念就是"念的不是你看到的"。
    //
    // 认 DragInteraction 而不是 isScrollInProgress：后者把自动跟随滚动也算进来，
    // 只能再拿一个布尔标志猜"这次是谁发起的"；而相邻段短于一次滚动动画时，
    // 上一轮 effect 的 finally 会把新一轮刚置上的标志清掉，朗读就这样被自己停掉。
    // 程序滚动（animateScrollToItem）不产生 DragInteraction，天然不用猜来源。
    LaunchedEffect(listState, progressSession) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    progressSession?.takeIf { it.restorationApplied }?.userGestureToken = interaction
                    stopAloud()
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    val session = progressSession ?: return@collect
                    val start = when (interaction) {
                        is DragInteraction.Stop -> interaction.start
                        is DragInteraction.Cancel -> interaction.start
                        else -> return@collect
                    }
                    launch {
                        // Stop 之后还可能开始 fling；下一帧起等真正停止，再清本次来源。
                        withFrameNanos { }
                        snapshotFlow { listState.isScrollInProgress }.first { !it }
                        if (session.userGestureToken === start) {
                            if (session.restorationApplied) {
                                session.show(listState.firstVisibleItemIndex, userInitiated = true)
                            }
                            session.userGestureToken = null
                        }
                    }
                }
            }
        }
    }

    // 与「跳到位置」面板同一个口径：已读段数 / 总段数，四舍五入。
    // 原来用整数截断，4 段读到第 2 段时顶栏 50%、面板 50%，但 3 段时顶栏 66%、面板 67% —— 同屏两个数字。
    val percent by remember(document) {
        derivedStateOf {
            val total = document?.paragraphs?.size ?: 0
            if (total <= 0) 0 else (((listState.firstVisibleItemIndex + 1) * 100f) / total).roundToInt().coerceIn(0, 100)
        }
    }

    // 「跳到位置」面板：打开时把目标段落定死，拖动只更新文案。
    // TextProgressSheet 的 Slider 以 paragraphIndex 为 remember key，换段落会在拖动中被重建，
    // 所以预览阶段必须保持 paragraphIndex 不变（只换 fraction / 文案 / 章名）。
    var progressOpen by remember(book.filePath) { mutableStateOf(false) }
    var progressTarget by remember(book.filePath) { mutableStateOf<TextProgressTarget?>(null) }
    fun openProgress() {
        val doc = document ?: return
        progressTarget = TextProgressJump.targetOfParagraph(doc, outline, visibleParagraph)
        progressOpen = true
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            ReaderTopBar(
                title = book.title,
                onBack = leaveReader,
                actions = {
                    if (paragraphCount > 1) {
                        // 进度只写「12%」：带「已读」两个字会把标题挤没。
                        // 同时是「跳到位置」的入口——几百段的书里，想回到第三章只能一路狂滚。
                        TextButton(
                            onClick = { openProgress() },
                            contentPadding = PaddingValues(horizontal = Spacing.xs),
                        ) {
                            Text(
                                text = percent.toString() + "%",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (outline.isNotEmpty()) {
                        IconButton(onClick = { tocOpen = true }) {
                            Icon(Icons.AutoMirrored.Outlined.List, contentDescription = "目录")
                        }
                    }
                    // 入口按"从哪开始念"来理解：已在朗读时再点一次是从当前可见段落重新起读，
                    // 而不是停止——控制条上已经有停止键，顶栏再放一个停止会让人以为朗读坏了。
                    TextButton(onClick = { startAloud() }) { Text("朗读") }
                    // 标注 / 搜索 / 阅读设置收进溢出菜单：三个图标按钮加返回键、进度与朗读，
                    // 在 360dp 屏上会把书名压成省略号（ReaderTopBar 的 title 固定 maxLines = 1）。
                    Box {
                        IconButton(onClick = { overflowOpen = true }) {
                            Icon(Icons.Outlined.MoreVert, contentDescription = "更多操作")
                        }
                        DropdownMenu(
                            expanded = overflowOpen,
                            onDismissRequest = { overflowOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        if (annotations.isEmpty()) "标注" else "标注（" + annotations.size + "）",
                                    )
                                },
                                enabled = annotationStore != null,
                                onClick = {
                                    overflowOpen = false
                                    openAnnotations()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("书内搜索") },
                                onClick = {
                                    overflowOpen = false
                                    searchOpen = true
                                },
                            )
                            if (restorationPreserved) {
                                DropdownMenuItem(
                                    text = { Text("使用当前阅读位置") },
                                    onClick = {
                                        overflowOpen = false
                                        acceptCurrentProgress()
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("阅读设置") },
                                onClick = {
                                    overflowOpen = false
                                    settingsOpen = true
                                },
                            )
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            val current = document
            val openFailure = failure
            when {
                openFailure != null -> TextReaderMessage(
                    title = openFailure.title,
                    detail = openFailure.detail,
                    onBack = leaveReader,
                )

                current == null -> TextReaderLoading()

                current.isEmpty -> TextReaderMessage(
                    title = "这个文件没有文字",
                    detail = "《" + book.title + "》解出来是空文档，可能是空文件或编码无法识别。",
                    onBack = leaveReader,
                )

                else -> TextFlow(
                    document = current,
                    listState = listState,
                    fontSizeSp = fontSizeSp,
                    lineHeightMultiplier = lineHeightMultiplier,
                    hit = activeHit,
                    speechParagraph = if (ttsState == TtsPlaybackState.Idle) -1 else aloudParagraph,
                    speechStart = ttsSentence?.startChar ?: -1,
                    speechEnd = ttsSentence?.endChar ?: -1,
                    annotations = annotationsByParagraph,
                    onLongPress = { index -> openAnnotationTools(index) },
                    onImageClick = { paragraphIndex ->
                        imageIndex = TextImageCatalog.indexOfParagraph(current, paragraphIndex) ?: -1
                    },
                )
            }
            // 标注工具条：长按某段后浮在底部。与朗读控制条互斥（长按会先停朗读），
            // 所以两个都写 BottomCenter 也不会叠在一起。
            val target = annotationTarget
            if (target >= 0 && current != null && target in current.paragraphs.indices) {
                val marks = annotationsByParagraph[target].orEmpty()
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                ) {
                    TextAnnotationToolbar(
                        paragraphLength = current.paragraphs[target].text.length,
                        // 与正文底色用同一个函数：两边各写一套优先级时，先写笔记后点高亮的段
                        // 会一边显示笔记蓝、一边把黄色色点标成选中。
                        currentColor = TextAnnotations.paintColorOf(marks),
                        bookmarked = marks.any { it.type == ReaderAnnotationType.BOOKMARK },
                        onHighlight = { key ->
                            // 点下就收工具条：写入要走 IO，等回调关闭的话这期间还能再点一次，
                            // 两次都读到"还没有高亮"就会插两条，之后改色只改得到第一条。
                            dismissAnnotationTools()
                            applyHighlight(target, key)
                        },
                        onNote = {
                            noteTargetIndex = target
                            dismissAnnotationTools()
                        },
                        onToggleBookmark = {
                            dismissAnnotationTools()
                            toggleBookmark(target)
                        },
                        onCopy = { copyParagraph(current.paragraphs[target].text) },
                        onDismiss = { dismissAnnotationTools() },
                        // 翻译用的就是本段正文：与复制同一个来源，避免"复制到的"和"翻出来的"不是同一段。
                        translationText = { current.paragraphs[target].text },
                    )
                }
            }
            // 朗读控制条浮在正文之上：不做 mini-player 顶替底栏那一套，
            // 文本阅读器没有底栏，浮起来才不挤掉最后几行。
            if (ttsState != TtsPlaybackState.Idle) {
                TtsBar(
                    state = ttsState,
                    rate = ttsRate,
                    progressUnit = ParagraphProgressUnit,
                    sleepTimerLabel = { sleepTimer.label },
                    onSleepTimer = sleepTimer::open,
                    onPlayPause = {
                        if (ttsState is TtsPlaybackState.Playing) ttsPlayback.pause() else ttsPlayback.resume()
                    },
                    onPrevious = { stepPreviousSentence() },
                    onNext = { stepNextSentence() },
                    onCycleRate = {
                        val next = TtsRates[(TtsRates.indexOf(ttsRate) + 1).mod(TtsRates.size)]
                        ttsRate = next
                        ttsPlayback.setRate(next)
                    },
                    onStop = { stopAloud() },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                )
            }
        }
    }

    ReaderSleepTimerSheet(sleepTimer)

    if (tocOpen && outline.isNotEmpty()) {
        TextTocSheet(
            chapters = outline,
            activeParagraphIndex = visibleParagraph,
            onPick = { chapter ->
                tocOpen = false
                // 跳到别的章还接着念旧位置，听起来就是"念错了地方"：跳转即停。
                // 工具条同理：它记的是原来那一段，留着就能对屏幕外的段落动手。
                dismissAnnotationTools()
                stopAloud()
                navigateToParagraph(chapter.paragraphIndex)
            },
            onDismiss = { tocOpen = false },
        )
    }

    if (searchOpen && document != null) {
        TextSearchSheet(
            query = searchQuery,
            hits = searchHits,
            truncated = searchTruncated,
            onQueryChange = { next ->
                searchQuery = next
                // 换词就撤掉上一次跳转的命中高亮：否则那一段会一直带着底色，像被永久标记了。
                activeHit = null
            },
            onPick = { picked ->
                activeHit = picked
                searchOpen = false
                // 同上：跳到命中处就停读，否则声音停留在一屏之外。
                dismissAnnotationTools()
                stopAloud()
                // 段落是排版单位：滚到该段首（段内精确到字符需要 TextLayoutResult，收益不值这个复杂度），
                // 段内命中位置靠行内高亮标出来。
                navigateToParagraph(picked.paragraphIndex)
            },
            onDismiss = { searchOpen = false },
        )
    }

    val progressDoc = document
    val shownProgress = progressTarget
    if (progressOpen && progressDoc != null && shownProgress != null) {
        TextProgressSheet(
            target = shownProgress,
            canGoPreviousChapter = TextProgressJump
                .chapterStep(progressDoc, outline, shownProgress.paragraphIndex, -1) != null,
            canGoNextChapter = TextProgressJump
                .chapterStep(progressDoc, outline, shownProgress.paragraphIndex, 1) != null,
            // 拖动只换文案：Slider 以 paragraphIndex 为 key，换段会在拖动中把滑块重建掉。
            onSeek = { fraction ->
                val preview = TextProgressJump.targetOf(progressDoc, outline, fraction)
                progressTarget = shownProgress.copy(
                    fraction = preview.fraction,
                    percentLabel = preview.percentLabel,
                    positionLabel = preview.positionLabel,
                    chapterTitle = preview.chapterTitle,
                    chapterIndex = preview.chapterIndex,
                )
            },
            onJump = { fraction ->
                val landed = TextProgressJump.targetOf(progressDoc, outline, fraction)
                progressOpen = false
                progressTarget = landed
                dismissAnnotationTools()
                stopAloud()
                navigateToParagraph(landed.paragraphIndex, animate = false)
            },
            onChapterStep = { direction ->
                val landed = TextProgressJump
                    .chapterStep(progressDoc, outline, shownProgress.paragraphIndex, direction)
                if (landed != null) {
                    progressOpen = false
                    progressTarget = landed
                    dismissAnnotationTools()
                    stopAloud()
                    navigateToParagraph(landed.paragraphIndex, animate = false)
                }
            },
            onDismiss = { progressOpen = false },
        )
    }

    if (imageIndex in images.indices) {
        TextImageViewer(
            images = images,
            initialIndex = imageIndex,
            onDismiss = { imageIndex = -1 },
            // 保存入口跟随根层接收器：没有实例就整条入口隐藏（TextImageViewer 对 null 的处理）。
            onSave = imageSaveAction?.onSave,
            saveEnabled = imageSaveAction?.enabled == true,
        )
    }

    if (annotationsOpen) {
        AnnotationListSheet(
            annotations = annotations,
            loading = annotationsLoading,
            emptyHint = "暂无标注。长按正文任意一段，用弹出的工具条加高亮、写笔记或加书签。",
            onDismiss = { annotationsOpen = false },
            onJump = { jumpToAnnotation(it) },
            onEditNote = {
                // 与 EPUB / PDF 同一顺序：先关侧栏再开编辑弹层，两个浮层不叠。
                annotationsOpen = false
                noteDraft = it
            },
            onDelete = { pendingDelete = it },
            // 导出与另两种格式共用同一套规划器：纯文本标注落在「正文」一节，
            // 位置文案由 textLocationOf 换成段号（字符偏移对读者没有意义）。
            onExport = {
                annotationsOpen = false
                exportOpen = true
            },
            // 文本没有章节锚点可对位（TXT 更是连标题都没有）：给段号，同段多条才分得清。
            subtitleOf = { annotation ->
                document?.let { doc ->
                    TextAnnotations.paragraphOf(doc, annotation)
                        ?.takeIf { it in doc.paragraphs.indices }
                        ?.let { "第 " + (it + 1) + " 段" }
                }
            },
            loadFailed = annotationsLoadFailed,
            onRetry = { annotationVersion += 1 },
        )
    }

    if (exportOpen) {
        val doc = document
        if (doc != null) {
            val exportDocument = remember(annotations, doc, book) {
                AnnotationExportPlanner.plan(
                    book = book,
                    annotations = annotations,
                    textLocationOf = { offset ->
                        "第 " + (TextAnnotations.paragraphIndexOfOffset(doc, offset) + 1) + " 段"
                    },
                )
            }
            AnnotationExportSheet(
                document = exportDocument,
                onDismiss = { exportOpen = false },
                onNotify = { notify(it) },
            )
        }
    }

    if (noteTargetIndex >= 0) {
        AnnotationNoteEditorDialog(
            title = "写笔记",
            initialText = "",
            onDismiss = { noteTargetIndex = -1 },
            onConfirm = { text -> saveNewNote(text) },
        )
    }

    noteDraft?.let { draft ->
        AnnotationNoteEditorDialog(
            title = "编辑笔记",
            initialText = draft.note,
            onDismiss = { noteDraft = null },
            onConfirm = { text -> updateNote(draft, text) },
        )
    }

    pendingDelete?.let { annotation ->
        AnnotationDeleteDialog(
            annotation = annotation,
            onDismiss = { pendingDelete = null },
            onConfirm = { deleteAnnotation(annotation) },
        )
    }

    if (settingsOpen) {
        ReaderSettingsSheet(
            fontSizeSp = fontSizeSp,
            lineHeightMultiplier = lineHeightMultiplier,
            onFontSizeChange = onFontSizeChange,
            onLineHeightChange = onLineHeightChange,
            onDismiss = { settingsOpen = false },
        )
    }
}

/** 仅承载当前正文的宿主状态，原始恢复判定由 TextProgressRestore 统一处理。 */
private class TextReaderProgressSession(
    val document: TextDocument,
    val restore: TextProgressRestore,
) {
    var state by mutableStateOf(restore.state)
    var restorationApplied by mutableStateOf(false)
    var userGestureToken: DragInteraction.Start? = null
    var navigationToken: Any? = null

    fun show(index: Int, userInitiated: Boolean) {
        if (index !in document.paragraphs.indices) return
        val offset = document.charOffsets.getOrNull(index) ?: return
        state = state.paragraphShown(
            TextVisibleProgress(ReaderLocator.Text(offset, 0), index, document.paragraphs.size),
            userInitiated = userInitiated,
        )
    }
}

/** 滚动停止多久后落一次进度。 */
private const val ProgressSaveDelayMillis = 600L

/** 输入停顿多久才真正开搜：逐键全表扫会卡住主线程。 */
private const val SearchDebounceMillis = 180L

/**
 * 朗读进度文案的单位。
 *
 * 文本阅读器按「段」推进，所以不能沿用状态机默认的「本页」——那会让用户以为自己在翻页。
 * 写成常量而不是就地字面量：文案散落在 TtsBar 与状态机两侧时，漏改一处就会静默显示错单位。
 */
private const val ParagraphProgressUnit = "本段"

/**
 * 纯文本类（TXT / Markdown / FB2 / HTML）打开前允许的最大文件字节数。
 *
 * 解码器的字符上限是 4M（[TextFileDecoder.MAX_TEXT_CHARS]），按 UTF-8 最多 4 字节/字符算约 16 MB，
 * 这里留一点余量。真正的意义是**在 readBytes 之前**就拦住超大文件，而不是读到内存里再截断。
 */
private const val MaxTextFileBytes = 24L * 1024 * 1024

/**
 * 容器格式（MOBI / AZW3 / DOCX）的上限。
 *
 * 这类文件不整块解码：解析器按记录 / zip 部件流式读，24 MB 的文本门槛会把正常带插图的书挡在外面
 * （一部带图的 DOCX 很容易过 30 MB）。上限仍然要有——几百 MB 的扫描件塞进解析器只会换来一次 OOM，
 * 不如在这里给一句「文件太大」。
 */
private const val MaxContainerFileBytes = 256L * 1024 * 1024

/** 正文最大行宽：平板上正文铺满会一行上千像素，读起来像海报。 */
private val TextColumnMaxWidth = 760.dp

/** 段落流：一段一项，段间靠内边距呼吸，不用分隔线（文本本来就没有格子）。 */
@Composable
private fun TextFlow(
    document: TextDocument,
    listState: LazyListState,
    fontSizeSp: Float,
    lineHeightMultiplier: Float,
    hit: TextSearchHit?,
    speechParagraph: Int,
    speechStart: Int,
    speechEnd: Int,
    annotations: Map<Int, List<ReaderAnnotation>>,
    onLongPress: (Int) -> Unit,
    onImageClick: (Int) -> Unit,
) {
    val sizeSp = normalizeFontSize(fontSizeSp)
    val lineHeightSp = normalizeLineHeight(lineHeightMultiplier) * sizeSp
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = TextColumnMaxWidth),
            contentPadding = PaddingValues(
                start = Spacing.lg,
                end = Spacing.lg,
                top = Spacing.md,
                bottom = Spacing.xxl * 2,
            ),
        ) {
            itemsIndexed(document.paragraphs) { index, paragraph ->
                // 只有当前命中那一段带区间；命中切换时其余段回到 -1，高亮自然消失。
                val hitStart = if (hit?.paragraphIndex == index) hit.start else -1
                val hitEnd = if (hit?.paragraphIndex == index) hit.end else -1
                // 朗读区间同理：只有正在念的那一段带区间，换段后其余段自然回到 -1。
                val speechRangeStart = if (speechParagraph == index) speechStart else -1
                val speechRangeEnd = if (speechParagraph == index) speechEnd else -1
                // 这一段有高亮/笔记就整段带底色（标注是段落级的，没有更细的区间可用）。
                // 只有书签不上色：书签没有颜色，回退成默认黄会和高亮完全分不出来。
                // 颜色来自调色板 key；用户自己塞的十六进制也算，未知 key 回退黄色。
                val marks = annotations[index].orEmpty()
                val annotationBackground = if (!TextAnnotations.hasPaint(marks)) {
                    null
                } else {
                    annotationColor(TextAnnotations.paintColorOf(marks) ?: EpubAnnotationPalette.default.key)
                }
                val image = paragraph.image
                if (image != null) {
                    // 图片段：整段是一张图，不参与搜索命中 / 朗读 / 标注（text 为空，那三处都按空串跳过）。
                    TextImageBlock(
                        image = image,
                        modifier = Modifier.padding(vertical = Spacing.xs),
                        onClick = { onImageClick(index) },
                    )
                } else {
                    TextParagraphView(
                        paragraph = paragraph,
                        baseSizeSp = sizeSp,
                        lineHeightSp = lineHeightSp,
                        first = index == 0,
                        highlightStart = hitStart,
                        highlightEnd = hitEnd,
                        speechStart = speechRangeStart,
                        speechEnd = speechRangeEnd,
                        annotationBackground = annotationBackground,
                        onLongPress = { onLongPress(index) },
                    )
                }
            }
        }
    }
}

/**
 * 一段正文。标题按「用户字号 × 层级系数」缩放，不用固定 TextStyle 字号——
 * 否则用户放大字号时，标题会显得比正文还小。
 */
@Composable
private fun TextParagraphView(
    paragraph: TextParagraph,
    baseSizeSp: Float,
    lineHeightSp: Float,
    first: Boolean,
    highlightStart: Int = -1,
    highlightEnd: Int = -1,
    speechStart: Int = -1,
    speechEnd: Int = -1,
    annotationBackground: Color? = null,
    onLongPress: () -> Unit = {},
) {
    val level = paragraph.headingLevel
    val text = paragraph.text
    // 两种区间都直接标在已排好的文本上：不拆段、不重排，滚到该段就有上下文。
    // 搜索命中走 tertiary 系（"这是你要找的字"），朗读走 primary 系（"正在念这一句"）：
    // 语义不同就该长得不一样，同一段里也可能同时出现（从搜索结果跳过来接着朗读）。
    val hitBackground = MaterialTheme.colorScheme.tertiaryContainer
    val hitForeground = MaterialTheme.colorScheme.onTertiaryContainer
    val speechBackground = MaterialTheme.colorScheme.primaryContainer
    val speechForeground = MaterialTheme.colorScheme.onPrimaryContainer
    val decorated = remember(
        text,
        highlightStart,
        highlightEnd,
        speechStart,
        speechEnd,
        annotationBackground,
        hitBackground,
        hitForeground,
        speechBackground,
        speechForeground,
    ) {
        val hasHit = highlightStart in 0 until highlightEnd
        val hasSpeech = speechStart in 0 until speechEnd
        if (!hasHit && !hasSpeech && annotationBackground == null) {
            AnnotatedString(text)
        } else {
            buildAnnotatedString {
                append(text)
                // 标注在最下层：整段底色先铺，搜索命中与朗读句再压上去（后加的 SpanStyle 覆盖同属性）。
                if (annotationBackground != null && text.isNotEmpty()) {
                    addStyle(SpanStyle(background = annotationBackground), 0, text.length)
                }
                if (hasHit) {
                    val start = highlightStart.coerceIn(0, text.length)
                    val end = highlightEnd.coerceIn(start, text.length)
                    if (end > start) {
                        addStyle(
                            SpanStyle(
                                background = hitBackground,
                                color = hitForeground,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            start,
                            end,
                        )
                    }
                }
                if (hasSpeech) {
                    val start = speechStart.coerceIn(0, text.length)
                    val end = speechEnd.coerceIn(start, text.length)
                    if (end > start) {
                        addStyle(
                            SpanStyle(
                                background = speechBackground,
                                color = speechForeground,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            start,
                            end,
                        )
                    }
                }
            }
        }
    }
    // 长按手势绑在段落本身上：pointerInput 的 key 用 Unit，靠 rememberUpdatedState 拿最新回调，
    // 否则每次重组都会重启手势识别器（一段一次，滚起来不划算）。
    //
    // 除了触摸手势还要挂语义动作：pointerInput 不产生任何无障碍节点，读屏用户拿不到
    // 「标注这一段」的入口，整个标注功能对他们等于不存在。
    val currentLongPress by rememberUpdatedState(onLongPress)
    val longPressModifier = Modifier
        .pointerInput(Unit) {
            detectTapGestures(onLongPress = { currentLongPress() })
        }
        .semantics {
            onLongClick(label = "标注本段") {
                currentLongPress()
                true
            }
        }
    if (level in 1..6) {
        val scale = when (level) {
            1 -> 1.70f
            2 -> 1.50f
            3 -> 1.32f
            4 -> 1.20f
            5 -> 1.12f
            else -> 1.06f
        }
        Text(
            text = decorated,
            style = MaterialTheme.typography.titleLarge,
            fontSize = (baseSizeSp * scale).sp,
            lineHeight = (lineHeightSp * scale).sp,
            fontWeight = FontWeight.SemiBold,
            modifier = longPressModifier.padding(
                top = if (first) Spacing.xs else Spacing.lg,
                bottom = Spacing.xs,
            ),
        )
    } else {
        Text(
            text = decorated,
            style = MaterialTheme.typography.bodyLarge,
            fontSize = baseSizeSp.sp,
            lineHeight = lineHeightSp.sp,
            modifier = longPressModifier.padding(vertical = Spacing.xxs),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TextReaderLoading() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // 与 EPUB / PDF 阅读器同一套「等待中」语汇：统一进度指示器的波浪线，不用已废弃的圆形转圈。
        LinearWavyProgressIndicator(
            modifier = Modifier
                .width(160.dp)
                .height(Spacing.xxs),
        )
        Spacer(Modifier.height(Spacing.md))
        Text(
            text = "正在打开…",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TextReaderMessage(title: String, detail: String, onBack: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Spacing.xl, vertical = Spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = detail,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(Spacing.lg))
        Button(onClick = onBack) { Text("返回书架") }
    }
}

/**
 * 打开书籍并投影成统一的 [TextDocument]：每条格式路径的差别只在「怎么得到段落」。
 *
 * - TXT：按 BOM/编码解码后空行分段、段内软换行折成空格；
 * - Markdown：空行分段、保留段内换行、识别 # 标题；
 * - FB2：交给 [Fb2Parser] 从 XML 里取出章节标题、正文段落与内嵌图片；
 * - HTML：交给 [HtmlTextExtractor] 剥掉标签取出标题、段落与插图（相对路径按本书目录解析）；
 * - MOBI / AZW3：交给 [MobiParser]（PalmDOC 解压 / KF8 的 zip 骨架都在它内部）；
 * - DOCX：交给 [DocxParser]（SAX 读 OOXML，表格已拍平成段落）。
 *
 * 六条路最终都得到同一个 [TextDocument]，所以阅读、进度、标注、搜索对格式零分叉。
 *
 * 异常一律翻译成三类带类型的信息（过大 / 暂不支持 / 解析失败），由 [describeOpenFailure]
 * 决定文案：调用方在协程里跑这个函数，抛什么都不能穿到主线程。
 */
private fun openDocument(file: File, format: BookFormat): TextDocument {
    // 先按字节拦一道：文本类的解码器上限是在**已经读进内存并解码之后**才截断的，
    // 一本几十 MB 的「合集」txt 会先把整个 ByteArray 和完整解码串塞进堆，中低端机直接 OOM。
    val bytes = file.length()
    val limit = textDocumentByteLimit(format)
    if (bytes > limit) throw TextFileTooLargeException(bytes, limit)
    return try {
        when (format) {
            // 容器格式：解析器自己读文件，不要先 decode 成字符串（那是二进制）。
            BookFormat.Mobi, BookFormat.Azw3 ->
                TextDocumentParser.fromParagraphs(MobiParser.parse(file).paragraphs)

            BookFormat.Docx ->
                TextDocumentParser.fromParagraphs(DocxParser.parse(file).paragraphs)

            BookFormat.Fb2 -> {
                val text = TextFileDecoder.decode(file.readBytes()).text
                val document = Fb2Parser.parse(text)
                TextDocumentParser.fromParagraphs(
                    document.paragraphs.map { TextParagraph(it.text, it.headingLevel, it.image) },
                )
            }

            // baseDir 给 img 的相对路径用：书导入时文件与图片一起复制到书架目录，
            // 相对路径就是相对「这本书所在的目录」。
            BookFormat.Html -> {
                val text = TextFileDecoder.decode(file.readBytes()).text
                TextDocumentParser.fromParagraphs(
                    HtmlTextExtractor.extract(text, baseDir = file.parentFile),
                )
            }

            BookFormat.Markdown ->
                TextDocumentParser.parse(TextFileDecoder.decode(file.readBytes()).text, markdown = true)

            BookFormat.Text ->
                TextDocumentParser.parse(TextFileDecoder.decode(file.readBytes()).text, markdown = false)

            // 走到这里说明格式有自己的阅读器却没接进文本链路（PDF / EPUB / 漫画），
            // 或者根本是未知格式。绝不能退化成「按纯文本解码」——那会把二进制解成一屏乱码，
            // 用户还以为书坏了。显式抛「暂不支持」，由错误屏说清楚。
            BookFormat.Pdf, BookFormat.Epub, BookFormat.Cbz, BookFormat.Cbr, BookFormat.Unsupported ->
                throw TextFormatNotSupportedException(format)
        }
    } catch (tooLarge: TextFileTooLargeException) {
        throw tooLarge
    } catch (unsupported: TextFormatNotSupportedException) {
        throw unsupported
    } catch (error: Exception) {
        // 解析器的异常类型五花八门（MobiParseException / DocxParseException / ZipException /
        // SAXException…），统一包成「解析失败」并保留原始原因，日志与错误屏都能看出是哪一步坏的。
        throw TextParseException(format, error)
    }
}

/**
 * 本格式允许打开的最大字节数。
 *
 * 纯文本类必须整块读进内存再解码，所以卡 24 MB；容器格式由解析器流式读，门槛放宽到 256 MB。
 * 写成函数而不是就地判断，是为了让 JVM 单测能直接锁住「哪些格式按文本门槛、哪些按容器门槛」。
 */
internal fun textDocumentByteLimit(format: BookFormat): Long = when (format) {
    BookFormat.Mobi, BookFormat.Azw3, BookFormat.Docx -> MaxContainerFileBytes
    else -> MaxTextFileBytes
}

/** 文件超过本格式的打开上限；单独成类型，错误屏才能说「文件过大」而不是「解析失败」。 */
internal class TextFileTooLargeException(val bytes: Long, val limitBytes: Long) :
    Exception("file is " + bytes + " bytes, limit is " + limitBytes)

/** 该格式有自己的阅读器，但不走文本链路（PDF / EPUB / 漫画 / 未知）。 */
internal class TextFormatNotSupportedException(val format: BookFormat) :
    Exception("format " + format.raw + " is not handled by the text reader")

/** 解析器报错（坏文件、容器不认识、加密等）；原始异常留在 cause 里。 */
internal class TextParseException(val format: BookFormat, cause: Throwable) :
    Exception(cause.message, cause)

/**
 * 错误屏的呈现模型：标题 + 正文。
 *
 * 标题统一成「无法打开《书名》」，正文以「类别：原因」开头 —— 类别（解析失败 / 暂不支持 /
 * 文件过大 / 读取失败）才是用户能据此决定下一步的信息，原因给的是细节。
 */
internal data class TextOpenFailure(val title: String, val detail: String)

/**
 * 把打开失败翻译成两行用户能读的文案。
 *
 * 分类而不是直接展示 exception.message：解析器的 message 是给开发者看的
 * （"MOBI_PARSE: ..."），而「暂不支持」和「这本书坏了」对用户是两件完全不同的事 ——
 * 前者无论怎么重试都没用，后者换一本就行。
 */
internal fun describeOpenFailure(
    bookTitle: String,
    format: BookFormat,
    error: Throwable,
): TextOpenFailure {
    val title = "无法打开《" + bookTitle + "》"
    return when (error) {
        is TextFileTooLargeException -> TextOpenFailure(
            title = title,
            detail = "文件过大：有 " + megabytesLabel(error.bytes) + "，超过 " +
                megabytesLabel(error.limitBytes) + " 上限。可以先在电脑上拆分，或转成 EPUB / PDF 再导入。",
        )

        is TextFormatNotSupportedException -> TextOpenFailure(
            title = title,
            detail = "暂不支持：" + error.format.label + " 格式没有接入文本阅读器。" +
                "当前支持的格式有 " + nativeReadableFormats() + "。",
        )

        is TextParseException -> TextOpenFailure(
            title = title,
            detail = "解析失败：" + reasonOf(error) + "。文件可能已损坏，或不是有效的 " +
                format.label + " 文件。",
        )

        else -> TextOpenFailure(
            title = title,
            detail = "读取失败：" + reasonOf(error) + "。",
        )
    }
}

/** 取最内层可读原因：解析器常把真实原因放在 cause 里，外层只有一句笼统的话。 */
private fun reasonOf(error: Throwable): String {
    // 先把整条因果链摊开：既要用最内层的 message，也要在最内层没 message 时用它的类名
    // （"IllegalStateException" 至少能定位到是哪一层坏的，外层类名永远是包装类）。
    val chain = generateSequence(error) { it.cause }.toList()
    val reason = chain.mapNotNull { it.message?.trim()?.takeIf(String::isNotEmpty) }.lastOrNull()
    return reason ?: chain.last().javaClass.simpleName ?: "未知原因"
}

/** 字节数 → "12.3 MB"，与书架的体积显示同一套单位。 */
private fun megabytesLabel(bytes: Long): String =
    String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))

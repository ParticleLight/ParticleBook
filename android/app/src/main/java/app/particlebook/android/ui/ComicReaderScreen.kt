@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package app.particlebook.android.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.particlebook.android.reader.comic.ComicArchive
import app.particlebook.android.reader.comic.ComicArchiveFactory
import app.particlebook.android.reader.comic.ComicBook
import app.particlebook.android.reader.comic.ComicFitSize
import app.particlebook.android.reader.comic.ComicPageSampling
import app.particlebook.android.reader.comic.ComicPaging
import app.particlebook.android.reader.comic.ComicZoom
import app.particlebook.android.reader.comic.ComicZoomMath
import app.particlebook.android.ui.data.Book
import app.particlebook.android.ui.data.ReadingProgress
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "PBComic"

/** 翻页落定后才写进度：滑动中的中间页会被记录器当成「翻了 N 页」。 */
private const val PROGRESS_DEBOUNCE_MS = 240L

/** 回弹/双击动画时长：够短不拖沓，够长看得见方向。 */
private const val ZOOM_ANIM_MS = 220

/** 页缓存预算上下限：见 [ComicBitmapCache] 的注释。 */
private const val CACHE_MIN_BYTES = 24 * 1024 * 1024
private const val CACHE_MAX_BYTES = 64 * 1024 * 1024

/**
 * 漫画（CBZ / CBR）阅读器。
 *
 * 结构上分三层，每层只关心一件事：
 * 1. 本 Composable 负责**打开/关闭**：解包与索引在 IO 线程做，失败给可重试的错误页；
 * 2. [ComicPagerPane] 负责**页码与手势状态**：Pager、缩放状态、进度落库、顶栏；
 * 3. [ComicPageView] 负责**单页解码与绘制**：只管自己这一页的字节与位图。
 *
 * 为什么把缩放状态提到 pane 级而不是每页各自持有：翻页必须重置缩放（否则下一页会以 2x
 * 停在一个随机角落），而「翻页」这个事件只有 Pager 知道；放页内就必然要反向通知父级，绕一圈。
 */
@Composable
internal fun ComicReaderScreen(
    book: Book,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    ImmersiveSystemBars()
    var reloadTick by remember(book.id, book.filePath) { mutableStateOf(0) }
    var state by remember(book.id, book.filePath) { mutableStateOf<ComicReaderState>(ComicReaderState.Opening) }

    LaunchedEffect(book.id, book.filePath, reloadTick) {
        state = ComicReaderState.Opening
        state = try {
            val opened = withContext(Dispatchers.IO) {
                ComicArchiveFactory.open(File(book.filePath))
            }
            ComicReaderState.Ready(opened)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "comic open failed: " + book.filePath, error)
            ComicReaderState.Failed(comicErrorMessage(error))
        }
    }

    // 归档持有文件句柄：状态切换（重试）与秒退都要能关掉。DisposableEffect 的 onDispose 在
    // 键变化和离开组合时都会触发，正好覆盖这两种情况；close 对同一归档重复调用是幂等的。
    DisposableEffect(state) {
        val opened = (state as? ComicReaderState.Ready)?.comic
        onDispose { runCatching { opened?.close() } }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        when (val current = state) {
            is ComicReaderState.Opening -> ComicOpening()
            is ComicReaderState.Failed -> ComicReaderError(
                message = current.message,
                onRetry = { reloadTick++ },
                onBack = onBack,
            )
            is ComicReaderState.Ready -> ComicPagerPane(book = book, comic = current.comic, onBack = onBack)
        }
    }
}

private sealed interface ComicReaderState {
    data object Opening : ComicReaderState
    class Ready(val comic: ComicBook) : ComicReaderState
    class Failed(val message: String) : ComicReaderState
}

/**
 * 阅读主体：横向翻页 + 缩放 + 顶栏 + 进度。
 *
 * 进度只走 [ReadingProgress.saveComicProgress]，恢复只走 [ReadingProgress.savedPage]：
 * 书架 Hero 的百分比、阅读统计的翻页数都从同一条记录派生，阅读器另存一份必然对不上。
 */
@Composable
private fun ComicPagerPane(
    book: Book,
    comic: ComicBook,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val archive = comic.archive
    val pageCount = archive.pageCount
    val cache = remember(archive) { ComicBitmapCache(cacheBudgetBytes()) }
    val initialPage = remember(archive) {
        ComicPaging.restorePage(ReadingProgress.savedPage(context, book.id), pageCount)
    }
    val pagerState = rememberPagerState(initialPage = initialPage) { pageCount }
    var chromeVisible by remember(archive) { mutableStateOf(true) }
    var zoom by remember(archive) { mutableStateOf(ComicZoom.None) }
    var settleTarget by remember(archive) { mutableStateOf<ComicZoom?>(null) }

    // 翻页即复位：放大态属于「这一页」的位置，跨页保留会让下一页只显示一个角。
    LaunchedEffect(pagerState.currentPage) {
        settleTarget = null
        if (zoom.isZoomed) zoom = ComicZoom.None
    }

    // 进度：等滑动静下来再写（collectLatest + delay 就是防抖），避免一次快速滑动记成一串翻页。
    LaunchedEffect(pagerState, pageCount) {
        snapshotFlow { pagerState.currentPage }.collectLatest { page ->
            delay(PROGRESS_DEBOUNCE_MS)
            ReadingProgress.saveComicProgress(context, book.id, page, pageCount)
        }
    }

    // 离开时再存一次当前页：防抖窗口内退出不会丢最后一次翻页。
    DisposableEffect(pagerState, book.id) {
        val state = pagerState
        onDispose {
            runCatching { ReadingProgress.saveComicProgress(context, book.id, state.currentPage, pageCount) }
        }
    }

    // 松手/双击后的回弹动画：由 settleTarget 触发，动画结束把目标清空，避免重复播放。
    LaunchedEffect(settleTarget) {
        val target = settleTarget ?: return@LaunchedEffect
        val start = zoom
        if (!ComicZoomMath.isSettled(start, target)) {
            animate(0f, 1f, animationSpec = tween(ZOOM_ANIM_MS, easing = FastOutSlowInEasing)) { value, _ ->
                zoom = ComicZoomMath.lerp(start, target, value)
            }
        }
        zoom = target
        settleTarget = null
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // 采样与缩放边界都按真实像素算：dp 换算会随 density 漂移，同一台机器旋转后结果不同。
        val viewportWidthPx = constraints.maxWidth.toFloat()
        val viewportHeightPx = constraints.maxHeight.toFloat()
        val latestZoom = rememberUpdatedState(zoom)

        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
            // 放大态下 Pager 必须让位：否则单指拖动会先被翻页抢走，图根本没机会平移。
            userScrollEnabled = !zoom.isZoomed,
            key = { it },
        ) { page ->
            ComicPageView(
                archive = archive,
                pageIndex = page,
                cache = cache,
                viewportWidthPx = viewportWidthPx,
                viewportHeightPx = viewportHeightPx,
                zoom = zoom,
                latestZoom = latestZoom,
                onZoomChange = { zoom = it },
                onZoomTarget = { settleTarget = it },
                onToggleChrome = { chromeVisible = !chromeVisible },
            )
        }

        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            ComicChrome(
                // 展示兜底：包内 ComicInfo → 书架书名 → 文件名（后者只应对书名全空的历史数据）。
                title = comic.title
                    ?: book.title.ifBlank { File(book.filePath).nameWithoutExtension },
                pageLabel = ComicPaging.label(pagerState.currentPage, pageCount),
                progress = ComicPaging.fraction(pagerState.currentPage, pageCount),
                onBack = onBack,
            )
        }
    }
}

/** 顶栏（黑底渐变，不遮图的前提下给返回/标题/页码）与底部 2dp 进度线。 */
@Composable
private fun ComicChrome(
    title: String,
    pageLabel: String,
    progress: Float,
    onBack: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // 渐变先画、insets 后让位：这样状态栏区域也被压暗，白字在亮页上也读得清。
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.82f), Color.Transparent),
                    ),
                )
                .statusBarsPadding()
                .height(Spacing.minTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回",
                    tint = Color.White,
                    modifier = Modifier.size(Spacing.lg),
                )
            }
            Text(
                text = title,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = Spacing.sm),
                color = Color.White,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = pageLabel,
                color = Color.White.copy(alpha = 0.85f),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(end = Spacing.md),
            )
        }
        Spacer(Modifier.weight(1f))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
                .background(Color.White.copy(alpha = 0.14f)),
        ) {
            if (progress > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .height(2.dp)
                        .background(Color.White.copy(alpha = 0.72f)),
                )
            }
        }
    }
}

private sealed interface ComicPageState {
    data object Loading : ComicPageState
    class Ready(val bitmap: Bitmap) : ComicPageState
    data object Failed : ComicPageState
}

/**
 * 单页：解码 + 绘制 + 手势。
 *
 * 每页自己管自己的解码，是为了让 Pager 的预取（beyondViewportPageCount = 1）自然工作：
 * 相邻页进入组合就开始解码，滑过去时通常已经就绪；解码并发由缓存里的 Mutex 收口。
 */
@Composable
private fun ComicPageView(
    archive: ComicArchive,
    pageIndex: Int,
    cache: ComicBitmapCache,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
    zoom: ComicZoom,
    latestZoom: State<ComicZoom>,
    onZoomChange: (ComicZoom) -> Unit,
    onZoomTarget: (ComicZoom) -> Unit,
    onToggleChrome: () -> Unit,
) {
    var page by remember(archive, pageIndex, viewportWidthPx, viewportHeightPx) {
        mutableStateOf(
            cache.peek(pageIndex)?.let { ComicPageState.Ready(it) } ?: ComicPageState.Loading,
        )
    }
    LaunchedEffect(archive, pageIndex, viewportWidthPx, viewportHeightPx) {
        // 缓存命中就不必再进 IO：旋转屏幕时这里会重跑，但不会重新解码。
        if (page is ComicPageState.Ready) return@LaunchedEffect
        val bitmap = withContext(Dispatchers.IO) {
            cache.load(archive, pageIndex, viewportWidthPx, viewportHeightPx)
        }
        page = if (bitmap == null) ComicPageState.Failed else ComicPageState.Ready(bitmap)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        when (val current = page) {
            is ComicPageState.Loading -> LoadingIndicator(color = Color.White)
            is ComicPageState.Failed -> Text(
                text = "第 " + (pageIndex + 1) + " 页无法显示",
                color = Color.White.copy(alpha = 0.6f),
                style = MaterialTheme.typography.bodyMedium,
            )
            is ComicPageState.Ready -> {
                val image = remember(current.bitmap) { current.bitmap.asImageBitmap() }
                val fit = remember(current.bitmap, viewportWidthPx, viewportHeightPx) {
                    ComicZoomMath.fittedSize(
                        imageWidth = current.bitmap.width,
                        imageHeight = current.bitmap.height,
                        viewportWidth = viewportWidthPx,
                        viewportHeight = viewportHeightPx,
                    )
                }
                // 手势挂在**未变换**的容器上：graphicsLayer 会连输入坐标一起变换，
                // 挂在内层会让放大后的拖动位移被 scale 反除，手感随缩放级别变迟钝。
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .comicGestures(
                            fit = fit,
                            viewportWidthPx = viewportWidthPx,
                            viewportHeightPx = viewportHeightPx,
                            zoomState = latestZoom,
                            onZoomChange = onZoomChange,
                            onZoomTarget = onZoomTarget,
                        )
                        .pointerInput(fit) {
                            detectTapGestures(
                                onTap = { onToggleChrome() },
                                onDoubleTap = { offset ->
                                    onZoomTarget(
                                        ComicZoomMath.doubleTap(
                                            current = latestZoom.value,
                                            tapX = offset.x,
                                            tapY = offset.y,
                                            viewportWidth = viewportWidthPx,
                                            viewportHeight = viewportHeightPx,
                                            fit = fit,
                                        ),
                                    )
                                },
                            )
                        },
                ) {
                    Image(
                        bitmap = image,
                        contentDescription = "第 " + (pageIndex + 1) + " 页",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = zoom.scale
                                scaleY = zoom.scale
                                translationX = zoom.offsetX
                                translationY = zoom.offsetY
                            },
                    )
                }
            }
        }
    }
}

/**
 * 缩放/拖动手势。
 *
 * 不用 `detectTransformGestures`：它无条件消费事件，单指横向滑动会在放大态之前就被吞掉，
 * 结果是 Pager 永远翻不了页。这里的规则是「**只在需要平移时才消费**」：
 * - 1x + 单指 → 不消费，交给 Pager 翻页；
 * - 双指（捏合）→ 消费，进缩放；
 * - 已放大 + 单指 → 消费，平移图片。
 *
 * 双击/单击不在这里：交给 detectTapGestures，避免和捏合的取消逻辑互相干扰。
 */
private fun Modifier.comicGestures(
    fit: ComicFitSize,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
    zoomState: State<ComicZoom>,
    onZoomChange: (ComicZoom) -> Unit,
    onZoomTarget: (ComicZoom) -> Unit,
): Modifier = pointerInput(fit, viewportWidthPx, viewportHeightPx) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var multiTouch = false
        var transformed = false
        while (true) {
            val event = awaitPointerEvent()
            val pressedCount = event.changes.count { it.pressed }
            if (pressedCount >= 2) multiTouch = true
            val transformedThisFrame = multiTouch || zoomState.value.isZoomed
            if (transformedThisFrame) {
                val centroid = event.calculateCentroid(useCurrent = true)
                val pan = event.calculatePan()
                val current = zoomState.value
                if (centroid.x.isFinite() && centroid.y.isFinite()) {
                    val next = ComicZoomMath.transform(
                        current = current,
                        zoomChange = event.calculateZoom(),
                        panX = pan.x,
                        panY = pan.y,
                        centroidX = centroid.x,
                        centroidY = centroid.y,
                        viewportWidth = viewportWidthPx,
                        viewportHeight = viewportHeightPx,
                        fit = fit,
                    )
                    if (next.scale != current.scale || next.offsetX != current.offsetX || next.offsetY != current.offsetY) {
                        onZoomChange(next)
                        transformed = true
                    }
                }
                event.changes.forEach { change -> change.consume() }
            }
            if (pressedCount == 0) {
                if (transformedThisFrame || transformed) {
                    onZoomTarget(
                        ComicZoomMath.settle(
                            current = zoomState.value,
                            viewportWidth = viewportWidthPx,
                            viewportHeight = viewportHeightPx,
                            fit = fit,
                        ),
                    )
                }
                break
            }
        }
    }
}

/**
 * 页位图缓存。
 *
 * 预算按**字节**：漫画页解码后单张可达 24 MB，按张数限制在高分辨率机型上照样 OOM。
 * 上限取堆的 1/8，夹在 24 MB（覆盖 2 张 2K 页，翻页不闪）与 64 MB（大堆设备也别把前台挤爆）之间。
 *
 * 淘汰时不 recycle：位图与 Compose 绘制不同步，回收正在绘制的位图会得到
 * "trying to use a recycled bitmap"，交给 GC 更安全。
 */
private class ComicBitmapCache(private val maxBytes: Int) {

    private val mutex = Mutex()

    private val cache = object : LruCache<Int, Bitmap>(maxBytes) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.allocationByteCount
    }

    /** 同步命中检查：只用于组合期给 produceState 一个不发闪的初值。 */
    fun peek(index: Int): Bitmap? = cache.get(index)

    suspend fun load(
        archive: ComicArchive,
        index: Int,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
    ): Bitmap? = mutex.withLock {
        cache.get(index)?.let { return it }
        val bytes = archive.pageBytes(index) ?: return null
        val bitmap = try {
            decode(bytes, viewportWidthPx, viewportHeightPx)
        } catch (oom: OutOfMemoryError) {
            // 解码这一页就要爆堆：先把缓存全丢，让这一页自己失败，而不是把整个阅读器带走。
            Log.w(TAG, "comic page decode OOM; evicting page cache", oom)
            cache.evictAll()
            null
        } catch (error: Exception) {
            Log.w(TAG, "comic page decode failed: page=" + index, error)
            null
        } ?: return null
        cache.put(index, bitmap)
        bitmap
    }

    /**
     * 两段式解码：[ComicPageSampling] 只看尺寸（inJustDecodeBounds），真正解码时直接按倍数丢像素。
     * 先算后解，比「先解码再缩放」省掉一次满分辨率位图的内存峰值。
     */
    private fun decode(bytes: ByteArray, viewportWidthPx: Float, viewportHeightPx: Float): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = ComicPageSampling.sampleSize(
            imageWidth = bounds.outWidth,
            imageHeight = bounds.outHeight,
            viewportWidth = viewportWidthPx.roundToInt(),
            viewportHeight = viewportHeightPx.roundToInt(),
        )
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}

/** 缓存预算：堆的 1/8，夹在 [CACHE_MIN_BYTES]..[CACHE_MAX_BYTES]。 */
private fun cacheBudgetBytes(): Int {
    val quarter = Runtime.getRuntime().maxMemory() / 8
    return quarter.coerceIn(CACHE_MIN_BYTES.toLong(), CACHE_MAX_BYTES.toLong()).toInt()
}

@Composable
private fun ComicOpening() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        LoadingIndicator(color = Color.White)
        Spacer(Modifier.height(Spacing.md))
        Text(
            text = "正在打开…",
            color = Color.White.copy(alpha = 0.7f),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** 坏包/空包：给可执行的下一步（重试、返回书架），而不是一个白屏。 */
@Composable
private fun ComicReaderError(
    message: String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Spacing.xl, vertical = Spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Outlined.BrokenImage,
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.55f),
            modifier = Modifier.size(Spacing.xxl),
        )
        Spacer(Modifier.height(Spacing.md))
        Text("无法打开这本漫画", color = Color.White, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = message,
            color = Color.White.copy(alpha = 0.65f),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(Spacing.lg))
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            TextButton(onClick = onRetry) { Text("重试", color = Color.White) }
            TextButton(onClick = onBack) { Text("返回", color = Color.White) }
        }
    }
}

/** 解析层的失败都以 "COMIC_PARSE: " 分类，展示时去掉协议前缀，只留人能读的那半句。 */
private fun comicErrorMessage(error: Throwable): String {
    val raw = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    return raw.removePrefix("COMIC_PARSE: ")
}

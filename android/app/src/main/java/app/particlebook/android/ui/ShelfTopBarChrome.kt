package app.particlebook.android.ui

import androidx.compose.ui.graphics.Color

/**
 * 书架顶栏滚动状态的颜色不变量。
 *
 * Material3 的 [androidx.compose.material3.TopAppBar] 会对 containerColor 做
 * animateColorAsState。若展开态传 [Color.Transparent]，它的 RGB 是纯黑，插值到
 * surface@86% 的中段会得到一层灰黑色，浅色主题下表现为顶栏闪黑。
 *
 * 因此展开态必须用「RGB 恒等于 surface、alpha=0」，收起态只改 alpha。这样无论
 * Compose 用哪种色彩空间插值，中间帧都只能落在 surfaceDim 与 surface@86% 之间。
 *
 * 顶栏与筛选条使用同一套颜色/透明度参数（见 LibraryScreen.kt），
 * 筛选条只对 alpha 做 Float 动画，不再让第二个 Color 动画参与，避免两者差帧。
 */
internal const val SHELF_TOP_BAR_COLLAPSE_OFFSET: Int = 24

internal const val SHELF_TOP_BAR_COLLAPSED_ALPHA: Float = 0.86f

/** 书架网格是否已越过顶栏展开阈值；索引和偏移都来自同一个 LazyGridState。 */
internal fun shelfTopBarCollapsed(
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffset: Int,
): Boolean =
    firstVisibleItemIndex > 0 ||
        firstVisibleItemScrollOffset > SHELF_TOP_BAR_COLLAPSE_OFFSET

/**
 * 顶栏/筛选条背景色：只改 alpha，RGB 始终是 [surface]。
 *
 * 不要在这里返回 [Color.Transparent]；它的 RGB 是黑色，M3 的 containerColor
 * 动画会把黑色混进浅色背景。
 */
internal fun shelfTopBarScrim(collapsed: Boolean, surface: Color): Color =
    surface.copy(alpha = if (collapsed) SHELF_TOP_BAR_COLLAPSED_ALPHA else 0f)

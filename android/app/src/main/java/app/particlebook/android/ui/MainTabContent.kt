package app.particlebook.android.ui

import androidx.compose.animation.core.SpringSpec
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds

/**
 * 三个顶层目的地共用一个横向滚动坐标；快速反向时取消旧滚动，从当前位置转向最新选择。
 * 页面由 Pager 连续铺满视口，避免各自独立的进出动画在多次重定向时露出空白。
 * 每个目的地独立保存 rememberSaveable 状态；RTL 排列与滚动方向交给原生 Pager。
 */
@Composable
internal fun MainTabContent(
    tabIndex: Int,
    stateHolder: SaveableStateHolder,
    reduceMotion: Boolean,
    content: @Composable (Int) -> Unit,
) {
    val pagerState = rememberPagerState(initialPage = tabIndex, pageCount = { 3 })
    LaunchedEffect(tabIndex, reduceMotion) {
        if (reduceMotion) {
            pagerState.scrollToPage(tabIndex)
        } else {
            pagerState.animateScrollToPage(tabIndex, animationSpec = mainTabSlideSpec())
        }
    }
    HorizontalPager(
        state = pagerState,
        modifier = Modifier.fillMaxSize().clipToBounds(),
        userScrollEnabled = false,
        key = ::mainTabStateKey,
    ) { tab ->
        Box(Modifier.fillMaxSize()) {
            stateHolder.SaveableStateProvider(mainTabStateKey(tab)) {
                content(tab)
            }
        }
    }
}

/** 状态槽与目的地绑定，不与当前显示槽位或页面标题绑定。 */
internal fun mainTabStateKey(tabIndex: Int): String = "main-tab-$tabIndex"

/** 沿用产品位移刚度，整页滚动使用临界阻尼，避免静止起步时回弹。 */
internal fun mainTabSlideSpec(): SpringSpec<Float> =
    Motion.product.spatialDefault.copy(dampingRatio = 1f).spec()

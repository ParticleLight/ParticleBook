package app.particlebook.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.particlebook.android.platform.AndroidSecretStore
import app.particlebook.android.settings.SettingsSecretBridge
import app.particlebook.android.settings.SettingsStore
import app.particlebook.android.settings.SharedPreferencesSettingsStorage
import app.particlebook.android.settings.TranslationApiKey
import app.particlebook.android.settings.TranslationConfig
import app.particlebook.android.settings.TranslationKeyController
import app.particlebook.android.settings.TranslationKeyState
import app.particlebook.android.settings.TranslationMessages
import app.particlebook.android.settings.TranslationResult
import app.particlebook.android.settings.TranslationService
import app.particlebook.android.settings.isTransientTranslationError

/**
 * 划词翻译的展示层。
 *
 * 三处选区工具条（PDF / EPUB / 纯文本）共用 [TranslationActionButton]：它只负责「取选区文本 →
 * 弹 sheet」，翻译本身在 settings.TranslationService 里，错误文案在 TranslationMessages 里。
 *
 * 交互约定：
 * - 结果只活在这个 sheet 里：不写书库、不加批注、不改正文，关闭即丢（需求如此，也避免把
 *   未校对机翻沉淀成用户数据）。
 * - 未配置 Key / 未启用 / 缺 baseUrl 或 model 时由服务返回配置类错误，sheet 显示文案 + 「去哪改」
 *   的提示，且不给「重试」——那种情况下重试按钮只会空转。
 * - 超时 / 网络 / 5xx / 空译文可重试；AUTH 与 PROVIDER 属于「改了设置才会好」，只给提示。
 * - 关闭 sheet 会取消在途请求（LaunchedEffect 取消 → 传输层断开连接）。
 */
internal sealed interface TranslationUiState {
    data object Loading : TranslationUiState
    data class Ready(val source: String, val translated: String) : TranslationUiState
    data class Failed(
        val source: String,
        val message: String,
        val hint: String?,
        val retryable: Boolean,
    ) : TranslationUiState
}

/** 领域结果 → 界面状态。纯函数：文案、提示、是否可重试都在这里定，Composable 不做判断。 */
internal fun translationUiState(source: String, result: TranslationResult): TranslationUiState =
    when (result) {
        is TranslationResult.Success -> TranslationUiState.Ready(source, result.translatedText)
        is TranslationResult.Failure -> TranslationUiState.Failed(
            source = source,
            message = TranslationMessages.message(result.error.code, result.error.detail),
            hint = TranslationMessages.hint(result.error.code),
            retryable = isTransientTranslationError(result.error.code),
        )
    }

/**
 * 「翻译」入口：三个选区工具条上的那个按钮。
 *
 * [selectionText] 是 **取文本的函数** 而不是文本本身：工具条重组很频繁（选区拖动、主题切换），
 * 传值会让宿主每帧读一次选区状态；传函数只在真正点击时取一次快照。
 * 取到的文本为空（选区已失效、或宿主只接了计数不接文本）就不弹 sheet，避免出现空白的翻译面板。
 */
@Composable
internal fun TranslationActionButton(
    selectionText: () -> String?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.textButtonColors(),
) {
    var pendingSource by remember { mutableStateOf<String?>(null) }
    TextButton(
        onClick = {
            val text = selectionText()?.trim().orEmpty()
            if (text.isNotEmpty()) pendingSource = text
        },
        modifier = modifier,
        enabled = enabled,
        colors = colors,
    ) {
        Text("翻译")
    }
    pendingSource?.let { source ->
        TranslationSheet(sourceText = source, onDismiss = { pendingSource = null })
    }
}

/** 从设置与 Keystore 组装服务。配置与 Key 都在 IO 线程上现读（服务内部负责），这里只搭线。 */
@Composable
internal fun rememberTranslationService(): TranslationService {
    val context = LocalContext.current.applicationContext
    return remember(context) {
        val store = SettingsStore(SharedPreferencesSettingsStorage.from(context))
        val keyController = TranslationKeyController(SettingsSecretBridge(AndroidSecretStore(context)))
        TranslationService(
            configSource = { TranslationConfig.from(store.load()) },
            apiKeySource = {
                // 一次成功的读取就够；只有读不到时才去问状态，好把「未配置」和「已保存但解不开」分开。
                val raw = keyController.read()
                if (!raw.isNullOrBlank()) {
                    TranslationApiKey.present(raw)
                } else {
                    val status = keyController.status()
                    if (status.state == TranslationKeyState.CORRUPTED) {
                        TranslationApiKey.unreadable(status.message ?: "已保存的 Key 无法读取，请重新设置")
                    } else {
                        TranslationApiKey.missing()
                    }
                }
            },
        )
    }
}

/** 译文与原文的最大展示高度：超出后块内滚动，sheet 不会被一段长文撑到屏幕外。 */
private val TranslationTextMaxHeight: Dp = 168.dp

/**
 * 翻译结果面板（底部 sheet）。
 *
 * [sourceText] 是打开面板时定格的选区文本：面板打开后选区在宿主那侧可能变化，
 * 但用户看到的原文必须和正在翻译的文本一致。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TranslationSheet(
    sourceText: String,
    onDismiss: () -> Unit,
) {
    val service = rememberTranslationService()
    val context = LocalContext.current
    val clipboard = remember(context) {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var attempt by remember(sourceText) { mutableIntStateOf(0) }
    var state by remember(sourceText) { mutableStateOf<TranslationUiState>(TranslationUiState.Loading) }
    var copied by remember(sourceText) { mutableStateOf(false) }

    LaunchedEffect(sourceText, attempt) {
        state = TranslationUiState.Loading
        copied = false
        state = translationUiState(sourceText, service.translate(sourceText))
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        contentWindowInsets = { WindowInsets(0) },
    ) {
        ImmersiveDialogWindow()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = Spacing.md),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.md, end = Spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "翻译",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(Spacing.minTouchTarget),
                ) {
                    Icon(Icons.Filled.Close, contentDescription = "关闭翻译")
                }
            }
            Text(
                text = "只在这里显示：不写入书库，也不改动正文",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xxs),
            )
            TextBlock(label = "原文", text = sourceText)
            Spacer(Modifier.height(Spacing.sm))
            when (val current = state) {
                TranslationUiState.Loading -> LoadingBlock()
                is TranslationUiState.Ready -> TranslatedBlock(
                    state = current,
                    copied = copied,
                    onCopy = {
                        clipboard?.setPrimaryClip(ClipData.newPlainText("译文", current.translated))
                        copied = true
                    },
                    onRetry = { attempt++ },
                    onDismiss = onDismiss,
                )
                is TranslationUiState.Failed -> FailureBlock(
                    state = current,
                    onRetry = { attempt++ },
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun TextBlock(label: String, text: String) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = scheme.primary,
            modifier = Modifier.padding(bottom = Spacing.xxs),
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = scheme.surfaceContainerLow,
            border = BorderStroke(1.dp, scheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier
                    .heightIn(max = TranslationTextMaxHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(Spacing.sm),
            ) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurface,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LoadingBlock() {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        LinearWavyProgressIndicator(modifier = Modifier.width(Spacing.xxl))
        Text(
            text = "正在翻译…",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TranslatedBlock(
    state: TranslationUiState.Ready,
    copied: Boolean,
    onCopy: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    TextBlock(label = "译文", text = state.translated)
    SheetActions(
        onRetry = onRetry,
        retryLabel = "重试",
        primary = if (copied) "已复制" else "复制",
        onPrimary = onCopy,
        onDismiss = onDismiss,
    )
}

@Composable
private fun FailureBlock(
    state: TranslationUiState.Failed,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md)) {
        Text(
            text = state.message,
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.error,
        )
        state.hint?.let { hint ->
            Text(
                text = hint,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(top = Spacing.xxs),
            )
        }
    }
    SheetActions(
        onRetry = if (state.retryable) onRetry else null,
        retryLabel = "重试",
        primary = null,
        onPrimary = null,
        onDismiss = onDismiss,
    )
}

@Composable
private fun SheetActions(
    onRetry: (() -> Unit)?,
    retryLabel: String,
    primary: String?,
    onPrimary: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.End,
    ) {
        if (onRetry != null) {
            TextButton(onClick = onRetry, modifier = Modifier.heightIn(min = Spacing.minTouchTarget)) {
                Text(retryLabel)
            }
        }
        if (primary != null && onPrimary != null) {
            TextButton(onClick = onPrimary, modifier = Modifier.heightIn(min = Spacing.minTouchTarget)) {
                Text(primary)
            }
        }
        TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = Spacing.minTouchTarget)) {
            Text("关闭")
        }
    }
}

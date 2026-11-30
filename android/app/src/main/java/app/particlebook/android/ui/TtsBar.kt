package app.particlebook.android.ui

import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.particlebook.android.reader.tts.TtsPlaybackState
import app.particlebook.android.reader.tts.TtsVoiceCatalog
import app.particlebook.android.reader.tts.TtsVoiceOption
import app.particlebook.android.reader.tts.TtsVoicePreferences
import app.particlebook.android.reader.tts.TtsVoiceStatus
import app.particlebook.android.reader.tts.TtsVoiceStatusStore
import app.particlebook.android.reader.tts.voiceFallbackForSelection
import app.particlebook.android.reader.tts.voiceOptionState
import app.particlebook.android.settings.SettingsStore
import app.particlebook.android.settings.SharedPreferencesSettingsStorage

/** 朗读用的语速档位；顺序即点击循环顺序。 */
internal val TtsRates = listOf(0.8f, 1.0f, 1.2f, 1.5f)

/** 没有定时计划时，定时按钮上的字面（有计划时换成宿主给的 m:ss）。 */
private const val SLEEP_TIMER_IDLE_LABEL = "定时"

/** 没选具体音色时，音色按钮上的字面（选了以后换成语言短名，如「中文」）。 */
private const val VOICE_ENTRY_IDLE_LABEL = "音色"

/** 「不指定音色」这一项的文案；同时用于切换成功的提示。 */
private const val DEFAULT_VOICE_LABEL = "系统默认"

/** 音色相关的日志标签：保存失败与引擎回退都归这里，排障时一个过滤词能看到全链路。 */
private const val TTS_VOICE_LOG_TAG = "TtsVoice"

/**
 * 朗读控制条：Idle 时本组件自己提前 return，只有朗读/暂停时才渲染。
 *
 * 两种形态，由 [onSleepTimer] 决定（宿主还没接定时入口时行为与旧版逐项相同）：
 * - **单行**（[onSleepTimer] == null）：一行实测 56dp 高——48dp 图标按钮（Spacing.minTouchTarget）
 *   + 上下各 4dp 内边距，进度夹在播放控制与语速之间。
 * - **双行**（给了 [onSleepTimer]）：同一张 Surface 里加一条顶行「进度 + 音色 + 定时按钮」，
 *   下面是原样的播放控制行。**不在单行里加第 6 个按钮**：这一行已经有 4 个 48dp 图标按钮 +
 *   语速 + 3 个固定部件，再挤一个 48dp 目标只会把「本页 n / m」压成省略号，或者逼着缩小命中区；
 *   而定时、音色都是低频入口，抬到顶行后既保住 48dp，也不用改写播放行的间距关系。
 *   三个阅读器（EPUB / PDF / TXT）都传了 [onSleepTimer]，所以生产形态一定是双行；
 *   单行形态作为契约保留，但**没有顶行也就没有音色入口**，这是有意的：宁可少一个入口，
 *   也不把播放行挤坏。
 *
 * 音色（R8 tts-voice）：
 * - 入口是顶行上一个 48dp TextButton（图标 + 语言短名），只在朗读条内出现；
 * - 弹层 = M3 ModalBottomSheet：当前项、默认项、可选列表，空列表给明确说明；
 * - 选择同时写两处：进程内 [TtsVoicePreferences]（引擎每句前读）与 schema 的
 *   `tts.voice`（下次启动播种）。写入失败只记日志，不挡本次切换；
 * - 目录来自 [TtsVoiceCatalog] 的进程内快照，由 [AndroidTtsSpeaker] 在引擎就绪后发布：
 *   朗读条没有引擎句柄，另起一个 TextToSpeech 只为枚举音色会和正在朗读的引擎抢实例；
 * - 引擎事实来自 [TtsVoiceStatusStore]：选择写的是"意图"，引擎拒绝后由状态快照告诉界面
 *   "这一项已回退系统默认"。弹层在对应行补一条提示、入口播报改口径、选择的 Toast 只说
 *   "已选择/正在切换"——**不假装成功**（失败是下一句才发生的事，这里不能提前宣布）。
 *
 * 摆位与容器：浮在正文之上的卡片，**不占**底栏高度——EPUB 侧用 align(BottomCenter) 盖在底栏之上
 * （底栏必须始终可点，否则朗读时翻不了页），PDF 侧由调用方用它替换底栏；一律交给调用方的 modifier。
 * 双行形态比单行高约 52dp（顶行 48dp 触控目标 + 4dp 间距），调用方按实际测量留出遮挡余量。
 *
 * 规范对齐（M3 Expressive 可用面）：
 * - 容器：colorScheme.surfaceContainerHigh + shapes.extraLarge（浮层条档位）+ Elevation.level2/level3。
 * - 按钮：M3 IconButton / TextButton，不另造按钮；命中区固定 48dp（Spacing.minTouchTarget）。
 * - 图标一律带随状态变化的 contentDescription（播放/暂停/上一句/下一句/停止/语速/定时/音色），
 *   语速按钮额外用 semantics 播报「语速 x，点按切换」，音色按钮播报「朗读音色，当前 …，点按选择」。
 * - 禁用色按规范取 onSurface.copy(alpha = 0.38f)（当前回调恒可用，但颜色契约先立好）。
 * - 会变的数字走 TypeTokens 的数值档：进度「本页 n / m」用 [AppType.compactNumber]（labelMedium + tnum），
 *   语速「1.2x」与定时「m:ss」用 [AppType.inlineNumber]（labelLarge + tnum）。
 *
 * 参数 [sleepTimerLabel] 是**函数**而不是 String：倒计时每秒变一次，若父阅读器在自己的作用域里读
 * `sleepTimer.label`，观察点落在整块阅读器上，每秒钟整屏重组一次。传 lambda 后读取发生在
 * [TtsBarTopRow] 内部（推迟读取），重组范围缩到定时那一行。
 *
 * 无障碍：定时倒计时每秒变一次，所以**不设 liveRegion**（设了就是每秒一次 TalkBack 播报）；
 * 剩余时间由定时按钮的 contentDescription 承载（「朗读定时停止，当前剩余 m:ss」），
 * 可见文字从语义树摘掉，读屏不会把同一串数字读两遍。音色列表按 M3 单选组处理
 * （selectableGroup + Role.RadioButton），整行命中区 ≥48dp。
 *
 * 无状态组件：所有朗读动作都由上层回调驱动。仅有的内部状态是音色弹层开关与音色选择/目录的
 * 观察点——这三样都没有宿主可传：朗读条拿不到播放器，也拿不到设置仓库。
 * 仓内没有 @Preview（全仓没有 Compose 预览），拆成这样是为了不拉起 TTS 引擎也能断言按钮与进度文案。
 */
@Composable
internal fun TtsBar(
    state: TtsPlaybackState,
    rate: Float,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onCycleRate: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    progressUnit: String = TtsPlaybackState.DEFAULT_PROGRESS_UNIT,
    sleepTimerLabel: () -> String? = { null },
    onSleepTimer: (() -> Unit)? = null,
) {
    if (state is TtsPlaybackState.Idle) return
    val playing = state is TtsPlaybackState.Playing
    // 进度文案由状态机给（"本页 n / total"）：total 是**当前朗读单元**的句数而不是全书句数，
    // UI 再自己下标/判空就会重演「把 total 当全书」和「Idle 显示 0 / 0」两个老问题。
    // 单位（页 / 段）由调用方给：文本阅读器按段落朗读时传「本段」。
    val progressLabel = state.progressLabel(progressUnit).orEmpty()
    // 语速文案保持原格式（1.0 -> "1x"、1.2 -> "1.2x"），只多算一次供无障碍播报复用。
    val rateLabel = rate.toString().trimEnd('0').trimEnd('.') + "x"
    val scheme = MaterialTheme.colorScheme

    // 音色选择与目录都是进程级状态：朗读条只读，选择由这里写。订阅而不是每帧读快照，
    // 是为了「引擎后发布音色表」与「别处改了选择」两种情况都能立刻反映到入口文案上。
    var voiceList by remember { mutableStateOf(TtsVoiceCatalog.current()) }
    var selectedVoiceKey by remember { mutableStateOf(TtsVoicePreferences.current()) }
    // 引擎侧事实：选了谁（上面）与真的在用谁（这里）分开，失败时界面才有话可说。
    var voiceStatus by remember { mutableStateOf(TtsVoiceStatusStore.current()) }
    var voiceSheetOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    // 只在真正选择时才写入；构造本身不读盘（SettingsStore.load 才是读）。
    val settingsStore = remember(context) {
        runCatching {
            SettingsStore(SharedPreferencesSettingsStorage.from(context.applicationContext))
        }.getOrNull()
    }
    DisposableEffect(Unit) {
        val onVoiceChanged: () -> Unit = { selectedVoiceKey = TtsVoicePreferences.current() }
        val onCatalogChanged: () -> Unit = { voiceList = TtsVoiceCatalog.current() }
        val onStatusChanged: () -> Unit = { voiceStatus = TtsVoiceStatusStore.current() }
        TtsVoicePreferences.addListener(onVoiceChanged)
        TtsVoiceCatalog.addListener(onCatalogChanged)
        TtsVoiceStatusStore.addListener(onStatusChanged)
        // 组合通常晚于引擎就绪：注册后立刻对齐一次，不用等下一次发布才看到列表/回退提示。
        selectedVoiceKey = TtsVoicePreferences.current()
        voiceList = TtsVoiceCatalog.current()
        voiceStatus = TtsVoiceStatusStore.current()
        onDispose {
            TtsVoicePreferences.removeListener(onVoiceChanged)
            TtsVoiceCatalog.removeListener(onCatalogChanged)
            TtsVoiceStatusStore.removeListener(onStatusChanged)
        }
    }
    val currentVoice = voiceList.find(selectedVoiceKey)
    val voiceLabel = currentVoice?.languageLabel ?: VOICE_ENTRY_IDLE_LABEL
    // 回退是引擎侧事实：选中的 key 被拒绝时，播报必须先说"已回退"，不能继续说"当前 X"。
    val selectedFallback = voiceFallbackForSelection(selectedVoiceKey, voiceStatus)
    val voiceDescription = when {
        selectedFallback != null -> "朗读音色，本机不可用，已回退系统默认，点按重新选择"
        currentVoice != null -> "朗读音色，当前" + currentVoice.displayName + "，点按选择"
        selectedVoiceKey != null -> "朗读音色，已选音色在当前系统不可用，点按重新选择"
        else -> "朗读音色，当前系统默认，点按选择"
    }

    // 浮在正文之上时是"卡片"而不是"整宽色带"，圆角让读者能看出这是可关闭的控件层。
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        tonalElevation = Elevation.level2,
        shadowElevation = Elevation.level3,
    ) {
        if (onSleepTimer == null) {
            // 没有定时入口：保持原单行布局，进度仍夹在播放控制与语速之间。
            // 单行没有顶行，因此也没有音色入口（见文件头的取舍说明）。
            TtsPlaybackRow(
                playing = playing,
                rateLabel = rateLabel,
                progressLabel = progressLabel,
                onPlayPause = onPlayPause,
                onPrevious = onPrevious,
                onNext = onNext,
                onCycleRate = onCycleRate,
                onStop = onStop,
            )
        } else {
            Column(modifier = Modifier.fillMaxWidth()) {
                TtsBarTopRow(
                    progressLabel = progressLabel,
                    voiceLabel = voiceLabel,
                    voiceDescription = voiceDescription,
                    onVoice = { voiceSheetOpen = true },
                    sleepTimerLabel = sleepTimerLabel,
                    onSleepTimer = onSleepTimer,
                )
                TtsPlaybackRow(
                    playing = playing,
                    rateLabel = rateLabel,
                    // 进度已经挪到顶行；这一行留空，让语速 / 停止照旧贴右缘。
                    progressLabel = null,
                    onPlayPause = onPlayPause,
                    onPrevious = onPrevious,
                    onNext = onNext,
                    onCycleRate = onCycleRate,
                    onStop = onStop,
                )
            }
        }
    }

    if (voiceSheetOpen) {
        TtsVoiceSheet(
            currentKey = selectedVoiceKey,
            options = voiceList.options,
            status = voiceStatus,
            orphanKey = selectedVoiceKey?.takeIf { voiceList.find(it) == null },
            onSelect = { option ->
                val key = option?.key
                val changed = TtsVoicePreferences.select(key)
                if (changed) {
                    // 空串 = 系统默认，正是 schema 里 tts.voice 的默认值；写入失败只记日志，
                    // 不撤销本次切换：本次会话已经按进程内选择生效，下次启动回退默认而已。
                    val store = settingsStore
                    if (store == null) {
                        // 不能静默：用户以为"下次启动还在"，实际根本没写盘。
                        Log.w(TTS_VOICE_LOG_TAG, "settings store unavailable, tts.voice not saved: " + key)
                    } else {
                        runCatching {
                            store.set(TtsVoicePreferences.SETTING_KEY, key.orEmpty())
                        }.onFailure { error ->
                            Log.w(TTS_VOICE_LOG_TAG, "save tts.voice failed: " + key, error)
                        }
                    }
                }
                voiceSheetOpen = false
                val name = option?.displayName ?: DEFAULT_VOICE_LABEL
                // 不承诺成功：引擎接受与否要到下一句 speak 才知道，失败会经 TtsVoiceStatusStore
                // 反映到入口播报与弹层提示。这里只说"已选择/正在切换"，已判明的失败才说回退。
                val rejected = voiceFallbackForSelection(key, voiceStatus)
                val message = when {
                    changed && rejected != null -> "已选择" + name + "，该音色本机不可用，将回退系统默认"
                    changed -> "已选择" + name + "，正在切换"
                    rejected != null -> "该音色本机不可用，已回退系统默认"
                    else -> "当前已是" + name
                }
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            },
            onDismiss = { voiceSheetOpen = false },
        )
    }
}

/**
 * 顶行：左边朗读进度，右边音色入口与定时入口。
 *
 * 只在 [TtsBar] 拿到 [onSleepTimer] 时存在。进度用与单行形态同一个 [AppType.compactNumber]，
 * 两种形态里"本页 3 / 9"的字号与等宽特性一致，接上定时/音色不会让这串数字跳一档。
 *
 * 剩余时间在这里读一次：[sleepTimerLabel] 是 lambda，读取发生在本行作用域——
 * 每秒变化只重组这一行，不会把父阅读器的整屏拖进来。
 */
@Composable
private fun TtsBarTopRow(
    progressLabel: String,
    voiceLabel: String,
    voiceDescription: String,
    onVoice: () -> Unit,
    sleepTimerLabel: () -> String?,
    onSleepTimer: () -> Unit,
) {
    val sleepTimerText = sleepTimerLabel()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = Spacing.xs, end = Spacing.xxs, top = Spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = progressLabel,
            style = AppType.compactNumber,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        // 音色入口：与定时按钮同一套收法（M3 TextButton 自带 58dp 最小宽度，不收会把进度挤成省略号）。
        // 标签用语言短名而不是全名：全名「中文（中国）」在 360dp 屏上会把进度顶没。
        TextButton(
            onClick = onVoice,
            modifier = Modifier
                .defaultMinSize(minWidth = 0.dp, minHeight = Spacing.minTouchTarget)
                .semantics { contentDescription = voiceDescription },
            contentPadding = PaddingValues(horizontal = Spacing.xs, vertical = Spacing.xxs),
            colors = ttsTextButtonColors(),
        ) {
            Icon(
                imageVector = Icons.Outlined.RecordVoiceOver,
                contentDescription = null,
            )
            Spacer(Modifier.width(Spacing.xxs))
            Text(
                text = voiceLabel,
                style = AppType.inlineNumber,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(
            onClick = onSleepTimer,
            // 与语速按钮同一套收法：M3 TextButton 自带 58dp 最小宽度，不收会把顶行的进度挤成省略号；
            // 高度仍按 48dp 准入，命中区不缩。
            modifier = Modifier
                .defaultMinSize(minWidth = 0.dp, minHeight = Spacing.minTouchTarget)
                .semantics { contentDescription = sleepTimerContentDescription(sleepTimerText) },
            contentPadding = PaddingValues(horizontal = Spacing.xs, vertical = Spacing.xxs),
            colors = ttsTextButtonColors(),
        ) {
            Icon(
                imageVector = Icons.Outlined.Timer,
                contentDescription = null,
            )
            Spacer(Modifier.width(Spacing.xxs))
            Text(
                // 有计划时是宿主格式化好的 m:ss，没计划时是「定时」两字；
                // 两档都用 inlineNumber（labelLarge + tnum），m:ss 每秒变化时按钮宽度不抖。
                text = sleepTimerText ?: SLEEP_TIMER_IDLE_LABEL,
                style = AppType.inlineNumber,
                // 可见数字从语义树摘掉：读屏只念按钮的 contentDescription，
                // 不会把「4:32」连同「朗读定时停止，当前剩余 4:32」念两遍。
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

/**
 * 定时按钮的可读名称：视觉上只有「定时 / m:ss」，读屏要能听出这是定时入口、当前还剩多久。
 * 没有计划时明确说「未设置」，而不是让按钮沉默。
 */
private fun sleepTimerContentDescription(label: String?): String =
    if (label == null) "朗读定时停止，未设置" else "朗读定时停止，当前剩余 " + label

/**
 * 音色弹层（M3 ModalBottomSheet）。
 *
 * 纯受控：选中项、候选列表、关闭时机都由 [TtsBar] 决定；本组件只在点行时发 [onSelect]，
 * 不本地改选中态——先改本地再等进程内偏好回传，两边不一致时会出现"弹层关掉了但勾没跟上"。
 *
 * 空列表不是错误态而是缺数据：明确告诉用户去系统设置装语音数据，同时**保留默认项**，
 * 让「系统默认」始终可选中（否则弹层会变成一条死路）。
 *
 * [status] 是引擎侧事实，只用来在**对应那一行**补一条"已回退"提示（[voiceOptionState]）；
 * 勾选仍是用户的意图，不被回退改写——用户的选择还在，只是这次没生效。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TtsVoiceSheet(
    currentKey: String?,
    options: List<TtsVoiceOption>,
    status: TtsVoiceStatus,
    orphanKey: String?,
    onSelect: (TtsVoiceOption?) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        // 与目录 / 定时 / 设置弹层同一套 insets 约定：底部避让导航条由内容自己做。
        contentWindowInsets = { WindowInsets(0) },
    ) {
        ImmersiveDialogWindow()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                // 横屏 + 200% 字号时「标题 + 说明 + 一长串音色」会高过弹层窗口：
                // 给这一列自己的滚动，比让 sheet 把最后几项裁掉好；装得下时不产生位移。
                .verticalScroll(rememberScrollState())
                .padding(bottom = Spacing.md)
                .navigationBarsPadding(),
        ) {
            TtsVoiceSheetHeader(onDismiss = onDismiss)
            Text(
                text = "选择朗读时使用的声音。切换后从下一句开始生效，不需要重新开始朗读；本机不支持的音色会自动回退系统默认。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = Spacing.md, end = Spacing.md, bottom = Spacing.xxs),
            )
            if (orphanKey != null) {
                // 持久化的音色在当前系统里不存在（换了引擎 / 卸载了语音包）：说清楚会回退，
                // 而不是让用户对着一个没有勾选的列表猜。
                Text(
                    text = "已保存的音色在当前系统的语音列表里不可用，朗读时会回退到系统默认。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = Spacing.md, end = Spacing.md, bottom = Spacing.xs),
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = Spacing.xxs)
                    .selectableGroup(),
            ) {
                val defaultState = voiceOptionState(
                    optionKey = null,
                    currentKey = currentKey,
                    status = status,
                )
                TtsVoiceOptionRow(
                    label = DEFAULT_VOICE_LABEL,
                    supporting = "按语言自动选择音色",
                    selected = defaultState.selected,
                    note = defaultState.note,
                    onClick = { onSelect(null) },
                )
                if (options.isNotEmpty()) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = Spacing.md),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                }
                options.forEach { option ->
                    val rowState = voiceOptionState(
                        optionKey = option.key,
                        currentKey = currentKey,
                        status = status,
                    )
                    TtsVoiceOptionRow(
                        label = option.displayName,
                        supporting = option.detail,
                        selected = rowState.selected,
                        note = rowState.note,
                        onClick = { onSelect(option) },
                    )
                }
            }
            if (options.isEmpty()) {
                Text(
                    text = "系统没有返回可用的朗读音色，可以先在系统设置的「文字转语音」里安装语音数据再回来选择；在此之前使用系统默认音色。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(
                        start = Spacing.md,
                        end = Spacing.md,
                        top = Spacing.sm,
                    ),
                )
            }
        }
    }
}

/** 弹层标题行：左边标题，右边关闭；行高下限与图标按钮一致，命中区不缩。 */
@Composable
private fun TtsVoiceSheetHeader(onDismiss: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Spacing.minTouchTarget)
            .padding(start = Spacing.md, end = Spacing.xxs, top = Spacing.xxs, bottom = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "朗读音色",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onDismiss) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "关闭朗读音色",
            )
        }
    }
}

/**
 * 一条音色选项：整行可选，单选点放行尾（与定时弹层、设置页的单选行同一形状）。
 *
 * 两行文本：主标题是本地化全名，副标题是音质 + 是否联网——去重后同语言只剩一行，
 * 用户仍需要知道"这个要不要下载/联网"。标题不设 maxLines：200% 字号下宁可折行也不截断。
 *
 * [note] 是第三行（error 色）：引擎刚拒绝过这一项时由 [voiceOptionState] 给文案。放在行内而不是
 * 弹层顶部，是因为提示必须贴着"哪一项不行"；行本身 [Modifier.selectable] 合并子节点，
 * 读屏会把这条一起念出来，不用额外的 contentDescription。
 */
@Composable
private fun TtsVoiceOptionRow(
    label: String,
    supporting: String,
    selected: Boolean,
    onClick: () -> Unit,
    note: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Spacing.minTouchTarget)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = Spacing.md, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (note != null) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        RadioButton(selected = selected, onClick = null)
    }
}

/**
 * 原样的播放控制行：上一句 / 播放暂停 / 下一句 /（进度）/ 语速 / 停止。
 *
 * [progressLabel] 为 null 时不渲染进度文本、改用一个 weight(1f) 占位——
 * 双行形态里进度在顶行，但语速与停止必须仍贴右缘，两行右侧控件才成一列。
 */
@Composable
private fun TtsPlaybackRow(
    playing: Boolean,
    rateLabel: String,
    progressLabel: String?,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onCycleRate: () -> Unit,
    onStop: () -> Unit,
) {
    val iconButtonColors = ttsIconButtonColors()
    val textButtonColors = ttsTextButtonColors()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.xs, vertical = Spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xxs),
    ) {
        IconButton(
            onClick = onPrevious,
            modifier = Modifier.size(Spacing.minTouchTarget),
            colors = iconButtonColors,
        ) {
            Icon(Icons.Filled.SkipPrevious, contentDescription = "上一句")
        }
        IconButton(
            onClick = onPlayPause,
            modifier = Modifier.size(Spacing.minTouchTarget),
            colors = iconButtonColors,
        ) {
            Icon(
                imageVector = if (playing) Icons.Outlined.Pause else Icons.Filled.PlayArrow,
                contentDescription = if (playing) "暂停朗读" else "继续朗读",
            )
        }
        IconButton(
            onClick = onNext,
            modifier = Modifier.size(Spacing.minTouchTarget),
            colors = iconButtonColors,
        ) {
            Icon(Icons.Filled.SkipNext, contentDescription = "下一句")
        }
        if (progressLabel == null) {
            Spacer(Modifier.weight(1f))
        } else {
            Text(
                text = progressLabel,
                style = AppType.compactNumber,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        // 语速按钮的留白必须收到 8dp：M3 TextButton 内部还套着一层 ButtonDefaults.MinWidth
        // （58dp）的最小宽度约束，外面再写 defaultMinSize(minWidth = 0.dp) 也压不到它下面，
        // 真正决定宽度的是内容 + contentPadding。不收的话这行的固定部件会把「本页 n / m」
        // 挤成省略号，真正要看的进度反而看不见。高度仍按 48dp 准入，不牺牲命中区。
        TextButton(
            onClick = onCycleRate,
            modifier = Modifier
                .defaultMinSize(minWidth = 0.dp, minHeight = Spacing.minTouchTarget)
                .semantics { contentDescription = "语速 " + rateLabel + "，点按切换" },
            contentPadding = PaddingValues(horizontal = Spacing.xs, vertical = Spacing.xxs),
            colors = textButtonColors,
        ) {
            // 语速是循环切换的会变数字，必须等宽：1x → 1.2x → 1.5x 时按钮宽度不能跟着跳。
            Text(rateLabel, style = AppType.inlineNumber)
        }
        IconButton(
            onClick = onStop,
            modifier = Modifier.size(Spacing.minTouchTarget),
            colors = iconButtonColors,
        ) {
            Icon(Icons.Filled.Close, contentDescription = "停止朗读")
        }
    }
}

/** 图标按钮着色：启用用 onSurface、禁用按规范 38% 透明（颜色只从语义角色来）。 */
@Composable
private fun ttsIconButtonColors(): IconButtonColors {
    val scheme = MaterialTheme.colorScheme
    return IconButtonDefaults.iconButtonColors(
        contentColor = scheme.onSurface,
        disabledContentColor = scheme.onSurface.copy(alpha = 0.38f),
    )
}

/** 文字按钮着色：动作色 primary、禁用同样 38% 透明；语速/定时/音色共用一套，避免三处各写一份。 */
@Composable
private fun ttsTextButtonColors(): ButtonColors {
    val scheme = MaterialTheme.colorScheme
    return ButtonDefaults.textButtonColors(
        contentColor = scheme.primary,
        disabledContentColor = scheme.onSurface.copy(alpha = 0.38f),
    )
}

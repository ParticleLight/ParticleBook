package app.particlebook.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.particlebook.android.data.ReadingGoals
import app.particlebook.android.platform.AndroidSecretStore
import app.particlebook.android.settings.SettingsExportFile
import app.particlebook.android.settings.SettingsSecretBridge
import app.particlebook.android.settings.SettingsSchema
import app.particlebook.android.settings.SettingsStore
import app.particlebook.android.settings.SharedPreferencesSettingsStorage
import app.particlebook.android.settings.TranslationKeyController
import app.particlebook.android.ui.backup.LibraryBackupSection
import app.particlebook.android.ui.data.DownloadLocation
import app.particlebook.android.zlib.ZAccount
import app.particlebook.android.zlib.ZMirrorInfo
import app.particlebook.android.zlib.ZlibClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 设置（§17.4）：34sp Serif 大标题 + 分组容器（28dp 圆角 / 1dp outlineVariant 边框 / 行高 ≥64dp），
 * 行内不用 Card、不用 leading 图标，跳转行右侧是「当前值 + chevron」。修改即时生效，没有保存按钮。
 *
 * 2026-11 组件基线：Segmented button 已废弃（component-selection.md「Deprecated map」、
 * m3-expressive.md「Deprecated baselines」），替代品 connected button group 在 material3 1.4.0
 * 没有公开组件；「互斥且全部可见」的选择按同一份 reference 的「Selection and toggles」首选
 * RadioButton。主题选择因此是单选列表，不再有分段按钮分支。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    themeMode: AppThemeMode,
    onThemeModeChange: (AppThemeMode) -> Unit,
    fontSize: Int,
    onFontSizeChange: (Int) -> Unit,
    lineHeight: Float,
    onLineHeightChange: (Float) -> Unit,
    defaultSort: LibrarySort,
    onDefaultSortChange: (LibrarySort) -> Unit,
    onImportClick: () -> Unit,
    onClearReadingRecords: () -> Unit,
    account: ZAccount?,
    onLoginClick: () -> Unit,
    onLogout: () -> Unit,
    onDownloadsClick: () -> Unit,
    // 统计 / 更新日志 / 开源许可：三个页面各自是全屏覆盖层，由 AppRoot 承载，
    // 设置页只负责入口，回调默认空实现以便既有无参数调用点（预览/测试）继续编译。
    onReadingStatsClick: () -> Unit = {},
    onChangelogClick: () -> Unit = {},
    onLicensesClick: () -> Unit = {},
    // 书源管理：线路从「线路」行的弹层升级为分层管理页，由 AppRoot 承载全屏覆盖层。
    onZlibSourcesClick: () -> Unit = {},
    // A023-5：恢复设置后把 AppRoot 的 rememberSaveable 状态重新读一遍，
    // 否则当前页仍显示恢复前的字号/行高（prefs 已更新，但 Compose 状态没变）。
    onSettingsRestored: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    // A023-3/4：翻译 Key 只走 Android Keystore；SettingsSecretBridge 固定 translation.apiKey 槽位。
    val translationKeyController = remember {
        TranslationKeyController(
            SettingsSecretBridge(AndroidSecretStore(context.applicationContext)),
        )
    }
    // A023-5：设置导出/恢复入口。只写 filesDir/settings-export.json，不含翻译 Key；
    // 完整备份/恢复 UI 仍属 P3，这里只覆盖设置 JSON 的往返。
    val settingsStore = remember {
        SettingsStore(SharedPreferencesSettingsStorage.from(context.applicationContext))
    }
    // 翻译服务与选区面板走同一份装配（rememberTranslationService）：设置页的「测试连接」
    // 与阅读器里的翻译必须是同一条链路，否则会出现"测试通过、选区失败"的不一致。
    val translationService = rememberTranslationService()
    val settingsExportFile = remember { SettingsExportFile(context.filesDir) }
    val client = remember { ZlibClient.get(context.applicationContext) }
    var mirrorInfo by remember { mutableStateOf<ZMirrorInfo?>(null) }
    // 线路信息是网络请求：null 既可能是"没查到"也可能是"还没查完"，界面上必须分开表达，
    // 否则用户看到的是永久「—」，分不清是空还是失败。
    var mirrorReady by remember { mutableStateOf(false) }
    var mirrorSheetOpen by rememberSaveable { mutableStateOf(false) }
    var logoutDialogOpen by rememberSaveable { mutableStateOf(false) }
    // P1c：下载目录可在默认目录与用户选择的 SAF 文件夹之间切换（选择结果持久化在 DownloadLocation）。
    var downloadLabel by remember {
        mutableStateOf(DownloadLocation.summary(context.applicationContext))
    }
    // 自定义下载目录是二态设置：关 = 默认目录，开 = 用户选的 SAF 文件夹。
    // 开关只是 DownloadLocation 既有状态的镜像，写入仍走 setTree / reset 两条原路径。
    var customDownloadDir by remember {
        mutableStateOf(DownloadLocation.isCustom(context.applicationContext))
    }
    val treeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        // P2-2：只有授权 + 可写校验都通过才保存；失败时目录不变，提示也必须说清「未更改」。
        val accepted = DownloadLocation.setTree(context.applicationContext, uri)
        downloadLabel = DownloadLocation.summary(context.applicationContext)
        customDownloadDir = DownloadLocation.isCustom(context.applicationContext)
        scope.launch {
            snackbarHostState.showSnackbar(
                if (accepted) {
                    "已切换下载目录"
                } else {
                    "无法使用该文件夹（需要可写权限），下载目录未更改"
                },
            )
        }
    }
    LaunchedEffect(Unit) {
        // P2-2：启动校验持久授权；失效时回默认目录并提示重选，避免下载一直写只读目录。
        if (DownloadLocation.validateStoredTree(context.applicationContext)) {
            downloadLabel = DownloadLocation.summary(context.applicationContext)
            snackbarHostState.showSnackbar("下载目录授权已失效，已恢复默认目录，请重新选择")
        }
        mirrorInfo = withContext(Dispatchers.IO) {
            runCatching { client.mirrorInfo() }.getOrNull()
        }
        mirrorReady = true
    }
    val versionName = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "—"
    }
    var storageBytes by remember { mutableLongStateOf(0L) }
    // 目录遍历是 IO：读完才敢说"0 MB"，否则「0.0 MB」会被当成"没占用"。
    var storageReady by remember { mutableStateOf(false) }
    var fontSheetOpen by rememberSaveable { mutableStateOf(false) }
    var lineHeightSheetOpen by rememberSaveable { mutableStateOf(false) }
    var sortSheetOpen by rememberSaveable { mutableStateOf(false) }
    // 阅读目标与字号/行距不同：它们不在 AppRoot 的 rememberSaveable 里，而是直接落 SettingsStore。
    // 页面重组时从 store 读一次，改完立即写回；恢复设置后由 onSettingsRestored 分支重新同步。
    var dailyGoalMinutes by remember {
        mutableIntStateOf(settingsStore.getInt(SettingsSchema.READING_DAILY_GOAL_KEY))
    }
    var weeklyGoalMinutes by remember {
        mutableIntStateOf(settingsStore.getInt(SettingsSchema.READING_WEEKLY_GOAL_KEY))
    }
    var goalSheetTarget by remember { mutableStateOf<GoalTarget?>(null) }
    // 这些弹层都要 skipPartiallyExpanded：默认的半展开高度装不下「标题 + 预览 + 滑杆」，
    // 滑杆会被压到最后一行，实测只剩 32px 高，手指没法拖。导航条也要自己避让，否则「完成」被胶囊盖住。
    val fontSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val lineHeightSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val sortSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val goalSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var clearDialogOpen by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        storageBytes = withContext(Dispatchers.IO) {
            File(context.filesDir, "_pb_files")
                .walkTopDown()
                .filter { it.isFile }
                .sumOf { it.length() }
        }
        storageReady = true
    }
    val storageLabel = if (storageBytes <= 0L) {
        "—"
    } else {
        String.format(Locale.US, "%.1f MB", storageBytes / 1024.0 / 1024.0)
    }
    // 字体放大到 1.4 倍以上时底部胶囊变高（72dp），列表留白按 large 档取。
    // 注意：这与主题选择控件无关——主题始终是单选列表，不再有「大字号才降级」的分支。
    val largeFontScale = LocalDensity.current.fontScale >= 1.4f
    // P0-1 / P2-8：设置页没有 bottomBar：内容直接到屏底，底留白须自己盖过胶囊上沿（124dp；200% 132dp）。
    val bottomInset = if (largeFontScale) 140.dp else Spacing.listBottomInset + Spacing.xs

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        // P1c：设置页有悬浮胶囊，Snackbar 底边落在胶囊上沿 + 8dp（已含导航条）。
        snackbarHost = { AppSnackbarHost(snackbarHostState, aboveCapsule = true) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top)),
            contentPadding = PaddingValues(bottom = bottomInset),
        ) {
            item {
                Text(
                    text = "设置",
                    style = AppType.pageTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(
                        start = Spacing.screen + 4.dp,
                        top = Spacing.md,
                        bottom = Spacing.xs,
                    ),
                )
            }

            item {
                SettingsGroup(title = "阅读") {
                    SettingsRow(
                        title = "字号",
                        support = "EPUB 正文字号（PDF 保持原版式）",
                        value = fontSize.toString() + " sp",
                        showChevron = true,
                        onClick = { fontSheetOpen = true },
                    )
                    SettingsRow(
                        title = "行距",
                        support = "EPUB 正文行距（PDF 保持原版式）",
                        value = lineHeightLabel(lineHeight),
                        showChevron = true,
                        onClick = { lineHeightSheetOpen = true },
                    )
                    SettingsRow(
                        title = "默认排序",
                        support = "打开书架时的排序方式",
                        value = defaultSort.label,
                        showChevron = true,
                        onClick = { sortSheetOpen = true },
                    )
                    // 目标值只影响统计页的进度卡，不改变书架/阅读器行为；因此放在「阅读」组末尾，
                    // 与字号/行距/排序这些「阅读偏好」同组，但不混进「数据」组。
                    SettingsRow(
                        title = "每日目标",
                        support = "统计页今日进度；0 关闭",
                        value = goalMinutesLabel(dailyGoalMinutes),
                        showChevron = true,
                        onClick = { goalSheetTarget = GoalTarget.Daily },
                    )
                    SettingsRow(
                        title = "每周目标",
                        support = "统计页最近 7 天；0 关闭",
                        value = goalMinutesLabel(weeklyGoalMinutes),
                        showChevron = true,
                        onClick = { goalSheetTarget = GoalTarget.Weekly },
                    )
                }
            }

            item {
                SettingsGroup(title = "外观") {
                    SettingsRow(
                        title = "主题",
                        support = "深色模式跟随系统，或手动指定",
                    )
                    // 2026-11 组件基线：Segmented button 已废弃，替代品 connected button group 在
                    // material3 1.4.0 没有公开组件；「互斥且全部可见」的选择按 component-selection.md
                    // 的「Selection and toggles」首选 RadioButton。因此这里不再按字号分叉——
                    // 任何字号（含 200%）都用同一份单选列表，标题与说明都允许换行，不做截断。
                    AppThemeMode.entries.forEach { mode ->
                        ThemeModeRow(
                            mode = mode,
                            selected = themeMode == mode,
                            onSelect = { onThemeModeChange(mode) },
                        )
                    }
                }
            }

            item {
                SettingsGroup(title = "书库") {
                    SettingsRow(
                        title = "导入本地文件",
                        support = "EPUB / PDF，从系统文件选择器添加",
                        showChevron = true,
                        onClick = onImportClick,
                    )
                    SettingsRow(
                        title = "存储占用",
                        value = if (storageReady) storageLabel else null,
                        loading = !storageReady,
                    )
                }
            }

            item {
                TranslationSettingsSection(
                    store = settingsStore,
                    keyController = translationKeyController,
                    service = translationService,
                )
            }

            item {
                SettingsGroup(title = "Z-Library") {
                    SettingsRow(
                        title = "账号",
                        support = if (account == null) {
                            "登录后可下载更多书籍"
                        } else {
                            "已登录"
                        },
                        value = account?.email?.take(24) ?: "登录",
                        showChevron = true,
                        onClick = {
                            if (account == null) {
                                onLoginClick()
                            } else {
                                logoutDialogOpen = true
                            }
                        },
                    )
                    // 二态设置用 Switch 表达：开 = 自己选目录，关 = 默认目录。
                    // 关掉时不弹确认框——目录只是回到默认位置，已下载的书不受影响。
                    SettingsSwitchRow(
                        title = "使用自定义下载目录",
                        support = if (customDownloadDir) {
                            "当前：" + downloadLabel
                        } else {
                            "默认目录：" + DownloadLocation.defaultDir(context.applicationContext)
                                .absolutePath
                        },
                        checked = customDownloadDir,
                        onCheckedChange = { useCustom ->
                            if (useCustom) {
                                treeLauncher.launch(null)
                            } else {
                                DownloadLocation.reset(context.applicationContext)
                                downloadLabel =
                                    DownloadLocation.summary(context.applicationContext)
                                customDownloadDir = false
                                scope.launch {
                                    snackbarHostState.showSnackbar("已恢复默认下载目录")
                                }
                            }
                        },
                    )
                    SettingsRow(
                        title = "选择文件夹",
                        support = downloadLabel,
                        showChevron = true,
                        onClick = { treeLauncher.launch(null) },
                    )
                    SettingsRow(
                        title = "下载记录",
                        showChevron = true,
                        onClick = onDownloadsClick,
                    )
                    SettingsRow(
                        title = "线路",
                        value = mirrorInfo?.let { "线路 " + it.index + " / " + it.total }
                            ?: if (mirrorReady) "未检测到" else null,
                        loading = !mirrorReady,
                        showChevron = true,
                        onClick = { mirrorSheetOpen = true },
                    )
                    SettingsRow(
                        title = "书源管理",
                        support = "查看全部线路、探测可用性与手动切换",
                        showChevron = true,
                        onClick = onZlibSourcesClick,
                    )
                    SettingsRow(
                        title = "说明",
                        support = "下载的书籍会自动导入书架；线路不通时可手动切换。",
                    )
                }
            }

            item {
                SettingsGroup(title = "数据") {
                    SettingsRow(
                        title = "导出设置",
                        support = "写入 settings-export.json；不含翻译 Key",
                        showChevron = true,
                        onClick = {
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { settingsExportFile.write(settingsStore) }
                                }
                                result.onSuccess { file ->
                                    snackbarHostState.showSnackbar("已导出到 " + file.absolutePath)
                                }.onFailure { error ->
                                    snackbarHostState.showSnackbar(
                                        "导出失败：" + (error.message ?: "未知错误"),
                                    )
                                }
                            }
                        },
                    )
                    SettingsRow(
                        title = "恢复设置",
                        support = "从 settings-export.json 恢复；翻译 Key 需重新输入",
                        showChevron = true,
                        onClick = {
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { settingsExportFile.restore(settingsStore) }
                                }
                                result.onSuccess { imported ->
                                    // 恢复设置会整份改写 prefs；本页的字号/行距由 AppRoot 回调重读，
                                    // 两个目标值只存在本页，必须自己再读一次，否则行尾仍显示旧值。
                                    dailyGoalMinutes =
                                        settingsStore.getInt(SettingsSchema.READING_DAILY_GOAL_KEY)
                                    weeklyGoalMinutes =
                                        settingsStore.getInt(SettingsSchema.READING_WEEKLY_GOAL_KEY)
                                    onSettingsRestored()
                                    snackbarHostState.showSnackbar(
                                        "已恢复 " + imported.importedKeyCount + " 个全局键、" +
                                            imported.bookValues.size + " 本书的覆盖值",
                                    )
                                }.onFailure { error ->
                                    snackbarHostState.showSnackbar(
                                        "恢复失败：" + (error.message ?: "未知错误"),
                                    )
                                }
                            }
                        },
                    )
                    LibraryBackupSection(
                        onMessage = { message ->
                            scope.launch { snackbarHostState.showSnackbar(message) }
                        },
                    )
                    SettingsRow(
                        title = "阅读统计",
                        support = "阅读时长、连续天数与最近 7 天分布",
                        showChevron = true,
                        onClick = onReadingStatsClick,
                    )
                    SettingsRow(
                        title = "清除阅读记录",
                        support = "移除所有书籍的阅读进度与阅读统计",
                        destructive = true,
                        onClick = { clearDialogOpen = true },
                    )
                }
            }

            item {
                SettingsGroup(title = "关于") {
                    SettingsRow(title = "版本", value = versionName)
                    SettingsRow(
                        title = "更新日志",
                        support = "安卓版每个版本的改动",
                        showChevron = true,
                        onClick = onChangelogClick,
                    )
                    SettingsRow(
                        title = "开源许可",
                        support = "使用的第三方库与许可",
                        showChevron = true,
                        onClick = onLicensesClick,
                    )
                }
            }
        }
    }

    if (fontSheetOpen) {
        ModalBottomSheet(
            onDismissRequest = { fontSheetOpen = false },
            sheetState = fontSheetState,
            contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = Spacing.screen),
            ) {
                // 标题行同时给出当前值：滑块本身不标刻度，不给数字用户就不知道停在几 sp。
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = Spacing.minTouchTarget),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "字号",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = fontSize.toString() + " sp",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "故乡的河里，有一条小小的船……",
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = fontSize.sp,
                        // D6：预览行距跟随当前「行距」设置，并且与正文用同一条换算
                        // （字号 × 倍率 × 字体固有行高），否则两个 sheet 的预览会互相打架。
                        lineHeight = previewLineHeightSp(fontSize.toFloat(), lineHeight).sp,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.size(Spacing.xs))
                Slider(
                    value = fontSize.toFloat(),
                    onValueChange = { onFontSizeChange(it.roundToInt()) },
                    valueRange = FontSizeRange,
                    steps = FontSizeSteps,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = Spacing.minTouchTarget)
                        // 滑块无刻度文案，读屏必须能读到范围与当前值。
                        .semantics {
                            contentDescription = "字号"
                            stateDescription = fontSize.toString() + " sp，范围 " +
                                FontSizeRange.start.roundToInt() + " 到 " +
                                FontSizeRange.endInclusive.roundToInt() + " sp"
                        },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    FilledTonalButton(onClick = { fontSheetOpen = false }) { Text("完成") }
                }
                Spacer(Modifier.size(Spacing.sm))
            }
        }
    }

    if (lineHeightSheetOpen) {
        ModalBottomSheet(
            onDismissRequest = { lineHeightSheetOpen = false },
            sheetState = lineHeightSheetState,
            contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = Spacing.screen),
            ) {
                Text("行距", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.size(Spacing.xs))
                Text(
                    text = "故乡的河里，有一条小小的船……",
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = fontSize.sp,
                        lineHeight = previewLineHeightSp(fontSize.toFloat(), lineHeight).sp,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.size(Spacing.xs))
                // 行距从「4 档单选」改成与阅读器弹层同一条滑杆：schema 允许 1.2..3.0，
                // 原来的 1.3/1.5/1.7/2.0 四档连默认值 1.8 都选不到。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = lineHeightLabel(lineHeight),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Slider(
                    value = normalizeLineHeight(lineHeight),
                    onValueChange = { raw -> onLineHeightChange(normalizeLineHeight(raw)) },
                    valueRange = ReaderTypographySpec.MIN_LINE_HEIGHT..ReaderTypographySpec.MAX_LINE_HEIGHT,
                    steps = ReaderTypographySpec.LINE_HEIGHT_STEPS,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = Spacing.minTouchTarget)
                        .semantics {
                            contentDescription = "行距"
                            stateDescription = lineHeightLabel(lineHeight)
                        },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    FilledTonalButton(onClick = { lineHeightSheetOpen = false }) { Text("完成") }
                }
                Spacer(Modifier.size(Spacing.sm))
            }
        }
    }

    if (sortSheetOpen) {
        ModalBottomSheet(
            onDismissRequest = { sortSheetOpen = false },
            sheetState = sortSheetState,
            contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = Spacing.screen),
            ) {
                Text("默认排序", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.size(Spacing.xs))
                LibrarySort.entries.forEach { option ->
                    ListItem(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = Spacing.minTouchTarget)
                            .selectable(
                                selected = defaultSort == option,
                                role = Role.RadioButton,
                                onClick = { onDefaultSortChange(option) },
                            )
                            .padding(horizontal = RowExtraHorizontalPadding),
                        colors = settingsRowColors(),
                        headlineContent = {
                            Text(
                                text = option.label,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        },
                        trailingContent = {
                            RadioButton(
                                selected = defaultSort == option,
                                onClick = null,
                            )
                        },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    FilledTonalButton(onClick = { sortSheetOpen = false }) { Text("完成") }
                }
                Spacer(Modifier.size(Spacing.sm))
            }
        }
    }

    val goalTarget = goalSheetTarget
    if (goalTarget != null) {
        val currentMinutes = when (goalTarget) {
            GoalTarget.Daily -> dailyGoalMinutes
            GoalTarget.Weekly -> weeklyGoalMinutes
        }
        val sheetTitle = when (goalTarget) {
            GoalTarget.Daily -> "每日目标"
            GoalTarget.Weekly -> "每周目标"
        }
        ModalBottomSheet(
            onDismissRequest = { goalSheetTarget = null },
            sheetState = goalSheetState,
            contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    // 200% 字号下 5~6 个选项加标题会超过半屏；整列可滚，避免「完成」被挤出屏幕。
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.screen),
            ) {
                Text(sheetTitle, style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.size(Spacing.xxs))
                Text(
                    text = "按分钟计；0 表示关闭，不显示对应进度。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.size(Spacing.xs))
                val options = when (goalTarget) {
                    GoalTarget.Daily -> dailyGoalOptions(currentMinutes)
                    GoalTarget.Weekly -> weeklyGoalOptions(currentMinutes)
                }
                options.forEach { minutes ->
                    GoalOptionRow(
                        minutes = minutes,
                        selected = currentMinutes == minutes,
                        onSelect = {
                            val key = when (goalTarget) {
                                GoalTarget.Daily -> SettingsSchema.READING_DAILY_GOAL_KEY
                                GoalTarget.Weekly -> SettingsSchema.READING_WEEKLY_GOAL_KEY
                            }
                            runCatching { settingsStore.set(key, minutes) }
                                .onSuccess {
                                    when (goalTarget) {
                                        GoalTarget.Daily -> dailyGoalMinutes = minutes
                                        GoalTarget.Weekly -> weeklyGoalMinutes = minutes
                                    }
                                }
                                .onFailure { error ->
                                    scope.launch {
                                        snackbarHostState.showSnackbar(
                                            "保存目标失败：" + (error.message ?: "未知错误"),
                                        )
                                    }
                                }
                        },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    FilledTonalButton(onClick = { goalSheetTarget = null }) { Text("完成") }
                }
                Spacer(Modifier.size(Spacing.sm))
            }
        }
    }

    if (clearDialogOpen) {
        AlertDialog(
            onDismissRequest = { clearDialogOpen = false },
            title = { Text("清除阅读记录？") },
            text = { Text("会移除所有书籍的阅读进度、阅读时长与翻页记录，此操作不可撤销。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        clearDialogOpen = false
                        onClearReadingRecords()
                    },
                ) {
                    Text("清除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { clearDialogOpen = false }) { Text("取消") }
            },
        )
    }

    if (logoutDialogOpen) {
        AlertDialog(
            onDismissRequest = { logoutDialogOpen = false },
            title = { Text("退出登录？") },
            text = { Text("退出后可以随时重新登录；已下载的书仍保留在书架。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        logoutDialogOpen = false
                        onLogout()
                        scope.launch { snackbarHostState.showSnackbar("已退出登录") }
                    },
                ) {
                    Text("退出登录", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { logoutDialogOpen = false }) { Text("取消") }
            },
        )
    }

    if (mirrorSheetOpen) {
        ZlibMirrorSheet(
            client = client,
            onDismiss = { mirrorSheetOpen = false },
            onSwitched = { host ->
                mirrorSheetOpen = false
                scope.launch {
                    snackbarHostState.showSnackbar("已切换到 " + host)
                    mirrorInfo = withContext(Dispatchers.IO) {
                        runCatching { client.mirrorInfo() }.getOrNull()
                    }
                    mirrorReady = true
                }
            },
        )
    }
}

/** M3 禁用态内容透明度（规范：on* 角色 38%）。 */
private const val DisabledContentAlpha = 0.38f

/** 行左右内边距：与分组容器 20dp 对齐（列表行不贴边框）。 */
private val RowHorizontalPadding = 20.dp

/** M3 ListItem 自带的左右内边距（1.4.0 内部常量，非构造参数）。 */
private val ListItemInnerPadding = 16.dp

/**
 * ListItem 的左右内边距是私有常量（javap 1.4.0 aar：ListItemStartPadding/EndPadding = 16dp），
 * 构造参数里没有 contentPadding，外面补 4dp 正好到 20dp，和分组容器对齐。
 */
private val RowExtraHorizontalPadding = RowHorizontalPadding - ListItemInnerPadding

/**
 * 分组容器（§17.4）：M3 extraLarge 圆角（28dp）+ 1dp outlineVariant 边框，行之间不用分割线。
 * 段标题用 titleSmall + primary：M3 里"章节名"落在 title 档，比 labelLarge 更有层级感。
 */
@Composable
internal fun SettingsGroup(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth().padding(horizontal = Spacing.screen)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(
                start = Spacing.xxs,
                top = Spacing.lg,
                bottom = Spacing.xs,
            ),
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(Modifier.padding(vertical = Spacing.xxs), content = content)
        }
    }
}

/**
 * 行容器色：分组容器已经铺了 surfaceContainerLow，行再刷一层同色即可，
 * 不用裸 transparent——保持"颜色只从语义角色来"这条规则。
 */
@Composable
private fun settingsRowColors() = ListItemDefaults.colors(
    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
)

/**
 * 主题单选行（2026-11 基线）：整行 [selectable] + [Role.RadioButton]，行尾 [RadioButton] 只做视觉，
 * onSelect 由整行触发——命中区是整行（≥ [Spacing.minTouchTarget]），不依赖 20dp 的小圆点。
 *
 * - 标题 + 说明都不设 maxLines：200% 字号时宁可换行长高，也不 ellipsis 截断（§14.5）。
 * - 单选点放行尾，与同组 Switch / chevron 共用一条右侧控制列，扫描时是一列控件而不是一列圆点。
 */
@Composable
private fun ThemeModeRow(
    mode: AppThemeMode,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Spacing.minTouchTarget)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(horizontal = RowExtraHorizontalPadding),
        colors = settingsRowColors(),
        headlineContent = {
            Text(
                text = mode.label,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        supportingContent = {
            Text(
                text = themeModeSupport(mode),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = {
            RadioButton(selected = selected, onClick = null)
        },
    )
}

/** 主题三档的说明：讲清「跟不跟随系统」，避免用户把「浅色」理解成「跟随系统但当前是浅色」。 */
private fun themeModeSupport(mode: AppThemeMode): String = when (mode) {
    AppThemeMode.System -> "跟随系统设置自动切换深浅色"
    AppThemeMode.Light -> "始终使用浅色，不随系统切换"
    AppThemeMode.Dark -> "始终使用深色，不随系统切换"
}

/** 目标值文案：0 不写成「0 分钟」，而是明确说「关闭」。 */
internal fun goalMinutesLabel(minutes: Int): String =
    if (minutes <= 0) "关闭" else minutes.toString() + " 分钟"

/** 每日目标档位；与每周档位分开，避免把 180 这类周档误塞进每日列表。 */
private val DAILY_GOAL_OPTIONS: List<Int> = ReadingGoals.PRESET_MINUTES

/**
 * 每周目标档位。
 *
 * 必须包含 schema 默认值 180，否则首次打开时没有任何单选项被选中；上限至少到 600，
 * 不能沿用每日档位把周目标卡在 120。
 */
private val WEEKLY_GOAL_OPTIONS: List<Int> = listOf(
    0,
    60,
    ReadingGoals.DEFAULT_WEEKLY_GOAL_MINUTES,
    300,
    600,
).distinct()

/**
 * 每日目标可选档位。
 *
 * 每日档位是固定集合，不把当前值补进列表：历史/导入值即使等于 180，也不能因此把
 * 每日目标误当成每周档位。非法或负数同样回退到固定档位。
 */
@Suppress("UNUSED_PARAMETER")
internal fun dailyGoalOptions(current: Int): List<Int> = DAILY_GOAL_OPTIONS

/**
 * 每周目标可选档位。
 *
 * 固定包含 0（关闭）、60、180（schema 默认）、300、600；当前值不参与扩列，
 * 因此选中 60 后 180 仍然存在，也不会再出现「默认值永远选不回」的问题。
 */
@Suppress("UNUSED_PARAMETER")
internal fun weeklyGoalOptions(current: Int): List<Int> = WEEKLY_GOAL_OPTIONS

/** 阅读目标单选行：整行 selectable + 行尾 RadioButton，命中区与其它设置行一致。 */
@Composable
private fun GoalOptionRow(
    minutes: Int,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Spacing.minTouchTarget)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(horizontal = RowExtraHorizontalPadding),
        colors = settingsRowColors(),
        headlineContent = {
            Text(
                text = goalMinutesLabel(minutes),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        trailingContent = {
            RadioButton(selected = selected, onClick = null)
        },
    )
}

/**
 * 设置行（§17.4）：M3 [ListItem] 承载信息层级——标题 bodyLarge、说明 bodySmall（onSurfaceVariant）、
 * 当前值 bodyMedium + chevron。命中区 ≥ [Spacing.minTouchTarget]（48dp），两行内容自然更高。
 *
 * 状态齐备：
 * - [enabled] = false：按 M3 禁用内容色渲染，且不挂 clickable（不做成"点了没反应"）；
 * - [loading] = true：行尾换成 16dp 进度指示，代替"没查完就先写 0"的假值。
 */
@Composable
internal fun SettingsRow(
    title: String,
    support: String? = null,
    value: String? = null,
    showChevron: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
    loading: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val titleColor = when {
        !enabled -> scheme.onSurface.copy(alpha = DisabledContentAlpha)
        destructive -> scheme.error
        else -> scheme.onSurface
    }
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Spacing.minTouchTarget)
            .then(
                if (onClick != null && enabled) Modifier.clickable(onClick = onClick) else Modifier,
            )
            .padding(horizontal = RowExtraHorizontalPadding),
        colors = settingsRowColors(),
        headlineContent = {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = if (support != null) {
            {
                Text(
                    text = support,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            null
        },
        trailingContent = if (loading) {
            { SettingsRowSpinner() }
        } else if (value != null || showChevron) {
            { SettingsRowValue(value = value, showChevron = showChevron, enabled = enabled) }
        } else {
            null
        },
    )
}

/**
 * 二态设置行：M3 [ListItem] + 行尾 [Switch]。
 *
 * 整行 [toggleable]：点标题与点开关是同一个动作（M3 的 switch-row 语义），
 * 命中区 = 整行（≥ [Spacing.minTouchTarget]），不依赖 Switch 本体那点拇指区域。
 * Switch 的 onCheckedChange 传 null，避免同一手势触发两次。
 */
@Composable
internal fun SettingsSwitchRow(
    title: String,
    support: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Spacing.minTouchTarget)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = RowExtraHorizontalPadding),
        colors = settingsRowColors(),
        headlineContent = {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) {
                    scheme.onSurface
                } else {
                    scheme.onSurface.copy(alpha = DisabledContentAlpha)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = if (support != null) {
            {
                Text(
                    text = support,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            null
        },
        trailingContent = {
            Switch(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
            )
        },
    )
}

/** 行尾加载态：16dp 进度指示，和 bodyMedium 的值同高，不改变行高。 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SettingsRowSpinner() {
    LoadingIndicator(modifier = Modifier.size(Spacing.md))
}

/** 行尾「当前值 + chevron」；值缺失时只留 chevron。 */
@Composable
private fun SettingsRowValue(value: String?, showChevron: Boolean, enabled: Boolean) {
    val tint = if (enabled) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DisabledContentAlpha)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (value != null) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = tint,
                maxLines = 1,
            )
        }
        if (showChevron) {
            Spacer(Modifier.size(Spacing.xxs))
            Icon(
                imageVector = Icons.Outlined.ChevronRight,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * 字号滑块范围：直接取 [ReaderTypographySpec]，与 schema（12..32）和阅读器弹层共用一份常量，
 * 免得「设置页能调到 14、阅读器里却能到 32」这种两套刻度。
 */
private val FontSizeRange = ReaderTypographySpec.MIN_FONT_SIZE_SP..ReaderTypographySpec.MAX_FONT_SIZE_SP
private const val FontSizeSteps = ReaderTypographySpec.FONT_SIZE_STEPS

/** 当前打开的是哪一个目标的单选弹层。 */
private enum class GoalTarget {
    Daily,
    Weekly,
}

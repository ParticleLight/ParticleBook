package app.particlebook.android.ui.backup

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.particlebook.android.data.backup.LibraryBackup
import app.particlebook.android.data.backup.LibraryBackupPreview
import app.particlebook.android.data.backup.LibraryBackupProgress
import app.particlebook.android.data.backup.LibraryBackupStatus
import app.particlebook.android.data.backup.LibraryPendingRestore
import app.particlebook.android.data.backup.LibraryRestoreOutcome
import app.particlebook.android.ui.SettingsRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置页「数据」组里的书库备份/恢复两行。
 *
 * 为什么单独一个文件而不是继续往 SettingsScreen.kt 里塞：这一块自带两个 SAF 启动器、
 * 两个确认对话框、三条异步流程（导出 / 校验+暂存 / 取消待应用），放进 1176 行的设置页
 * 会把它彻底搅浑。UI 只发两个 [SettingsRow]，文案与状态都留在这里。
 *
 * 两个安全点：
 * - 「恢复书库」先做全量校验，校验通过才弹确认；确认之后也只是 stage，真正的替换发生在
 *   下次启动、数据库打开之前（见 RestoreCoordinator），所以文案必须说"重启后生效"。
 * - 失败只变成一条中文 snackbar；启动期恢复失败另有一次完整说明对话框（两行说明会被截断）。
 */
@Composable
internal fun LibraryBackupSection(onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var exporting by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<LibraryBackupProgress?>(null) }
    var preview by remember { mutableStateOf<LibraryBackupPreview?>(null) }
    var pending by remember { mutableStateOf<LibraryPendingRestore?>(null) }
    var outcome by remember { mutableStateOf<LibraryRestoreOutcome?>(null) }
    var pendingDialogOpen by remember { mutableStateOf(false) }
    var failureNotice by remember { mutableStateOf<FailureNotice?>(null) }
    var dismissedNoticeAt by remember { mutableStateOf(0L) }
    var refreshToken by remember { mutableIntStateOf(0) }

    val busy = exporting || restoring

    LaunchedEffect(refreshToken) {
        val loaded = withContext(Dispatchers.IO) {
            val pendingValue = runCatching { LibraryBackup.pendingRestore(context) }.getOrNull()
            val outcomeValue = runCatching { LibraryBackup.lastOutcome(context) }.getOrNull()
            pendingValue to outcomeValue
        }
        pending = loaded.first
        outcome = loaded.second
        // 启动期失败时还没有界面，snackbar 来不及；这里把结果完整弹一次（同一结果不重复弹）。
        val failed = loaded.second?.takeIf { !it.applied }
        failureNotice = if (failed != null && failed.at != dismissedNoticeAt) {
            LibraryBackupStatus.failureNotice(failed)?.let { text -> FailureNotice(at = failed.at, text = text) }
        } else {
            null
        }
    }

    // 用户点掉失败提示：清掉 last-restore.json，设置页恢复默认说明。
    val acknowledgeNotice: () -> Unit = {
        val notice = failureNotice
        if (notice != null) {
            failureNotice = null
            dismissedNoticeAt = notice.at
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { LibraryBackup.acknowledgeOutcome(context) }
                }
                result.onFailure { error -> onMessage(error.message ?: "清除恢复结果提示失败") }
                refreshToken++
            }
        }
    }

    val createLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(MIME_TYPE),
        onResult = { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            exporting = true
            progress = null
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        LibraryBackup.exportTo(context, uri) { reporter -> progress = reporter }
                    }
                }
                exporting = false
                progress = null
                result.onSuccess { export ->
                    onMessage(LibraryBackupStatus.exportMessage(export))
                    refreshToken++
                }.onFailure { error -> onMessage(error.message ?: "导出失败") }
            }
        },
    )

    val openLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
        onResult = { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            restoring = true
            progress = null
            scope.launch {
                // 校验通过才弹确认框：预览会在确认/取消时释放。
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        LibraryBackup.prepareRestore(context, uri) { reporter -> progress = reporter }
                    }
                }
                restoring = false
                progress = null
                result.onSuccess { checked -> preview = checked }
                    .onFailure { error -> onMessage(error.message ?: "这个备份无法使用") }
            }
        },
    )

    SettingsRow(
        title = "书库备份",
        support = when {
            exporting -> LibraryBackupStatus.progressLabel("正在导出", progress)
            else -> "书架、书籍文件、阅读进度、标注、标签与阅读会话打包为 zip"
        },
        showChevron = true,
        enabled = !busy,
        loading = exporting,
        onClick = { createLauncher.launch(LibraryBackup.suggestedFileName()) },
    )
    SettingsRow(
        title = "恢复书库",
        support = LibraryBackupStatus.restoreSupport(
            pending = pending,
            outcome = outcome,
            restoring = restoring,
            progress = progress,
        ),
        // 失败结果用错误色标题持续提醒，直到用户看过并确认（acknowledgeOutcome 清掉结果文件）。
        destructive = outcome?.applied == false,
        showChevron = true,
        enabled = !busy,
        loading = restoring,
        onClick = {
            if (pending != null) {
                pendingDialogOpen = true
            } else {
                openLauncher.launch(arrayOf("*/*"))
            }
        },
    )

    val checkedPreview = preview
    if (checkedPreview != null) {
        AlertDialog(
            onDismissRequest = {
                checkedPreview.discard()
                preview = null
            },
            title = { Text("确认恢复这个书库？") },
            text = {
                Text(
                    buildString {
                        append("会替换当前书库：书架、书籍文件、阅读进度、标注、标签与阅读会话都将被这份备份覆盖。")
                        append("\n\n备份时间：")
                        append(LibraryBackupStatus.formatTime(checkedPreview.createdAt))
                        append("\n共 ")
                        append(checkedPreview.bookCount)
                        append(" 本书、")
                        append(checkedPreview.fileCount)
                        append(" 个文件（")
                        append(LibraryBackupStatus.formatBytes(checkedPreview.totalBytes))
                        append("）")
                        append("\n\n现在只会写入暂存区，重启应用后才真正替换；重启前的书库不受影响。")
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        preview = null
                        restoring = true
                        progress = null
                        scope.launch {
                            val staged = withContext(Dispatchers.IO) {
                                runCatching {
                                    LibraryBackup.stageRestore(context, checkedPreview) { reporter ->
                                        progress = reporter
                                    }
                                }
                            }
                            restoring = false
                            progress = null
                            staged.onSuccess {
                                onMessage("书库已就绪，重启应用后完成替换")
                                refreshToken++
                            }.onFailure { error ->
                                onMessage(error.message ?: "恢复准备失败")
                                refreshToken++
                            }
                        }
                    },
                ) {
                    // 这个动作会在重启后整库覆盖，按项目里 destructive 对话框的惯例用 error 色。
                    Text("替换并暂存", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        checkedPreview.discard()
                        preview = null
                    },
                ) { Text("取消") }
            },
        )
    }

    val notice = failureNotice
    if (notice != null) {
        AlertDialog(
            onDismissRequest = acknowledgeNotice,
            title = { Text("上次恢复未完成") },
            text = { Text(notice.text) },
            confirmButton = {
                TextButton(onClick = acknowledgeNotice) { Text("知道了") }
            },
        )
    }

    val currentPending = pending
    if (pendingDialogOpen && currentPending != null) {
        AlertDialog(
            onDismissRequest = { pendingDialogOpen = false },
            title = { Text("有待应用的恢复") },
            text = {
                Text(
                    "已校验 " + LibraryBackupStatus.formatTime(currentPending.stagedAt) +
                        " 准备的备份，重启应用后才会真正替换书库。" +
                        "\n取消会丢弃这次暂存，当前书库保持不变。",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDialogOpen = false
                        scope.launch {
                            val cancelled = withContext(Dispatchers.IO) {
                                runCatching { LibraryBackup.cancelPendingRestore(context) }
                            }
                            cancelled.onSuccess { done ->
                                onMessage(if (done) "已取消这次恢复，书库保持不变" else "这次恢复已经进入应用流程，无法取消")
                                refreshToken++
                            }.onFailure { error ->
                                onMessage(error.message ?: "取消失败")
                            }
                        }
                    },
                ) { Text("取消这次恢复") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDialogOpen = false }) { Text("稍后重启") }
            },
        )
    }
}

/** 启动期恢复失败的提示内容；[at] 用来避免同一次结果重复弹窗。 */
private data class FailureNotice(val at: Long, val text: String)

private const val MIME_TYPE = "application/zip"

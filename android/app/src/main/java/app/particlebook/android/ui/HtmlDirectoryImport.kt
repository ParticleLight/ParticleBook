package app.particlebook.android.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.particlebook.android.ui.data.HtmlTreeEntry
import app.particlebook.android.ui.data.ImportOutcome
import app.particlebook.android.ui.data.LibraryStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private data class PendingHtmlDirectory(
    val treeUri: Uri,
    val entries: List<HtmlTreeEntry>,
)

/**
 * 书架「导入 HTML 文件夹」的 M3 入口。
 *
 * 只负责本次 SAF tree grant 的选择、根目录 HTML 列表与显式单选；复制、预算、
 * 清单和落库都由 [LibraryStore.htmlDirectoryEntries] / [LibraryStore.importHtmlDirectory]
 * 承担。每次选择结束即丢弃 tree URI，不持久化目录权限。
 */
@Composable
internal fun rememberHtmlDirectoryImporter(
    store: LibraryStore,
    snackbarHostState: SnackbarHostState,
    onImported: (ImportOutcome) -> Unit,
): () -> Unit {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var busyLabel by remember { mutableStateOf("") }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var pending by remember { mutableStateOf<PendingHtmlDirectory?>(null) }
    var selectedId by remember { mutableStateOf<String?>(null) }

    fun fail(message: String) {
        busy = false
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    fun cancelActive() {
        activeJob?.cancel()
    }

    /**
     * 复制/查询都走这里：LAZY 先把 Job 记进状态再启动，避免极快完成时留下一个
     * 已结束但仍让 busy 对话框常驻的引用；finally 只在仍是当前 Job 时清空。
     */
    fun launchTracked(block: suspend () -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                if (activeJob === coroutineContext[Job]) activeJob = null
            }
        }
        activeJob = job
        job.start()
    }

    fun importDirectory(treeUri: Uri, entry: HtmlTreeEntry) {
        busyLabel = "正在导入 HTML…"
        launchTracked {
            try {
                store.importHtmlDirectory(treeUri, entry.documentId)
                    .onSuccess { outcome ->
                        busy = false
                        onImported(outcome)
                    }
                    .onFailure { throwable ->
                        if (throwable is CancellationException) throw throwable
                        fail("导入失败：" + (throwable.message ?: "未知错误"))
                    }
            } catch (cancelled: CancellationException) {
                busy = false
                throw cancelled
            } catch (throwable: Exception) {
                fail("导入失败：" + (throwable.message ?: "未知错误"))
            }
        }
    }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri == null) {
            // 用户取消系统选择器：不提示、不改变书架。
            busy = false
            return@rememberLauncherForActivityResult
        }
        busyLabel = "正在读取文件夹…"
        launchTracked {
            val entries = try {
                store.htmlDirectoryEntries(uri)
            } catch (cancelled: CancellationException) {
                busy = false
                throw cancelled
            } catch (throwable: Exception) {
                Result.failure(throwable)
            }
            entries.fold(
                onSuccess = { all ->
                    // 只认根目录直接 HTML；不递归、不按 MIME、不自行拼路径。
                    val html = all.filter { entry ->
                        !entry.isDirectory && entry.name.isHtmlEntryName()
                    }
                    when {
                        html.isEmpty() -> fail(
                            "这个文件夹没有可选的 HTML/HTM/XHTML，请选择直接包含 HTML 文件的文件夹。",
                        )
                        html.size == 1 -> {
                            // 单个根 HTML：系统选择器已是显式授权，直接导入，不再多弹确认。
                            importDirectory(uri, html.single())
                        }
                        else -> {
                            selectedId = null
                            pending = PendingHtmlDirectory(uri, html)
                        }
                    }
                },
                onFailure = { throwable ->
                    if (throwable is CancellationException) {
                        busy = false
                        throw throwable
                    }
                    fail("无法读取文件夹：" + (throwable.message ?: "未知错误"))
                },
            )
        }
    }

    BackHandler(enabled = activeJob != null) { cancelActive() }

    if (activeJob != null && pending == null) {
        AlertDialog(
            onDismissRequest = { cancelActive() },
            title = { Text(busyLabel.ifBlank { "正在处理 HTML 文件夹…" }) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LinearWavyProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = busyLabel },
                    )
                    Text(
                        "最多 1024 个文件和子文件夹、64 MiB、8 层目录。完成前可取消。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { cancelActive() }) { Text("取消") }
            },
        )
    }

    pending?.let { directory ->
        AlertDialog(
            onDismissRequest = {
                pending = null
                selectedId = null
                busy = false
            },
            title = { Text("选择入口 HTML") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("根目录有 " + directory.entries.size + " 个 HTML，请选择要导入的一个。")
                    Text(
                        "会保留图片、CSS、字体等文件；当前只渲染正文与本地插图，" +
                            "CSS/字体不参与排版，其他 HTML 不串联导航，脚本/网络不执行。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp),
                    ) {
                        items(directory.entries) { entry ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .selectable(
                                        selected = entry.documentId == selectedId,
                                        role = Role.RadioButton,
                                        onClick = { selectedId = entry.documentId },
                                    )
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = entry.documentId == selectedId,
                                    onClick = null,
                                )
                                Text(
                                    text = entry.name,
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(start = 12.dp),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = selectedId != null,
                    onClick = {
                        val chosen = selectedId
                            ?.let { id -> directory.entries.firstOrNull { it.documentId == id } }
                            ?: return@TextButton
                        pending = null
                        selectedId = null
                        importDirectory(directory.treeUri, chosen)
                    },
                ) { Text("导入") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pending = null
                        selectedId = null
                        busy = false
                    },
                ) { Text("取消") }
            },
        )
    }

    return {
        if (!busy) {
            busy = true
            try {
                launcher.launch(null)
            } catch (throwable: Exception) {
                fail("无法打开文件夹选择器：" + (throwable.message ?: "未知错误"))
            }
        }
    }
}

private fun String.isHtmlEntryName(): Boolean =
    substringAfterLast('.', "").lowercase() in HTML_ENTRY_EXTENSIONS

private val HTML_ENTRY_EXTENSIONS = setOf("html", "htm", "xhtml")

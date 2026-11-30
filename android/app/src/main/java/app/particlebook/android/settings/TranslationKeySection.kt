package app.particlebook.android.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.particlebook.android.ui.Spacing

/**
 * 设置页「翻译」分区里的 **API Key 行**（A023-3/4 的存储部分）。
 *
 * 职责边界：
 * - 这里只管 Key 的**存储**：状态展示、输入/更换、清除。Key 明文只在输入框里出现，
 *   不写进 rememberSaveable、不回显、不拼进任何文案。
 * - 「测试连接」**不是**这里的事：测试要真的发一次请求，而请求属于 ui 层的
 *   TranslationService 装配，所以由调用方传入 [onTestConnection]；本行只负责按钮的
 *   禁用态（[testing]）与把结果交给调用方渲染（[onMessage]）。
 *   旧实现在这里调 TranslationMock（不联网、永远返回成功），与真实链路口径不一致，
 *   已随本次改动移除。
 * - 视觉不再自带分组标题与容器：调用方把它放进 SettingsScreen 的 SettingsGroup 里，
 *   行高与左右内边距（64dp / 20dp）与同组其它行对齐。
 */
@Composable
fun TranslationKeyRow(
    controller: TranslationKeyController,
    testing: Boolean,
    onTestConnection: () -> Unit,
    onMessage: (text: String, ok: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var status by remember(controller) { mutableStateOf(controller.status()) }
    var dialogOpen by remember { mutableStateOf(false) }
    var clearDialogOpen by remember { mutableStateOf(false) }
    var keyInput by remember { mutableStateOf("") }

    fun refresh() {
        status = controller.status()
    }

    Column(modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .clickable {
                    keyInput = ""
                    dialogOpen = true
                }
                .padding(horizontal = 20.dp, vertical = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "翻译 API Key",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = status.message
                        ?: "Key 只保存在本机 Keystore，不写入设置导出或备份",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = status.shortLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = if (status.isCorrupted) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
            )
            Spacer(Modifier.size(Spacing.xxs))
            Icon(
                imageVector = Icons.Outlined.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 12.dp, bottom = Spacing.xxs),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 没有 Key 时同样可点：缺 Key 的结论要由真实请求给出来（面板文案会点名缺什么），
            // 一个灰着不动的按钮反而让用户不知道差在哪。
            TextButton(
                onClick = onTestConnection,
                enabled = !testing,
                modifier = Modifier.heightIn(min = Spacing.minTouchTarget),
            ) {
                Text(if (testing) "测试中…" else "测试连接")
            }
            if (status.state != TranslationKeyState.NOT_CONFIGURED) {
                TextButton(
                    onClick = { clearDialogOpen = true },
                    modifier = Modifier.heightIn(min = Spacing.minTouchTarget),
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text("清除")
                }
            }
        }
    }

    if (dialogOpen) {
        AlertDialog(
            onDismissRequest = {
                dialogOpen = false
                keyInput = ""
            },
            title = {
                Text(if (status.isConfigured) "更换 API Key" else "设置 API Key")
            },
            text = {
                Column {
                    OutlinedTextField(
                        value = keyInput,
                        onValueChange = { keyInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("API Key") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    Text(
                        text = "保存后点「测试连接」会真的发一次请求；Key 不会出现在设置导出、备份或日志中。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = Spacing.xs),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = keyInput.isNotBlank(),
                    onClick = {
                        val result = controller.save(keyInput)
                        refresh()
                        onMessage(result.message, result.ok)
                        dialogOpen = false
                        keyInput = ""
                    },
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        dialogOpen = false
                        keyInput = ""
                    },
                ) {
                    Text("取消")
                }
            },
        )
    }

    if (clearDialogOpen) {
        AlertDialog(
            onDismissRequest = { clearDialogOpen = false },
            title = { Text("清除 API Key") },
            text = { Text("清除后翻译入口会回到「未配置」，需要重新输入 Key。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        val result = controller.clear()
                        refresh()
                        onMessage(result.message, result.ok)
                        clearDialogOpen = false
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text("清除")
                }
            },
            dismissButton = {
                TextButton(onClick = { clearDialogOpen = false }) {
                    Text("取消")
                }
            },
        )
    }
}

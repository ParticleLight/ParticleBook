package app.particlebook.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.particlebook.android.settings.BASE_URL_QUERY_HINT
import app.particlebook.android.settings.SettingsStore
import app.particlebook.android.settings.SettingsValues
import app.particlebook.android.settings.TranslationApiFormat
import app.particlebook.android.settings.TranslationConfig
import app.particlebook.android.settings.TranslationKeyController
import app.particlebook.android.settings.TranslationKeyRow
import app.particlebook.android.settings.TranslationKeyState
import app.particlebook.android.settings.TranslationMessages
import app.particlebook.android.settings.TranslationResult
import app.particlebook.android.settings.TranslationService
import app.particlebook.android.settings.TranslationSettingsKeys
import app.particlebook.android.settings.chatCompletionsUrl
import app.particlebook.android.settings.translationTargetLabel
import app.particlebook.android.settings.translationUtf8Length
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 设置页「翻译」分区：把 SettingsSchema 里参与请求的 6 个 translation.* 键与 API Key 放到一处，
 * 让"配置 → 选区翻译"这条链路能自己闭环。translation.provider 只作供应商展示名、不参与请求，
 * 因此这里既不给它输入框，也不新增/迁移任何 schema 键。
 *
 * 分工：
 * - **纯函数**（本文件上半部分）负责所有判断：缺什么、草稿能不能存、测试结果怎么说。
 *   UI 只调用它们，不做字符串拼装，因此这些规则全部可以在 JVM 单测里覆盖。
 * - **[TranslationSettingsSection]** 只做布局与写设置；Key 的存储与输入框交给
 *   [app.particlebook.android.settings.TranslationKeyRow]。
 * - 「测试连接」走的是与选区翻译**同一条** [TranslationService]：固定样例文本，
 *   缺 Key/baseUrl/model 时显示的就是那条真实错误，不会再有"Mock 成功"。
 *
 * 写设置一律走 [SettingsStore.set]，schema 不新增键、不做迁移；下一次选区翻译在
 * [TranslationService.translate] 里现读 [SettingsStore]，因此保存后立刻生效，无需重启。
 */

// ---------------------------------------------------------------- 配置就绪度（纯函数）

/** 一枚「还差点什么」。顺序即展示顺序：开关 → 格式 → 地址 → 模型 → Key。 */
internal enum class TranslationGap(val label: String) {
    DISABLED("启用开关"),
    UNSUPPORTED_FORMAT("接口格式（本轮只支持 chat_completion）"),
    MISSING_BASE_URL("接口地址"),
    INVALID_BASE_URL("接口地址（需要 http(s) 完整地址）"),
    MISSING_MODEL("模型"),
    MISSING_KEY("API Key"),
    UNREADABLE_KEY("API Key（已保存但读不出来，请重设）"),
}

/**
 * 逐项检查「现在能不能真的翻一次」。
 *
 * 这里检查的条件与 [app.particlebook.android.settings.translationConfigProblem] 保持一致：
 * 设置页先说缺什么，用户就不必先点一次「翻译」再从错误文案里倒推。
 */
internal fun translationSetupGaps(
    config: TranslationConfig,
    keyState: TranslationKeyState,
): List<TranslationGap> = buildList {
    if (!config.enabled) add(TranslationGap.DISABLED)
    if (TranslationApiFormat.parse(config.apiFormat) != TranslationApiFormat.CHAT_COMPLETION) {
        add(TranslationGap.UNSUPPORTED_FORMAT)
    }
    when {
        config.baseUrl.isBlank() -> add(TranslationGap.MISSING_BASE_URL)
        chatCompletionsUrl(config.baseUrl) == null -> add(TranslationGap.INVALID_BASE_URL)
    }
    if (config.model.isBlank()) add(TranslationGap.MISSING_MODEL)
    when (keyState) {
        TranslationKeyState.NOT_CONFIGURED -> add(TranslationGap.MISSING_KEY)
        TranslationKeyState.CORRUPTED -> add(TranslationGap.UNREADABLE_KEY)
        TranslationKeyState.CONFIGURED -> Unit
    }
}

/** 明文 http 传输的提示：OpenAI 兼容接口用 Bearer 头发 Key，明文链路上等同于公开。 */
internal const val TRANSLATION_INSECURE_TRANSPORT_WARNING =
    "接口地址是 http://，API Key 会明文传输；请优先使用 https://"

/**
 * 只在真的用明文 http 时才提示；https 或未配置时返回 null（不制造噪音）。
 * 这是 P2 级别的问题，不阻断使用，但必须让用户看得见。
 */
internal fun translationTransportWarning(baseUrl: String): String? =
    if (baseUrl.trim().startsWith("http://", ignoreCase = true)) TRANSLATION_INSECURE_TRANSPORT_WARNING else null

/** 分区底部那行结论：缺什么就点名缺什么，齐了就说清怎么用。 */
internal fun translationSetupSummary(gaps: List<TranslationGap>): String = if (gaps.isEmpty()) {
    "已就绪：选中文本后点「翻译」，译文在底部面板显示，不写入书库。"
} else {
    "还差：" + gaps.map { it.label }.distinct().joinToString("、") + "。补齐后选区翻译立即可用。"
}

// ---------------------------------------------------------------- 字段草稿（纯函数）

/** 保存失败时给用户看的话；不拼接异常文本（里面可能有存储路径）。 */
internal const val TRANSLATION_SAVE_FAILED = "保存失败，请检查输入后重试"

/** 文本框输入 → 可落盘的值，或一句拒绝理由。 */
internal sealed interface TranslationDraft {
    data class Accepted(val value: String) : TranslationDraft
    data class Rejected(val message: String) : TranslationDraft
}

/**
 * 接口地址草稿：空串是合法的（清空 = 回到未配置，就绪度会点名）。
 *
 * 长度按 **UTF-8 字节**判断，与 SettingsSchema 的 maxLength 同口径；按字符数判断会让
 * 700 个汉字的地址在这层通过、到 [SettingsStore.set] 才被拒，用户只看到笼统的保存失败。
 * 带 `?`/`#` 的地址在拼端点时会落错位置，这里提前用与 service 相同的提示拒绝。
 */
internal fun translationBaseUrlDraft(raw: String): TranslationDraft {
    val value = raw.trim()
    if (value.isEmpty()) return TranslationDraft.Accepted("")
    if (translationUtf8Length(value) > MAX_BASE_URL_LENGTH) {
        return TranslationDraft.Rejected("接口地址过长（最多 " + MAX_BASE_URL_LENGTH + " 字节）")
    }
    if (value.contains('?') || value.contains('#')) {
        return TranslationDraft.Rejected(BASE_URL_QUERY_HINT)
    }
    if (chatCompletionsUrl(value) == null) {
        return TranslationDraft.Rejected("接口地址必须是 http(s) URL，例如 https://api.openai.com/v1")
    }
    return TranslationDraft.Accepted(value)
}

/** 模型名草稿：同样允许清空（然后由就绪度提示缺模型），长度同样按 UTF-8 字节。 */
internal fun translationModelDraft(raw: String): TranslationDraft {
    val value = raw.trim()
    if (value.isEmpty()) return TranslationDraft.Accepted("")
    if (translationUtf8Length(value) > MAX_MODEL_LENGTH) {
        return TranslationDraft.Rejected("模型名过长（最多 " + MAX_MODEL_LENGTH + " 字节）")
    }
    return TranslationDraft.Accepted(value)
}

/**
 * 写一个标量设置；返回 null 表示成功，否则是给用户看的中文错误。
 *
 * 捕获范围必须是 [Exception] 而不是几个具体类型：`SettingsStore.set` 除了
 * [app.particlebook.android.settings.SettingsException]（值非法）还会把
 * `SharedPreferences.commit()` 返回 false 转成 **IllegalStateException** 抛出，
 * 且不在这里吞掉。设置页在点击回调里调用本函数，漏一个异常就是整页崩。
 * 协程取消（[CancellationException]）必须原样重抛，否则会把取消伪装成保存失败。
 */
internal fun writeTranslationValue(store: SettingsStore, key: String, value: Any?): String? = try {
    store.set(key, value)
    null
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (_: Exception) {
    TRANSLATION_SAVE_FAILED
}

/** 配置读不出来时分区顶部那句话（不含异常文本，异常里可能有存储路径）。 */
internal const val TRANSLATION_STORAGE_FAILED = "设置读取失败，已按默认值显示；请重启应用或检查本地存储"

/** 一份配置快照，外加"存储本身读不出来"的标记（storageFailed 时 config 是 schema 默认值）。 */
internal data class TranslationConfigSnapshot(
    val config: TranslationConfig,
    val storageFailed: Boolean = false,
)

/**
 * 读配置的安全包装：读不出来时退回 schema 默认值并打标记，绝不让 composition 抛异常。
 *
 * 两个真实触发点都在 [SettingsStore] 内部：
 * 1. `SharedPreferences` 读取/解析失败（IOException 等）；
 * 2. 导入的设置版本高于当前 schema（`SettingsVersionException`）。
 * 两者都发生在 `load()` 里，而调用点 `remember { ... }` 在 composition 阶段，一抛就是整页崩。
 */
internal fun readTranslationConfig(store: SettingsStore): TranslationConfigSnapshot = try {
    TranslationConfigSnapshot(TranslationConfig.from(store.load()))
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (_: Exception) {
    TranslationConfigSnapshot(
        config = TranslationConfig.from(SettingsValues(emptyMap())),
        storageFailed = true,
    )
}

/** 写一个已校验的草稿；被拒绝的草稿直接把拒绝理由当作错误返回。 */
internal fun writeTranslationSetting(
    store: SettingsStore,
    key: String,
    draft: TranslationDraft,
): String? = when (draft) {
    is TranslationDraft.Rejected -> draft.message
    is TranslationDraft.Accepted -> writeTranslationValue(store, key, draft.value)
}

/** 目标语言预设：与 [translationTargetLabel] 认识的代码保持一致，避免出现没有显示名的选项。 */
internal val TRANSLATION_LANGUAGE_PRESETS: List<String> =
    listOf("zh", "en", "ja", "ko", "fr", "de", "es", "ru")

/** 超时预设（schema 允许 5..300 秒）；当前值不在预设里时补进去，免得导入的自定义值"消失"。 */
internal val TRANSLATION_TIMEOUT_PRESETS: List<Int> = listOf(15, 30, 60, 120, 300)

internal fun translationLanguageChoices(current: String): List<String> {
    val code = current.trim().ifEmpty { "zh" }
    return if (TRANSLATION_LANGUAGE_PRESETS.contains(code)) {
        TRANSLATION_LANGUAGE_PRESETS
    } else {
        TRANSLATION_LANGUAGE_PRESETS + code
    }
}

internal fun translationTimeoutChoices(current: Int): List<Int> =
    if (TRANSLATION_TIMEOUT_PRESETS.contains(current)) {
        TRANSLATION_TIMEOUT_PRESETS
    } else {
        (TRANSLATION_TIMEOUT_PRESETS + current).sorted()
    }

// ---------------------------------------------------------------- 连接自测（纯函数）

/** 连接自测用的固定样例：不读用户正文，设置页不会把书里的内容发出去。 */
internal const val TRANSLATION_TEST_SAMPLE = "Hello."

internal const val TRANSLATION_TESTING_MESSAGE = "正在用示例文本测试连接…"

/** 分区底部的一行反馈：[hint] 只在错误能靠"去哪改"解决时才非空。 */
internal data class TranslationFeedbackLine(
    val text: String,
    val ok: Boolean,
    val hint: String? = null,
)

/** 译文预览上限：自测反馈里只需要证明"确实翻出来了"，不需要把整段译文塞进一行。 */
internal fun translationPreview(text: String, maxChars: Int = 40): String {
    val flat = text.replace(Regex("\\s+"), " ").trim()
    if (flat.length <= maxChars) return flat
    return flat.take(maxChars) + "…"
}

/**
 * 真实请求的结果 → 反馈行。
 * 成功才说成功；失败时沿用 [TranslationMessages] 的文案与「去哪改」提示，
 * 因此设置页与选区面板对同一个错误说同一句话。
 */
internal fun translationConnectionFeedback(result: TranslationResult): TranslationFeedbackLine =
    when (result) {
        is TranslationResult.Success -> TranslationFeedbackLine(
            text = "连接正常，示例文本已翻译：" + translationPreview(result.translatedText),
            ok = true,
        )
        is TranslationResult.Failure -> TranslationFeedbackLine(
            text = TranslationMessages.message(result.error.code, result.error.detail),
            ok = false,
            hint = TranslationMessages.hint(result.error.code),
        )
    }

// ---------------------------------------------------------------- 分区

/** 分区里的弹窗目标。文本框与选项列表共用同一份枚举，避免四五份 remember 状态。 */
internal enum class TranslationField {
    BASE_URL,
    MODEL,
    TARGET_LANGUAGE,
    TIMEOUT,
}

/**
 * 设置页「翻译」分区。
 *
 * [store] / [keyController] 由设置页复用（同一份 SettingsStore 与 Keystore 桥），
 * [service] 必须是与选区翻译同一个装配（[rememberTranslationService]），否则「测试连接」
 * 通过、选区翻译失败这类不一致又会出现。
 */
@Composable
internal fun TranslationSettingsSection(
    store: SettingsStore,
    keyController: TranslationKeyController,
    service: TranslationService,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    // 用 readTranslationConfig 而不是直接 store.load()：读取失败/版本过高时退回默认值，
    // 不能让 composition 抛异常把整页设置崩掉。
    var snapshot by remember(store) { mutableStateOf(readTranslationConfig(store)) }
    val config = snapshot.config
    var keyStatus by remember(keyController) { mutableStateOf(keyController.status()) }
    var editing by remember { mutableStateOf<TranslationField?>(null) }
    var feedback by remember { mutableStateOf<TranslationFeedbackLine?>(null) }
    var testing by remember { mutableStateOf(false) }

    fun reload() {
        snapshot = readTranslationConfig(store)
        keyStatus = keyController.status()
    }

    fun report(text: String, ok: Boolean) {
        feedback = TranslationFeedbackLine(text = text, ok = ok)
    }

    val gaps = translationSetupGaps(config, keyStatus.state)

    SettingsGroup(title = "翻译", modifier = modifier) {
        SettingsSwitchRow(
            title = "启用翻译",
            support = "关闭后选区工具条的「翻译」会提示未启用",
            checked = config.enabled,
            onCheckedChange = { enabled ->
                writeTranslationValue(store, TranslationSettingsKeys.ENABLED, enabled)
                    ?.let { report(it, false) }
                reload()
            },
        )
        SettingsRow(
            title = "接口地址",
            support = TRANSLATION_BASE_URL_SUPPORT,
            value = config.baseUrl.ifBlank { "未设置" },
            showChevron = true,
            onClick = { editing = TranslationField.BASE_URL },
        )
        SettingsRow(
            title = "模型",
            support = "填供应商文档里的模型名，例如 gpt-4o-mini",
            value = config.model.ifBlank { "未设置" },
            showChevron = true,
            onClick = { editing = TranslationField.MODEL },
        )
        SettingsRow(
            title = "目标语言",
            support = "译文使用的语言",
            value = translationTargetLabel(config.targetLanguage) + "（" + config.targetLanguage + "）",
            showChevron = true,
            onClick = { editing = TranslationField.TARGET_LANGUAGE },
        )
        SettingsRow(
            title = "请求超时",
            support = "单次翻译最长等待时间",
            value = config.timeoutSeconds.toString() + " 秒",
            showChevron = true,
            onClick = { editing = TranslationField.TIMEOUT },
        )
        // 接口格式不是可选项：本轮只有 chat_completion 有实现，另外两种是显式拒绝的分支。
        // 因此这里做成只读展示；只有导入过别的值时，才提供"改回来"的动作，不留死按钮。
        val formatSupported =
            TranslationApiFormat.parse(config.apiFormat) == TranslationApiFormat.CHAT_COMPLETION
        val resetFormat: (() -> Unit)? = if (formatSupported) {
            null
        } else {
            {
                writeTranslationValue(
                    store,
                    TranslationSettingsKeys.API_FORMAT,
                    TranslationApiFormat.CHAT_COMPLETION.wireValue,
                )?.let { report(it, false) }
                reload()
            }
        }
        SettingsRow(
            title = "接口格式",
            support = if (formatSupported) {
                "OpenAI 兼容 chat/completions（唯一已实现的格式）"
            } else {
                "当前值不受支持，点这里改回 chat_completion"
            },
            value = config.apiFormat.ifBlank { TranslationApiFormat.CHAT_COMPLETION.wireValue },
            showChevron = !formatSupported,
            onClick = resetFormat,
        )
        TranslationKeyRow(
            controller = keyController,
            testing = testing,
            onTestConnection = {
                if (!testing) {
                    testing = true
                    feedback = TranslationFeedbackLine(TRANSLATION_TESTING_MESSAGE, ok = true)
                    scope.launch {
                        val result = service.translate(TRANSLATION_TEST_SAMPLE)
                        feedback = translationConnectionFeedback(result)
                        testing = false
                        // 请求失败也可能是因为 Key 刚被清除/导入覆盖：测试完顺手对齐状态。
                        keyStatus = keyController.status()
                    }
                }
            },
            onMessage = { text, ok ->
                report(text, ok)
                reload()
            },
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = Spacing.xs, bottom = Spacing.sm),
        ) {
            translationTransportWarning(config.baseUrl)?.let { warning ->
                Text(
                    text = warning,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = Spacing.xxs),
                )
            }
            if (snapshot.storageFailed) {
                Text(
                    text = TRANSLATION_STORAGE_FAILED,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = Spacing.xxs),
                )
            }
            Text(
                text = translationSetupSummary(gaps),
                style = MaterialTheme.typography.bodySmall,
                color = if (gaps.isEmpty()) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            feedback?.let { line ->
                Text(
                    text = line.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (line.ok) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    modifier = Modifier.padding(top = Spacing.xxs),
                )
                line.hint?.let { hint ->
                    Text(
                        text = hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = Spacing.xxs),
                    )
                }
            }
        }
    }

    when (editing) {
        TranslationField.BASE_URL -> TranslationTextDialog(
            title = "接口地址",
            label = "Base URL",
            support = TRANSLATION_BASE_URL_SUPPORT,
            initial = config.baseUrl,
            keyboardType = KeyboardType.Uri,
            onSave = { raw ->
                writeTranslationSetting(store, TranslationSettingsKeys.BASE_URL, translationBaseUrlDraft(raw))
                    .also { if (it == null) reload() }
            },
            onDismiss = { editing = null },
        )

        TranslationField.MODEL -> TranslationTextDialog(
            title = "模型",
            label = "Model",
            support = "填供应商文档里的模型名，例如 gpt-4o-mini",
            initial = config.model,
            keyboardType = KeyboardType.Text,
            onSave = { raw ->
                writeTranslationSetting(store, TranslationSettingsKeys.MODEL, translationModelDraft(raw))
                    .also { if (it == null) reload() }
            },
            onDismiss = { editing = null },
        )

        TranslationField.TARGET_LANGUAGE -> TranslationChoiceDialog(
            title = "目标语言",
            options = translationLanguageChoices(config.targetLanguage)
                .map { code -> code to translationTargetLabel(code) + "（" + code + "）" },
            selected = config.targetLanguage.trim().ifEmpty { "zh" },
            onSelect = { code ->
                writeTranslationValue(store, TranslationSettingsKeys.TARGET_LANGUAGE, code)
                    ?.let { report(it, false) }
                reload()
                editing = null
            },
            onDismiss = { editing = null },
        )

        TranslationField.TIMEOUT -> TranslationChoiceDialog(
            title = "请求超时",
            options = translationTimeoutChoices(config.timeoutSeconds)
                .map { seconds -> seconds.toString() to seconds.toString() + " 秒" },
            selected = config.timeoutSeconds.toString(),
            onSelect = { raw ->
                val seconds = raw.toIntOrNull()
                if (seconds == null) {
                    report(TRANSLATION_SAVE_FAILED, false)
                } else {
                    writeTranslationValue(store, TranslationSettingsKeys.TIMEOUT_SECONDS, seconds)
                        ?.let { report(it, false) }
                    reload()
                }
                editing = null
            },
            onDismiss = { editing = null },
        )

        null -> Unit
    }
}

// ---------------------------------------------------------------- 弹窗

/** 单行文本设置弹窗：[onSave] 返回 null 表示已保存，否则把错误留在弹窗里继续编辑。 */
@Composable
private fun TranslationTextDialog(
    title: String,
    label: String,
    support: String,
    initial: String,
    keyboardType: KeyboardType,
    onSave: (String) -> String?,
    onDismiss: () -> Unit,
) {
    var input by remember(initial) { mutableStateOf(initial) }
    var error by remember(initial) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it
                        error = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(label) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                )
                Text(
                    text = error ?: support,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (error != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(top = Spacing.xs),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val problem = onSave(input)
                    if (problem == null) onDismiss() else error = problem
                },
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

/** 单选弹窗：长列表（语言/超时）在弹窗内滚动，行高保持 ≥48dp 的可点区域。 */
@Composable
private fun TranslationChoiceDialog(
    title: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                options.forEach { (value, label) ->
                    TranslationChoiceRow(
                        label = label,
                        selected = value == selected,
                        onSelect = { onSelect(value) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        },
    )
}

/** 整行可选 + 行尾单选点：命中区是整行，不依赖那个 20dp 的圆点。 */
@Composable
private fun TranslationChoiceRow(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Spacing.minTouchTarget)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = Spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(start = Spacing.xs),
        )
    }
}

// ---------------------------------------------------------------- 常量

private const val MAX_BASE_URL_LENGTH = 2048

private const val MAX_MODEL_LENGTH = 200

private const val TRANSLATION_BASE_URL_SUPPORT =
    "OpenAI 兼容：https://api.openai.com/v1，也接受完整 …/chat/completions"

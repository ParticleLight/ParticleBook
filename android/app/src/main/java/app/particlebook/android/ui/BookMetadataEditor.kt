package app.particlebook.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import app.particlebook.android.ui.data.Book
import app.particlebook.android.ui.data.normalizeUserTags
import kotlinx.coroutines.CancellationException

/**
 * 详情页三件可编辑元数据：书名 / 作者 / 用户标签。
 *
 * 这是**已规范化**的写入值（不是输入框原文）：书名 trim 过、作者空串归 null、标签拆分去重后
 * 的形态。构造只走 [fromInputs]（输入框原文）与 [from]（书架上当前值）。
 *
 * 身份相关字段（[Book.tags] / stableKey）不在这里：用户标签是另一件东西，改它不会改书身份。
 */
data class BookMetadataEdit(
    val title: String,
    val author: String?,
    val userTags: List<String>,
) {

    /**
     * 书名 trim 后为空 → 不可保存。
     *
     * 界面用这个判据禁用保存按钮，[app.particlebook.android.ui.data.LibraryStore.updateMetadata]
     * 用同一个 [app.particlebook.android.ui.data.normalizeBookTitle] 拒绝落盘：两层同判据，
     * 不会出现「按钮亮着、写入被静默丢掉」。
     */
    val isSaveable: Boolean get() = title.isNotEmpty()

    /** 与书架上这一本当前值是否完全相同：没改动就不该产生一次索引写。 */
    fun matches(book: Book): Boolean =
        title == book.title && author == book.author && userTags == book.userTags

    companion object {

        /** 输入框原文 → 写入值：书名/作者 trim，标签按逗号或换行拆分后 trim、去空、去重。 */
        fun fromInputs(title: String, author: String, tagsText: String): BookMetadataEdit =
            BookMetadataEdit(
                title = title.trim(),
                author = author.trim().takeIf { it.isNotEmpty() },
                userTags = parseUserTagInput(tagsText),
            )

        /** 书架当前值 → 编辑初值（[book] 的 userTags 已是规范化形态，不重复拆分）。 */
        fun from(book: Book): BookMetadataEdit =
            BookMetadataEdit(
                title = book.title,
                author = book.author?.trim()?.takeIf { it.isNotEmpty() },
                userTags = book.userTags,
            )
    }
}

/**
 * 详情页「保存元数据」的回调形状：返回 true 表示**索引已落盘**，父层会把新的 [Book] 交回来。
 *
 * 返回 false / 抛异常都按失败处理：保留编辑态并提示重试。宿主要保证「true ⇒ 磁盘已写」，
 * 否则又回到「界面已改、磁盘没写」。
 */
typealias BookMetadataSaver = suspend (bookId: Long, edit: BookMetadataEdit) -> Boolean

/** 保存失败时的统一文案：可重试，不谎报成功。 */
internal const val METADATA_SAVE_FAILED = "保存失败，请重试"

/** 书名为空时的就地提示；保存按钮同时是禁用状态，这条只解释原因。 */
internal const val METADATA_TITLE_REQUIRED = "书名不能为空"

/** 一次保存尝试的结果：[saved] 为 true 才允许退出编辑态。 */
internal data class MetadataSaveOutcome(
    val saved: Boolean,
    val errorMessage: String?,
)

/**
 * 保存流程的纯逻辑：校验 → 调 [save] → 归一成「成功 / 失败 + 文案」。
 *
 * 抽出来是为了能在纯 JVM 单测里驱动三种真实分支（成功 / 返回 false / 抛异常），
 * 而不是把「失败要保留编辑态」只写在 Compose 的 lambda 里、靠人肉 review 保证。
 * 协程取消照常向上抛：它不是「保存失败」，不该被吞成一条错误文案。
 */
internal suspend fun runMetadataSave(
    save: BookMetadataSaver,
    bookId: Long,
    edit: BookMetadataEdit,
): MetadataSaveOutcome {
    if (!edit.isSaveable) return MetadataSaveOutcome(saved = false, errorMessage = METADATA_TITLE_REQUIRED)
    return try {
        if (save(bookId, edit)) {
            MetadataSaveOutcome(saved = true, errorMessage = null)
        } else {
            MetadataSaveOutcome(saved = false, errorMessage = METADATA_SAVE_FAILED)
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        MetadataSaveOutcome(saved = false, errorMessage = METADATA_SAVE_FAILED)
    }
}

/** 标签输入框的拆分符：英文/中文逗号与换行。只按这些切，不猜其它标点。 */
private val USER_TAG_SEPARATORS = charArrayOf(',', '，', '\n', '\r')

/** 输入框原文 → 标签列表：拆分交给 [normalizeUserTags]（trim、去空、去重、保序）。 */
internal fun parseUserTagInput(raw: String): List<String> =
    normalizeUserTags(raw.split(*USER_TAG_SEPARATORS))

/** 标签列表 → 输入框初值；用「, 」回填，与拆分规则对称（再拆一次得到同一份列表）。 */
internal fun formatUserTagInput(tags: List<String>): String = tags.joinToString(", ")

/**
 * 详情页的编辑表单（M3 文本字段 + 保存/取消）。
 *
 * 纯展示组件：草稿、保存中、错误文案全部由宿主（[BookDetailSheet]）持有，
 * 这里不 remember 任何业务状态 —— 组件被重组/复用都不会把「未落盘的编辑」藏进自己肚子里。
 *
 * 无障碍：每个字段都有 label；空书名用 isError + supportingText 说明原因，
 * 不只靠按钮变灰；保存失败的原因用 error 色文本，读屏能听到。
 */
@Composable
internal fun BookMetadataEditor(
    title: String,
    author: String,
    tagsText: String,
    onTitleChange: (String) -> Unit,
    onAuthorChange: (String) -> Unit,
    onTagsChange: (String) -> Unit,
    saveEnabled: Boolean,
    saving: Boolean,
    errorMessage: String?,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = title,
            onValueChange = onTitleChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("书名") },
            singleLine = true,
            enabled = !saving,
            // 空书名是「必填未填」，不是脏输入：标红并给出原因，保存按钮同时禁用。
            isError = title.isBlank(),
            supportingText = if (title.isBlank()) {
                { Text(METADATA_TITLE_REQUIRED) }
            } else {
                null
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        )
        Spacer(Modifier.height(Spacing.xs))
        OutlinedTextField(
            value = author,
            onValueChange = onAuthorChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("作者") },
            singleLine = true,
            enabled = !saving,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        )
        Spacer(Modifier.height(Spacing.xs))
        OutlinedTextField(
            value = tagsText,
            onValueChange = onTagsChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("标签") },
            // 多行是为了让「一行一个标签」的粘贴也顺手；拆分同时认逗号与换行。
            singleLine = false,
            minLines = 2,
            enabled = !saving,
            supportingText = { Text("用逗号或换行分隔，重复的标签会自动合并") },
        )
        if (errorMessage != null) {
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = errorMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.height(Spacing.sm))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(
                onClick = onCancel,
                enabled = !saving,
                modifier = Modifier.heightIn(min = Spacing.minTouchTarget),
            ) {
                Text("取消")
            }
            Spacer(Modifier.size(Spacing.xs))
            Button(
                onClick = onSave,
                // 空书名禁用；保存中禁用（防连点重复写索引）。
                enabled = saveEnabled && !saving,
                modifier = Modifier.heightIn(min = Spacing.minTouchTarget),
            ) {
                Text(if (saving) "保存中…" else "保存")
            }
        }
    }
}

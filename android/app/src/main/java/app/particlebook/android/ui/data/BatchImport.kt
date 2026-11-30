package app.particlebook.android.ui.data

/**
 * 批量导入（系统文件选择器多选）的纯逻辑：单个文件结果 → 批次汇总 → 提示文案 / 是否自动打开。
 *
 * 为什么单独成文件：UI 层只负责「按选择顺序逐本调用 [LibraryStore.importDocument] + 组装结果」，
 * 而汇总结论（新增 / 已在书架 / 失败各几本、失败只列前 3 个、只有「全部成功且新增恰好 1 本 PDF」
 * 才自动打开）必须能在 JVM 上直接断言，不依赖 Compose、ActivityResult 或设备。
 *
 * 约定：
 * - 顺序即用户在多选器里的选择顺序，汇总不改写顺序（失败项也按出现顺序取前 N 个）；
 * - 「空批次」= 用户取消了选择器，[BatchImportSummary.message] 返回 null，UI 不提示任何东西；
 * - 单文件批次沿用导入前的文案（「已导入《…》」/「已在书架：《…》」），避免一句话被计数摘要冲淡。
 */

/** 批量导入里单个文件的处理结果；由 UI 在 [LibraryStore.importDocument] 的回调里组装。 */
sealed interface BatchImportItem {
    /** 本次新增到书架。 */
    data class Added(val book: Book) : BatchImportItem

    /** 命中已有条目（同 SAF URI 或同内容指纹），本次没有新增。 */
    data class Duplicate(val book: Book) : BatchImportItem

    /** 复制或登记失败；[fileName] 只用于提示，[reason] 是用户可读原因。 */
    data class Failed(val fileName: String, val reason: String) : BatchImportItem
}

/** 汇总后的一条失败明细。 */
data class BatchImportFailure(val fileName: String, val reason: String)

/**
 * 一次批量导入的汇总。构造后只读：文案与「是否自动打开」都由它派生，UI 不再各自判断口径。
 */
data class BatchImportSummary(
    val added: List<Book> = emptyList(),
    val duplicates: List<Book> = emptyList(),
    val failures: List<BatchImportFailure> = emptyList(),
) {

    val addedCount: Int get() = added.size

    val duplicateCount: Int get() = duplicates.size

    val failureCount: Int get() = failures.size

    val totalCount: Int get() = addedCount + duplicateCount + failureCount

    /** 用户取消了选择器（一个文件都没选）。 */
    val isEmpty: Boolean get() = totalCount == 0

    /**
     * 自动打开的书：只有「全部成功且新增恰好 1 本 PDF」才返回非空。
     *
     * - 任一失败或任一重复都不打开：批量导入后不能连续弹阅读器；
     * - 新增 EPUB 仍按旧行为只提示、留在书架，不抢走用户当前的页面。
     */
    val autoOpenBook: Book?
        get() {
            if (failures.isNotEmpty() || duplicates.isNotEmpty()) return null
            val only = added.singleOrNull() ?: return null
            return only.takeIf { it.format == BookFormat.Pdf }
        }

    /** 「新增 N · 已在书架 M · 失败 K」。 */
    val countLine: String
        get() = "新增 " + addedCount + " · 已在书架 " + duplicateCount + " · 失败 " + failureCount

    /**
     * 失败明细：前 [maxFailures] 个文件名与原因，其余只报个数（snackbar 不能无限长）。
     * 没有失败时返回空串，调用方不需要再判空分支。
     */
    fun failureDetail(maxFailures: Int = DEFAULT_FAILURE_LINES): String {
        if (failures.isEmpty() || maxFailures <= 0) return ""
        val head = failures.take(maxFailures).joinToString("；") { failure ->
            failure.fileName + "（" + failure.reason + "）"
        }
        val rest = failures.size - maxFailures
        return if (rest > 0) head + "；另有 " + rest + " 个失败" else head
    }

    /** snackbar 文案；空批次返回 null（取消选择不是错误，不能弹「新增 0 / 失败 0」）。 */
    fun message(maxFailures: Int = DEFAULT_FAILURE_LINES): String? {
        if (isEmpty) return null
        if (failures.isEmpty() && duplicates.isEmpty() && added.size == 1) {
            return "已导入《" + added.single().title + "》"
        }
        if (failures.isEmpty() && added.isEmpty() && duplicates.size == 1) {
            return "已在书架：《" + duplicates.single().title + "》"
        }
        val detail = failureDetail(maxFailures)
        return if (detail.isEmpty()) countLine else countLine + "：" + detail
    }

    companion object {
        /** snackbar 里最多列出的失败条数。 */
        const val DEFAULT_FAILURE_LINES = 3
    }
}

/**
 * 把逐本结果折成汇总。纯函数：不读存储、不看 UI，失败项按出现顺序保留。
 *
 * 顺序遍历（不并发）由调用方保证；这里只做计数与分桶，避免 UI 里出现第二套口径。
 */
fun summarizeBatchImport(items: List<BatchImportItem>): BatchImportSummary {
    val added = ArrayList<Book>(items.size)
    val duplicates = ArrayList<Book>(items.size)
    val failures = ArrayList<BatchImportFailure>(items.size)
    for (item in items) {
        when (item) {
            is BatchImportItem.Added -> added += item.book
            is BatchImportItem.Duplicate -> duplicates += item.book
            is BatchImportItem.Failed -> failures += BatchImportFailure(item.fileName, item.reason)
        }
    }
    return BatchImportSummary(added = added, duplicates = duplicates, failures = failures)
}

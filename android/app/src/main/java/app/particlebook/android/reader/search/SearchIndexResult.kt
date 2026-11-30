package app.particlebook.android.reader.search

/**
 * 一次索引调用的结果（多格式通用）。EPUB 仍保留更细的 [EpubIndexResult]（空章/坏章/重复 spine 计数），
 * 由 [SearchIndexing] 折算成本类型只用于日志；文本/PDF 直接返回本类型。
 *
 * 失败不用返回值表达：扫描/写库异常原样抛给调用方（[SearchIndexing] 只记日志），
 * 这样「失败回滚」的事务语义不会被包装层悄悄吞掉。
 */
internal sealed interface SearchIndexResult {
    val bookId: Long
    val docType: String

    /** 真正重建了索引。 */
    data class Indexed(
        override val bookId: Long,
        override val docType: String,
        val documentCount: Int,
        /** 扫描单元数：EPUB 章 / PDF 页 / 文本段落。 */
        val unitCount: Int,
        /** 有单元但没文字（空章、无文本层页面、图片段）。 */
        val skippedUnits: Int,
        /** 触到页数或字符上限，索引只覆盖了文件的一部分。 */
        val truncated: Boolean,
        val textHash: String,
        val indexedAt: Long,
        /** 解析器/抽取器警告（坏页、分组等）；只用于日志。 */
        val warnings: List<String> = emptyList(),
    ) : SearchIndexResult

    /** 命中 checkpoint，没有写库。 */
    data class Skipped(
        override val bookId: Long,
        override val docType: String,
        val reason: SearchIndexSkipReason,
        val textHash: String,
        val documentCount: Int,
        val indexedAt: Long,
    ) : SearchIndexResult

    /**
     * 这本书没有可用索引，但**不是错误**：扫描件没有文本层、PDF 加密、文件打不开。
     * 调用方已经写入负缓存 checkpoint 并清掉了旧文档；重复触发会被 checkpoint 直接挡掉。
     */
    data class Unavailable(
        override val bookId: Long,
        override val docType: String,
        val reason: SearchIndexUnavailableReason,
        val detail: String? = null,
    ) : SearchIndexResult
}

internal enum class SearchIndexSkipReason {
    /** 文件 size/mtime 与 checkpoint 一致，连解析都省了。 */
    SOURCE_UNCHANGED,

    /** 解析后文档哈希一致，只刷新文件指纹，没重写文档。 */
    TEXT_UNCHANGED,
}

/** 「有这本书、但没有可搜索文本」的原因；wire 值进 checkpoint，改动等于让负缓存全部失效。 */
internal enum class SearchIndexUnavailableReason(val wire: String) {
    /** 打开失败 / 页数非法：文件损坏或不是真正的 PDF。 */
    SOURCE_UNREADABLE("source_unreadable"),

    /** 需要密码。 */
    ENCRYPTED("encrypted"),

    /** 打得开、但没有文本层（扫描件）或整本都是空白。 */
    NO_TEXT("no_text"),
    ;

    companion object {
        fun fromWire(raw: String?): SearchIndexUnavailableReason? =
            entries.firstOrNull { it.wire == raw }
    }
}

/**
 * 无法产出可索引文本（例如整本只有图片）——此时不写库，保留旧索引。
 *
 * 与 [SearchIndexResult.Unavailable] 的区别：这里是「抽取器坏了 / 输入不可信」，保持旧索引；
 * Unavailable 是「这本书本来就没有文本层」，要清掉旧文档。
 */
open class SearchIndexException(message: String, cause: Throwable? = null) : Exception(message, cause)

package app.particlebook.android.reader.search

import app.particlebook.android.data.SearchIndexKeys

/**
 * 书级索引 checkpoint，存在 index_state 的 value 里。
 *
 * 为什么需要它：[SearchDocumentInput] 只存文本，无法回答「这本书现在的索引是不是还对应磁盘上这个文件」。
 * checkpoint 同时记三件独立的事：
 * - [sourceSize] / [sourceMtime]：文件指纹，命中就完全跳过解析（最便宜的路径）；
 * - [textHash]：文档集合哈希，文件被重新保存但内容没变时，跳过写库、只刷新指纹；
 * - [unavailable]：这条记录是不是「打不开 / 没文字」的负缓存（PDF 扫描件、加密文件）。
 *
 * 格式是分号分隔的 key=value，带版本前缀。解码一律容错：坏值当作没有 checkpoint 重建，
 * 宁可多索引一次，也不要信任一个半截/异版本的记录。
 *
 * 字段名的历史包袱：第三个字段仍叫 `spine=`。EPUB 是第一个消费者，旧版本已经把这行写进了
 * 用户设备的 index_state；改名会让所有老 checkpoint 解码失败、整架书重扫一遍。因此
 * [unitCount] 在线上格式里保持 spine 这个名字（语义已泛化为「扫描单元数」：EPUB 章数 /
 * PDF 页数 / 文本段落数），新增字段只能追加在后面。
 */
internal data class SearchIndexCheckpoint(
    /** 抽取 + 分词 + locator 规则的整体版本；变化即强制全书重建。 */
    val algorithm: Int,
    /** 文档集合 SHA-256（小写 hex）。 */
    val textHash: String,
    val indexedAt: Long,
    /** 扫描单元数（诊断用，不参与判等）：EPUB spine 条目、PDF 扫描页数、文本段落数。 */
    val unitCount: Int,
    /** 写入的文档行数（诊断用，不参与判等）。 */
    val documentCount: Int,
    val sourceSize: Long,
    val sourceMtime: Long,
    /** 非空表示这次没有产出索引（加密 / 打不开 / 没有文本层），值是原因；用于负缓存与日志。 */
    val unavailable: SearchIndexUnavailableReason? = null,
) {

    /** 文件 stat 是否与 checkpoint 一致；mtime<=0（文件系统不提供）时永不认为未变，宁可重建。 */
    fun matchesSource(size: Long, mtime: Long): Boolean =
        mtime > 0L && sourceMtime == mtime && sourceSize == size

    fun encode(): String = buildString {
        append(VERSION)
        append(";algorithm=").append(algorithm)
        append(";hash=").append(textHash)
        append(";indexed_at=").append(indexedAt)
        append(";spine=").append(unitCount)
        append(";docs=").append(documentCount)
        append(";size=").append(sourceSize)
        append(";mtime=").append(sourceMtime)
        unavailable?.let { append(";unavailable=").append(it.wire) }
    }

    companion object {
        const val VERSION = "v1"
        private const val HASH_LENGTH = 64
        private const val KEY_UNAVAILABLE = "unavailable"

        fun key(docType: String, bookId: Long): String = SearchIndexKeys.bookCheckpoint(docType, bookId)

        fun decode(raw: String?): SearchIndexCheckpoint? {
            val value = raw?.trim().orEmpty()
            val prefix = VERSION + ";"
            if (!value.startsWith(prefix)) return null
            val fields = HashMap<String, String>()
            for (part in value.substring(prefix.length).split(';')) {
                if (part.isEmpty()) continue
                val separator = part.indexOf('=')
                if (separator <= 0 || separator == part.lastIndex) return null
                fields[part.substring(0, separator)] = part.substring(separator + 1)
            }
            val algorithm = fields["algorithm"]?.toIntOrNull() ?: return null
            val hash = fields["hash"]?.takeIf(::isSha256Hex) ?: return null
            val indexedAt = fields["indexed_at"]?.toLongOrNull() ?: return null
            val spine = fields["spine"]?.toIntOrNull() ?: return null
            val documents = fields["docs"]?.toIntOrNull() ?: return null
            val size = fields["size"]?.toLongOrNull() ?: return null
            val mtime = fields["mtime"]?.toLongOrNull() ?: return null
            if (algorithm < 1 || indexedAt < 0 || spine < 0 || documents < 0 || size < 0) return null
            // 未知的不可用原因按「已索引」处理：新增枚举值不应该让整本书每轮都重扫。
            val unavailable = fields[KEY_UNAVAILABLE]?.let { SearchIndexUnavailableReason.fromWire(it) }
            return SearchIndexCheckpoint(
                algorithm = algorithm,
                textHash = hash,
                indexedAt = indexedAt,
                unitCount = spine,
                documentCount = documents,
                sourceSize = size,
                sourceMtime = mtime,
                unavailable = unavailable,
            )
        }

        private fun isSha256Hex(value: String): Boolean =
            value.length == HASH_LENGTH && value.all { it in '0'..'9' || it in 'a'..'f' }
    }
}

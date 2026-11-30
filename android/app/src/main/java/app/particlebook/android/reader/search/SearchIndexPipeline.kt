package app.particlebook.android.reader.search

import app.particlebook.android.data.IndexStateRow
import app.particlebook.android.data.SearchDocumentInput
import app.particlebook.android.data.SearchIndexBatch
import app.particlebook.android.data.SearchIndexStore
import java.io.File
import java.security.MessageDigest

/** [SearchIndexPipeline.commit] 的结果：真的替换了文档，还是只刷新了指纹。 */
internal sealed interface SearchIndexWrite {
    val checkpoint: SearchIndexCheckpoint

    data class Replaced(override val checkpoint: SearchIndexCheckpoint) : SearchIndexWrite

    data class Unchanged(override val checkpoint: SearchIndexCheckpoint) : SearchIndexWrite
}

/**
 * 索引写入的公共流程：checkpoint 读取 → 文件指纹快路径 → 文档哈希 → 单事务提交。
 *
 * 抽出来的原因：EPUB / 文本 / PDF 三个索引器的差异只在「怎么抽出文档」，
 * 而 checkpoint 的编码、哈希的 frame 规则、『哈希没变只刷新指纹』的语义必须完全一致——
 * 复制三份迟早漂移，搜索侧就会出现「同一本书两个格式两套判等标准」。
 *
 * 线程与事务：本类不切线程（调用方在 IO dispatcher 上调），每次提交只有一次
 * [SearchIndexStore.replaceIndex]，异常时旧索引保持原样。
 */
internal class SearchIndexPipeline(
    private val store: SearchIndexStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** 读取与 [algorithmVersion] 匹配的 checkpoint；坏值/旧版本一律当作没有。 */
    fun checkpoint(bookId: Long, docType: String, algorithmVersion: Int): SearchIndexCheckpoint? =
        store.indexState(SearchIndexCheckpoint.key(docType, bookId))
            ?.value
            ?.let { SearchIndexCheckpoint.decode(it) }
            ?.takeIf { it.algorithm == algorithmVersion }

    /** 文件 size/mtime 与 checkpoint 一致：不用解析就能回答「索引还是新的」。 */
    fun unchangedSource(checkpoint: SearchIndexCheckpoint?, file: File): Boolean =
        checkpoint != null && checkpoint.matchesSource(file.length(), file.lastModified())

    /**
     * 文档集合哈希：对每条文档的 docType/locator/rawText 做长度前缀 frame 后喂 SHA-256。
     *
     * 长度前缀避免「拼接歧义」——否则 (locator="ab", text="c") 和 (locator="a", text="bc")
     * 会算出同一个哈希，导致改章节目录后错误跳过重建。种子带 docType 与算法版本：
     * 抽取规则变化、或两种格式共用同一个 docType 但抽取方式不同时，都不会错误命中。
     */
    fun documentHash(
        docType: String,
        algorithmVersion: Int,
        documents: List<SearchDocumentInput>,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        frame(digest, docType + "-search-documents-v" + algorithmVersion)
        for (document in documents) {
            frame(digest, document.docType)
            frame(digest, document.locator)
            frame(digest, document.rawText)
        }
        return hex(digest.digest())
    }

    /**
     * 单事务提交：删旧行 + 插新行 + 写 checkpoint。
     *
     * [previous] 的文档哈希与本次一致时（重新保存但内容没变）不重写文档，只把
     * size/mtime 刷新进 checkpoint —— 这就是 [SearchIndexWrite.Unchanged]。
     */
    fun commit(
        bookId: Long,
        docType: String,
        algorithmVersion: Int,
        file: File,
        previous: SearchIndexCheckpoint?,
        documents: List<SearchDocumentInput>,
        unitCount: Int,
    ): SearchIndexWrite {
        val key = SearchIndexCheckpoint.key(docType, bookId)
        val textHash = documentHash(docType, algorithmVersion, documents)
        val sourceSize = file.length()
        val sourceMtime = file.lastModified()
        if (previous != null && previous.textHash == textHash) {
            val refreshed = previous.copy(
                sourceSize = sourceSize,
                sourceMtime = sourceMtime,
                unavailable = null,
            )
            store.putIndexState(listOf(IndexStateRow(key, refreshed.encode(), clock())))
            return SearchIndexWrite.Unchanged(refreshed)
        }
        val indexedAt = clock()
        val checkpoint = SearchIndexCheckpoint(
            algorithm = algorithmVersion,
            textHash = textHash,
            indexedAt = indexedAt,
            unitCount = unitCount,
            documentCount = documents.size,
            sourceSize = sourceSize,
            sourceMtime = sourceMtime,
        )
        store.replaceIndex(
            SearchIndexBatch(
                bookId = bookId,
                docType = docType,
                documents = documents,
                state = listOf(IndexStateRow(key, checkpoint.encode(), indexedAt)),
            ),
        )
        return SearchIndexWrite.Replaced(checkpoint)
    }

    /**
     * 写入「这本书没有可搜索文本」的负缓存，并清掉旧文档。
     *
     * 必须清旧文档：加密/损坏的 PDF 可能覆盖了同 id 的旧版本，留着旧行会让搜索命中
     * 一本已经打不开的书。文档集合为空，但 checkpoint 在，回填与打开书都不会再排一次队。
     */
    fun markUnavailable(
        bookId: Long,
        docType: String,
        algorithmVersion: Int,
        file: File,
        reason: SearchIndexUnavailableReason,
    ): SearchIndexCheckpoint {
        val key = SearchIndexCheckpoint.key(docType, bookId)
        val indexedAt = clock()
        val checkpoint = SearchIndexCheckpoint(
            algorithm = algorithmVersion,
            // 空文档集合的哈希是确定的：等文件真的出现文本层时哈希必然不同，能自动重建。
            textHash = documentHash(docType, algorithmVersion, emptyList()),
            indexedAt = indexedAt,
            unitCount = 0,
            documentCount = 0,
            sourceSize = file.length(),
            sourceMtime = file.lastModified(),
            unavailable = reason,
        )
        store.replaceIndex(
            SearchIndexBatch(
                bookId = bookId,
                docType = docType,
                documents = emptyList(),
                state = listOf(IndexStateRow(key, checkpoint.encode(), indexedAt)),
            ),
        )
        return checkpoint
    }

    private fun frame(digest: MessageDigest, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val length = bytes.size
        digest.update(
            byteArrayOf(
                (length ushr 24).toByte(),
                (length ushr 16).toByte(),
                (length ushr 8).toByte(),
                length.toByte(),
            ),
        )
        digest.update(bytes)
    }

    private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            append(HEX_DIGITS[value ushr 4])
            append(HEX_DIGITS[value and 0x0F])
        }
    }

    private companion object {
        const val HEX_DIGITS = "0123456789abcdef"
    }
}

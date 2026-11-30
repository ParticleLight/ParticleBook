package app.particlebook.android.reader.search

import app.particlebook.android.data.SearchIndexStore
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/**
 * 文本类格式（TXT / Markdown / FB2 / HTML）→ search_documents 的索引器。纯 JVM，不依赖 Compose/Android。
 *
 * 与 [EpubSearchIndexer] 共用 [SearchIndexPipeline]：checkpoint 语义、文档哈希的 frame 规则、
 * 「哈希没变只刷新指纹」的处理完全一致，差异只剩 [SearchDocumentSource] 怎么抽文本。
 *
 * 线程与事务：[index] 是 suspend 但内部是阻塞文件 IO，调用方负责放到 IO dispatcher
 * （见 [SearchIndexing]）；落库只有 [SearchIndexStore.replaceIndex] 一次原子写。
 *
 * 空结果保护：整本抽不出文本时抛 [SearchIndexException]，不提交空批——否则
 * 「解析失败」会被误当成「这本书没内容」而清掉已有索引。
 */
internal class TextSearchIndexer(
    store: SearchIndexStore,
    private val source: SearchDocumentSource,
    clock: () -> Long = System::currentTimeMillis,
) {

    private val pipeline = SearchIndexPipeline(store, clock)

    suspend fun index(bookId: Long, file: File): SearchIndexResult {
        require(bookId > 0L) { "bookId must be positive: " + bookId }
        require(file.isFile) { "text file not found: " + file.path }

        val docType = source.format.docType
        val stored = pipeline.checkpoint(bookId, docType, source.algorithmVersion)
        currentCoroutineContext().ensureActive()
        if (pipeline.unchangedSource(stored, file)) {
            val checkpoint = stored ?: error("unreachable: unchanged source without checkpoint")
            return SearchIndexResult.Skipped(
                bookId = bookId,
                docType = docType,
                reason = SearchIndexSkipReason.SOURCE_UNCHANGED,
                textHash = checkpoint.textHash,
                documentCount = checkpoint.documentCount,
                indexedAt = checkpoint.indexedAt,
            )
        }

        val extracted = source.extract(file)
        currentCoroutineContext().ensureActive()
        if (extracted.documents.isEmpty()) {
            throw SearchIndexException(
                "no indexable text in " + file.name + " (book " + bookId + "); existing index kept",
            )
        }

        return when (
            val write = pipeline.commit(
                bookId = bookId,
                docType = docType,
                algorithmVersion = source.algorithmVersion,
                file = file,
                previous = stored,
                documents = extracted.documents,
                unitCount = extracted.unitCount,
            )
        ) {
            is SearchIndexWrite.Unchanged -> SearchIndexResult.Skipped(
                bookId = bookId,
                docType = docType,
                reason = SearchIndexSkipReason.TEXT_UNCHANGED,
                textHash = write.checkpoint.textHash,
                documentCount = write.checkpoint.documentCount,
                indexedAt = write.checkpoint.indexedAt,
            )

            is SearchIndexWrite.Replaced -> SearchIndexResult.Indexed(
                bookId = bookId,
                docType = docType,
                documentCount = write.checkpoint.documentCount,
                unitCount = write.checkpoint.unitCount,
                skippedUnits = extracted.skippedUnits,
                truncated = extracted.truncated,
                textHash = write.checkpoint.textHash,
                indexedAt = write.checkpoint.indexedAt,
                warnings = extracted.warnings,
            )
        }
    }
}

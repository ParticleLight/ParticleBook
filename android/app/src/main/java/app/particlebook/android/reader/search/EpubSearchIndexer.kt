package app.particlebook.android.reader.search

import app.particlebook.android.data.SearchDocumentInput
import app.particlebook.android.data.SearchIndexStore
import app.particlebook.android.reader.ReaderLocator
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/**
 * EPUB → search_documents 的索引器（PB-006）。纯 JVM，不依赖 Compose/Android。
 *
 * 线程与事务：
 * - [index] 是 suspend，但内部是阻塞文件 IO；调用方负责放到 IO dispatcher（见 [SearchIndexing]）；
 * - 抽取与哈希全在内存完成，落库只有 [SearchIndexStore.replaceIndex] 一次原子写：
 *   要么整本提交，要么回滚，搜索侧永远看不到半本书；
 * - 每个章节之间检查协程活跃性，取消发生在写库之前，不会留下部分索引。
 *
 * 幂等（两条快路径，都不写文档行）：
 * 1. 文件 size/mtime 与 checkpoint 一致 → 直接跳过，不解析；
 * 2. 解析后文档集合哈希一致（例如重新保存但内容没变）→ 只刷新指纹。
 *
 * 空结果保护：整本抽不出文本时抛 [EpubIndexException]，不提交空批，
 * 避免把「解析失败」误当成「这本书没内容」而清掉已有索引。
 *
 * checkpoint 与哈希的实现在 [SearchIndexPipeline]：多格式共用同一套判等规则，
 * 本类只保留「EPUB 怎么切章 + spine 诊断计数」这部分格式知识。
 */
class EpubSearchIndexer(
    store: SearchIndexStore,
    private val extractor: EpubTextExtractor = EpubTextExtractor(),
    clock: () -> Long = System::currentTimeMillis,
) {

    private val pipeline = SearchIndexPipeline(store, clock)

    suspend fun index(bookId: Long, file: File): EpubIndexResult {
        require(bookId > 0L) { "bookId must be positive: " + bookId }
        require(file.isFile) { "epub file not found: " + file.path }

        val stored = pipeline.checkpoint(bookId, DOC_TYPE, ALGORITHM_VERSION)
        currentCoroutineContext().ensureActive()
        if (pipeline.unchangedSource(stored, file)) {
            val checkpoint = stored ?: error("unreachable: unchanged source without checkpoint")
            return EpubIndexResult.Skipped(
                bookId = bookId,
                reason = EpubIndexSkipReason.SOURCE_UNCHANGED,
                textHash = checkpoint.textHash,
                documentCount = checkpoint.documentCount,
                indexedAt = checkpoint.indexedAt,
            )
        }

        val extracted = extractor.extract(file)
        currentCoroutineContext().ensureActive()
        if (extracted.chapters.isEmpty()) {
            throw EpubIndexException(
                "no indexable text in " + file.name + " (book " + bookId + "); existing index kept",
            )
        }

        val documents = extracted.chapters.map { chapter ->
            SearchDocumentInput(
                docType = DOC_TYPE,
                // block 位指向该章第一个有文本的 block，UI 可据此跳转；charOffset 留给命中词细化。
                locator = ReaderLocator.Epub(
                    chapterHref = chapter.chapterHref,
                    blockIndex = chapter.firstTextBlockIndex,
                    charOffset = 0,
                ).encode(),
                rawText = chapter.text,
            )
        }

        return when (
            val write = pipeline.commit(
                bookId = bookId,
                docType = DOC_TYPE,
                algorithmVersion = ALGORITHM_VERSION,
                file = file,
                previous = stored,
                documents = documents,
                unitCount = extracted.spineEntryCount,
            )
        ) {
            is SearchIndexWrite.Unchanged -> EpubIndexResult.Skipped(
                bookId = bookId,
                reason = EpubIndexSkipReason.TEXT_UNCHANGED,
                textHash = write.checkpoint.textHash,
                documentCount = write.checkpoint.documentCount,
                indexedAt = write.checkpoint.indexedAt,
            )

            is SearchIndexWrite.Replaced -> EpubIndexResult.Indexed(
                bookId = bookId,
                documentCount = write.checkpoint.documentCount,
                spineEntryCount = extracted.spineEntryCount,
                skippedEmptyChapters = extracted.emptyChapterCount,
                skippedBrokenChapters = extracted.brokenChapterCount,
                duplicateSpineEntries = extracted.duplicateSpineEntryCount,
                textHash = write.checkpoint.textHash,
                indexedAt = write.checkpoint.indexedAt,
                warnings = extracted.warnings,
            )
        }
    }

    companion object {
        /** search_documents.doc_type；搜索侧按它过滤「书内正文」命中。 */
        const val DOC_TYPE = "epub"

        /** 抽取/分词/locator 规则版本；改动这些规则时 +1，强制全书重建。 */
        const val ALGORITHM_VERSION = 1
    }
}

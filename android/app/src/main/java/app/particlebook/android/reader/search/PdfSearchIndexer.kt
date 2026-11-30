package app.particlebook.android.reader.search

import app.particlebook.android.data.SearchDocumentInput
import app.particlebook.android.data.SearchIndexStore
import app.particlebook.android.data.SearchTokenizer
import app.particlebook.android.reader.ReaderLocator
import app.particlebook.android.reader.pdf.PdfTextFailureReason
import app.particlebook.android.reader.pdf.PdfTextOpenResult
import app.particlebook.android.reader.pdf.PdfTextSource
import app.particlebook.android.reader.text.TextFileDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/** 打开 PDF 文本层的唯一入口；生产实现是 PdfiumAndroidTextSource，测试可注入假实现。 */
internal fun interface PdfSearchTextOpener {
    fun open(file: File): PdfTextOpenResult
}

/** PDF 索引上限；默认值对应「一次后台任务可以被接受的最坏成本」。 */
internal data class PdfIndexLimits(
    /** 最多扫多少页；4000 页以上的 PDF 通常是合集/扫描本，全量抽取会长时间占住 CPU。 */
    val maxPages: Int = 4_000,
    /** 单本最多写多少字符；与阅读器文本上限同源，避免索引远大于正文缓存。 */
    val maxChars: Int = TextFileDecoder.MAX_TEXT_CHARS,
)

/**
 * PDF → search_documents 的索引器。不依赖 Android：PDFium 通过 [PdfSearchTextOpener] 注入。
 *
 * 失败语义与文本类不同：PDF 的「失败」是可分类的、可预期的（扫描件、加密、文件损坏），
 * 因此不需要抛异常让调用方反复重试，而是写一条**负缓存** checkpoint 并返回
 * [SearchIndexResult.Unavailable]。下次触发被 checkpoint 的 size/mtime 快路径直接挡掉；
 * 文件一旦变化（重新下载、换版本）会自动重扫。
 *
 * 资源：文本源在 finally 里 close（内部先关缓存页、再关文档句柄，生产实现还会关 fd）。
 *
 * 文本清洗：PDFium 抽出的中文常在字与字之间插空格，而 [SearchTokenizer] 的 CJK bigram
 * 以「相邻字符」为条件——不消掉这些空格，「第一章」这个二元组永远命不中。因此
 * [normalizePdfText] 在折叠空白时，若空格两侧都是 CJK 字符就整段丢掉。
 */
internal class PdfSearchIndexer(
    store: SearchIndexStore,
    clock: () -> Long = System::currentTimeMillis,
    private val limits: PdfIndexLimits = PdfIndexLimits(),
    private val opener: PdfSearchTextOpener,
) {

    private val pipeline = SearchIndexPipeline(store, clock)

    suspend fun index(bookId: Long, file: File): SearchIndexResult {
        require(bookId > 0L) { "bookId must be positive: " + bookId }
        require(file.isFile) { "pdf file not found: " + file.path }

        val stored = pipeline.checkpoint(bookId, DOC_TYPE, ALGORITHM_VERSION)
        currentCoroutineContext().ensureActive()
        if (pipeline.unchangedSource(stored, file)) {
            val checkpoint = stored ?: error("unreachable: unchanged source without checkpoint")
            val cached = checkpoint.unavailable
            if (cached != null) {
                return SearchIndexResult.Unavailable(
                    bookId = bookId,
                    docType = DOC_TYPE,
                    reason = cached,
                    detail = "cached checkpoint (" + cached.wire + ")",
                )
            }
            return SearchIndexResult.Skipped(
                bookId = bookId,
                docType = DOC_TYPE,
                reason = SearchIndexSkipReason.SOURCE_UNCHANGED,
                textHash = checkpoint.textHash,
                documentCount = checkpoint.documentCount,
                indexedAt = checkpoint.indexedAt,
            )
        }

        val opened = opener.open(file)
        val source = when (opened) {
            is PdfTextOpenResult.Failure -> {
                val reason = unavailableReason(opened.reason)
                pipeline.markUnavailable(bookId, DOC_TYPE, ALGORITHM_VERSION, file, reason)
                return SearchIndexResult.Unavailable(
                    bookId = bookId,
                    docType = DOC_TYPE,
                    reason = reason,
                    detail = opened.message ?: opened.reason.name,
                )
            }

            is PdfTextOpenResult.Success -> opened.source
        }

        try {
            val scan = scanPages(source)
            currentCoroutineContext().ensureActive()
            if (scan.documents.isEmpty()) {
                pipeline.markUnavailable(bookId, DOC_TYPE, ALGORITHM_VERSION, file, SearchIndexUnavailableReason.NO_TEXT)
                return SearchIndexResult.Unavailable(
                    bookId = bookId,
                    docType = DOC_TYPE,
                    reason = SearchIndexUnavailableReason.NO_TEXT,
                    detail = "no text layer in " + scan.pagesScanned + " page(s)",
                )
            }
            return when (
                val write = pipeline.commit(
                    bookId = bookId,
                    docType = DOC_TYPE,
                    algorithmVersion = ALGORITHM_VERSION,
                    file = file,
                    previous = stored,
                    documents = scan.documents,
                    unitCount = scan.pagesScanned,
                )
            ) {
                is SearchIndexWrite.Unchanged -> SearchIndexResult.Skipped(
                    bookId = bookId,
                    docType = DOC_TYPE,
                    reason = SearchIndexSkipReason.TEXT_UNCHANGED,
                    textHash = write.checkpoint.textHash,
                    documentCount = write.checkpoint.documentCount,
                    indexedAt = write.checkpoint.indexedAt,
                )

                is SearchIndexWrite.Replaced -> SearchIndexResult.Indexed(
                    bookId = bookId,
                    docType = DOC_TYPE,
                    documentCount = write.checkpoint.documentCount,
                    unitCount = write.checkpoint.unitCount,
                    skippedUnits = scan.pagesWithoutText,
                    truncated = scan.truncated,
                    textHash = write.checkpoint.textHash,
                    indexedAt = write.checkpoint.indexedAt,
                    warnings = scan.warnings,
                )
            }
        } finally {
            // close 幂等；失败只影响句柄回收，不能覆盖主流程的异常/返回值。
            runCatching { source.close() }
        }
    }

    private suspend fun scanPages(source: PdfTextSource): PdfScan {
        val pageCount = source.pageCount
        if (pageCount <= 0) {
            return PdfScan(
                documents = emptyList(),
                pagesScanned = 0,
                pagesWithoutText = 0,
                truncated = false,
                warnings = listOf("PDF_EMPTY pageCount=" + pageCount),
            )
        }
        val pageLimit = minOf(pageCount, limits.maxPages)
        val documents = ArrayList<SearchDocumentInput>(minOf(pageLimit, 256))
        val warnings = ArrayList<String>(0)
        var pagesScanned = 0
        var pagesWithoutText = 0
        var truncated = pageCount > limits.maxPages
        var chars = 0
        for (pageIndex in 0 until pageLimit) {
            currentCoroutineContext().ensureActive()
            pagesScanned++
            val text = try {
                val page = source.page(pageIndex)
                if (page.hasTextLayer) normalizePdfText(page.text) else ""
            } catch (error: Throwable) {
                // PDFium 的异常会被 PdfTextSource 包一层，取消原因要看 cause 链；抛错了会
                // 让「用户切走界面」变成「这本书索引坏了一半」。
                val cancellation = error.cancellationCause()
                if (cancellation != null) throw cancellation
                warnings += "PDF_PAGE_FAILED page=" + pageIndex + " (" + error.javaClass.simpleName + ")"
                ""
            }
            if (text.isEmpty()) {
                pagesWithoutText++
                continue
            }
            val room = limits.maxChars - chars
            if (room <= 0) {
                truncated = true
                break
            }
            val body = if (text.length > room) {
                truncated = true
                safePrefix(text, room)
            } else {
                text
            }
            if (body.isEmpty()) continue
            documents += SearchDocumentInput(
                docType = DOC_TYPE,
                // 一页一条：locator 就是页码，搜索结果可以直接跳到该页。
                locator = ReaderLocator.Pdf(pageIndex).encode(),
                rawText = body,
            )
            chars += body.length
        }
        return PdfScan(
            documents = documents,
            pagesScanned = pagesScanned,
            pagesWithoutText = pagesWithoutText,
            truncated = truncated,
            warnings = warnings,
        )
    }

    private fun unavailableReason(reason: PdfTextFailureReason): SearchIndexUnavailableReason = when (reason) {
        PdfTextFailureReason.ENCRYPTED -> SearchIndexUnavailableReason.ENCRYPTED
        PdfTextFailureReason.OPEN_FAILED,
        PdfTextFailureReason.PAGE_COUNT_INVALID,
        -> SearchIndexUnavailableReason.SOURCE_UNREADABLE
    }

    private class PdfScan(
        val documents: List<SearchDocumentInput>,
        val pagesScanned: Int,
        val pagesWithoutText: Int,
        val truncated: Boolean,
        val warnings: List<String>,
    )

    companion object {
        /** search_documents.doc_type。 */
        const val DOC_TYPE = "pdf"

        /** 抽取/清洗/locator 规则版本；改动这些规则时 +1，强制全书重建。 */
        const val ALGORITHM_VERSION = 1
    }
}

/**
 * PDF 文本清洗：丢 NUL，折叠空白，CJK 之间的空格整段丢掉（保留 bigram 邻接）。
 *
 * 只处理空白与 NUL：不做全角/半角、长横线之类的「智能」替换——那属于分词层的职责，
 * 在这里改会让文档哈希随着清洗规则频繁失效。
 */
internal fun normalizePdfText(raw: String): String {
    if (raw.isEmpty()) return ""
    val builder = StringBuilder(raw.length)
    var pendingSpace = false
    for (char in raw) {
        if (char == '\u0000') continue
        if (char.isWhitespace()) {
            pendingSpace = true
            continue
        }
        if (pendingSpace && builder.isNotEmpty()) {
            val previous = builder[builder.length - 1]
            if (!(SearchTokenizer.isCjk(previous) && SearchTokenizer.isCjk(char))) {
                builder.append(' ')
            }
        }
        pendingSpace = false
        builder.append(char)
    }
    return builder.toString()
}

/** 按 UTF-16 码元截断，且不切开代理对。 */
internal fun safePrefix(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    var end = maxChars
    if (end < text.length &&
        end > 0 &&
        Character.isHighSurrogate(text[end - 1]) &&
        Character.isLowSurrogate(text[end])
    ) {
        end--
    }
    return text.substring(0, end)
}

/** 取异常链上的取消原因；[PdfTextSource] 会把原始异常包进 PdfTextSourceException。 */
private fun Throwable.cancellationCause(): CancellationException? {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        val cancellation = current as? CancellationException
        if (cancellation != null) return cancellation
        current = current.cause
        depth++
    }
    return null
}

private const val MAX_CAUSE_DEPTH = 8

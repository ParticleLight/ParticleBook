package app.particlebook.android.reader.search

import android.content.Context
import android.util.Log
import app.particlebook.android.data.LibraryRuntime
import app.particlebook.android.data.SearchIndexStore
import app.particlebook.android.reader.pdf.PdfiumAndroidTextSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 索引触发点（多格式）：导入完成、书架首载回填、或打开书时调用一次 [request]。
 *
 * 设计取舍：
 * - 进程级 SupervisorJob + Dispatchers.IO：不占主线程，也不随某个阅读界面退出而被取消；
 * - 同一本书 + 同一 docType 的并发请求合并（书架快速点开两次只跑一遍）；是否真的重建由
 *   checkpoint 决定，重复调用是廉价的；
 * - 串行闸门：索引写入是「删旧行 + 写正文 + 写 checkpoint」的整本事务，多本并发时每个事务
 *   都要抢 SQLite 的写锁；批量导入/书架连点会同时排进几十本，排队比并发便宜；
 * - 失败只写日志，绝不向上抛：索引是可重建的派生数据，不能影响阅读。
 *
 * 格式分发是这里唯一的格式知识：EPUB 走 [EpubSearchIndexer]，文本类（TXT / Markdown / FB2 /
 * HTML / MOBI / AZW3 / DOCX）走 [TextSearchIndexer] + 对应 [SearchDocumentSource]，
 * PDF 走 [PdfSearchIndexer] + PDFium 文本源。漫画没有文本层，不在分发里 —— 见 [SearchIndexFormat]。
 */
object SearchIndexing {
    private const val TAG = "PBIndexer"

    /** PDF 一页文本就够用；缓存越小，扫描大文件时峰值内存越低。 */
    private const val PDF_PAGE_CACHE = 1

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** "docType:bookId" -> 运行中标记；只用于去重，不放任何索引状态。 */
    private val inFlight = ConcurrentHashMap<String, Boolean>()

    private val gate = Semaphore(permits = 1)

    fun request(context: Context, bookId: Long, format: SearchIndexFormat, file: File) {
        if (bookId <= 0L) {
            Log.d(TAG, "skip index request for invalid book id " + bookId)
            return
        }
        val key = format.docType + ":" + bookId
        if (inFlight.putIfAbsent(key, true) != null) {
            Log.d(TAG, "index already running for " + key)
            return
        }
        val appContext = context.applicationContext
        scope.launch {
            gate.withPermit {
                try {
                    currentCoroutineContext().ensureActive()
                    val store = LibraryRuntime.searchIndexStore(appContext)
                    Log.i(TAG, describe(format, bookId, indexOne(appContext, store, format, bookId, file)))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Log.w(TAG, "index failed for " + format.label + " book " + bookId + "; reading is unaffected", error)
                } finally {
                    inFlight.remove(key)
                }
            }
        }
    }

    private suspend fun indexOne(
        context: Context,
        store: SearchIndexStore,
        format: SearchIndexFormat,
        bookId: Long,
        file: File,
    ): SearchIndexResult = when (format) {
        SearchIndexFormat.Epub -> summarize(EpubSearchIndexer(store).index(bookId, file))
        SearchIndexFormat.Txt ->
            TextSearchIndexer(store, PlainTextSearchDocumentSource(markdown = false)).index(bookId, file)
        SearchIndexFormat.Markdown ->
            TextSearchIndexer(store, PlainTextSearchDocumentSource(markdown = true)).index(bookId, file)
        SearchIndexFormat.Fb2 ->
            TextSearchIndexer(store, Fb2SearchDocumentSource).index(bookId, file)
        SearchIndexFormat.Html ->
            TextSearchIndexer(store, HtmlSearchDocumentSource).index(bookId, file)
        // MOBI / AZW3 / DOCX 与文本类同一条链路：解析器产出段落流，索引只认段落。
        // 解析器未接线时抛的是各自的 ParseException，会被 request() 的兜底 catch 记日志，不影响阅读。
        SearchIndexFormat.Mobi ->
            TextSearchIndexer(store, MobiSearchDocumentSource).index(bookId, file)
        SearchIndexFormat.Azw3 ->
            TextSearchIndexer(store, Azw3SearchDocumentSource).index(bookId, file)
        SearchIndexFormat.Docx ->
            TextSearchIndexer(store, DocxSearchDocumentSource).index(bookId, file)
        SearchIndexFormat.Pdf ->
            PdfSearchIndexer(store) { target ->
                PdfiumAndroidTextSource.open(context, target, password = null, cacheLimit = PDF_PAGE_CACHE)
            }.index(bookId, file)
    }

    /** EPUB 的结果类型带更多诊断字段；这里折算成通用结果，只为统一日志。 */
    private fun summarize(result: EpubIndexResult): SearchIndexResult = when (result) {
        is EpubIndexResult.Indexed -> SearchIndexResult.Indexed(
            bookId = result.bookId,
            docType = EpubSearchIndexer.DOC_TYPE,
            documentCount = result.documentCount,
            unitCount = result.spineEntryCount,
            skippedUnits = result.skippedEmptyChapters + result.skippedBrokenChapters,
            truncated = false,
            textHash = result.textHash,
            indexedAt = result.indexedAt,
            warnings = result.warnings,
        )

        is EpubIndexResult.Skipped -> SearchIndexResult.Skipped(
            bookId = result.bookId,
            docType = EpubSearchIndexer.DOC_TYPE,
            reason = when (result.reason) {
                EpubIndexSkipReason.SOURCE_UNCHANGED -> SearchIndexSkipReason.SOURCE_UNCHANGED
                EpubIndexSkipReason.TEXT_UNCHANGED -> SearchIndexSkipReason.TEXT_UNCHANGED
            },
            textHash = result.textHash,
            documentCount = result.documentCount,
            indexedAt = result.indexedAt,
        )
    }

    private fun describe(format: SearchIndexFormat, bookId: Long, result: SearchIndexResult): String {
        val prefix = format.label + " book " + bookId + ": "
        return when (result) {
            is SearchIndexResult.Indexed -> buildString {
                append(prefix).append("indexed docs=").append(result.documentCount)
                append(" units=").append(result.unitCount)
                append(" empty=").append(result.skippedUnits)
                if (result.truncated) append(" truncated=true")
                append(" hash=").append(result.textHash.take(12))
                if (result.warnings.isNotEmpty()) append(" warnings=").append(result.warnings.size)
            }

            is SearchIndexResult.Skipped -> prefix + "skipped reason=" + result.reason +
                " docs=" + result.documentCount +
                " hash=" + result.textHash.take(12)

            is SearchIndexResult.Unavailable -> buildString {
                append(prefix).append("unavailable reason=").append(result.reason.wire)
                result.detail?.let { append(" detail=").append(it) }
            }
        }
    }
}

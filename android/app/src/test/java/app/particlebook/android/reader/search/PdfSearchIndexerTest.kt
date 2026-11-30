package app.particlebook.android.reader.search

import app.particlebook.android.reader.ReaderLocator
import app.particlebook.android.reader.pdf.PdfBox
import app.particlebook.android.reader.pdf.PdfTextDocumentHandle
import app.particlebook.android.reader.pdf.PdfTextFailureReason
import app.particlebook.android.reader.pdf.PdfTextOpenResult
import app.particlebook.android.reader.pdf.PdfTextPageHandle
import app.particlebook.android.reader.pdf.PdfTextSource
import app.particlebook.android.reader.pdf.PdfTextTextHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PDF 索引器（纯 JVM，PDFium 用假句柄注入）。
 *
 * 重点不是「能不能抽字」，而是失败语义：加密/打开失败/扫描件都写成负缓存 checkpoint
 * 并返回 Unavailable，旧文档行必须被清掉（否则会把上次的页码当成本次的结果），
 * 句柄无论成功失败都要关，取消不能被当成「单页失败」吞掉。
 */
class PdfSearchIndexerTest {

    private val temp = ArrayList<File>()

    @After
    fun cleanup() {
        temp.forEach { it.delete() }
    }

    private fun pdfFile(body: String = "%PDF-1.4 test"): File {
        val file = File.createTempFile("pb-search-", "-doc.pdf")
        file.writeText(body)
        temp += file
        return file
    }

    private fun opener(document: FakeDocument): PdfSearchTextOpener =
        PdfSearchTextOpener { PdfTextSource.open({ document }, cacheLimit = 1) }

    private fun index(
        store: FakeSearchIndexStore,
        file: File,
        bookId: Long = 6L,
        limits: PdfIndexLimits = PdfIndexLimits(),
        opener: PdfSearchTextOpener,
        now: Long = 2_000L,
    ): SearchIndexResult = runBlocking {
        PdfSearchIndexer(store = store, clock = { now }, limits = limits, opener = opener).index(bookId, file)
    }

    private fun pageOf(locator: String): Int? =
        (ReaderLocator.decode(locator) as? ReaderLocator.Pdf)?.page

    private fun rowsByPage(store: FakeSearchIndexStore, bookId: Long) =
        store.rows(bookId, "pdf").sortedBy { pageOf(it.locator) ?: -1 }

    @Test
    fun indexesEveryPageWithPdfLocators() {
        val first = FakePage("第 一 章")
        val second = FakePage("Second   page\nnext line")
        val document = FakeDocument(listOf(first, second))
        val store = FakeSearchIndexStore()

        val result = index(store, pdfFile(), opener = opener(document)) as SearchIndexResult.Indexed

        assertEquals("pdf", result.docType)
        assertEquals(2, result.documentCount)
        assertEquals(2, result.unitCount)
        assertEquals(0, result.skippedUnits)
        assertFalse(result.truncated)
        val rows = rowsByPage(store, 6L)
        assertEquals(listOf("第一章", "Second page next line"), rows.map { it.rawText })
        assertEquals(listOf(0, 1), rows.map { pageOf(it.locator) })
        assertTrue("页码要能直接跳转", rows.all { ReaderLocator.decode(it.locator) is ReaderLocator.Pdf })
        assertTrue(document.closed)
        assertTrue("缓存页也要回收", first.closed && second.closed)
    }

    @Test
    fun countsTextlessPagesAsSkipped() {
        val document = FakeDocument(listOf(FakePage(""), FakePage("   "), FakePage("有字")))
        val store = FakeSearchIndexStore()

        val result = index(store, pdfFile(), opener = opener(document)) as SearchIndexResult.Indexed

        assertEquals(1, result.documentCount)
        assertEquals(3, result.unitCount)
        assertEquals(2, result.skippedUnits)
        assertEquals(listOf(2), rowsByPage(store, 6L).map { pageOf(it.locator) })
    }

    @Test
    fun encryptedPdfWritesNegativeCheckpointAndClearsOldRows() {
        val file = pdfFile("%PDF-1.4 version one")
        val store = FakeSearchIndexStore()
        val good = FakeDocument(listOf(FakePage("旧版正文")))
        index(store, file, opener = opener(good))
        assertEquals(1, store.rows(6L, "pdf").size)

        file.writeText("%PDF-1.4 version two, longer")
        var openCalls = 0
        val failing = PdfSearchTextOpener {
            openCalls++
            PdfTextOpenResult.Failure(PdfTextFailureReason.ENCRYPTED, "password required")
        }

        val first = index(store, file, opener = failing)

        assertTrue(first is SearchIndexResult.Unavailable)
        val unavailable = first as SearchIndexResult.Unavailable
        assertEquals(SearchIndexUnavailableReason.ENCRYPTED, unavailable.reason)
        assertEquals("password required", unavailable.detail)
        assertTrue("上次的页码不能留在库里", store.rows(6L, "pdf").isEmpty())
        val checkpoint = SearchIndexCheckpoint.decode(store.stateValue(SearchIndexCheckpoint.key("pdf", 6L)))
        assertEquals(SearchIndexUnavailableReason.ENCRYPTED, checkpoint!!.unavailable)
        assertEquals(0, checkpoint.documentCount)
        assertEquals(1, openCalls)

        val second = index(store, file, opener = failing)

        assertTrue(second is SearchIndexResult.Unavailable)
        val cached = second as SearchIndexResult.Unavailable
        assertEquals(SearchIndexUnavailableReason.ENCRYPTED, cached.reason)
        assertEquals("负缓存命中后不该再打开 PDFium", 1, openCalls)
        assertTrue(cached.detail.orEmpty().contains("cached checkpoint"))
    }

    @Test
    fun openFailureIsRecordedAsUnreadableSource() {
        val file = pdfFile()
        val store = FakeSearchIndexStore()
        val failing = PdfSearchTextOpener {
            PdfTextOpenResult.Failure(PdfTextFailureReason.OPEN_FAILED, "boom")
        }

        val result = index(store, file, opener = failing)

        assertTrue(result is SearchIndexResult.Unavailable)
        val unavailable = result as SearchIndexResult.Unavailable
        assertEquals(SearchIndexUnavailableReason.SOURCE_UNREADABLE, unavailable.reason)
        assertEquals("boom", unavailable.detail)
        val checkpoint = SearchIndexCheckpoint.decode(store.stateValue(SearchIndexCheckpoint.key("pdf", 6L)))
        assertEquals(SearchIndexUnavailableReason.SOURCE_UNREADABLE, checkpoint!!.unavailable)
    }

    @Test
    fun scannedPdfWithoutTextLayerIsUnavailable() {
        val document = FakeDocument(listOf(FakePage(""), FakePage(" \n ")))
        val store = FakeSearchIndexStore()

        val result = index(store, pdfFile(), opener = opener(document))

        assertTrue(result is SearchIndexResult.Unavailable)
        val unavailable = result as SearchIndexResult.Unavailable
        assertEquals(SearchIndexUnavailableReason.NO_TEXT, unavailable.reason)
        assertTrue(unavailable.detail.orEmpty().contains("no text layer"))
        assertTrue(store.rows(6L, "pdf").isEmpty())
        assertNotNull(
            SearchIndexCheckpoint.decode(store.stateValue(SearchIndexCheckpoint.key("pdf", 6L)))!!.unavailable,
        )
        assertTrue(document.closed)
    }

    @Test
    fun stopsAtPageLimitAndFlagsTruncation() {
        val pages = (0 until 5).map { FakePage("page " + it) }
        val document = FakeDocument(pages)
        val store = FakeSearchIndexStore()

        val result = index(
            store = store,
            file = pdfFile(),
            limits = PdfIndexLimits(maxPages = 2),
            opener = opener(document),
        ) as SearchIndexResult.Indexed

        assertEquals(2, result.documentCount)
        assertEquals(2, result.unitCount)
        assertTrue("页数被截断要报出来", result.truncated)
        assertEquals(listOf(0, 1), rowsByPage(store, 6L).map { pageOf(it.locator) })
    }

    @Test
    fun stopsAtCharacterLimitAndFlagsTruncation() {
        val document = FakeDocument(listOf(FakePage("abcdefghij")))
        val store = FakeSearchIndexStore()

        val result = index(
            store = store,
            file = pdfFile(),
            limits = PdfIndexLimits(maxChars = 5),
            opener = opener(document),
        ) as SearchIndexResult.Indexed

        assertEquals(1, result.documentCount)
        assertTrue(result.truncated)
        assertEquals("abcde", rowsByPage(store, 6L).single().rawText)
    }

    @Test
    fun brokenPageIsSkippedAndOthersSurvive() {
        val document = FakeDocument(listOf(null, FakePage("好页")))
        val store = FakeSearchIndexStore()

        val result = index(store, pdfFile(), opener = opener(document)) as SearchIndexResult.Indexed

        assertEquals(1, result.documentCount)
        assertEquals(1, result.skippedUnits)
        assertEquals(listOf(1), rowsByPage(store, 6L).map { pageOf(it.locator) })
        assertTrue(result.warnings.any { it.contains("PDF_PAGE_FAILED") && it.contains("page=0") })
        assertTrue(document.closed)
    }

    @Test
    fun cancellationFromPdfiumIsNotSwallowedAsPageFailure() {
        val document = FakeDocument(listOf(FakePage("第一页"), FakePage(null, PageFailure.CANCELLATION)))
        val store = FakeSearchIndexStore()

        val error = runCatching { index(store, pdfFile(), opener = opener(document)) }.exceptionOrNull()

        assertTrue(
            "取消必须原样抛出，不能被记成 PDF_PAGE_FAILED",
            error is CancellationException,
        )
        assertTrue("取消也要回收句柄", document.closed)
        assertTrue(store.rows(6L, "pdf").isEmpty())
        assertNull(store.stateValue(SearchIndexCheckpoint.key("pdf", 6L)))
    }

    @Test
    fun normalizationDropsCjkSpacingButKeepsLatinWords() {
        assertEquals("第一章", normalizePdfText("第 一 章"))
        assertEquals("Hello world", normalizePdfText("Hello \n world"))
        assertEquals("中文 English 中文", normalizePdfText("中文 English 中文"))
        assertEquals("中文 123", normalizePdfText("中文 123"))
        assertEquals("", normalizePdfText(" \u0000 \n"))
        assertEquals("", normalizePdfText(""))
    }

    @Test
    fun safePrefixNeverSplitsSurrogatePairs() {
        assertEquals("abc", safePrefix("abcdef", 3))
        assertEquals("", safePrefix("\uD83D\uDE00x", 1))
        assertEquals("\uD83D\uDE00", safePrefix("\uD83D\uDE00x", 2))
        assertEquals("abc", safePrefix("abc", 10))
        assertEquals("", safePrefix("abc", 0))
    }

    private enum class PageFailure { NONE, TEXT_PAGE, CANCELLATION }

    private class FakeText(private val body: String) : PdfTextTextHandle {
        var closed = false
            private set

        override val charCount: Int get() = body.length

        override fun charAt(index: Int): Char = body[index]

        override fun charBox(index: Int): PdfBox? = null

        override fun text(): String = body

        override fun close() {
            closed = true
        }
    }

    private class FakePage(
        private val body: String?,
        private val failure: PageFailure = PageFailure.NONE,
    ) : PdfTextPageHandle {
        var closed = false
            private set

        override val widthPoints: Int = 612
        override val heightPoints: Int = 792
        override val cropBox: PdfBox? = null
        override val rotationDegrees: Int = 0

        override fun openTextPage(): PdfTextTextHandle = when (failure) {
            PageFailure.NONE -> FakeText(body.orEmpty())
            PageFailure.TEXT_PAGE -> throw IllegalStateException("no text layer")
            PageFailure.CANCELLATION -> throw CancellationException("reader left the screen")
        }

        override fun close() {
            closed = true
        }
    }

    private class FakeDocument(private val pages: List<FakePage?>) : PdfTextDocumentHandle {
        var closed = false
            private set

        override val pageCount: Int get() = pages.size

        override fun openPage(pageIndex: Int): PdfTextPageHandle =
            pages.getOrNull(pageIndex) ?: throw IllegalStateException("broken page " + pageIndex)

        override fun close() {
            closed = true
        }
    }
}

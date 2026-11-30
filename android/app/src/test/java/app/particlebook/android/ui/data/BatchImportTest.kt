package app.particlebook.android.ui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批量导入的汇总契约（纯 JVM，不需要设备/Compose）。
 *
 * 覆盖 FEATURE-GAPS 第 5 节要求的四类批次：全成功、部分重复、部分失败、空列表；
 * 以及「只有全部成功且新增恰好 1 本 PDF 才自动打开」这条唯一自动打开规则。
 */
class BatchImportTest {

    private fun book(
        id: Long,
        format: BookFormat = BookFormat.Epub,
        title: String = "book-" + id,
    ) = Book(
        id = id,
        title = title,
        author = "作者" + id,
        format = format,
        filePath = "/tmp/book-" + id + "." + format.raw,
        fileSize = 1024L * id,
    )

    private fun added(id: Long, format: BookFormat = BookFormat.Epub, title: String = "book-" + id) =
        BatchImportItem.Added(book(id, format, title))

    private fun duplicate(id: Long, format: BookFormat = BookFormat.Epub, title: String = "book-" + id) =
        BatchImportItem.Duplicate(book(id, format, title))

    private fun failed(name: String, reason: String = "复制失败") = BatchImportItem.Failed(name, reason)

    // ------------------------------------------------------------------ 空列表

    @Test
    fun cancelledPickerProducesSilentEmptySummary() {
        val summary = summarizeBatchImport(emptyList())

        assertTrue(summary.isEmpty)
        assertEquals(0, summary.totalCount)
        assertNull("取消选择不能弹提示", summary.message())
        assertNull(summary.autoOpenBook)
        assertEquals("", summary.failureDetail())
    }

    // ------------------------------------------------------------------ 全成功

    @Test
    fun allNewBooksAreCountedAndNothingOpensForMultiFileBatches() {
        val summary = summarizeBatchImport(listOf(added(2), added(3, BookFormat.Pdf)))

        assertEquals(2, summary.addedCount)
        assertEquals(0, summary.duplicateCount)
        assertEquals(0, summary.failureCount)
        assertNull("批量导入不能连续弹阅读器", summary.autoOpenBook)
        assertEquals("新增 2 · 已在书架 0 · 失败 0", summary.message())
    }

    @Test
    fun singleNewPdfOpensReader() {
        val summary = summarizeBatchImport(listOf(added(7, BookFormat.Pdf, title = "论文")))

        assertEquals(7L, summary.autoOpenBook?.id)
        assertEquals("已导入《论文》", summary.message())
    }

    @Test
    fun singleNewEpubOnlyAnnouncesImport() {
        val summary = summarizeBatchImport(listOf(added(4, BookFormat.Epub, title = "三体")))

        assertNull("EPUB 仍按旧行为只提示、留在书架", summary.autoOpenBook)
        assertEquals("已导入《三体》", summary.message())
    }

    // ------------------------------------------------------------------ 部分重复

    @Test
    fun singleDuplicateKeepsLegacyMessageAndDoesNotOpen() {
        val summary = summarizeBatchImport(listOf(duplicate(9, BookFormat.Pdf, title = "旧论文")))

        assertEquals(0, summary.addedCount)
        assertEquals(1, summary.duplicateCount)
        assertNull(summary.autoOpenBook)
        assertEquals("已在书架：《旧论文》", summary.message())
    }

    @Test
    fun mixedBatchReportsAllThreeCounts() {
        val summary = summarizeBatchImport(
            listOf(added(1), duplicate(1, title = "重复书"), added(2, BookFormat.Pdf)),
        )

        assertEquals(2, summary.addedCount)
        assertEquals(1, summary.duplicateCount)
        assertEquals(0, summary.failureCount)
        assertNull("有重复就不算「全部成功」", summary.autoOpenBook)
        assertEquals("新增 2 · 已在书架 1 · 失败 0", summary.message())
    }

    @Test
    fun allDuplicatesStillReportACountableSummary() {
        val summary = summarizeBatchImport(listOf(duplicate(1), duplicate(2, BookFormat.Pdf)))

        assertEquals("新增 0 · 已在书架 2 · 失败 0", summary.message())
        assertNull(summary.autoOpenBook)
    }

    // ------------------------------------------------------------------ 部分失败

    @Test
    fun failureSuppressesAutoOpenEvenForSingleNewPdf() {
        val summary = summarizeBatchImport(
            listOf(added(5, BookFormat.Pdf), failed("坏书.epub", "文件损坏")),
        )

        assertEquals(1, summary.failureCount)
        assertNull("任一失败都不能自动打开", summary.autoOpenBook)
        assertEquals(
            "新增 1 · 已在书架 0 · 失败 1：坏书.epub（文件损坏）",
            summary.message(),
        )
    }

    @Test
    fun failuresListOnlyFirstThreeNamesAndCountTheRest() {
        val summary = summarizeBatchImport(
            listOf(
                failed("a.epub", "无法读取"),
                failed("b.pdf", "复制失败"),
                failed("c.txt", "不支持"),
                failed("d.fb2", "登记失败"),
                failed("e.html", "超时"),
            ),
        )

        val detail = summary.failureDetail()
        assertTrue(
            "前 3 个要带文件名",
            detail.contains("a.epub") && detail.contains("b.pdf") && detail.contains("c.txt"),
        )
        assertTrue(
            "前 3 个要带原因",
            detail.contains("无法读取") && detail.contains("复制失败") && detail.contains("不支持"),
        )
        assertFalse("第 4 个之后只报个数", detail.contains("d.fb2") || detail.contains("e.html"))
        assertTrue(detail.endsWith("另有 2 个失败"))

        val message = summary.message()
        assertTrue(message!!.startsWith("新增 0 · 已在书架 0 · 失败 5："))
        assertTrue(message.endsWith(detail))
    }

    @Test
    fun failureDetailHonoursCustomLimitAndDegenerateLimit() {
        val summary = summarizeBatchImport(listOf(failed("a.epub"), failed("b.epub")))

        // 自定义上限只裁列表，仍要报「还有几个没列出」，否则用户会以为只有一个失败。
        assertEquals("a.epub（复制失败）；另有 1 个失败", summary.failureDetail(maxFailures = 1))
        assertEquals("", summary.failureDetail(maxFailures = 0))
        assertEquals("", summary.failureDetail(maxFailures = -1))
        assertEquals(3, BatchImportSummary.DEFAULT_FAILURE_LINES)
    }

    // ------------------------------------------------------------------ 顺序与不可变

    @Test
    fun summaryPreservesSelectionOrder() {
        val summary = summarizeBatchImport(
            listOf(added(3), failed("x.epub"), added(1, BookFormat.Pdf), duplicate(8)),
        )

        assertEquals(listOf(3L, 1L), summary.added.map { it.id })
        assertEquals(listOf("x.epub"), summary.failures.map { it.fileName })
        assertEquals(listOf(8L), summary.duplicates.map { it.id })
        assertEquals(4, summary.totalCount)
    }
}

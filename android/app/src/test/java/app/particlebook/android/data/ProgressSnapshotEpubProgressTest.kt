package app.particlebook.android.data

import app.particlebook.android.reader.ReaderLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EPUB 全书进度的快照语义：只有显式、有限、0..1 的 bookFraction 才算全书位置。
 * 旧 page/total 仍是章内位置，不能反推整本；TEXT/PDF 保持原页码数学。
 */
class ProgressSnapshotEpubProgressTest {

    private fun epub(
        page: Int? = 0,
        totalPages: Int? = 10,
        bookFraction: Double? = null,
        locator: String = ReaderLocator.Epub("chapter.xhtml", blockIndex = 0).encode(),
    ) = ProgressSnapshot(
        bookId = 1L,
        locatorJson = locator,
        page = page,
        totalPages = totalPages,
        bookFraction = bookFraction,
    )

    @Test
    fun validFractionDrivesLabelFractionAndCompletion() {
        val half = epub(bookFraction = 0.5)
        assertEquals("已读 50%", half.percentLabel())
        assertEquals(50, half.wholePercent())
        assertEquals(0.5, half.fraction()!!.toDouble(), 1e-9)
        assertFalse(half.isFinished())

        val complete = epub(bookFraction = 1.0)
        assertEquals("已读 100%", complete.percentLabel())
        assertEquals(100, complete.wholePercent())
        assertEquals(1.0, complete.fraction()!!.toDouble(), 1e-9)
        assertTrue(complete.isFinished())
    }

    @Test
    fun zeroFractionIsARealPositionButNotFinished() {
        val snapshot = epub(bookFraction = 0.0)
        assertEquals("已读 0%", snapshot.percentLabel())
        assertEquals(0, snapshot.wholePercent())
        assertEquals(0.0, snapshot.fraction()!!.toDouble(), 1e-9)
        assertFalse(snapshot.isFinished())
    }

    @Test
    fun absentOrInvalidFractionIsUnknownInsteadOfGuessed() {
        val invalid = listOf<Double?>(
            null,
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
            -0.001,
            1.000_001,
        )
        invalid.forEach { value ->
            val snapshot = epub(page = 9, totalPages = 10, bookFraction = value)
            assertEquals(value.toString(), "阅读中", snapshot.percentLabel())
            assertNull(value.toString(), snapshot.wholePercent())
            assertNull(value.toString(), snapshot.fraction())
            assertFalse(value.toString(), snapshot.isFinished())
            // 章内位置仍可用于恢复；未知的只是全书比例。
            assertEquals(9, snapshot.savedPage())
        }
    }

    @Test
    fun legacyMigrationJsonEpubDoesNotInferFractionFromPageTotals() {
        val snapshot = epub(
            page = 9,
            totalPages = 10,
            locator = "{\"kind\":\"epub\",\"page\":9,\"total\":10}",
        )
        assertEquals("阅读中", snapshot.percentLabel())
        assertNull(snapshot.fraction())
        assertNull(snapshot.wholePercent())
        assertFalse(snapshot.isFinished())
        assertTrue(snapshot.hasProgress())
    }

    @Test
    fun malformedEpubPrefixStaysEpubWithoutGuessing() {
        val snapshot = epub(
            page = 9,
            totalPages = 10,
            locator = "v1|epub|bad",
        )
        assertNull(snapshot.locator())
        assertEquals("阅读中", snapshot.percentLabel())
        assertNull(snapshot.fraction())
        assertFalse(snapshot.isFinished())
        assertTrue(snapshot.hasProgress())
    }

    @Test
    fun singlePageChapterIsARealReadingPosition() {
        val unknown = epub(page = 0, totalPages = 1)
        assertTrue(unknown.hasProgress())
        assertEquals(0, unknown.savedPage())
        assertEquals("阅读中", unknown.percentLabel())

        val complete = epub(page = 0, totalPages = 1, bookFraction = 1.0)
        assertTrue(complete.hasProgress())
        assertTrue(complete.isFinished())
        assertEquals("已读 100%", complete.percentLabel())
    }

    @Test
    fun nearCompleteFractionIsNotFinished() {
        val snapshot = epub(bookFraction = Math.nextDown(1.0))
        assertEquals("已读 99%", snapshot.percentLabel())
        // The legacy Float view must not round a non-terminal position up to a full bar.
        assertEquals(Math.nextDown(1.0f).toDouble(), snapshot.fraction()!!.toDouble(), 0.0)
        assertFalse(snapshot.isFinished())
    }

    @Test
    fun textAndPdfKeepLegacyMathAndIgnoreStrayFraction() {
        val pdf = ProgressSnapshot(
            bookId = 1L,
            locatorJson = ReaderLocator.Pdf(page = 0).encode(),
            page = 0,
            totalPages = 100,
            bookFraction = 0.5,
        )
        assertEquals("已读 1%", pdf.percentLabel())
        assertEquals(0.01, pdf.fraction()!!.toDouble(), 1e-4)
        assertFalse(pdf.isFinished())
        assertNull(pdf.wholePercent())

        val text = ProgressSnapshot(
            bookId = 2L,
            locatorJson = ReaderLocator.Text(offset = 0, length = 0).encode(),
            page = 99,
            totalPages = 100,
        )
        assertEquals("已读 100%", text.percentLabel())
        assertTrue(text.isFinished())
    }

    @Test
    fun bookFractionRoundTripsThroughProgressRow() {
        val snapshot = epub(page = 3, totalPages = 10, bookFraction = 0.25)
        val row = snapshot.toRow()
        assertEquals(0.25, row.bookFraction!!, 0.0)
        assertEquals(0.25, ProgressSnapshot.fromRow(row).bookFraction!!, 0.0)
        assertNull(ProgressSnapshot.fromRow(ProgressRow(bookId = 2L)).bookFraction)
    }
}

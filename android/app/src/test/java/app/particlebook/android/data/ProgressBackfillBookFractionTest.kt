package app.particlebook.android.data

import app.particlebook.android.reader.ReaderLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ProgressBackfill.merge 的全书比例继承边界。
 *
 * 这里只调用真实 merge，不复制合并实现：已有 EPUB 位置带合法 bookFraction 时，
 * 较新的 legacy 回填只有落在同一 locator/page/total 才允许继承；位置不同或旧比例非法时
 * 必须归 null，不会把别的页的比例带过来。
 */
class ProgressBackfillBookFractionTest {

    private val chapter = ReaderLocator.Epub(
        chapterHref = "OEBPS/chapter.xhtml",
        blockIndex = 2,
        charOffset = 4,
        length = 9,
    )
    private val locator = chapter.encode()

    @Test
    fun newerLegacyAtSameEpubPositionKeepsExistingBookFraction() {
        val existing = ProgressSnapshot(
            bookId = 1L,
            locatorJson = locator,
            page = 2,
            totalPages = 10,
            updatedAt = 100L,
            bookFraction = 0.5,
        )

        val result = ProgressBackfill.merge(
            db = mapOf(1L to existing),
            legacy = listOf(
                LegacyProgress(
                    bookId = 1L,
                    page = 2,
                    totalPages = 10,
                    lastReadAt = 200L,
                    locatorRaw = locator,
                ),
            ),
            formatOf = { "epub" },
        )

        val merged = result.merged.getValue(1L)
        assertEquals(200L, merged.updatedAt)
        assertEquals(2, merged.page!!)
        assertEquals(10, merged.totalPages!!)
        assertEquals(locator, merged.locatorJson)
        assertEquals(0.5, merged.bookFraction!!, 0.0)
        assertEquals(0.5, result.toSave.single().bookFraction!!, 0.0)
        assertEquals(0, result.conflicts)
        assertEquals(0, result.missingBooks)
    }

    @Test
    fun newerLegacyAtDifferentEpubPositionDropsBookFraction() {
        val differentLocator = ReaderLocator.Epub(
            chapterHref = "OEBPS/other.xhtml",
            blockIndex = 2,
            charOffset = 4,
            length = 9,
        ).encode()
        val sameLocator = locator
        val existingLocator = ProgressSnapshot(
            bookId = 1L,
            locatorJson = locator,
            page = 2,
            totalPages = 10,
            updatedAt = 100L,
            bookFraction = 0.5,
        )
        val existingPage = ProgressSnapshot(
            bookId = 2L,
            locatorJson = sameLocator,
            page = 2,
            totalPages = 10,
            updatedAt = 100L,
            bookFraction = 0.5,
        )

        val result = ProgressBackfill.merge(
            db = mapOf(1L to existingLocator, 2L to existingPage),
            legacy = listOf(
                LegacyProgress(
                    bookId = 1L,
                    page = 2,
                    totalPages = 10,
                    lastReadAt = 200L,
                    locatorRaw = differentLocator,
                ),
                LegacyProgress(
                    bookId = 2L,
                    page = 3,
                    totalPages = 10,
                    lastReadAt = 200L,
                    locatorRaw = sameLocator,
                ),
            ),
            formatOf = { "epub" },
        )

        assertNull(result.merged.getValue(1L).bookFraction)
        assertEquals(3, result.merged.getValue(2L).page!!)
        assertNull(result.merged.getValue(2L).bookFraction)
        assertTrue(result.toSave.all { it.bookFraction == null })
        assertEquals(2, result.toSave.size)
        assertEquals(0, result.conflicts)
        assertEquals(0, result.missingBooks)
    }

    @Test
    fun invalidExistingBookFractionIsNotPropagated() {
        val existing = ProgressSnapshot(
            bookId = 1L,
            locatorJson = locator,
            page = 2,
            totalPages = 10,
            updatedAt = 100L,
            bookFraction = 1.25,
        )

        val result = ProgressBackfill.merge(
            db = mapOf(1L to existing),
            legacy = listOf(
                LegacyProgress(
                    bookId = 1L,
                    page = 2,
                    totalPages = 10,
                    lastReadAt = 200L,
                    locatorRaw = locator,
                ),
            ),
            formatOf = { "epub" },
        )

        val merged = result.merged.getValue(1L)
        assertEquals(200L, merged.updatedAt)
        assertNull(merged.bookFraction)
        assertNull(result.toSave.single().bookFraction)
        assertEquals(0, result.conflicts)
        assertEquals(0, result.missingBooks)
    }
}
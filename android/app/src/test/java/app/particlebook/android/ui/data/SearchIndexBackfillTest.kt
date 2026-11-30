package app.particlebook.android.ui.data

import app.particlebook.android.data.IndexStateRow
import app.particlebook.android.data.SearchIndexBatch
import app.particlebook.android.data.SearchIndexStore
import app.particlebook.android.reader.search.SearchIndexFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多格式全文索引的回填计划（纯 JVM）。
 *
 * 契约：
 * - 只挑 [SearchIndexFormat] 里有的格式（枚举成员 == 有生产索引器）、id > 0、filePath 非空的书；
 * - checkpoint 按「书 + docType」判定，与索引器写入侧同键；
 * - 顺序与书架一致，同一 id 只出现一次；不支持的格式不查 checkpoint（不做无意义 IO）。
 */
class SearchIndexBackfillTest {

    private fun book(
        id: Long,
        format: BookFormat = BookFormat.Epub,
        filePath: String = "/tmp/book-" + id + "." + format.raw,
    ) = Book(
        id = id,
        title = "book-" + id,
        author = null,
        format = format,
        filePath = filePath,
        fileSize = 1024L * id,
    )

    private fun planIds(
        books: List<Book>,
        indexed: Set<Pair<SearchIndexFormat, Long>> = emptySet(),
    ): List<Long> = SearchIndexBackfill.plan(books) { format, id -> (format to id) in indexed }.map { it.id }

    @Test
    fun planSelectsEveryFormatWithAProductionIndexer() {
        val shelf = listOf(
            book(1, BookFormat.Epub),
            book(2, BookFormat.Pdf),
            book(3, BookFormat.Text),
            book(4, BookFormat.Fb2),
            book(5, BookFormat.Html),
            book(6, BookFormat.Markdown),
            book(7, BookFormat.Unsupported),
            book(8, BookFormat.Mobi),
            book(9, BookFormat.Azw3),
            book(10, BookFormat.Docx),
            book(11, BookFormat.Cbz),
            book(12, BookFormat.Cbr),
        )

        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L, 8L, 9L, 10L), planIds(shelf))
    }

    @Test
    fun planSkipsComicsBecauseTheyHaveNoTextLayer() {
        val queried = ArrayList<Pair<SearchIndexFormat, Long>>()
        val shelf = listOf(book(1, BookFormat.Cbz), book(2, BookFormat.Cbr), book(3, BookFormat.Docx))

        SearchIndexBackfill.plan(shelf) { format, id ->
            queried += format to id
            false
        }

        // 漫画只有页图像：不排索引，也不白查一次 checkpoint。
        assertEquals(listOf(SearchIndexFormat.Docx to 3L), queried)
    }

    @Test
    fun planSkipsBooksThatAlreadyHaveTheirOwnCheckpoint() {
        val shelf = listOf(book(1, BookFormat.Pdf), book(2, BookFormat.Text), book(3, BookFormat.Epub))

        assertEquals(
            listOf(3L),
            planIds(shelf, setOf(SearchIndexFormat.Pdf to 1L, SearchIndexFormat.Txt to 2L)),
        )
    }

    @Test
    fun planIgnoresInvalidIdsBlankPathsAndRepeatedIds() {
        val shelf = listOf(book(0), book(-3), book(4, filePath = " "), book(5), book(5), book(6))

        assertEquals(listOf(5L, 6L), planIds(shelf))
    }

    @Test
    fun planDoesNotQueryCheckpointsForUnsupportedBooks() {
        val queried = ArrayList<Pair<SearchIndexFormat, Long>>()
        val shelf = listOf(book(1, BookFormat.Unsupported), book(2, BookFormat.Pdf), book(3, BookFormat.Html))

        SearchIndexBackfill.plan(shelf) { format, id ->
            queried += format to id
            false
        }

        assertEquals(listOf(SearchIndexFormat.Pdf to 2L, SearchIndexFormat.Html to 3L), queried)
    }

    @Test
    fun checkpointKeyIsScopedByDocTypeAndBook() {
        // 键必须与索引器写入的键是同一行，否则每本书都会被判成「未索引」。
        assertEquals("index:epub:9", SearchIndexBackfill.checkpointKey(SearchIndexFormat.Epub, 9))
        assertEquals("index:pdf:9", SearchIndexBackfill.checkpointKey(SearchIndexFormat.Pdf, 9))
        assertEquals("index:fb2:9", SearchIndexBackfill.checkpointKey(SearchIndexFormat.Fb2, 9))
        assertEquals("index:html:9", SearchIndexBackfill.checkpointKey(SearchIndexFormat.Html, 9))
        // TXT 与 Markdown 共用一个 docType：任一格式建过索引，另一个也不必再排。
        assertEquals(
            SearchIndexBackfill.checkpointKey(SearchIndexFormat.Txt, 9),
            SearchIndexBackfill.checkpointKey(SearchIndexFormat.Markdown, 9),
        )
        assertEquals("index:text:9", SearchIndexBackfill.checkpointKey(SearchIndexFormat.Txt, 9))
    }

    @Test
    fun isIndexedReadsTheBookCheckpointRow() {
        val store = FakeSearchIndexStore()

        assertFalse(SearchIndexBackfill.isIndexed(store, SearchIndexFormat.Pdf, 11))
        assertEquals(listOf("index:pdf:11"), store.queriedKeys)

        store.states["index:pdf:11"] = IndexStateRow(key = "index:pdf:11", value = "v1;algorithm=1")

        assertTrue(SearchIndexBackfill.isIndexed(store, SearchIndexFormat.Pdf, 11))
    }

    @Test
    fun planWithStoreUsesTheRealCheckpointRows() {
        val store = FakeSearchIndexStore()
        store.states["index:text:2"] = IndexStateRow(key = "index:text:2", value = "v1;algorithm=1")
        val shelf = listOf(book(1, BookFormat.Pdf), book(2, BookFormat.Text), book(3, BookFormat.Markdown))

        // TXT 与 Markdown 共用 text 的 checkpoint 键：2 号已建过索引被跳过，3 号仍要排一次。
        assertEquals(listOf(1L, 3L), SearchIndexBackfill.plan(shelf, store).map { it.id })
    }

    /** 只实现读口：回填只查 index_state，写口用不到但也必须满足接口。 */
    private class FakeSearchIndexStore : SearchIndexStore {
        val states = HashMap<String, IndexStateRow>()
        val queriedKeys = ArrayList<String>()

        override fun indexState(key: String): IndexStateRow? {
            queriedKeys += key
            return states[key]
        }

        override fun putIndexState(rows: List<IndexStateRow>) = Unit

        override fun replaceIndex(batch: SearchIndexBatch) = Unit
    }
}

package app.particlebook.android.ui.data

import app.particlebook.android.data.IndexStateRow
import app.particlebook.android.data.SearchIndexBatch
import app.particlebook.android.data.SearchIndexKeys
import app.particlebook.android.data.SearchIndexStore
import app.particlebook.android.reader.search.EpubSearchIndexer
import app.particlebook.android.reader.search.SearchIndexFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回填门禁的算法号语义（纯 JVM）。
 *
 * 背景：AppRoot 的两条触发路径（导入后 requestIndexIfNeeded、书架回填 plan）都只问
 * [SearchIndexBackfill.isIndexed]，所以门禁一旦只判「行存在」，提升索引器算法号对已导入的书
 * 就是静默无效的。这里的契约：
 * - 没有行 → 排队；
 * - 正向行 + 当前算法号 → 跳过；
 * - 正向行 + 旧/异算法号 → 排队（真正要不要重建由索引器按 size/mtime/hash 再判）；
 * - 负缓存（加密 / 无文本层 / 打开失败）→ 跳过，不因算法号升级被无限重试；
 * - 解不开的旧编码/半截行 → 跳过，维持改造前的行为，避免一次升级把整架书重扫。
 *
 * 用例里的 checkpoint 值按 index_state 的线上格式手写（v1;algorithm=…），不引用
 * reader/search 的 internal 编码类：值本身是已落库的兼容契约，值得单独钉住。
 */
class SearchIndexBackfillAlgorithmTest {

    private fun book(id: Long, format: BookFormat = BookFormat.Text) = Book(
        id = id,
        title = "book-" + id,
        author = null,
        format = format,
        filePath = "/tmp/book-" + id + "." + format.raw,
        fileSize = 1024L * id,
    )

    /** index_state 里的书级 checkpoint 值；[unavailableWire] 非空即负缓存（no_text / encrypted / source_unreadable）。 */
    private fun checkpointValue(algorithm: Int, unavailableWire: String? = null): String {
        val base = "v1;algorithm=" + algorithm +
            ";hash=" + "a".repeat(64) +
            ";indexed_at=1700000000000" +
            ";spine=3" +
            ";docs=2" +
            ";size=4096" +
            ";mtime=1700000000000"
        return if (unavailableWire == null) base else base + ";unavailable=" + unavailableWire
    }

    private fun key(format: SearchIndexFormat, id: Long): String =
        SearchIndexKeys.bookCheckpoint(format.docType, id)

    private fun put(store: RecordingStore, format: SearchIndexFormat, id: Long, raw: String) {
        val rowKey = key(format, id)
        store.states[rowKey] = IndexStateRow(key = rowKey, value = raw)
    }

    @Test
    fun absentCheckpointQueuesTheBookWithOneReadPerCandidate() {
        val store = RecordingStore()
        val shelf = listOf(book(41, BookFormat.Text), book(42, BookFormat.Html))

        assertEquals(listOf(41L, 42L), SearchIndexBackfill.plan(shelf, store).map { it.id })
        assertEquals(listOf("index:text:41", "index:html:42"), store.queriedKeys)
        // 回填只读 checkpoint：不写库、不 stat 文件、不算 hash。
        assertEquals(0, store.writes)
    }

    @Test
    fun currentAlgorithmCheckpointIsSkipped() {
        val store = RecordingStore()
        put(store, SearchIndexFormat.Pdf, 51, checkpointValue(SearchIndexFormat.Pdf.algorithmVersion))

        assertTrue(SearchIndexBackfill.isIndexed(store, SearchIndexFormat.Pdf, 51))
        assertTrue(SearchIndexBackfill.plan(listOf(book(51, BookFormat.Pdf)), store).isEmpty())
    }

    @Test
    fun staleAlgorithmPositiveCheckpointIsQueuedAgain() {
        val store = RecordingStore()
        // 当前算法号是 1，「旧版本」只会在版本提升之后出现；用 current + 1 模拟那次提升。
        put(store, SearchIndexFormat.Txt, 52, checkpointValue(SearchIndexFormat.Txt.algorithmVersion))
        val bumped = SearchIndexFormat.Txt.algorithmVersion + 1

        // 按今天的版本：算数。
        assertTrue(SearchIndexBackfill.isIndexed(store, SearchIndexFormat.Txt, 52))
        // 版本提升后：同一行不再算数，回填会重新排一次队。
        assertFalse(SearchIndexBackfill.isIndexed(store, SearchIndexFormat.Txt, 52, bumped))
        assertEquals(
            listOf(52L),
            SearchIndexBackfill.plan(listOf(book(52, BookFormat.Text))) { format, id ->
                SearchIndexBackfill.isIndexed(store, format, id, bumped)
            }.map { it.id },
        )
    }

    @Test
    fun negativeCacheIsNotRetriedAfterAnAlgorithmBump() {
        val store = RecordingStore()
        put(
            store,
            SearchIndexFormat.Pdf,
            53,
            checkpointValue(SearchIndexFormat.Pdf.algorithmVersion, unavailableWire = "no_text"),
        )
        val bumped = SearchIndexFormat.Pdf.algorithmVersion + 1

        assertTrue(SearchIndexBackfill.isIndexed(store, SearchIndexFormat.Pdf, 53, bumped))
        assertTrue(
            SearchIndexBackfill.plan(listOf(book(53, BookFormat.Pdf))) { format, id ->
                SearchIndexBackfill.isIndexed(store, format, id, bumped)
            }.isEmpty(),
        )
        // 判定不写库：负缓存不因一次回填被刷成新算法号。
        assertEquals(0, store.writes)
    }

    @Test
    fun undecodableLegacyRowKeepsTheBookSkipped() {
        val store = RecordingStore()
        // 改造前「有行就算建过」的形态：不解码的半截值（SearchIndexBackfillTest 也钉了这条）。
        put(store, SearchIndexFormat.Html, 54, "v1;algorithm=1")

        assertTrue(SearchIndexBackfill.isIndexed(store, SearchIndexFormat.Html, 54))
        assertTrue(SearchIndexBackfill.plan(listOf(book(54, BookFormat.Html)), store).isEmpty())
    }

    @Test
    fun planMixesFreshStaleNegativeAndMissingRowsInShelfOrder() {
        val store = RecordingStore()
        put(store, SearchIndexFormat.Txt, 61, checkpointValue(SearchIndexFormat.Txt.algorithmVersion))
        // 正向行但算法号不一致（模拟由另一版本索引器写入）。
        put(store, SearchIndexFormat.Pdf, 62, checkpointValue(SearchIndexFormat.Pdf.algorithmVersion + 1))
        put(
            store,
            SearchIndexFormat.Fb2,
            63,
            checkpointValue(SearchIndexFormat.Fb2.algorithmVersion, unavailableWire = "encrypted"),
        )
        val shelf = listOf(
            book(61, BookFormat.Text),
            book(62, BookFormat.Pdf),
            book(63, BookFormat.Fb2),
            book(64, BookFormat.Html),
        )

        // 61 当前版本 → 跳过；62 版本不一致的正向行 → 排队；63 负缓存 → 跳过；64 无行 → 排队。
        assertEquals(listOf(62L, 64L), SearchIndexBackfill.plan(shelf, store).map { it.id })
    }

    @Test
    fun formatAlgorithmVersionsTrackTheirIndexers() {
        assertEquals(EpubSearchIndexer.ALGORITHM_VERSION, SearchIndexFormat.Epub.algorithmVersion)
        // 文本类格式共用一个索引器算法号；TXT 与 Markdown 还共用一个 docType/checkpoint。
        assertEquals(SearchIndexFormat.Txt.algorithmVersion, SearchIndexFormat.Markdown.algorithmVersion)
        assertEquals(SearchIndexFormat.Txt.algorithmVersion, SearchIndexFormat.Fb2.algorithmVersion)
        assertEquals(SearchIndexFormat.Txt.algorithmVersion, SearchIndexFormat.Html.algorithmVersion)
    }

    /** 只读口有意义；写口用来断言「回填从不写库」。 */
    private class RecordingStore : SearchIndexStore {
        val states = HashMap<String, IndexStateRow>()
        val queriedKeys = ArrayList<String>()
        var writes = 0
            private set

        override fun indexState(key: String): IndexStateRow? {
            queriedKeys += key
            return states[key]
        }

        override fun putIndexState(rows: List<IndexStateRow>) {
            writes++
        }

        override fun replaceIndex(batch: SearchIndexBatch) {
            writes++
        }
    }
}

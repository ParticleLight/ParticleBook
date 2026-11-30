package app.particlebook.android.ui.data

import app.particlebook.android.data.SearchIndexKeys
import app.particlebook.android.data.SearchIndexStore
import app.particlebook.android.reader.search.EpubSearchIndexer
import app.particlebook.android.reader.search.SearchIndexCheckpoint
import app.particlebook.android.reader.search.SearchIndexFormat

/**
 * 全文索引的回填计划（多格式）。
 *
 * 索引器是「导入后 / 打开书时」建索引，于是导入后没打开过的书搜不到。这里把
 * 「哪些书需要补一次索引请求」的判断抽成纯函数：输入书架快照与 checkpoint 查询接口，
 * 输出待请求的书；不读文件、不碰 UI、不开协程。
 *
 * 判定口径（与索引器写入侧一致）：
 * - 只处理 [SearchIndexFormat] 里有的格式：枚举成员 == 有生产索引器，docx/mobi 之类
 *   不在这里出现，也就不需要额外白名单；
 * - 只处理 id > 0 且 filePath 非空的书：id 是索引表的主键，非正数连 checkpoint 键都拼不出来；
 * - checkpoint 仍然「算数」才跳过：没有行、算法号与当前索引器不一致的正向行都要排队，
 *   索引器被调用后还会按文件 size/mtime 再判一次；解不开的旧行与负缓存（加密 / 没文字）
 *   维持跳过，既避免升级时整架重排，也不因算法号升级被无限重试；
 * - 同一 id 只出现一次，顺序与书架一致。
 *
 * 串行由 [app.particlebook.android.reader.search.SearchIndexing] 内部的 Semaphore(1) 保证：
 * 调用方逐本 request，不要自己开并发。
 */
object SearchIndexBackfill {

    /** 书目格式 → 索引格式；没有生产索引器时返回 null（回填直接跳过）。 */
    fun formatOf(book: Book): SearchIndexFormat? = SearchIndexFormat.fromRaw(book.format.raw)

    /** 书级 checkpoint 主键（index:<docType>:<bookId>）。 */
    fun checkpointKey(format: SearchIndexFormat, bookId: Long): String =
        SearchIndexKeys.bookCheckpoint(format.docType, bookId)

    /**
     * 生产用查询：这本书的 checkpoint 是否仍然「算数」，算数就不必再排队。
     *
     * 只读一行 index_state，不做文件 stat、不算文档 hash（一次查询，仍是回填里最便宜的一步）：
     * - 没有行 → 需要建；
     * - 行解不开（旧编码 / 半截坏值）→ 按已处理，避免升级时整架重排（与改造前一致）；
     * - 负缓存（`unavailable=…`）→ 按已处理：加密 / 无文本层 / 打开失败不因算法升级反复重试；
     * - 正向行 → 只有 checkpoint 的 algorithm 与 [SearchIndexFormat.algorithmVersion] 一致才算数，
     *   索引器换了版本时已导入的书会重新排队，由索引器决定要不要真重建（size/mtime 未变则仍走快路径）。
     *
     * [algorithmVersion] 默认取格式自己的当前版本，只为测试与灰度保留这个口子；
     * 调用方负责放到 IO dispatcher。
     */
    fun isIndexed(
        store: SearchIndexStore,
        format: SearchIndexFormat,
        bookId: Long,
        algorithmVersion: Int = format.algorithmVersion,
    ): Boolean {
        val row = store.indexState(checkpointKey(format, bookId)) ?: return false
        val checkpoint = SearchIndexCheckpoint.decode(row.value) ?: return true
        if (checkpoint.unavailable != null) return true
        return checkpoint.algorithm == algorithmVersion
    }

    /**
     * 待回填列表：保持书架顺序，同一 id 只出现一次。
     *
     * [hasCheckpoint] 是唯一的外部输入（测试可直接给集合），因此本函数是纯的：
     * 同一份书架与同一份 checkpoint 集合永远得到同一个结果。
     */
    fun plan(books: List<Book>, hasCheckpoint: (SearchIndexFormat, Long) -> Boolean): List<Book> {
        val pending = ArrayList<Book>(books.size)
        val seen = HashSet<Long>(books.size)
        for (book in books) {
            if (book.id <= 0L) continue
            if (book.filePath.isBlank()) continue
            val format = formatOf(book) ?: continue
            if (!seen.add(book.id)) continue
            if (hasCheckpoint(format, book.id)) continue
            pending += book
        }
        return pending
    }

    /** 便捷重载：直接按 store 查询 checkpoint，Lead 接线时一行搞定。 */
    fun plan(books: List<Book>, store: SearchIndexStore): List<Book> =
        plan(books) { format, bookId -> isIndexed(store, format, bookId) }
}

/**
 * EPUB-only 的旧入口，只为 AppRoot 现有接线保留。
 *
 * 语义与改造前一致：只挑 EPUB、id > 0、没有 checkpoint 的书。新代码请用
 * [SearchIndexBackfill]（多格式）——但 AppRoot 目前对每本待回填书都调用
 * [app.particlebook.android.reader.search.EpubSearchIndexing.request]，
 * 这里如果放开格式，PDF/TXT 会被送进 EPUB 解析器。等 Lead 把触发点换成
 * [app.particlebook.android.reader.search.SearchIndexing.request] 后即可删除本对象。
 */
@Deprecated(
    message = "多格式回填用 SearchIndexBackfill；这里仅为 AppRoot 旧接线保留 EPUB 语义",
    replaceWith = ReplaceWith("SearchIndexBackfill"),
)
object EpubIndexBackfill {

    /** 与索引器同一个 docType 常量，避免回填查的 checkpoint 与写入侧不是同一行。 */
    val DOC_TYPE: String get() = EpubSearchIndexer.DOC_TYPE

    /** 书级 checkpoint 主键（index:epub:<bookId>）。 */
    fun checkpointKey(bookId: Long): String =
        SearchIndexBackfill.checkpointKey(SearchIndexFormat.Epub, bookId)

    fun isIndexed(store: SearchIndexStore, bookId: Long): Boolean =
        SearchIndexBackfill.isIndexed(store, SearchIndexFormat.Epub, bookId)

    fun plan(books: List<Book>, hasCheckpoint: (Long) -> Boolean): List<Book> =
        SearchIndexBackfill.plan(books) { format, bookId ->
            // 非 EPUB 直接当作「已处理」：这个重载必须保持 EPUB-only 的旧语义。
            format != SearchIndexFormat.Epub || hasCheckpoint(bookId)
        }
}

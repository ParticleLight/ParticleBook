package app.particlebook.android.ui.data

import android.content.Context
import app.particlebook.android.data.CatalogSync
import app.particlebook.android.data.LibraryRuntime
import app.particlebook.android.reader.search.SearchIndexFormat
import app.particlebook.android.reader.search.SearchIndexing
import java.io.File

/**
 * 全文索引请求的唯一入口：先把书架条目同步到 SQLite 的 books 行，再按 **canonical id** 建索引。
 *
 * 为什么不能直接把 `Book.id` 交给 SearchIndexing：
 * - search_documents.book_id 对 books(id) 有外键；书架是 books.json 单源，新导入的书不一定
 *   已经被 progress / annotation 的按需同步写进 SQLite。
 * - CatalogSync 以 stable_key 为身份 upsert，可能给新书分配另一个数字 id。索引必须写 canonical id，
 *   否则会撞外键；搜索侧 SearchViewModel 已经按 uiId → dbId 映射再映射回来。
 *
 * 同步失败（例如 DB 尚未打开）就不请求索引：索引是可重建的派生数据，宁可下一轮回填再试，
 * 也不能把外键异常写进日志后留下一个永远修不好的 checkpoint。
 */
internal object SearchIndexRequests {

    fun request(context: Context, book: Book, format: SearchIndexFormat) {
        if (book.id <= 0L || book.filePath.isBlank()) return
        val appContext = context.applicationContext
        val pinned = book.withPinnedIdentity()
        val canonicalId = runCatching {
            val repository = LibraryRuntime.repository(appContext)
            repository.transaction { tx ->
                CatalogSync.syncBookIds(tx, LibraryCatalogBridge.bookRows(listOf(pinned)))[pinned.id]
            }
        }.getOrNull() ?: return
        SearchIndexing.request(appContext, canonicalId, format, File(pinned.filePath))
    }
}

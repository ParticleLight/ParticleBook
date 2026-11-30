package app.particlebook.android.reader.search

import android.content.Context
import java.io.File

/**
 * EPUB 的兼容入口：旧调用方（AppRoot / EpubReaderScreen）只需要这一行。
 *
 * 真正的实现已经收口到 [SearchIndexing]（多格式排队 + 串行闸门）。保留本对象是为了让
 * 触发点的接线可以晚一步改：调用方不必同时理解「格式枚举」与「索引器分发」。
 */
object EpubSearchIndexing {

    fun request(context: Context, bookId: Long, file: File) {
        SearchIndexing.request(context, bookId, SearchIndexFormat.Epub, file)
    }
}

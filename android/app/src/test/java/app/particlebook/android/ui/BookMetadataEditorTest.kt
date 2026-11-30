package app.particlebook.android.ui

import app.particlebook.android.ui.data.Book
import app.particlebook.android.ui.data.BookFormat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 详情页编辑态的纯逻辑：标签拆分/回填、保存值归一、保存按钮判据、保存流程的失败分支，
 * 以及书架「按用户标签搜索」的命中行为。
 *
 * 为什么不测 Compose 树：本模块单测只有 junit（没有 Robolectric / Compose UI test），
 * composable 无法在纯 JVM 里实例化。所以把「空书名禁用保存」「失败保留编辑态」这类
 * 用户可见语义抽成纯函数（[BookMetadataEdit.isSaveable]、[runMetadataSave]）再在这里打，
 * 而不是把契约留在 lambda 里靠人肉 review。
 */
class BookMetadataEditorTest {

    // ---------------------------------------------------------------- 标签拆分 / 回填

    @Test
    fun parseUserTagInputSplitsOnCommasAndNewlinesThenTrimsDropsEmptyAndDedupes() {
        assertEquals(
            listOf("科幻", "待读", "硬核"),
            parseUserTagInput(" 科幻 ， 待读 ,, 硬核 \n 科幻 \n\n 待读 "),
        )
        // 只有分隔符 / 空白 → 空列表（不能让 "   " 变成一个标签）。
        assertTrue(parseUserTagInput("").isEmpty())
        assertTrue(parseUserTagInput("   ").isEmpty())
        assertTrue(parseUserTagInput(",,,，\n\r\n").isEmpty())
        // 单个标签、首尾空白：仍归一成一条。
        assertEquals(listOf("唯一"), parseUserTagInput("  唯一  "))
        // 大小写不同的拉丁标签保留原文，不合并。
        assertEquals(listOf("SciFi", "scifi"), parseUserTagInput("SciFi, scifi"))
    }

    @Test
    fun formatUserTagInputIsSymmetricWithParsing() {
        val tags = listOf("科幻", "待读", "Science Fiction")
        val text = formatUserTagInput(tags)
        assertEquals("科幻, 待读, Science Fiction", text)
        assertEquals("回填文本再拆一次必须得到同一份标签", tags, parseUserTagInput(text))
        assertEquals("空标签回填空串", "", formatUserTagInput(emptyList()))
        assertEquals(emptyList<String>(), parseUserTagInput(formatUserTagInput(emptyList())))
    }

    // ---------------------------------------------------------------- 保存值归一 / 按钮判据

    @Test
    fun fromInputsTrimsTitleAndAuthorAndNormalizesTags() {
        val edit = BookMetadataEdit.fromInputs("  三体  ", "  刘慈欣 ", tagsText = " 科幻 , 待读,科幻 ")
        assertEquals("书名 trim", "三体", edit.title)
        assertEquals("作者 trim", "刘慈欣", edit.author)
        assertEquals("标签拆分去重", listOf("科幻", "待读"), edit.userTags)

        val blankAuthor = BookMetadataEdit.fromInputs("三体", "   ", "")
        assertNull("空白作者归 null（与导入时没有作者同一形态）", blankAuthor.author)
        assertTrue(blankAuthor.userTags.isEmpty())
    }

    @Test
    fun fromBookKeepsCurrentValuesAsEditSeed() {
        val book = book(id = 1L, title = "书名", author = "作者", userTags = listOf("科幻"))
        val edit = BookMetadataEdit.from(book)
        assertEquals("书名", edit.title)
        assertEquals("作者", edit.author)
        assertEquals(listOf("科幻"), edit.userTags)
        assertTrue("初值必须与书架一致，否则一进编辑态就是脏状态", edit.matches(book))
    }

    @Test
    fun saveIsDisabledOnlyWhenTrimmedTitleIsEmpty() {
        assertFalse(BookMetadataEdit.fromInputs("", "", "").isSaveable)
        assertFalse("纯空白书名不可保存", BookMetadataEdit.fromInputs("   ", "作者", "科幻").isSaveable)
        assertFalse("换行/tab 也算空", BookMetadataEdit.fromInputs("\n\t ", "", "").isSaveable)
        assertTrue(BookMetadataEdit.fromInputs(" 书 ", "", "").isSaveable)
        // 作者与标签为空不影响可保存：它们都能被清空。
        assertTrue(BookMetadataEdit.fromInputs("书", "", "").isSaveable)
        assertTrue(BookMetadataEdit.fromInputs("书", "作者", "科幻,待读").isSaveable)
    }

    @Test
    fun matchesDetectsNoopEditsSoUnchangedSaveDoesNotRewriteIndex() {
        val book = book(id = 2L, title = "书名", author = "作者", userTags = listOf("科幻"))
        assertTrue(BookMetadataEdit.fromInputs(" 书名 ", " 作者 ", " 科幻 ").matches(book))
        assertFalse(BookMetadataEdit.fromInputs("书名 2", "作者", "科幻").matches(book))
        assertFalse(BookMetadataEdit.fromInputs("书名", "别的作者", "科幻").matches(book))
        assertFalse(BookMetadataEdit.fromInputs("书名", "作者", "科幻, 待读").matches(book))
        // 作者从 null 变成空串在归一后仍是 null → 不算改动。
        val noAuthor = book(id = 3L, title = "书名", author = null)
        assertTrue(BookMetadataEdit.fromInputs("书名", "   ", "").matches(noAuthor))
    }

    // ---------------------------------------------------------------- 保存流程（成功 / 失败 / 取消）

    @Test
    fun runMetadataSaveReportsSuccessAndPassesNormalizedEditOnce() = runBlocking {
        val calls = ArrayList<Pair<Long, BookMetadataEdit>>()
        val saver: BookMetadataSaver = { bookId, edit ->
            calls += bookId to edit
            true
        }

        val outcome = runMetadataSave(saver, bookId = 9L, edit = BookMetadataEdit.fromInputs(" 新书名 ", " 新作者 ", "科幻, 科幻, 待读"))

        assertTrue("返回 true 才算已落盘", outcome.saved)
        assertNull("成功不该带错误文案", outcome.errorMessage)
        assertEquals("保存只能触发一次", 1, calls.size)
        assertEquals(9L, calls.single().first)
        assertEquals("交给宿主的必须是规范化后的值", "新书名", calls.single().second.title)
        assertEquals("新作者", calls.single().second.author)
        assertEquals(listOf("科幻", "待读"), calls.single().second.userTags)
    }

    @Test
    fun runMetadataSaveTreatsFalseAsFailureAndKeepsEditableState() = runBlocking {
        // false = 宿主没能落盘（未知 id / 索引写失败）：必须报失败，界面据此保留编辑态。
        val outcome = runMetadataSave({ _, _ -> false }, bookId = 9L, edit = BookMetadataEdit.fromInputs("书名", "", ""))
        assertFalse(outcome.saved)
        assertEquals(METADATA_SAVE_FAILED, outcome.errorMessage)
    }

    @Test
    fun runMetadataSaveTurnsThrownWriteFailureIntoRetryMessage() = runBlocking {
        val outcome = runMetadataSave(
            { _, _ -> throw java.io.IOException("磁盘满了") },
            bookId = 9L,
            edit = BookMetadataEdit.fromInputs("书名", "", ""),
        )
        assertFalse("异常不能被当成保存成功", outcome.saved)
        assertEquals("提示要可重试、不谎报成功", METADATA_SAVE_FAILED, outcome.errorMessage)
    }

    @Test
    fun runMetadataSaveRejectsBlankTitleWithoutCallingTheWriter() = runBlocking {
        var called = false
        val outcome = runMetadataSave(
            { _, _ -> called = true; true },
            bookId = 9L,
            edit = BookMetadataEdit.fromInputs("   ", "", ""),
        )
        assertFalse(outcome.saved)
        assertEquals(METADATA_TITLE_REQUIRED, outcome.errorMessage)
        assertFalse("空书名连写路径都不该触发（按钮禁用只是第一道闸）", called)
    }

    @Test
    fun runMetadataSaveRethrowsCancellationInsteadOfReportingFailure() = runBlocking {
        val cancellation = CancellationException("页面关了")
        val thrown = runCatching {
            runMetadataSave({ _, _ -> throw cancellation }, bookId = 9L, edit = BookMetadataEdit.fromInputs("书名", "", ""))
        }.exceptionOrNull()
        assertSame("协程取消不是保存失败，不能被吞成一条错误文案", cancellation, thrown)
    }

    // ---------------------------------------------------------------- 书架搜索命中用户标签

    @Test
    fun filterBooksMatchesUserTags() {
        val sciFi = book(id = 1L, title = "三体", userTags = listOf("科幻", "待读"))
        val history = book(id = 2L, title = "史记", userTags = listOf("历史"))
        val untagged = book(id = 3L, title = "无标签的书")
        val all = listOf(sciFi, history, untagged)

        assertEquals("按中文用户标签命中", listOf(1L), filterBooks(all, "科幻", LibrarySort.Title, FormatFilter.All).map { it.id })
        assertEquals("同一本的多标签都能命中", listOf(1L), filterBooks(all, "待读", LibrarySort.Title, FormatFilter.All).map { it.id })
        assertEquals(listOf(2L), filterBooks(all, "历史", LibrarySort.Title, FormatFilter.All).map { it.id })
        // 拉丁标签大小写不敏感（与书名/作者的查询口径一致）。
        val latin = book(id = 4L, title = "Dune", userTags = listOf("SciFi"))
        assertEquals(listOf(4L), filterBooks(listOf(latin), "scifi", LibrarySort.Title, FormatFilter.All).map { it.id })
        // 空查询不受影响（顺序仍由排序决定）；没命中的查询返回空。
        assertEquals(listOf(1L, 2L, 3L), filterBooks(all, "   ", LibrarySort.Title, FormatFilter.All).map { it.id })
        assertTrue(filterBooks(all, "不存在的标签", LibrarySort.Title, FormatFilter.All).isEmpty())
    }

    @Test
    fun filterBooksStillMatchesTitleAndAuthorAfterAddingUserTags() {
        val book = book(id = 5L, title = "海底两万里", author = "凡尔纳", userTags = listOf("科幻"))
        assertEquals(listOf(5L), filterBooks(listOf(book), "海底", LibrarySort.Title, FormatFilter.All).map { it.id })
        assertEquals(listOf(5L), filterBooks(listOf(book), "凡尔纳", LibrarySort.Title, FormatFilter.All).map { it.id })
        // 用户标签与身份 tags 是两个字段，但两条搜索路径都要保留（回归：不能因为加了 userTags 就丢掉 tags 命中）。
        val tagged = book(id = 6L, title = "下载的书", tags = listOf("zlib-download"))
        assertEquals(
            "身份 tags 仍按原逻辑可搜（旧行为不变）",
            listOf(6L),
            filterBooks(listOf(tagged), "zlib-download", LibrarySort.Title, FormatFilter.All).map { it.id },
        )
        assertTrue("身份 tags 不会被复制进用户标签", tagged.userTags.isEmpty())
    }

    // ---------------------------------------------------------------- fixtures

    private fun book(
        id: Long,
        title: String,
        author: String? = null,
        tags: List<String> = emptyList(),
        userTags: List<String> = emptyList(),
    ): Book = Book(
        id = id,
        title = title,
        author = author,
        format = BookFormat.Epub,
        filePath = "/tmp/pb-metadata-" + id + ".epub",
        fileSize = 1024L,
        tags = tags,
        userTags = userTags,
    )
}

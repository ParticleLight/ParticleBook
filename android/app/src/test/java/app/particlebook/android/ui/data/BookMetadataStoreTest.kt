package app.particlebook.android.ui.data

import app.particlebook.android.data.StableKey

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * 详情页元数据编辑（书名 / 作者 / 用户标签）的持久化契约。
 *
 * 本地 JVM 单测里 android.jar 的 org.json 是 “not mocked”，生产 [JsonLibraryIndexCodec] 跑不起来，
 * 所以沿用仓库既有做法（见 LibraryRatingTest）：
 * 1. [MetadataIndexCodec] 写出与生产完全相同的 books.json 文本（含 userTags 字段），断言磁盘真实 JSON；
 * 2. 解码判定复用生产纯函数 [readUserTags] / [readBookRating]，脏值矩阵不经过 org.json；
 * 3. 最后补源码契约，防止测试替身与生产漂移。
 *
 * 覆盖的核心不变量：**未知 id / 空书名 / 写盘失败时，内存与磁盘都不变**；
 * 用户标签只存在于 userTags 字段，不动身份 tags、stableKey 与导入去重。
 */
class BookMetadataStoreTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pb-book-metadata-").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    // ---------------------------------------------------------------- 纯函数：规范化

    @Test
    fun normalizeUserTagsTrimsDropsEmptyAndDedupesKeepingFirstOrder() {
        assertEquals(
            listOf("科幻", "待读", "Science Fiction"),
            normalizeUserTags(listOf(" 科幻 ", "待读", "", "   ", "科幻", "Science Fiction", "待读 ")),
        )
        // 大小写不同的拉丁标签是不同标签（用户写的原文保留，不做小写归并）。
        assertEquals(listOf("SciFi", "scifi"), normalizeUserTags(listOf("SciFi", "scifi")))
        assertTrue(normalizeUserTags(emptyList()).isEmpty())
        assertTrue("全空白标签列表归一成空列表", normalizeUserTags(listOf("", "  ", "\n")).isEmpty())
    }

    @Test
    fun normalizeBookTitleRejectsBlankAndNormalizeBookAuthorBlanksToNull() {
        assertEquals("三体", normalizeBookTitle("  三体  "))
        assertNull(normalizeBookTitle(""))
        assertNull(normalizeBookTitle("   "))
        assertNull(normalizeBookTitle("\n\t "))

        assertEquals("刘慈欣", normalizeBookAuthor(" 刘慈欣 "))
        assertNull(normalizeBookAuthor(null))
        assertNull(normalizeBookAuthor(""))
        assertNull(normalizeBookAuthor("  "))
    }

    @Test
    fun readUserTagsDropsNonStringEntriesAndReusesNormalization() {
        // 脏 JSON（数字 / null / 重复 / 空白）只影响该字段，不让整份索引解析失败。
        assertEquals(
            listOf("科幻", "待读"),
            readUserTags(listOf(" 科幻 ", 42L, null, true, "科幻", "", "待读")),
        )
        assertTrue(readUserTags(emptyList()).isEmpty())
    }

    // ---------------------------------------------------------------- JSON 编解码往返

    @Test
    fun indexCodecRoundTripKeepsUserTagsApartFromIdentityTags() {
        val book = book(
            "identity.epub",
            id = 21L,
            tags = listOf(DOWNLOAD_TAG, "zlib:7788"),
            userTags = listOf("科幻", "待读"),
        )
        val codec = MetadataIndexCodec()
        val text = codec.encode(listOf(book))

        val entry = indexEntries(text).single()
        assertEquals("身份 tags 原样", listOf(DOWNLOAD_TAG, "zlib:7788"), entry["tags"])
        assertEquals("用户标签单独一个字段", listOf("科幻", "待读"), entry["userTags"])
        // stableKey 只由身份 tags 决定：加用户标签不能换身份。
        assertEquals("zlib:7788", entry["stableKey"])

        val decoded = codec.decode(text)
        assertEquals(listOf(book), decoded)
        assertEquals(listOf("科幻", "待读"), decoded.single().userTags)
    }

    @Test
    fun legacyIndexWithoutUserTagsDecodesAsEmptyList() {
        // 编辑功能之前写下的索引：完全没有 userTags 字段。
        val legacy = """
            {"version":1,"books":[
              {"id":7,"title":"旧书 A","author":null,"format":"epub",
               "filePath":"/tmp/a.epub","fileSize":1024,"addedAt":null,"tags":["zlib-download"],"rating":null}
            ]}
        """.trimIndent()
        val decoded = MetadataIndexCodec().decode(legacy)
        assertEquals(1, decoded.size)
        assertTrue("旧索引读入空用户标签，不是把 tags 当用户标签", decoded.single().userTags.isEmpty())
        assertEquals(listOf(DOWNLOAD_TAG), decoded.single().tags)

        // 真机路径：旧索引照常加载，编辑一次后新字段落盘，旧条目仍能读回。
        runBlocking {
            val dir = newTempDir("legacy-user-tags")
            File(dir, INDEX_FILE).writeText(legacy)
            val store = LibraryIndexStore(dir, MetadataIndexCodec())
            assertEquals(1, store.load { it }.size)

            val updated = store.updateMetadata(7L, "旧书 A（改名）", "作者", listOf("旧档"))
            assertEquals(listOf("旧档"), updated?.userTags)
            val reopened = LibraryIndexStore(dir, MetadataIndexCodec())
            val reloaded = reopened.load { it }.single()
            assertEquals("旧书 A（改名）", reloaded.title)
            assertEquals(listOf("旧档"), reloaded.userTags)
        }
    }

    @Test
    fun dirtyUserTagsInIndexDecodeCleanly() {
        val dirty = """
            {"version":1,"books":[
              {"id":1,"title":"重复","format":"epub","filePath":"/tmp/a.epub","fileSize":1,
               "userTags":[" 科幻 ","科幻","","   "]},
              {"id":2,"title":"非数组","format":"epub","filePath":"/tmp/b.epub","fileSize":1,"userTags":"科幻"},
              {"id":3,"title":"含非字符串","format":"epub","filePath":"/tmp/c.epub","fileSize":1,
               "userTags":["待读",7,null," 待读 "]}
            ]}
        """.trimIndent()
        val decoded = MetadataIndexCodec().decode(dirty)
        assertEquals(3, decoded.size)
        assertEquals(listOf("科幻"), decoded[0].userTags)
        assertTrue("非数组按缺失处理，不能让整份索引失败", decoded[1].userTags.isEmpty())
        assertEquals(listOf("待读"), decoded[2].userTags)
    }

    // ---------------------------------------------------------------- LibraryIndexStore.updateMetadata

    @Test
    fun updateMetadataPersistsTitleAuthorAndNormalizedTagsThenReloads() = runBlocking {
        val dir = newTempDir("persist")
        val store = LibraryIndexStore(dir, MetadataIndexCodec())
        store.load { it }
        val target = store.registerFile(bookFile(dir, "target.epub"), "原名", null, listOf(DOWNLOAD_TAG)).getOrThrow()

        val updated = store.updateMetadata(
            bookId = target.id,
            title = "  新书名  ",
            author = "  新作者 ",
            userTags = listOf(" 科幻 ", "科幻", "", "   ", "待读", "待读"),
        )
        assertEquals("返回更新后的条目", target.id, updated?.id)
        assertEquals("书名 trim", "新书名", updated?.title)
        assertEquals("作者 trim", "新作者", updated?.author)
        assertEquals("标签 trim / 去空 / 去重保序", listOf("科幻", "待读"), updated?.userTags)
        // 身份与来源字段一个都没被动过。
        assertEquals(target.tags, updated?.tags)
        assertEquals(target.stableKey, updated?.stableKey)
        assertEquals(target.filePath, updated?.filePath)
        assertTrue("来源 tag 不能被元数据编辑吞掉", updated?.tags?.contains(DOWNLOAD_TAG) == true)

        // 内存态立即可见（onCommitted 同步回写）。
        assertEquals(listOf("科幻", "待读"), store.books.first { it.id == target.id }.userTags)

        // 磁盘上是真实 JSON，且能重新读回。
        val text = File(dir, INDEX_FILE).readText()
        val entry = indexEntries(text).first { it["id"] == target.id }
        assertEquals("新书名", entry["title"])
        assertEquals("新作者", entry["author"])
        assertEquals(listOf("科幻", "待读"), entry["userTags"])
        assertNoTempFilesLeft(dir)

        val reopened = LibraryIndexStore(dir, MetadataIndexCodec())
        val reloaded = reopened.load { it }.first { it.id == target.id }
        assertEquals("新书名", reloaded.title)
        assertEquals("新作者", reloaded.author)
        assertEquals(listOf("科幻", "待读"), reloaded.userTags)
    }

    @Test
    fun updateMetadataClearsTagsAndAuthorWhenEmptied() = runBlocking {
        val dir = newTempDir("clear")
        val store = LibraryIndexStore(dir, MetadataIndexCodec())
        store.load { it }
        val target = store.registerFile(bookFile(dir, "clear.epub"), "有标签", "作者", emptyList()).getOrThrow()
        store.updateMetadata(target.id, "有标签", "作者", listOf("科幻", "待读"))

        val cleared = store.updateMetadata(target.id, "有标签", "   ", emptyList())
        assertEquals("作者清空归一成 null", null, cleared?.author)
        assertTrue("标签可以清空", cleared?.userTags?.isEmpty() == true)

        val text = File(dir, INDEX_FILE).readText()
        assertTrue("要写 JSON null: " + text, text.contains("\"author\":null"))
        assertTrue("清空后写空数组: " + text, text.contains("\"userTags\":[]"))
        assertNoTempFilesLeft(dir)

        val reopened = LibraryIndexStore(dir, MetadataIndexCodec())
        val reloaded = reopened.load { it }.first { it.id == target.id }
        assertNull(reloaded.author)
        assertTrue(reloaded.userTags.isEmpty())
    }

    @Test
    fun updateMetadataRejectsBlankTitleWithoutTouchingDiskOrMemory() = runBlocking {
        val dir = newTempDir("blank-title")
        val store = LibraryIndexStore(dir, MetadataIndexCodec())
        store.load { it }
        val target = store.registerFile(bookFile(dir, "blank.epub"), "原名", "原作者", emptyList()).getOrThrow()
        val notified = ArrayList<List<Book>>()
        store.onCommitted = { notified += it }

        val indexFile = File(dir, INDEX_FILE)
        val beforeText = indexFile.readText()
        val beforeBooks = store.books

        // 空书名一律拒绝：即使同时改了作者/标签，也不能写盘（界面侧用同一个判据禁用保存按钮）。
        assertNull(store.updateMetadata(target.id, "   ", "改后作者", listOf("科幻")))
        assertNull(store.updateMetadata(target.id, "", null, emptyList()))
        assertNull(store.updateMetadata(target.id, "\n\t ", null, emptyList()))

        assertEquals("空书名不写盘", beforeText, indexFile.readText())
        assertEquals("空书名不改内存", beforeBooks, store.books)
        assertTrue("空书名连「同一份列表」的回调都不该发（早于取锁就返回）", notified.isEmpty())
        assertNoTempFilesLeft(dir)
    }

    @Test
    fun updateMetadataUnknownIdWritesNothingAndDoesNotCreateIndex() = runBlocking {
        val dir = newTempDir("unknown")
        val store = LibraryIndexStore(dir, MetadataIndexCodec())
        // 不先 load：写 API 自带的「先读」保护不能因为未知 id 而凭空造出一份空索引。
        val notified = ArrayList<List<Book>>()
        store.onCommitted = { notified += it }

        assertNull(store.updateMetadata(987654321L, "没有这本书", "作者", listOf("科幻")))
        assertTrue("未知 id 不能在内存里造条目", store.books.isEmpty())
        assertFalse("未知 id 不能创建 books.json", File(dir, INDEX_FILE).exists())
        assertTrue("未知 id 的回调只能是原文列表，不能出现新值", notified.all { it.isEmpty() })
        assertNoTempFilesLeft(dir)

        // 已有索引的情况下同样不写：整份文本逐字节不变。
        val target = store.registerFile(bookFile(dir, "known.epub"), "已知", null, emptyList()).getOrThrow()
        val beforeText = File(dir, INDEX_FILE).readText()
        val beforeBooks = store.books
        notified.clear()
        assertNull(store.updateMetadata(target.id + 1000, "另一本", null, listOf("科幻")))
        assertEquals("未知 id 不写盘", beforeText, File(dir, INDEX_FILE).readText())
        assertEquals("未知 id 不改内存", beforeBooks, store.books)
        assertTrue("未知 id 的回调不能带新值", notified.all { it == beforeBooks })
    }

    @Test
    fun updateMetadataWithIdenticalValuesIsIdempotentAndDoesNotRewriteIndex() = runBlocking {
        val dir = newTempDir("idempotent")
        val store = LibraryIndexStore(dir, MetadataIndexCodec())
        store.load { it }
        val target = store.registerFile(bookFile(dir, "same.epub"), "同名", "同作者", emptyList()).getOrThrow()
        store.updateMetadata(target.id, "同名", "同作者", listOf("科幻"))

        val indexFile = File(dir, INDEX_FILE)
        val beforeText = indexFile.readText()
        val beforeModified = indexFile.lastModified()
        val notified = ArrayList<List<Book>>()
        store.onCommitted = { notified += it }

        // 规范化后与现值完全相同（多余空白 / 重复标签）→ 幂等命中：不重写索引，仍返回当前条目。
        val result = store.updateMetadata(target.id, " 同名 ", "同作者 ", listOf("科幻", " 科幻 "))
        assertEquals("同名", result?.title)
        assertEquals(listOf("科幻"), result?.userTags)
        assertEquals("幂等命中不重写索引", beforeText, indexFile.readText())
        assertEquals("幂等命中不产生新提交", beforeModified, indexFile.lastModified())
        assertTrue("幂等命中回调的仍是旧列表", notified.all { it == store.books })
        assertNoTempFilesLeft(dir)
    }

    @Test
    fun updateMetadataWriteFailureKeepsMemoryAndDiskThenRecovers() = runBlocking {
        val dir = newTempDir("write-failure")
        val store = LibraryIndexStore(dir, MetadataIndexCodec())
        store.load { it }
        val target = store.registerFile(bookFile(dir, "fail.epub"), "原名", null, emptyList()).getOrThrow()
        val beforeBooks = store.books
        val notified = ArrayList<List<Book>>()
        store.onCommitted = { notified += it }

        // 制造写盘失败：books.json 变成一个「非空目录」，原子 rename 与直写回退都会失败。
        // 这样失败发生在真实文件系统路径上，而不是只靠一个假 codec 假装抛异常。
        val indexFile = File(dir, INDEX_FILE)
        indexFile.delete()
        assertTrue(indexFile.mkdirs())
        File(indexFile, "blocker.txt").writeText("block")
        val beforeTree = indexFile.listFiles().orEmpty().map { it.name }.sorted()

        val failure = runCatching {
            store.updateMetadata(target.id, "新书名", "新作者", listOf("科幻"))
        }.exceptionOrNull()

        assertTrue("写盘失败必须抛给调用方（否则 UI 会当成保存成功）", failure != null)
        assertEquals("写盘失败不改内存", beforeBooks, store.books)
        assertTrue("写盘失败不通知 UI 刷新（界面不能以为改成功了）", notified.isEmpty())
        assertTrue("books.json 仍然不是文件", !indexFile.isFile)
        assertEquals("失败时不能破坏已有磁盘内容", beforeTree, indexFile.listFiles().orEmpty().map { it.name }.sorted())
        assertNoTempFilesLeft(dir)

        // 失败不是终态：障碍移除后同一条写路径仍然可用（不会把 store 锁死或永久脏）。
        val blocker = File(indexFile, "blocker.txt")
        blocker.delete()
        assertTrue(indexFile.delete())
        assertEquals("新书名", store.updateMetadata(target.id, "新书名", "新作者", listOf("科幻"))?.title)
        assertEquals(listOf("科幻"), store.books.first { it.id == target.id }.userTags)
        assertEquals("新书名", indexEntries(File(dir, INDEX_FILE).readText()).first { it["id"] == target.id }["title"])
        assertNoTempFilesLeft(dir)
    }

    @Test
    fun updateMetadataOnUnloadedStoreReadsIndexFirstAndKeepsOtherBooks() = runBlocking {
        val dir = newTempDir("unloaded")
        // 先由一个 store 写下两本书，再用一个「没有 load 过」的新 store 直接编辑：不能把已有的书冲掉。
        val seedStore = LibraryIndexStore(dir, MetadataIndexCodec())
        seedStore.load { it }
        seedStore.registerFile(bookFile(dir, "first.epub"), "第一本", null, emptyList()).getOrThrow()
        seedStore.registerFile(bookFile(dir, "second.epub"), "第二本", null, emptyList()).getOrThrow()
        val seeded = MetadataIndexCodec().decode(File(dir, INDEX_FILE).readText())
        assertEquals(2, seeded.size)

        val fresh = LibraryIndexStore(dir, MetadataIndexCodec())
        val updated = fresh.updateMetadata(seeded[0].id, "第一本（改）", "作者", listOf("科幻"))
        assertEquals("第一本（改）", updated?.title)
        assertEquals("未 load 也不能丢掉别的书", 2, fresh.books.size)

        val reloaded = LibraryIndexStore(dir, MetadataIndexCodec()).load { it }
        assertEquals(2, reloaded.size)
        assertEquals("第一本（改）", reloaded.first { it.id == seeded[0].id }.title)
        assertEquals("第二本", reloaded.first { it.id == seeded[1].id }.title)
    }

    // ---------------------------------------------------------------- 身份 / 去重不受用户标签影响

    @Test
    fun userTagsDoNotChangeStableKeyOrImportDedupe() = runBlocking {
        val dir = newTempDir("identity")
        val store = LibraryIndexStore(dir, MetadataIndexCodec())
        store.load { it }
        val uri = "content://com.android.providers.downloads.documents/document/4242"
        val uriTag = safUriTag(uri)
        val registered = store.registerFile(bookFile(dir, "dedupe.epub"), "原书名", "原作者", listOf(uriTag)).getOrThrow()
        val identityBefore = registered.identityKey
        assertTrue("前置：这本书靠 SAF URI 认身份", identityBefore.startsWith(StableKey.SAF_URI_PREFIX))

        val updated = store.updateMetadata(registered.id, "改过的书名", "改过的作者", listOf("科幻", "zlib-download"))!!
        assertEquals("用户标签不改 stableKey", identityBefore, updated.identityKey)
        assertEquals("用户标签不写进身份 tags", listOf(uriTag), updated.tags)
        assertEquals(identityBefore, StableKey.stableKeyFor(updated.id, updated.tags))
        // 即使用户标签长得像系统标签（zlib-download），也只是普通用户标签，不参与身份判定。
        assertEquals(listOf("科幻", "zlib-download"), updated.userTags)

        // 导入去重仍按身份 tags 命中同一本：同一个 SAF 文档不会被登记成第二条。
        val dedupe = findIdempotentBook(store.books, filePath = "/nowhere/other-copy.epub", tags = listOf(uriTag))
        assertEquals(registered.id, dedupe?.id)
        val duplicate = findDuplicateImport(store.books, uriTag, fingerprintTag = null) { it.id == registered.id }
        assertEquals(registered.id, duplicate?.book?.id)
        assertEquals(DuplicateImportKind.SAF_URI, duplicate?.kind)

        // 再写一次索引读回：身份仍是 SAF URI，用户标签完整保留。
        val reloaded = LibraryIndexStore(dir, MetadataIndexCodec()).load { it }.single()
        assertEquals(identityBefore, reloaded.identityKey)
        assertEquals(listOf("科幻", "zlib-download"), reloaded.userTags)
    }

    // ---------------------------------------------------------------- 源码契约（防替身漂移）

    @Test
    fun productionCodecAndStoreWireMetadataEditing() {
        val storeSource = sourceFile("src/main/java/app/particlebook/android/ui/data/LibraryStore.kt")
        assertTrue("写入侧要落 userTags 字段", storeSource.contains(".put(\"userTags\", JSONArray(book.userTags))"))
        assertTrue("读取侧要读 userTags 字段", storeSource.contains("item.optJSONArray(\"userTags\")"))
        assertTrue("读取侧复用纯函数规范化", storeSource.contains("userTags = readUserTags(userTags)"))
        assertTrue(
            "LibraryStore.updateMetadata 走 IO + 异常归一",
            storeSource.contains("suspend fun updateMetadata(\n        bookId: Long,\n        title: String,\n        author: String?,\n        userTags: List<String>,\n    ): Book?") &&
                storeSource.contains("indexStore.updateMetadata(bookId, title, author, userTags)") &&
                storeSource.contains("Log.e(TAG, \"update metadata failed id=\" + bookId, throwable)"),
        )
        assertTrue(
            "索引侧：空书名拒绝 + 未知 id 返回 null + 走同一条串行写路径",
            storeSource.contains("val normalizedTitle = normalizeBookTitle(title) ?: return null") &&
                storeSource.contains("normalizeUserTags(userTags)") &&
                storeSource.contains("writeIndexLocked(next) // 写失败直接抛：内存/磁盘都不动，编辑态保留在原值上。"),
        )

        val bookSource = sourceFile("src/main/java/app/particlebook/android/ui/data/Book.kt")
        assertTrue("Book 要带独立 userTags 字段", bookSource.contains("val userTags: List<String> = emptyList()"))

        val sheetSource = sourceFile("src/main/java/app/particlebook/android/ui/BookDetailSheet.kt")
        assertTrue("详情页要接受保存回调", sheetSource.contains("onSaveMetadata: BookMetadataSaver? = null"))
        assertTrue("保存成功才退出编辑态", sheetSource.contains("if (outcome.saved) editing = false"))

        val editorSource = sourceFile("src/main/java/app/particlebook/android/ui/BookMetadataEditor.kt")
        assertTrue("编辑组件用 M3 文本字段", editorSource.contains("OutlinedTextField("))
        assertTrue("标签拆分同时认逗号与换行", editorSource.contains("charArrayOf(',', '，', '\\n', '\\r')"))

        val screenSource = sourceFile("src/main/java/app/particlebook/android/ui/LibraryScreen.kt")
        assertTrue(
            "书架把保存回调接到 store 写路径",
            screenSource.contains("internal fun libraryMetadataSaver(store: LibraryStore): BookMetadataSaver") &&
                screenSource.contains("store.updateMetadata(bookId, edit.title, edit.author, edit.userTags) != null"),
        )
        assertTrue("书架搜索命中用户标签", screenSource.contains("book.userTags.any { it.lowercase().contains(keyword) }"))
    }

    // ---------------------------------------------------------------- helpers

    private fun newTempDir(name: String): File = File(root, name).apply { mkdirs() }

    private fun bookFile(dir: File, name: String): File = File(dir, name).apply {
        if (name.endsWith(".pdf", ignoreCase = true)) {
            writeBytes("%PDF-1.7 metadata test".toByteArray())
        } else {
            writeText("epub metadata test content")
        }
    }

    private fun book(
        path: String,
        id: Long,
        tags: List<String> = emptyList(),
        userTags: List<String> = emptyList(),
        rating: Int? = null,
    ): Book = Book(
        id = id,
        title = File(path).nameWithoutExtension,
        author = null,
        format = BookFormat.fromRaw(path.substringAfterLast('.', "")),
        filePath = path,
        fileSize = 0L,
        tags = tags,
        rating = rating,
        userTags = userTags,
    )

    private fun indexEntries(text: String): List<Map<String, Any?>> {
        val parsed = TestJson.asObject(TestJson.parse(text), "books.json")
        return TestJson.asArray(parsed["books"], "books.json.books")
            .map { TestJson.asObject(it, "books[] 条目") }
    }

    private fun assertNoTempFilesLeft(dir: File) {
        val leftovers = dir.listFiles().orEmpty()
            .filter { it.name.startsWith(INDEX_FILE + ".") && it.name.endsWith(".tmp") }
        assertTrue("不应残留临时文件: " + leftovers, leftovers.isEmpty())
    }

    /** 与 LibraryRatingTest 相同的源码定位：从测试工作目录向上找 android/app 根。 */
    private fun sourceFile(relative: String): String {
        val candidates = ArrayList<File>()
        candidates += File(relative)
        candidates += File("app/" + relative)
        var dir: File? = File(System.getProperty("user.dir") ?: "").absoluteFile
        repeat(6) {
            val current = dir
            if (current != null) {
                candidates += File(current, "android/app/" + relative)
                candidates += File(current, "app/" + relative)
                candidates += File(current, relative)
                dir = current.parentFile
            }
        }
        val found = candidates.firstOrNull { it.isFile }
        assumeTrue(
            "找不到 " + relative + "（工作目录=" + System.getProperty("user.dir") + "），跳过源码契约检查",
            found != null,
        )
        return found!!.readText()
    }

    private companion object {
        const val DOWNLOAD_TAG = "zlib-download"
        const val INDEX_FILE = "books.json"
    }
}

/**
 * 单测专用元数据编解码：字段与生产 [JsonLibraryIndexCodec] 一致（version=1 + books[]，camelCase，
 * userTags 在 rating 之前），编码只写 userTags、绝不把用户标签混进身份 tags。
 * 解码把 userTags 交给生产同一个 [readUserTags]。
 */
private class MetadataIndexCodec : LibraryIndexCodec {

    override fun encode(books: List<Book>): String = buildString {
        append("{\"version\":1,\"books\":[")
        books.forEachIndexed { index, book ->
            if (index > 0) append(',')
            append("{\"id\":").append(book.id)
            append(",\"title\":").append(TestJson.quote(book.title))
            append(",\"author\":").append(book.author?.let(TestJson::quote) ?: "null")
            append(",\"format\":").append(TestJson.quote(book.format.raw))
            append(",\"filePath\":").append(TestJson.quote(book.filePath))
            append(",\"fileSize\":").append(book.fileSize)
            append(",\"addedAt\":").append(book.addedAt?.let(TestJson::quote) ?: "null")
            append(",\"tags\":[")
            book.tags.forEachIndexed { tagIndex, tag ->
                if (tagIndex > 0) append(',')
                append(TestJson.quote(tag))
            }
            append(']')
            append(",\"userTags\":[")
            book.userTags.forEachIndexed { tagIndex, tag ->
                if (tagIndex > 0) append(',')
                append(TestJson.quote(tag))
            }
            append(']')
            append(",\"rating\":").append(book.rating?.toString() ?: "null")
            append(",\"stableKey\":").append(TestJson.quote(book.withPinnedIdentity().identityKey))
            append('}')
        }
        append("]}")
    }

    override fun decode(json: String): List<Book> {
        val root = TestJson.asObject(TestJson.parse(json), "books.json 根节点")
        val array = TestJson.asArray(root["books"], "books.json.books")
        return array.map { raw ->
            val item = TestJson.asObject(raw, "books[] 条目")
            val filePath = item["filePath"] as? String
                ?: throw IllegalArgumentException("books[] 缺少 filePath")
            val stableKey = StableKey.readPersistedIdentity(item["stableKey"])
                ?: StableKey.readPersistedIdentity(item["stable_key"])
            val userTags = (item["userTags"] as? List<*>)
                ?.let { readUserTags(it) }
                ?: emptyList()
            Book(
                id = item["id"] as? Long ?: throw IllegalArgumentException("books[] 缺少 id"),
                title = item["title"] as? String ?: "未命名",
                author = item["author"] as? String,
                format = BookFormat.fromRaw(item["format"] as? String),
                filePath = filePath,
                fileSize = item["fileSize"] as? Long ?: 0L,
                addedAt = item["addedAt"] as? String,
                tags = (item["tags"]?.let { TestJson.asArray(it, "tags") } ?: emptyList())
                    .map { it as String },
                rating = readBookRating(item["rating"]),
                stableKey = stableKey,
                userTags = userTags,
            )
        }
    }
}

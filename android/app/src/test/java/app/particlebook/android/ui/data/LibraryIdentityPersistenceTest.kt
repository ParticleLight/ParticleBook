package app.particlebook.android.ui.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * D0 身份生命周期回归：旧索引缺 identity 字段、load pin 写回、标签合并/copy、真实冷启、
 * 同 path 多身份、fixture 冲突、显式 alias、冲突失败与编码失败。
 *
 * 这里只跑纯 JVM：不启 Android、不碰真实 SQLite，也不把 fixtures 的 id 2/3 当成
 * 生产数据库事实。测试依赖 Book.stableKey/withPinnedIdentity（已落）以及
 * LibraryIndexStore/TestIndexCodec 的 D0 持久化实现。
 *
 * 明确不做的断言：
 * - 不要求显式 stableKey 等于当前 tags 的派生值（copy/富化后合法不等）。
 * - 不断言时间或自增 id 的精确值；只断言 persisted id 不被 fixture 抢占、fixture 换新 handle。
 * - 不把 JSON root=null / books 非数组当成 identity null；那是既有解码错误，另测。
 */
class LibraryIdentityPersistenceTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("pb-identity-").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun oldJsonWithoutIdentityFieldDecodesToNullBeforeLoad() {
        val old = book(42L, File(dir, "decode-old.txt").absolutePath, tags = listOf("saf-uri:OLD"), rating = 4)
        writeOldIndex(listOf(old))

        val decoded = TestIndexCodec().decode(mainBytes().toString(Charsets.UTF_8)).single()
        assertNull("旧 JSON 缺 identity 字段必须先解码为 null，不能在 decode 阶段按 tags 预派生", decoded.stableKey)
        assertEquals("旧字段缺失不得影响其它字段", 4, decoded.rating ?: -1)
        // JSON root=null / books 非数组是既有解析错误，不是本用例的 identity-null。
    }

    @Test
    fun setRatingBeforeExplicitLoadPinsOldJsonMissingKeyAndColdReads() = runBlocking {
        val old = book(1L, file("old-missing-key.txt").absolutePath)
        writeOldIndex(listOf(old))
        assertNull(
            "precondition: old books.json must omit stableKey",
            TestIndexCodec().decode(mainBytes().toString(Charsets.UTF_8)).single().stableKey,
        )

        val store = newStore()
        assertEquals("no explicit load before mutation", 0, store.books.size)
        assertEquals("setRating must pin and write before committing rating", 4, store.setRating(1L, 4)?.rating)
        assertEquals("legacy:1", store.books.single().stableKey)
        assertEquals(4, store.books.single().rating ?: -1)

        val onDisk = TestIndexCodec().decode(mainBytes().toString(Charsets.UTF_8)).single()
        assertEquals("legacy:1", onDisk.stableKey)
        assertEquals(4, onDisk.rating ?: -1)

        val reopened = newStore().load { it }.single()
        assertEquals("legacy:1", reopened.stableKey)
        assertEquals(4, reopened.rating ?: -1)
    }

    @Test
    fun oldJsonMissingIdentityPinsOnLoadThenTagMergeAndColdLoadKeepIt() = runBlocking {
        val file = file("old.txt")
        // 旧 JSON 完全没有 stableKey 字段：decode 必须是 null，而不是按 tags 预先派生。
        val old = book(42L, file.absolutePath, tags = listOf("saf-uri:OLD"), rating = 4)
        writeOldIndex(listOf(old))

        val store = newStore()
        val first = load(store).single()
        val key = first.stableKey
        assertNotNull("旧 JSON 缺 stableKey，load 后必须 pin", key)
        assertEquals("pin 只能派生一次", key, first.withPinnedIdentity().stableKey)
        assertEquals("pin 不得丢评分", 4, first.rating ?: -1)

        val disk = TestIndexCodec().decode(mainBytes().toString(Charsets.UTF_8)).single()
        assertEquals("pin 成功后必须把 key 写回 books.json", key, disk.stableKey)

        // 真实富化只替换 tags；copy 保留已 pin 的身份，不得按新 tags 重算。
        val copied = first.copy(tags = first.tags + "user:copy")
        assertEquals("copy/标签富化不得改变已 pin 身份", key, copied.stableKey)

        // registerFile 是最小真实标签合并路径；同 path 命中时必须保留原 key。
        val merged = store.registerFile(file, "old", null, listOf("user:merged")).getOrThrow()
        assertEquals("registerFile 合并 tags 不得改变已 pin 身份", key, merged.stableKey)

        // 真实 repoint：旧文件消失后按同一 identity tag 命中并换到新 path；key/rating 必须保留。
        val repointedFile = file("repointed.txt")
        assertTrue("旧文件应可删除", file.delete())
        val repointed = store.registerFile(
            repointedFile,
            "old",
            null,
            listOf("saf-uri:OLD", "user:repoint"),
        ).getOrThrow()
        assertEquals("repoint 不得改变已 pin 身份", key, repointed.stableKey)
        assertEquals("repoint 不得丢评分", 4, repointed.rating ?: -1)

        val reopened = newStore().load { it }.single()
        assertEquals("真实新 store 冷启身份不得漂移", key, reopened.stableKey)
        assertEquals("冷启后必须指向 repoint 的新文件", repointedFile.absolutePath, reopened.filePath)
        assertTrue("冷启仍保留标签合并结果", "user:merged" in reopened.tags)
        assertTrue("冷启仍保留 repoint 新标签", "user:repoint" in reopened.tags)
    }

    @Test
    fun samePathDifferentExplicitKeysKeepBothRowsAndOwnRatings() = runBlocking {
        val shared = file("shared.txt")
        // 显式 key 故意与 tags 不相等：key 是不透明持久身份，不能再按 tags 校验/重算。
        val a = book(2L, shared.absolutePath, tags = listOf("saf-uri:tag-a"), rating = 2, stableKey = "saf-uri:key-a")
        val b = book(3L, shared.absolutePath, tags = listOf("saf-uri:tag-b"), rating = 5, stableKey = "saf-uri:key-b")
        writeOldIndex(listOf(a, b), mapOf(2L to a.stableKey, 3L to b.stableKey))

        val first = load(newStore()).sortedBy { it.id }
        assertEquals("同 path 不同 key 不得折叠", 2, first.size)
        assertEquals(listOf("saf-uri:key-a", "saf-uri:key-b"), first.map { it.stableKey })
        assertEquals(listOf(2, 5), first.map { it.rating })

        val reopened = newStore().load { it }.sortedBy { it.id }
        assertEquals("冷启后仍必须是两行", 2, reopened.size)
        assertEquals(first.map { it.id }, reopened.map { it.id })
        assertEquals(first.map { it.stableKey }, reopened.map { it.stableKey })
        assertEquals(first.map { it.rating }, reopened.map { it.rating })
    }

    @Test
    fun fixtureIdTwoAndThreeOnSamePathKeepSeparateKeysAndRatings() = runBlocking {
        val shared = file("fixture-shared.txt")
        val persisted = book(99L, shared.absolutePath, tags = listOf("saf-uri:persisted"), rating = 5, stableKey = "saf-uri:persisted")
        writeOldIndex(listOf(persisted), mapOf(99L to persisted.stableKey))

        // assets/fixtures.json 的 id 2/3 形状：同 path、不同 key/rating，必须各自保留。
        val fixture2 = book(2L, shared.absolutePath, tags = listOf("seed:2"), rating = 2, stableKey = "legacy:2")
        val fixture3 = book(3L, shared.absolutePath, tags = listOf("seed:3"), rating = 3, stableKey = "legacy:3")
        val merged = load(newStore(), listOf(fixture2, fixture3))

        assertEquals("fixture 2/3 同 path 不得合并，也不得丢 persisted", 3, merged.size)
        assertEquals(2, merged.single { it.stableKey == "legacy:2" }.rating ?: -1)
        assertEquals(3, merged.single { it.stableKey == "legacy:3" }.rating ?: -1)
        assertEquals(5, merged.single { it.stableKey == "saf-uri:persisted" }.rating ?: -1)

        val reopened = newStore().load { it }
        assertEquals("冷启后三条都必须在", 3, reopened.size)
        assertEquals(
            setOf("legacy:2", "legacy:3", "saf-uri:persisted"),
            reopened.map { it.stableKey }.toSet(),
        )
        assertEquals(2, reopened.single { it.stableKey == "legacy:2" }.rating ?: -1)
        assertEquals(3, reopened.single { it.stableKey == "legacy:3" }.rating ?: -1)
        assertEquals(5, reopened.single { it.stableKey == "saf-uri:persisted" }.rating ?: -1)
    }

    @Test
    fun rawIdConflictKeepsPersistedIdentityAndMovesFixtureHandle() = runBlocking {
        val persistedFile = file("persisted.txt")
        val fixtureFile = file("fixture.txt")
        val persisted = book(2L, persistedFile.absolutePath, tags = listOf("saf-uri:persisted"), rating = 4, stableKey = "saf-uri:persisted")
        writeOldIndex(listOf(persisted), mapOf(2L to persisted.stableKey))

        // fixture 用同一个 raw id 2，但 key 不同：persisted 优先，fixture 只换 UI handle。
        val fixture = book(2L, fixtureFile.absolutePath, tags = listOf("saf-uri:fixture"), rating = 1, stableKey = "saf-uri:fixture")
        val merged = load(newStore(), listOf(fixture))

        assertEquals("两本书都必须存在", 2, merged.size)
        val kept = merged.single { it.stableKey == "saf-uri:persisted" }
        assertEquals("persisted 必须保留 raw id", 2L, kept.id)
        assertEquals("persisted 评分不得被 fixture 串改", 4, kept.rating ?: -1)

        val yielded = merged.single { it.stableKey == "saf-uri:fixture" }
        assertNotEquals("fixture 必须让出被占用的 raw id", 2L, yielded.id)
        assertTrue("fixture 仍应得到有效 handle", yielded.id > 0L)
        assertEquals("fixture 保留自己的评分", 1, yielded.rating ?: -1)

        // 同一个 fixture 再冷启一次：fixture 已被持久化后只能按 key 命中，不得再换 UI id/key。
        val reopened = load(newStore(), listOf(fixture)).sortedBy { it.id }
        assertEquals("同一 fixture 第二冷启不得新增行", 2, reopened.size)
        assertEquals(
            "同一 fixture 第二冷启 UI id 不得抖动",
            merged.associate { it.stableKey to it.id },
            reopened.associate { it.stableKey to it.id },
        )
        assertEquals(
            "同一 fixture 第二冷启 key/评分不得抖动",
            merged.associate { it.stableKey to it.rating },
            reopened.associate { it.stableKey to it.rating },
        )
    }

    @Test
    fun nullOldEntryConflictingWithExplicitLegacyAliasFailsWithoutTouchingBytes() = runBlocking {
        val a = book(42L, file("legacy-a.txt").absolutePath, tags = emptyList())
        val b = book(43L, file("legacy-b.txt").absolutePath, tags = emptyList(), stableKey = "legacy:42")
        // a 的 identity 字段显式为 null，pin 后应得到 legacy:42；b 已显式共享 legacy:42。
        writeOldIndex(listOf(a, b), mapOf(42L to null, 43L to "legacy:42"))
        val before = mainBytes()

        val store = newStore()
        var failure: Throwable? = null
        try {
            load(store)
        } catch (throwable: Throwable) {
            failure = throwable
        }

        assertNotNull("同一 legacy key 指向不同 path 必须显式报身份冲突", failure)
        assertTrue("必须是可识别的身份冲突，而不是静默合并", failure is IllegalStateException || failure is IllegalArgumentException)
        assertArrayEquals("冲突失败不得改写原 JSON", before, mainBytes())
        assertEquals("冲突失败不得发布内存状态", 0, store.books.size)
        assertTrue("冲突失败不得留下 tmp", noTmp())
    }

    @Test
    fun explicitSharedKeyAliasesArePreservedEvenWhenTagsNoLongerMatch() = runBlocking {
        val a = book(42L, file("alias-a.txt").absolutePath, tags = listOf("saf-uri:tag-a"), rating = 2, stableKey = "saf-uri:shared")
        val b = book(43L, file("alias-b.txt").absolutePath, tags = listOf("saf-uri:tag-b"), rating = 4, stableKey = "saf-uri:shared")
        writeOldIndex(listOf(a, b), mapOf(42L to a.stableKey, 43L to b.stableKey))

        val first = load(newStore())
        assertEquals("显式同 key alias 必须保留两条", 2, first.size)
        assertEquals(setOf("saf-uri:shared"), first.map { it.stableKey }.toSet())
        assertEquals(mapOf(42L to 2, 43L to 4), first.associate { it.id to it.rating })

        val reopened = newStore().load { it }
        assertEquals("冷启后 alias 仍必须是两条", 2, reopened.size)
        assertEquals(first.map { it.stableKey }, reopened.map { it.stableKey })
        assertEquals(first.associate { it.id to it.rating }, reopened.associate { it.id to it.rating })
    }

    @Test
    fun sameSafTagOldNullAndExplicitAliasesArePreservedAcrossDifferentPaths() = runBlocking {
        val a = book(42L, file("saf-alias-a.txt").absolutePath, tags = listOf("saf-uri:SHARED"), stableKey = null)
        val b = book(43L, file("saf-alias-b.txt").absolutePath, tags = listOf("saf-uri:SHARED"), stableKey = null)
        val c = book(44L, file("saf-alias-c.txt").absolutePath, tags = listOf("saf-uri:SHARED"), stableKey = "saf-uri:SHARED")
        // 两条旧 null + 一条显式同 key、path 各不相同：saf-uri 是确定身份，必须保留 alias 而不是误拒。
        writeOldIndex(listOf(a, b, c), mapOf(42L to null, 43L to null, 44L to "saf-uri:SHARED"))

        val loaded = load(newStore()).sortedBy { it.id }
        assertEquals("同 saf tag 的旧 null/显式 alias 不得被误拒或折叠", 3, loaded.size)
        assertEquals(setOf(42L, 43L, 44L), loaded.map { it.id }.toSet())
        assertEquals(setOf("saf-uri:SHARED"), loaded.map { it.stableKey }.toSet())
    }

    @Test
    fun unpinnedBookFailsFastAndPinsOnlyOnce() {
        val old = book(7L, File(dir, "unpinned.txt").absolutePath, tags = listOf("saf-uri:unpinned"), stableKey = null)
        val failure = runCatching { old.identityKey }.exceptionOrNull()
        assertTrue("未 pin 的 identityKey 必须 fail fast", failure is IllegalStateException || failure is IllegalArgumentException)

        val pinned = old.withPinnedIdentity()
        assertNotNull("withPinnedIdentity 必须补上 key", pinned.stableKey)
        assertEquals("identityKey 必须返回已 pin 的 key", pinned.stableKey, pinned.identityKey)
        assertEquals("已 pin 再调用不得改 key", pinned.stableKey, pinned.withPinnedIdentity().stableKey)
    }

    @Test
    fun encodeFailureDoesNotCommitReplaceMainJsonOrLeaveTmp() = runBlocking {
        val old = book(42L, file("encode.txt").absolutePath, tags = listOf("saf-uri:old"), rating = 4)
        writeOldIndex(listOf(old))
        val before = mainBytes()

        val store = LibraryIndexStore(dir, ExplodingEncodeCodec(), now = { NOW })
        var failure: Throwable? = null
        try {
            load(store)
        } catch (throwable: Throwable) {
            failure = throwable
        }

        assertNotNull("encode 失败必须向上抛出", failure)
        assertTrue("必须是 encode/IO 失败", failure is IOException)
        assertEquals("encode 失败不得提交内存", 0, store.books.size)
        assertArrayEquals("encode 失败不得改写主 JSON", before, mainBytes())
        assertTrue("encode 失败不得留下 tmp", noTmp())
    }

    // ------------------------------------------------------------------ helpers

    private fun book(
        id: Long,
        path: String,
        tags: List<String> = emptyList(),
        rating: Int? = null,
        stableKey: String? = null,
    ): Book = Book(
        id = id,
        title = "book-" + id,
        author = null,
        format = BookFormat.Text,
        filePath = path,
        fileSize = 236L,
        addedAt = "2026-11-27T00:00:00Z",
        tags = tags,
        rating = rating,
        stableKey = stableKey,
    )

    private fun file(name: String): File = File(dir, name).apply {
        parentFile?.mkdirs()
        writeText("fixture")
    }

    private fun newStore(codec: LibraryIndexCodec = TestIndexCodec()): LibraryIndexStore =
        LibraryIndexStore(dir, codec, now = { NOW })

    private suspend fun load(store: LibraryIndexStore, fixtures: List<Book> = emptyList()): List<Book> =
        store.load { persisted -> mergePersistedBooks(fixtures, persisted, dir) }

    private fun mainBytes(): ByteArray = File(dir, "books.json").readBytes()

    private fun noTmp(): Boolean = dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") }

    /**
     * 旧索引只写旧字段；keys 里出现的 id 才写 stableKey，值为 null 时明确写 JSON null。
     * 这样「字段缺失」与「显式 null」是两个独立输入，不靠建新 Book 的默认值伪造。
     */
    private fun writeOldIndex(books: List<Book>, keys: Map<Long, String?> = emptyMap()) {
        val out = StringBuilder("{\"version\":1,\"books\":[")
        books.forEachIndexed { index, book ->
            if (index > 0) out.append(',')
            out.append("{\"id\":").append(book.id)
            out.append(",\"title\":").append(TestJson.quote(book.title))
            out.append(",\"author\":").append(book.author?.let(TestJson::quote) ?: "null")
            out.append(",\"format\":").append(TestJson.quote("txt"))
            out.append(",\"filePath\":").append(TestJson.quote(book.filePath))
            out.append(",\"fileSize\":").append(book.fileSize)
            out.append(",\"addedAt\":").append(book.addedAt?.let(TestJson::quote) ?: "null")
            out.append(",\"tags\":[")
            book.tags.forEachIndexed { tagIndex, tag ->
                if (tagIndex > 0) out.append(',')
                out.append(TestJson.quote(tag))
            }
            out.append("],\"rating\":").append(book.rating ?: "null")
            if (keys.containsKey(book.id)) {
                out.append(",\"stableKey\":")
                val key = keys[book.id]
                out.append(if (key == null) "null" else TestJson.quote(key))
            }
            out.append('}')
        }
        out.append("]}")
        File(dir, "books.json").writeText(out.toString())
    }

    private class ExplodingEncodeCodec(
        private val delegate: LibraryIndexCodec = TestIndexCodec(),
    ) : LibraryIndexCodec {
        override fun encode(books: List<Book>): String = throw IOException("encode failed")

        override fun decode(json: String): List<Book> = delegate.decode(json)
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}

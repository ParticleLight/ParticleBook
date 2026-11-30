package app.particlebook.android.data

import app.particlebook.android.reader.ReaderAnnotation
import java.lang.reflect.Field
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * task-30：LibraryRuntime 生命周期回归（F6）。
 *
 * 背景：close() 原来只清 annotationStore / prewarmStarted / catalogReady，却留着上一次会话发布的
 * 书架快照 [LibraryRuntime.publishAnnotationCatalog]。下一次 ensure() 会把这份快照当成 activeBooks，
 * 用它把 stableKey 解析成 canonical id，而库已经重新打开：快照里的 id 可能属于另一本书，
 * 标注会被写到错书，或者解析不到时按既有语义被静默丢弃（list 返回空 / add 抛「书籍已移除」）。
 *
 * 冻结的行为：
 * 1. close() 清空发布态与 store 引用；SQLite 连接本身归 LibraryDatabaseProvider.close()；
 * 2. close() 幂等：连续多次调用不抛，末态仍是空；
 * 3. close() 之后 publishAnnotationCatalog 仍然合法——那是新一次会话的发布，不会被旧快照污染；
 * 4. publishAnnotationCatalog 存快照副本，调用方之后改自己的列表不影响 runtime。
 *
 * 生产调用面（2026-11 只读核查）：android/app/src/main 里没有任何 LibraryRuntime.close() 调用
 * （全模块 grep 只命中本文件的定义），进程一直复用同一个 runtime，所以第 1-4 条是测试与未来生命周期的
 * 防护，不是当前进程每天都走的路径。发布侧的顺序由 LibraryIndexStore.dispatchCommitted 的版本守卫保证：
 * 已被更新提交覆盖的旧回调在到达 annotationCatalog 之前就被丢弃，晚到的发布带的也是「当时最新」的书架。
 * 最后两个用例因此锁定的是：close 前后的解析不会串库，并发发布也不会把上一轮映射带回来。
 *
 * 单测没有 Context，打不开真实 SQLite，所以只断言本对象自己的字段；连接/DAO 的关闭归属
 * LibraryDatabaseProvider，由设备侧用例覆盖。
 */
class LibraryRuntimeLifecycleTest {

    private val catalogField: Field =
        LibraryRuntime::class.java.getDeclaredField("annotationCatalog").apply { isAccessible = true }

    private val storeField: Field =
        LibraryRuntime::class.java.getDeclaredField("annotationStore").apply { isAccessible = true }

    @Before
    fun setUp() {
        // LibraryRuntime 是进程级 object；先把状态归一，避免和其它用例互相污染。
        LibraryRuntime.close()
    }

    @After
    fun tearDown() {
        LibraryRuntime.close()
    }

    private fun book(id: Long, key: String): BookRow =
        BookRow(id = id, stableKey = key, title = "book-" + id)

    @Suppress("UNCHECKED_CAST")
    private fun publishedCatalog(): List<BookRow> = catalogField.get(LibraryRuntime) as List<BookRow>

    private fun installedStore(): SqliteAnnotationStore? = storeField.get(LibraryRuntime) as SqliteAnnotationStore?

    private fun installStore(store: SqliteAnnotationStore) {
        storeField.set(LibraryRuntime, store)
    }

    @Test
    fun closeClearsPublishedCatalogAndStore() {
        val rows = listOf(book(901, "legacy:901"), book(902, "legacy:902"))
        LibraryRuntime.publishAnnotationCatalog(rows)
        assertEquals(2, publishedCatalog().size)

        LibraryRuntime.close()

        assertTrue("close 必须丢掉上一次会话的书架快照", publishedCatalog().isEmpty())
        assertNull(LibraryRuntime.annotationStoreOrNull())
        assertNull(installedStore())
    }

    @Test
    fun closeIsIdempotent() {
        LibraryRuntime.publishAnnotationCatalog(listOf(book(903, "legacy:903")))
        LibraryRuntime.close()

        // 重复关闭不抛，且不会把已清空的发布态又填回去。
        LibraryRuntime.close()
        LibraryRuntime.close()

        assertTrue(publishedCatalog().isEmpty())
        assertNull(LibraryRuntime.annotationStoreOrNull())
    }

    @Test
    fun closeReleasesInstalledStoreAndItsRepository() {
        val repository = TestLibraryRepository()
        val persisted = repository.saveBook(book(0, "legacy:904"))
        val store = SqliteAnnotationStore(
            repository = repository,
            activeBooks = { listOf(book(persisted, "legacy:904")) },
        )
        installStore(store)
        assertSame(store, LibraryRuntime.annotationStoreOrNull())

        LibraryRuntime.close()

        assertNull("close 必须丢弃 store 及其 repository/DAO 引用", LibraryRuntime.annotationStoreOrNull())
        assertTrue(publishedCatalog().isEmpty())
        // 被丢弃的 store 不再被 runtime 引用；即便外部还握着它，读的也是重新打开的库。
        assertNull(installedStore())
    }

    @Test
    fun publishAfterCloseStartsFreshCatalog() {
        LibraryRuntime.publishAnnotationCatalog(listOf(book(905, "legacy:905")))
        LibraryRuntime.close()
        assertTrue(publishedCatalog().isEmpty())

        // close 只作废旧会话的发布，不封死对象：新会话（重开库后）发布照常生效。
        val fresh = book(906, "legacy:906")
        LibraryRuntime.publishAnnotationCatalog(listOf(fresh))

        assertEquals(listOf(fresh), publishedCatalog())
        assertNull(LibraryRuntime.annotationStoreOrNull())
    }

    @Test
    fun publishTakesSnapshotCopy() {
        val mutable = mutableListOf(book(907, "legacy:907"))
        LibraryRuntime.publishAnnotationCatalog(mutable)

        mutable.clear()

        assertEquals(1, publishedCatalog().size)
        assertEquals("legacy:907", publishedCatalog().first().stableKey)
    }

    @Test
    fun storeCreatedAfterCloseCannotResolveStaleShelfIds() {
        val repository = TestLibraryRepository()
        val persisted = repository.saveBook(book(0, "legacy:910"))
        repository.addAnnotation(
            AnnotationRow(
                bookId = persisted,
                kind = "highlight",
                locatorJson = "{\"kind\":\"epub\"}",
                quote = "old session quote",
            ),
        )
        // 模拟生产闭包 activeBooks = { annotationCatalog }：store 每次读都看 runtime 当前的发布态。
        val store = SqliteAnnotationStore(repository = repository, activeBooks = { publishedCatalog() })

        LibraryRuntime.publishAnnotationCatalog(listOf(book(persisted, "legacy:910")))
        assertEquals(1, store.list(persisted).size) // 对照：发布态还在时确实能解析到

        LibraryRuntime.close()

        // 关闭后没有重新发布：旧快照不能再被拿来把书架 id 解析成 DB id，读路径 fail-closed。
        assertEquals(emptyList<ReaderAnnotation>(), store.list(persisted))
    }

    @Test
    fun postClosePublishResolvesAgainstTheNewStoreOnly() {
        // 旧会话：stableKey 解析到 repository1 的 canonical id，并在 store1 里被缓存。
        val oldRepository = TestLibraryRepository()
        val oldId = oldRepository.saveBook(book(0, "legacy:920"))
        oldRepository.addAnnotation(
            AnnotationRow(
                bookId = oldId,
                kind = "highlight",
                locatorJson = "{\"kind\":\"epub\"}",
                quote = "old session quote",
            ),
        )
        val oldStore = SqliteAnnotationStore(
            repository = oldRepository,
            activeBooks = { publishedCatalog() },
        )
        LibraryRuntime.publishAnnotationCatalog(listOf(book(oldId, "legacy:920")))
        assertEquals("old session quote", oldStore.list(oldId).single().quote)

        LibraryRuntime.close()

        // 新会话：同一个 stableKey 在新库里是另一条 canonical 行（先放一本无关书把 id 序列推走）。
        val newRepository = TestLibraryRepository()
        newRepository.saveBook(book(0, "legacy:919"))
        val newId = newRepository.saveBook(book(0, "legacy:920"))
        assertTrue("用例前提：新旧会话的 canonical id 必须不同", newId != oldId)
        newRepository.addAnnotation(
            AnnotationRow(
                bookId = newId,
                kind = "highlight",
                locatorJson = "{\"kind\":\"epub\"}",
                quote = "new session quote",
            ),
        )
        val newStore = SqliteAnnotationStore(
            repository = newRepository,
            activeBooks = { publishedCatalog() },
        )

        // close 之后晚到的发布仍带旧会话的书架 id：解析只能落到新 store + 新库，旧映射不能复活。
        LibraryRuntime.publishAnnotationCatalog(listOf(book(oldId, "legacy:920")))

        assertEquals(listOf("new session quote"), newStore.list(oldId).map { it.quote })
        assertNull(LibraryRuntime.annotationStoreOrNull())
    }

    @Test
    fun publishRacingCloseNeverLeavesThePreviousRoundBehind() {
        val rounds = 100
        for (round in 0 until rounds) {
            val id = 1300L + round
            val rows = listOf(book(id, "legacy:" + id))
            val start = CountDownLatch(1)
            val publisher = Thread(
                {
                    start.await()
                    LibraryRuntime.publishAnnotationCatalog(rows)
                },
                "pb-publish-" + round,
            )
            publisher.start()
            start.countDown()
            // 这就是「close() 之后 onCommitted 才到达」的检查-执行窗口。
            LibraryRuntime.close()
            publisher.join(5000)

            val published = publishedCatalog()
            assertTrue(
                "末态只能是「被 close 清空」或「正好是这一轮发布的内容」；混入上一轮说明发布态复活",
                published.isEmpty() || published == rows,
            )
            assertNull(LibraryRuntime.annotationStoreOrNull())

            LibraryRuntime.close()
            assertTrue(publishedCatalog().isEmpty())
        }
    }

    @Test
    fun closeOnFreshRuntimeIsSafe() {
        LibraryRuntime.close()

        assertTrue(publishedCatalog().isEmpty())
        assertNull(LibraryRuntime.annotationStoreOrNull())
    }

    @Test
    fun invalidateCanonicalIdsWithoutStoreIsNoOpAndDoesNotOpenDatabase() {
        LibraryRuntime.close()

        LibraryRuntime.invalidateCanonicalIds(setOf(1L, 2L))
        LibraryRuntime.invalidateCanonicalIds(emptySet())

        // 未初始化时必须只读引用、不创建 store：JVM 上没有 android.database，
        // 一旦走 ensureAnnotationStore/initialize 就会抛错或至少让 store 非空。
        assertNull(LibraryRuntime.annotationStoreOrNull())
        assertTrue(publishedCatalog().isEmpty())
    }
}

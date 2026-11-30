package app.particlebook.android.data

import app.particlebook.android.reader.ReaderAnnotation
import app.particlebook.android.reader.ReaderAnnotationType
import app.particlebook.android.reader.ReaderLocator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * task-25 第 30 批：删书 → 标注退休的纯 JVM 行为回归（真实生产逻辑 + 内存 repository）。
 *
 * 冻结 API（Lead 锁定；实现见 task-24）：
 * ```
 * class SqliteAnnotationStore(
 *     repository: LibraryRepository,
 *     activeBooks: () -> List<BookRow>? = { null },   // 生产由 LibraryRuntime 恒传非 null（空表起步）
 *     clock: () -> Long = System::currentTimeMillis,
 * )
 * fun retireBooks(removed: List<BookRow>, remaining: List<BookRow>): Int
 * ```
 *
 * 行为约定（每条至少对应下面一个用例）：
 * 1. `removed` 的身份按 stableKey 解析成 DB canonical id；解析不到就一条都不清——绝不拿 raw id 去猜。
 *    典型陷阱：UI 侧 raw id 42 在 DB 里属于另一本书（stableKey 不同），删 42 不能碰它。
 * 2. purge 集合 = resolved − survivors 的 canonical；survivors = activeBooks 快照 ∪ `remaining`，
 *    按 uiId 去重、剔除已 retired 的 uiId。快照落后（新 alias 未发布）时靠 `remaining` 兜住；
 *    已退休的旧 uiId 留在 `remaining` 里也不能永久替 canonical 挡刀；反向同样成立——`survivors` 只按
 *    retired 的 UI id 剔除，禁止按 removed 的 stableKey 反过滤同 key 的活别名（那会误删 canonical）。
 * 3. retired 只按旧 uiId 记、永不清除：解析不到的 removed 只进 pending（可被清），旧 uiId 依旧永久拒写；
 *    同 stableKey 重新入库拿到新 uiId 后必须可写。
 * 4. 接了 activeBooks 时 list/add/update 把 uiId 映到 canonical 落库，并把返回的 bookId 映回 uiId；
 *    对被移除 / 未激活（快照里没有）/ 已退休的 uiId，add 明确抛 IllegalStateException("书籍已移除")，
 *    绝不伪装成功。`id = 0` 只是 EpubReaderAdapter 在 store == null 时的预览占位，不是持久 store 的成功语义。
 * 5. 没接 activeBooks（默认 { null }，旧独立 store）保持 raw 模式：bookId 原样落库；生产恒传非 null。
 * 6. 在架但 DB 缺 canonical 行时，add 先同步该行再插入（否则真实 SQLite 外键直接抛）。
 * 7. retire 每批只读一次 clock，同批所有行共用同一个 deleted_at/updated_at；DAO 失败后 retired 仍有效，
 *    重试沿用**首次**退休戳（不重新取时间），且旧 uiId 依旧拒写。
 * 8. update 先验证请求 uiId 存活/未退休，再用现存行的真实 canonical 与请求解析出的 canonical 比对；
 *    两条任一不满足都返回 null，且绝不复活已软删的行。
 * 9. retire 只统计/改写本次真正 active 的行：已软删的行保留原戳，别的书一行不动；重复批次返回 0。
 * 10. add 与 retire 由 store 内部同一把 monitor 串行：在途 add 先落地就被同批清掉，retire 先跑则迟到 add
 *     抛 IllegalStateException("书籍已移除")——两种顺序都不允许留下 active 孤儿行。
 *
 * 与 task-26 的分工：本文件只覆盖内存 repository 的行语义；真实 SQLite 外键/事务/回滚由
 * `AnnotationRemovalInstrumentation` 在设备上复测。
 */
class AnnotationBookRemovalTest {

    private fun book(id: Long, stableKey: String, title: String = "book-" + id): BookRow =
        BookRow(id = id, stableKey = stableKey, title = title)

    private fun annotation(
        bookId: Long,
        quote: String,
        type: ReaderAnnotationType = ReaderAnnotationType.HIGHLIGHT,
    ): ReaderAnnotation = ReaderAnnotation(
        bookId = bookId,
        type = type,
        locator = ReaderLocator.Text(0, quote.length),
        quote = quote,
        createdAt = 10L,
        updatedAt = 10L,
    )

    /** 无 catalog 的旧构造方式：验证 raw 模式。 */
    private fun rawStore(repository: LibraryRepository, stamp: Long = 500L): SqliteAnnotationStore =
        SqliteAnnotationStore(repository) { stamp }

    /** 可变快照：测试里可以模拟「发布前/发布后」的 activeBooks。 */
    private fun catalogStore(
        repository: LibraryRepository,
        catalog: () -> List<BookRow>,
        clock: () -> Long = { 1_000L },
    ): SqliteAnnotationStore = SqliteAnnotationStore(
        repository = repository,
        activeBooks = catalog,
        clock = clock,
    )

    /** 拒绝写入的统一断言：必须抛 IllegalStateException 且说明「书籍已移除」，不许静默返回占位。 */
    private fun assertBookRemoved(block: () -> Unit) {
        val error = assertThrows(IllegalStateException::class.java) { block() }
        assertTrue("拒绝原因必须说明书籍已移除：" + error.message, error.message?.contains("书籍已移除") == true)
    }

    @Test
    fun rawModeWithoutCatalogKeepsLegacyBookId() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:raw"))
        val store = rawStore(repository)

        val added = store.add(annotation(42, "raw"))

        assertTrue("raw 模式仍要分配 id", added.id > 0)
        assertEquals("raw 模式 bookId 原样返回", 42L, added.bookId)
        assertEquals("raw 模式 book_id 原样落库", 42L, repository.annotationRowsForTest().single().bookId)
        assertEquals(1, store.list(42).size)
        assertEquals("空退休批次不写库", 0, store.retireBooks(emptyList(), emptyList()))
        assertNull(repository.annotationRowsForTest().single().deletedAt)
    }

    @Test
    fun retireResolvesRemovedByStableKeyInsteadOfRawId() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:other"))
        repository.saveBook(book(70, "hash:removed"))
        val seed = rawStore(repository)
        seed.add(annotation(42, "keep"))
        seed.add(annotation(70, "purge-1"))
        seed.add(annotation(70, "purge-2"))

        // 删书后只剩 UI 900 指向另一本 canonical 42；removed UI 42 指向 canonical 70。
        val store = catalogStore(repository, catalog = { listOf(book(900, "hash:other")) })
        // removed 行声称 hash:removed，但它的 raw id 42 在 DB 里属于另一本书。
        val purged = store.retireBooks(listOf(book(42, "hash:removed")), emptyList())

        assertEquals("只清 stableKey 解析到的 canonical（70），不猜 raw 42", 2, purged)
        val byBook = repository.annotationRowsForTest().groupBy { it.bookId }
        assertEquals(listOf(1_000L, 1_000L), byBook.getValue(70L).map { it.deletedAt })
        assertNull("raw 42 属于别人的行，一根都不能动", byBook.getValue(42L).single().deletedAt)
        assertEquals("幸存书架身份仍可读取", "keep", store.list(900).single().quote)
        val added = store.add(annotation(900, "still-live"))
        assertTrue("幸存书架身份仍可新增", added.id > 0)
        assertEquals(900L, added.bookId)
        assertEquals(42L, repository.annotationRowsForTest().single { it.id == added.id }.bookId)
    }

    @Test
    fun retireUnknownIdentityPurgesNothing() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:known"))
        rawStore(repository).add(annotation(42, "a"))
        val store = catalogStore(repository, catalog = { listOf(book(42, "hash:known")) })

        assertEquals("解析不到的 removed 一律不清", 0, store.retireBooks(listOf(book(999, "hash:missing")), emptyList()))
        assertEquals("重复 retire 不得突然清库", 0, store.retireBooks(listOf(book(999, "hash:missing")), emptyList()))
        assertNull(repository.annotationRowsForTest().single().deletedAt)
    }

    @Test
    fun aliasKeepsAnnotationsUntilLastAliasIsRemoved() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        val seed = rawStore(repository)
        seed.add(annotation(42, "one"))
        seed.add(annotation(42, "two"))
        var catalog = listOf(book(70, "hash:shared"))
        val store = catalogStore(repository, catalog = { catalog })

        // 同一 stableKey 仍有 alias（70）在架：canonical 42 必须保留。
        assertEquals(
            "还有 alias 在架时不得清",
            0,
            store.retireBooks(listOf(book(42, "hash:shared")), listOf(book(70, "hash:shared"))),
        )
        assertTrue("两行都必须还活着", repository.annotationRowsForTest().all { it.deletedAt == null })

        // 最后一条 alias 也消失后才清 canonical。
        catalog = emptyList()
        assertEquals(2, store.retireBooks(listOf(book(70, "hash:shared")), emptyList()))
        assertEquals(listOf(1_000L, 1_000L), repository.annotationRowsForTest().map { it.deletedAt })
    }

    @Test
    fun staleCatalogStillHonoursRemainingAlias() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        val seed = rawStore(repository)
        seed.add(annotation(42, "one"))
        seed.add(annotation(42, "two"))
        // activeBooks 还没发布新 alias（空表），但 retire 的 remaining 已经带着 70。
        val store = catalogStore(repository, catalog = { emptyList() })

        assertEquals(
            "快照落后时 remaining 必须兜住 canonical",
            0,
            store.retireBooks(listOf(book(42, "hash:shared")), listOf(book(70, "hash:shared"))),
        )
        assertTrue(repository.annotationRowsForTest().all { it.deletedAt == null })
    }

    @Test
    fun liveSnapshotAliasProtectsCanonicalWhenRemainingIsStale() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        val seed = rawStore(repository)
        seed.add(annotation(42, "one"))
        seed.add(annotation(42, "two"))
        // 快照已发布新 alias 70，retire 的 remaining 参数落后（空），removed 是旧 UI 42。
        val store = catalogStore(repository, catalog = { listOf(book(70, "hash:shared")) })

        assertEquals(
            "activeBooks 里的活 alias 必须保护 canonical，禁止按 removed 的 stableKey 反过滤",
            0,
            store.retireBooks(listOf(book(42, "hash:shared")), emptyList()),
        )
        assertTrue("canonical 42 的标注必须全部保留", repository.annotationRowsForTest().all { it.deletedAt == null })

        // 旧 uiId 只拒写，不影响同一 canonical 的新 alias 正常读写。
        assertBookRemoved { store.add(annotation(42, "stale")) }
        val added = store.add(annotation(70, "after"))
        assertTrue(added.id > 0)
        assertEquals(70L, added.bookId)
        assertEquals(3, store.list(70).size)
    }

    @Test
    fun retiredSurvivorCannotProtectCanonicalForever() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        rawStore(repository).add(annotation(42, "only"))
        val store = catalogStore(repository, catalog = { emptyList() })

        // 第一次：9 被退休，但 alias 70 还在架 → 不清，9 进入 retired。
        assertEquals(
            0,
            store.retireBooks(listOf(book(9, "hash:shared")), listOf(book(70, "hash:shared"))),
        )
        // 第二次：remaining 里还挂着已退休的 9；它不能让 canonical 永久免清。
        assertEquals(1, store.retireBooks(listOf(book(42, "hash:shared")), listOf(book(9, "hash:shared"))))
        assertEquals(1_000L, repository.annotationRowsForTest().single().deletedAt)
    }

    @Test
    fun reimportUnderNewUiIdIsWritableWhileOldUiIdStaysRetired() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        val old = rawStore(repository).add(annotation(42, "old"))
        var catalog: List<BookRow> = emptyList()
        val store = catalogStore(repository, catalog = { catalog })

        assertEquals("删 42 时快照里已没有它", 1, store.retireBooks(listOf(book(42, "hash:shared")), emptyList()))

        assertBookRemoved { store.add(annotation(42, "stale-session")) }
        assertEquals("被拒的写入不能留下行", 1, repository.annotationRowsForTest().count { it.bookId == 42L })

        catalog = listOf(book(9, "hash:shared"))
        val added = store.add(annotation(9, "reimport"))
        assertTrue("同 stableKey 的新 uiId 必须可写", added.id > 0)
        assertEquals("返回的 bookId 必须映回 uiId", 9L, added.bookId)
        assertEquals(42L, repository.annotationRowsForTest().single { it.id == added.id }.bookId)
        assertEquals(listOf("reimport"), store.list(9).map { it.quote })
        assertTrue("旧 uiId 不能看到重导入后新书的标注", store.list(42).isEmpty())
        assertEquals(42L, repository.annotationRowsForTest().single { it.id == old.id }.bookId)
    }

    @Test
    fun addSyncsMissingCanonicalRowBeforeInsert() {
        val repository = TestLibraryRepository()
        val store = catalogStore(repository, catalog = { listOf(book(9, "hash:fresh")) })

        val added = store.add(annotation(9, "fresh"))

        assertTrue("DB 缺 canonical 行时 add 不得抛外键错", added.id > 0)
        assertEquals(9L, added.bookId)
        val synced = repository.books().single()
        assertEquals("先同步行、再插标注", synced.id, repository.annotationRowsForTest().single().bookId)
        assertEquals(1, store.list(9).size)
    }

    @Test
    fun retireStampsOneClockValuePerBatch() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:a"))
        repository.saveBook(book(43, "hash:b"))
        val seed = rawStore(repository)
        seed.add(annotation(42, "a1"))
        seed.add(annotation(42, "a2"))
        seed.add(annotation(43, "b1"))
        var catalog: List<BookRow> = listOf(book(43, "hash:b"))
        var reads = 0
        val store = catalogStore(repository, catalog = { catalog }, clock = {
            reads += 1
            1_000L + reads
        })

        assertEquals(2, store.retireBooks(listOf(book(42, "hash:a")), emptyList()))
        assertEquals("一批只读一次时钟", 1, reads)
        val batchA = repository.annotationRowsForTest().filter { it.bookId == 42L }
        assertEquals(listOf(1_001L, 1_001L), batchA.map { it.deletedAt })
        assertEquals(listOf(1_001L, 1_001L), batchA.map { it.updatedAt })

        catalog = emptyList()
        assertEquals(1, store.retireBooks(listOf(book(43, "hash:b")), emptyList()))
        assertEquals(2, reads)
        assertEquals(1_002L, repository.annotationRowsForTest().single { it.bookId == 43L }.deletedAt)
    }

    @Test
    fun retireOnlyTouchesActiveRowsAndKeepsOldStamps() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        repository.saveBook(book(43, "hash:other"))
        val seed = rawStore(repository)
        val alreadyDeleted = seed.add(annotation(42, "already-deleted"))
        repository.removeAnnotationsForBooks(setOf(42L), 111L)
        val active = seed.add(annotation(42, "active"))
        val otherBook = seed.add(annotation(43, "other"))
        val store = catalogStore(repository, catalog = { listOf(book(43, "hash:other")) })

        assertEquals("只数本次真正软删的行", 1, store.retireBooks(listOf(book(42, "hash:shared")), emptyList()))
        val rows = repository.annotationRowsForTest()
        assertEquals("旧软删戳不得被覆盖", 111L, rows.single { it.id == alreadyDeleted.id }.deletedAt)
        assertEquals(1_000L, rows.single { it.id == active.id }.deletedAt)
        assertNull("别的书一行不动", rows.single { it.id == otherBook.id }.deletedAt)
        assertEquals("重复 retire 返回 0", 0, store.retireBooks(listOf(book(42, "hash:shared")), emptyList()))

        // 已软删的行不能被 update 复活。
        val revive = ReaderAnnotation(
            id = alreadyDeleted.id,
            bookId = 42,
            type = ReaderAnnotationType.HIGHLIGHT,
            locator = ReaderLocator.Text(0, 3),
            quote = "already-deleted",
            note = "revive",
        )
        assertNull(store.update(revive))
        assertEquals(111L, repository.annotationRowsForTest().single { it.id == alreadyDeleted.id }.deletedAt)
    }

    @Test
    fun retryAfterBulkDeleteFailureKeepsRetiredAndFirstStamp() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        rawStore(repository).add(annotation(42, "a"))
        val flaky = FlakyBulkDeleteRepository(repository)
        var catalog: List<BookRow> = emptyList()
        var reads = 0
        val store = catalogStore(flaky, catalog = { catalog }, clock = {
            reads += 1
            1_000L * reads
        })

        val first = runCatching { store.retireBooks(listOf(book(42, "hash:shared")), emptyList()) }
        assertTrue("首轮 DAO 失败必须暴露（抛错或返回 0）", first.isFailure || first.getOrNull() == 0)
        assertNull("失败后不得留下半清状态", repository.annotationRowsForTest().single().deletedAt)

        flaky.failNext = false
        assertEquals("重试必须清掉", 1, store.retireBooks(listOf(book(42, "hash:shared")), emptyList()))
        assertEquals("重试沿用首次退休戳", 1_000L, repository.annotationRowsForTest().single().deletedAt)

        // 42 又出现在快照里（同 canonical 被重导入）：retired 仍然压过 catalog。
        catalog = listOf(book(42, "hash:shared"))
        assertBookRemoved { store.add(annotation(42, "late-write")) }
    }

    @Test
    fun listAndUpdateMapCanonicalRowsBackToUiId() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        val store = catalogStore(repository, catalog = { listOf(book(9, "hash:shared")) })

        val added = store.add(annotation(9, "mapped"))
        assertEquals("落库走 canonical", 42L, repository.annotationRowsForTest().single().bookId)

        val listed = store.list(9).single()
        assertEquals("list 必须映回 uiId", 9L, listed.bookId)
        assertEquals(added.id, listed.id)

        val updated = store.update(listed.copy(note = "edited"))
        assertNotNull(updated)
        assertEquals("update 返回值同样映回 uiId", 9L, requireNotNull(updated).bookId)
        assertEquals("edited", requireNotNull(updated).note)
        assertEquals("canonical book_id 不得被 UI id 覆写", 42L, repository.annotationRowsForTest().single().bookId)
    }

    @Test
    fun updateChecksRetirementByRequestedUiId() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        val row = rawStore(repository).add(annotation(42, "kept"))
        val store = catalogStore(repository, catalog = { listOf(book(42, "hash:shared"), book(9, "hash:shared")) })

        // 42 退休时 alias 9 仍在架：canonical 42 不清，但 42 这个 uiId 永久退休。
        assertEquals(
            0,
            store.retireBooks(listOf(book(42, "hash:shared")), listOf(book(9, "hash:shared"))),
        )
        assertNull("canonical 行必须还活着", repository.annotationRowsForTest().single().deletedAt)

        // 旧 session 仍拿 42 发起 update：现存行 canonical 也是 42，只有按请求 uiId 判退休才拦得住。
        val stale = ReaderAnnotation(
            id = row.id,
            bookId = 42,
            type = ReaderAnnotationType.HIGHLIGHT,
            locator = ReaderLocator.Text(0, 4),
            quote = "kept",
            note = "hijack",
        )
        assertNull(store.update(stale))
        assertEquals("", repository.annotationRowsForTest().single { it.id == row.id }.note)
    }

    @Test
    fun updateRejectsRowFromAnotherCanonical() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        repository.saveBook(book(77, "hash:other"))
        val foreign = rawStore(repository).add(annotation(77, "foreign"))
        val store = catalogStore(repository, catalog = { listOf(book(9, "hash:shared")) })

        val smuggled = ReaderAnnotation(
            id = foreign.id,
            bookId = 9,
            type = ReaderAnnotationType.HIGHLIGHT,
            locator = ReaderLocator.Text(0, 7),
            quote = "foreign",
            note = "hijack",
        )

        assertNull("请求 canonical 42 ≠ 现存行 canonical 77，必须拒绝", store.update(smuggled))
        assertEquals("", repository.annotationRowsForTest().single { it.id == foreign.id }.note)
    }

    @Test
    fun staleSessionCannotEditReimportedBook() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        rawStore(repository).add(annotation(42, "old"))
        var catalog: List<BookRow> = emptyList()
        val store = catalogStore(repository, catalog = { catalog })
        store.retireBooks(listOf(book(42, "hash:shared")), emptyList())

        catalog = listOf(book(9, "hash:shared"))
        val fresh = store.add(annotation(9, "new"))
        assertTrue(fresh.id > 0)

        val stale = ReaderAnnotation(
            id = fresh.id,
            bookId = 42,
            type = ReaderAnnotationType.HIGHLIGHT,
            locator = ReaderLocator.Text(0, 3),
            quote = "new",
            note = "hijack",
        )

        assertNull("旧 uiId 不能改新书的行", store.update(stale))
        assertEquals("", repository.annotationRowsForTest().single { it.id == fresh.id }.note)
        assertTrue(store.list(42).isEmpty())
    }

    @Test
    fun pendingUnmappedRetirementKeepsOldUiIdRetired() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:known"))
        var catalog: List<BookRow> = listOf(book(42, "hash:known"))
        val store = catalogStore(repository, catalog = { catalog })

        // stableKey 在 DB 里不存在：这次退休只能进 pending，清不到任何行。
        assertEquals(0, store.retireBooks(listOf(book(999, "hash:ghost")), emptyList()))

        // pending 允许被丢掉，但旧 uiId 的退休是永久的：即便快照又列出 999，也不许补行写入。
        catalog = listOf(book(42, "hash:known"), book(999, "hash:ghost"))
        assertBookRemoved { store.add(annotation(999, "ghost")) }
        assertTrue(repository.annotationRowsForTest().isEmpty())
    }

    @Test
    fun addForInactiveOrEmptyCatalogThrows() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        var catalog: List<BookRow> = listOf(book(42, "hash:shared"))
        val store = catalogStore(repository, catalog = { catalog })

        assertBookRemoved { store.add(annotation(7, "not-on-shelf")) }
        catalog = emptyList()
        assertBookRemoved { store.add(annotation(42, "empty-catalog")) }
        assertTrue("被拒的写入不能留下行", repository.annotationRowsForTest().isEmpty())
    }

    @Test
    fun inFlightAddLandsThenRetirePurgesIt() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val blocking = BlockingAddRepository(repository, entered, gate)
        // add 期间 42 仍在架（否则会被「未激活」先拦掉，测不到在途）；retire 前快照已发布删后状态。
        var catalog: List<BookRow> = listOf(book(42, "hash:shared"))
        val store = catalogStore(blocking, catalog = { catalog })
        val pool = Executors.newFixedThreadPool(2)
        try {
            val addFuture = pool.submit<ReaderAnnotation> { store.add(annotation(42, "inflight")) }
            assertTrue("add 必须真的进到 DAO", entered.await(5, TimeUnit.SECONDS))
            catalog = emptyList()
            val retireFuture = pool.submit<Int> {
                store.retireBooks(listOf(book(42, "hash:shared")), emptyList())
            }
            gate.countDown()
            addFuture.get(5, TimeUnit.SECONDS)
            retireFuture.get(5, TimeUnit.SECONDS)

            assertEquals(
                "两种顺序都不许留下 active 孤儿行",
                0,
                repository.annotationRowsForTest().count { it.bookId == 42L && it.deletedAt == null },
            )
            assertBookRemoved { store.add(annotation(42, "after")) }
        } finally {
            gate.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun inFlightRetireRejectsLateAdd() {
        val repository = TestLibraryRepository()
        repository.saveBook(book(42, "hash:shared"))
        rawStore(repository).add(annotation(42, "existing"))
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val blocking = BlockingBulkDeleteRepository(repository, entered, gate)
        // 真实时序：删书提交 → Runtime 先把删后快照发布成「42 不在架」→ 再调 retire，
        // 所以 retire 读到的 catalog 必须是空的（否则 survivors 会正当地保护 canonical，purge 应为 0）。
        var catalog: List<BookRow> = emptyList()
        val store = catalogStore(blocking, catalog = { catalog })
        val pool = Executors.newFixedThreadPool(2)
        try {
            val retireFuture = pool.submit<Int> {
                store.retireBooks(listOf(book(42, "hash:shared")), emptyList())
            }
            assertTrue("retire 必须真的进到 DAO", entered.await(5, TimeUnit.SECONDS))
            // 快照把 42 又列回来（重导入/回填），retired 已标记：迟到 add 仍必须抛。
            catalog = listOf(book(42, "hash:shared"))
            val addFuture = pool.submit<ReaderAnnotation> { store.add(annotation(42, "late")) }
            gate.countDown()

            val failure = assertThrows(ExecutionException::class.java) { addFuture.get(5, TimeUnit.SECONDS) }
            assertTrue("迟到 add 的失败原因必须是拒绝写入，不是超时/中断", failure.cause is IllegalStateException)
            assertTrue(
                "拒绝原因必须说明书籍已移除：" + failure.cause?.message,
                failure.cause?.message?.contains("书籍已移除") == true,
            )
            assertEquals("既有行要被清掉", 1, retireFuture.get(5, TimeUnit.SECONDS))
            assertEquals(
                0,
                repository.annotationRowsForTest().count { it.bookId == 42L && it.deletedAt == null },
            )
        } finally {
            gate.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun sameStoreReimportAfterPhysicalDeleteUsesNewCanonicalNotDeadCache() {
        // BLOCKER 回归（同一个 store 实例）：canonicalCache 里缓存的 42 在 books 行被物理删除后
        // 就是死 id。若 retireBooks 不清缓存，重导入拿到新 uiId 9 后 add 会直插 annotations(book_id=42)：
        // 内存 repository 不校验外键，所以这里必须断言「落库到新 canonical 行」，真实 SQLite 才是
        // FOREIGN KEY constraint failed。旧的 reimportUnderNewUiId… 用例每次新建 store，绕过了这条缓存。
        val repository = TestLibraryRepository()
        val removedRow = book(42, "hash:shared")
        repository.saveBook(removedRow)
        var catalog: List<BookRow> = listOf(removedRow)
        val store = catalogStore(repository, catalog = { catalog })

        val seeded = store.add(annotation(42, "before-delete"))
        assertEquals("首次 add 解析出的 canonical 必须是 42", 42L, repository.annotationRowsForTest().single { it.id == seeded.id }.bookId)

        assertEquals(1, store.retireBooks(listOf(removedRow), emptyList()))
        assertTrue("行被物理删除（LibraryStore.purgeRemovedBookRows 的等价动作）", repository.deleteBook(42))

        catalog = listOf(book(9, "hash:shared"))
        val added = store.add(annotation(9, "after-reimport"))

        assertTrue("重导入后必须可写", added.id > 0)
        assertEquals("返回的 bookId 映回新 uiId", 9L, added.bookId)
        assertEquals(
            "标注必须落到新 canonical 行，不能复用已删的 42",
            9L,
            repository.annotationRowsForTest().single { it.id == added.id }.bookId,
        )
        assertEquals("重导入必须把 stableKey 重新同步成新行", listOf(9L), repository.books().map { it.id })
        assertEquals(listOf("after-reimport"), store.list(9).map { it.quote })
        assertTrue("旧 uiId 永久退休，不能看到新书的标注", store.list(42).isEmpty())
    }

    @Test
    fun invalidateCanonicalIdsDropsDeadMappingAfterPhysicalDelete() {
        // 兜底入口：不经过 retireBooks（等价于 retire 解析读库失败，或删除提交前有在途 add
        // 把同一 canonical 重新填回缓存），物理删行后直接按 id 失效也必须让重导入落到新行。
        val repository = TestLibraryRepository()
        val removedRow = book(42, "hash:shared")
        repository.saveBook(removedRow)
        var catalog: List<BookRow> = listOf(removedRow)
        val store = catalogStore(repository, catalog = { catalog })

        val seeded = store.add(annotation(42, "before-delete"))
        assertEquals(42L, repository.annotationRowsForTest().single { it.id == seeded.id }.bookId)

        assertTrue("物理删行（LibraryStore.purgeRemovedBookRows 的等价动作）", repository.deleteBook(42))
        store.invalidateCanonicalIds(setOf(42))

        catalog = listOf(book(9, "hash:shared"))
        val added = store.add(annotation(9, "after-fallback"))

        assertEquals(9L, added.bookId)
        assertEquals(
            "兜底失效后必须落到新 canonical 行",
            9L,
            repository.annotationRowsForTest().single { it.id == added.id }.bookId,
        )
        assertEquals(listOf(9L), repository.books().map { it.id })
        assertEquals(listOf("after-fallback"), store.list(9).map { it.quote })

        // 空集 no-op：不能因为调用一次空失效就把刚回填的缓存清掉。
        store.invalidateCanonicalIds(emptySet())
        assertEquals(listOf("after-fallback"), store.list(9).map { it.quote })
    }
}

/** 只让批量软删失败一次：验证「先退休、后落库」的失败语义。 */
private class FlakyBulkDeleteRepository(
    private val delegate: LibraryRepository,
) : LibraryRepository by delegate {
    var failNext: Boolean = true

    override fun removeAnnotationsForBooks(bookIds: Set<Long>, deletedAt: Long): Int {
        if (failNext) throw IllegalStateException("bulk soft delete failed (test)")
        return delegate.removeAnnotationsForBooks(bookIds, deletedAt)
    }
}

/** 在 addAnnotation 里挂住，模拟「add 已进入数据层、retire 随后到」。 */
private class BlockingAddRepository(
    private val delegate: LibraryRepository,
    private val entered: CountDownLatch,
    private val gate: CountDownLatch,
) : LibraryRepository by delegate {
    override fun addAnnotation(row: AnnotationRow): Long {
        entered.countDown()
        check(gate.await(5, TimeUnit.SECONDS)) { "BlockingAddRepository 等待放行超时" }
        return delegate.addAnnotation(row)
    }
}

/** 在批量软删里挂住，模拟「retire 已标记 retired、DAO 还没落库，add 迟到」。 */
private class BlockingBulkDeleteRepository(
    private val delegate: LibraryRepository,
    private val entered: CountDownLatch,
    private val gate: CountDownLatch,
) : LibraryRepository by delegate {
    override fun removeAnnotationsForBooks(bookIds: Set<Long>, deletedAt: Long): Int {
        entered.countDown()
        check(gate.await(5, TimeUnit.SECONDS)) { "BlockingBulkDeleteRepository 等待放行超时" }
        return delegate.removeAnnotationsForBooks(bookIds, deletedAt)
    }
}

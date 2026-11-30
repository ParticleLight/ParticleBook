package app.particlebook.android.data

import android.content.Context
import android.util.Log
import app.particlebook.android.reader.AnnotationStore
import app.particlebook.android.reader.ReaderAnnotation

/**
 * P1-b 数据层启动入口：SQLite 单例 + 标注存储的进程级装配。
 *
 * - [prewarm] 在首帧后由 Activity 调一次，后台线程打开数据库；不阻塞冷启动。
 * - [lazyAnnotationStore] 返回给 Compose 的稳定对象；真正读写时才解析单例。
 * - 读写必须由调用方放到 IO dispatcher（AnnotationStore 契约为同步）。
 *
 * 这样即使 prewarm 还没跑完，第一次标注操作也会走 [ensure] 完成初始化；
 * 正常路径下用户在打开阅读器/标注时 prewarm 早已结束，不会在主线程开库。
 */
object LibraryRuntime {
    private const val TAG = "PBLibraryRuntime"

    private val lock = Any()

    @Volatile
    private var annotationStore: SqliteAnnotationStore? = null

    // Published by the committed JSON catalog only; publishing never opens SQLite or takes the writer lock.
    @Volatile
    private var annotationCatalog: List<BookRow> = emptyList()

    @Volatile
    private var prewarmStarted = false

    @Volatile
    private var catalogReady = false

    /** 首帧后调用：后台打开 SQLite，失败只记日志，不阻塞 UI。 */
    fun prewarm(context: Context) {
        if (prewarmStarted) return
        synchronized(lock) {
            if (prewarmStarted) return
            prewarmStarted = true
        }
        val appContext = context.applicationContext
        Thread({
            runCatching { ensure(appContext) }
                .onFailure { Log.w(TAG, "SQLite prewarm failed; will retry on first use", it) }
        }, "pb-sqlite-init").apply { isDaemon = true }.start()
    }

    /**
     * 书架同步前的数据层准备：开库 + 执行一次旧数据迁移（保留 books.json 原文件）。
     * 迁移失败只记日志，随后仍允许 CatalogSync 把当前书架写入 SQLite；
     * 失败结果由 P1 验收/诊断读取日志，不阻断阅读。
     */
    fun ensureCatalogReady(context: Context) {
        if (catalogReady) return
        synchronized(lock) {
            if (catalogReady) return
            val appContext = context.applicationContext
            ensure(appContext)
            // A014-3：只有确实存在旧 books.json 时才备份，避免每次冷启都复制一个空库。
            val legacyBooks = java.io.File(appContext.filesDir, "books.json")
            if (legacyBooks.isFile) {
                runCatching { LibraryDatabaseProvider.backupBeforeMigration(appContext) }
                    .onSuccess { backup ->
                        if (backup != null) Log.i(TAG, "pre-migration db backup: " + backup.absolutePath)
                    }
                    .onFailure { Log.w(TAG, "pre-migration db backup failed; migration will still run", it) }
            }
            runCatching { LibraryDatabaseProvider.migrateLegacy(appContext, preserveSource = true) }
                .onSuccess { Log.i(TAG, "legacy migration: " + it.javaClass.simpleName) }
                .onFailure { Log.w(TAG, "legacy migration failed; catalog sync will continue", it) }
            catalogReady = true
        }
    }

    /** 打开/复用 SQLite 并返回标注存储；可由任意线程调用（内部串行）。 */
    fun ensure(context: Context): AnnotationStore = ensureAnnotationStore(context)

    private fun ensureAnnotationStore(context: Context): SqliteAnnotationStore =
        annotationStore ?: synchronized(lock) {
            annotationStore ?: SqliteAnnotationStore(
                LibraryDatabaseProvider.initialize(context.applicationContext),
                activeBooks = { annotationCatalog },
            ).also { annotationStore = it }
        }

    /**
     * Pure in-memory publication from LibraryStore.onCommitted; safe before prewarm finishes.
     *
     * 只发布“当前” committed 快照：close() 之后再用关闭前的快照发布，等于把旧会话的书架映射又装回去（F6）。
     */
    fun publishAnnotationCatalog(rows: List<BookRow>) {
        annotationCatalog = rows.toList()
    }

    /** Committed removals share the exact reader-store monitor, including before first annotation use. */
    fun retireBookAnnotations(context: Context, removed: List<BookRow>, remaining: List<BookRow>): Int =
        ensureAnnotationStore(context.applicationContext).retireBooks(removed, remaining)

    /** 给 Compose 的稳定句柄；方法调用时才解析单例。 */
    fun lazyAnnotationStore(context: Context): AnnotationStore =
        LazyAnnotationStore(context.applicationContext)

    /** 已初始化时返回单例，未初始化返回 null；供只读诊断使用。 */
    fun annotationStoreOrNull(): SqliteAnnotationStore? = annotationStore

    /**
     * 物理删行后的标注缓存兜底失效：把 store 里已缓存的 stableKey → canonical 映射按 value 清掉。
     *
     * **未初始化时 no-op**：只读 [annotationStore] 这个引用，不打开 DB、不创建 store、不碰
     * retired/pending；因此冷启动早期调用它不会把 SQLite 提前拉起来。空集同样直接返回。
     */
    fun invalidateCanonicalIds(ids: Set<Long>) {
        if (ids.isEmpty()) return
        annotationStoreOrNull()?.invalidateCanonicalIds(ids)
    }

    fun repository(context: Context): LibraryRepository =
        LibraryDatabaseProvider.initialize(context.applicationContext)

    /**
     * 跨书全文索引的写入端口；与标注/书架共享同一个 SQLite 单例。
     * 方法同步，调用方负责放到 IO dispatcher（触发点见 reader/search/EpubSearchIndexing）。
     */
    fun searchIndexStore(context: Context): SearchIndexStore =
        LibraryDatabaseProvider.searchIndexStore(context.applicationContext)

    /**
     * 关闭单例并丢弃本对象持有的引用；可安全重复调用（幂等，不抛）。
     *
     * - [annotationStore] 置空：SqliteAnnotationStore 持有的 repository/DAO 引用、retired/pending/canonicalCache
     *   随对象一起变成垃圾，下一次 [ensure] 用重新打开的连接重建；
     * - [annotationCatalog] 置空：关闭后重建的 store 绝不能拿上一次会话（连接已关，甚至是另一个库）的书架
     *   快照去解析 stableKey → canonical id，否则标注会写到错书或被静默丢弃（F6）；
     * - [prewarmStarted]/[catalogReady] 复位，下次 [prewarm] / [ensureCatalogReady] 走完整初始化。
     *
     * 只释放本对象持有的引用：SQLite 连接由 [LibraryDatabaseProvider.close] 关闭，其它仍持有 repository 的
     * 调用方（LibraryStore/ProgressCatalog/索引器）必须自己重建，不能继续复用旧仓库。已在跑的 prewarm
     * 线程不会被取消；它最多把库重新打开，不会发布 catalog，所以旧书架快照不会复活。
     *
     * 当前调用面（2026-11 核查）：生产代码没有 close() 调用方，只有测试（LibraryRuntimeLifecycleTest）与
     * 未来「退出登录 / 切换书架根目录」这类生命周期才会调；进程从不关闭本对象。因此本方法清空发布态
     * 属于测试与未来生命周期的防护，而不是当前进程会走到的路径。
     *
     * 与之配套的是发布侧的顺序保证：唯一发布者 [publishAnnotationCatalog] 由 LibraryStore 的 onCommitted
     * 驱动，而 LibraryIndexStore.dispatchCommitted 会丢弃「已被更新提交覆盖」的旧版本回调（版本号比较），
     * 所以即便回调晚到，写进来的也是当时最新的 committed 书架，而不是更旧的一份快照。若将来真的引入
     * close() 调用方（同进程可能出现两个书架根目录），就必须再加 generation 守卫让关闭前后的发布分代，
     * 否则「close 之后晚到的发布」会把上一个会话的映射装回来（F6 的残留窗口）。
     */
    fun close() {
        synchronized(lock) {
            annotationStore = null
            annotationCatalog = emptyList()
            prewarmStarted = false
            catalogReady = false
        }
        LibraryDatabaseProvider.close()
    }
}

/** 轻量代理：把「第一次真正标注」之前的开库成本从组合期挪到调用期。 */
private class LazyAnnotationStore(private val context: Context) : AnnotationStore {
    private val delegate: AnnotationStore get() = LibraryRuntime.ensure(context)

    override fun list(bookId: Long): List<ReaderAnnotation> = delegate.list(bookId)

    override fun add(annotation: ReaderAnnotation): ReaderAnnotation = delegate.add(annotation)

    override fun update(annotation: ReaderAnnotation): ReaderAnnotation? = delegate.update(annotation)

    override fun remove(annotationId: Long): Boolean = delegate.remove(annotationId)
}

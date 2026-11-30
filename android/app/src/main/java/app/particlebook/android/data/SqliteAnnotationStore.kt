package app.particlebook.android.data

import app.particlebook.android.reader.AnnotationStore
import app.particlebook.android.reader.ReaderAnnotation
import app.particlebook.android.reader.ReaderAnnotationType
import app.particlebook.android.reader.ReaderLocator
import java.util.Locale

/**
 * P1-A021 标注持久化实现：AnnotationStore 契约 → AnnotationRow/SQLite。
 *
 * - locator 统一用 [ReaderLocator.encode] 写入 locator_json；decode 失败的行保留为占位行并带 locatorError/rawLocatorJson，不让整本书打不开。
 * - DB 的 kind 只有 bookmark/highlight/note；PDF 标注暂存为 highlight（P2 再拆）。
 * - add 分配数据库 id；update 只允许改 quote/note/color/updatedAt，locator/type/createdAt 不可变。
 * - remove 走软删，重复删除返回 false。
 *
 * 删书与标注写入的串行化：
 * - [retireBooks] 只把「书架 UI id」加入进程内 retired 集；stableKey 仅用于解析 SQLite canonical id，
 *   绝不被退休。这样同一本书重新导入拿到新 UI id 后仍可写，旧 UI id 永远拒绝。
 * - [activeBooks] 是书架已提交快照。null 表示旧调用点未接线，保持 raw id 语义；
 *   生产 Runtime 初始为空，读者须在书架提交发布后调用；未就绪时保持拒写，不回退猜测 raw id。
 * - 所有写路径与退休共用同一个 monitor；这不是跨 JSON/SQLite 的事务，只是进程内串行闭环。
 *
 * 同步 API；调用方负责放到 IO dispatcher。
 */
class SqliteAnnotationStore(
    private val repository: LibraryRepository,
    private val activeBooks: () -> List<BookRow>? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
) : AnnotationStore {

    private val monitor = Any()
    private val retired = HashSet<Long>()
    private val pending = LinkedHashMap<Long, PendingRemoval>()

    // stableKey 是稳定身份，canonical id 由 DB 镜像长期保留；只做正向缓存，
    // 未命中的 key 不缓存，避免把「书还没同步」固化成空映射。
    // store 生命周期与 LibraryRuntime 单例绑定，close 后重建即自然失效。
    // 注意：书被物理删除后旧 canonical 会变成死行（LibraryStore.purgeRemovedBookRows），
    // 所以 retireBooks 必须按 canonical 值反向清缓存；否则同一 stableKey 重新入库拿到新 id 后，
    // add 会拿死 id 直插 annotations.book_id，真实 SQLite 直接 FOREIGN KEY constraint failed。
    private val canonicalCache = HashMap<String, Long>()

    override fun list(bookId: Long): List<ReaderAnnotation> = synchronized(monitor) {
        if (bookId in retired) return@synchronized emptyList()

        val catalog = activeBooks()
        if (catalog == null) {
            return@synchronized repository.annotations(bookId)
                .asSequence()
                .map { row -> toAnnotation(row) }
                .sortedWith(compareBy({ it.createdAt }, { it.id }))
                .toList()
        }

        val requested = requestedBook(catalog, bookId) ?: return@synchronized emptyList()
        val canonical = canonicalFor(requested) ?: return@synchronized emptyList()
        return@synchronized repository.annotations(canonical)
            .asSequence()
            .map { row -> toAnnotation(row, uiBookId = bookId) }
            .sortedWith(compareBy({ it.createdAt }, { it.id }))
            .toList()
    }

    override fun add(annotation: ReaderAnnotation): ReaderAnnotation {
        return synchronized(monitor) {
            // 非空持久接口的 add 只有真实落库才算成功。删书提交后旧 UI id 的迟到写入
            // 必须显式失败，不能伪造一个 id=0 的“成功”让调用方以为已落库。
            if (annotation.bookId in retired) throw IllegalStateException("书籍已移除")

            val catalog = activeBooks()
            val now = clock()
            if (catalog == null) {
                val persisted = insert(annotation, annotation.bookId, now)
                return@synchronized toAnnotation(persisted)
            }

            val requested = requestedBook(catalog, annotation.bookId)
                ?: throw IllegalStateException("书籍已移除")
            val canonical = canonicalFor(requested)
            if (canonical != null) {
                val persisted = insert(annotation, canonical, now)
                return@synchronized toAnnotation(persisted, uiBookId = annotation.bookId)
            }

            // 新导入的书可能还没被 reading-progress 同步进 SQLite。此时先在同一事务里按
            // stableKey upsert 书本行，再插标注，避免真实 SQLite 的外键失败。
            val cacheKey = requested.stableKey.trim()
            var syncedCanonical: Long? = null
            val persisted = repository.transaction { tx ->
                val synced = CatalogSync.syncBookIds(tx, listOf(requested))[requested.id]
                if (synced == null) {
                    null
                } else {
                    syncedCanonical = synced
                    val row = rowFor(annotation, synced, now)
                    val id = tx.addAnnotation(row)
                    tx.annotationById(id) ?: row.copy(id = id)
                }
            }
            if (persisted != null && cacheKey.isNotEmpty()) {
                syncedCanonical?.let { canonicalCache[cacheKey] = it }
            }
            return@synchronized persisted?.let {
                toAnnotation(it, uiBookId = annotation.bookId)
            } ?: throw IllegalStateException("书籍已移除")
        }
    }

    override fun update(annotation: ReaderAnnotation): ReaderAnnotation? {
        return synchronized(monitor) {
            if (annotation.id <= 0) return@synchronized null
            val existing = repository.annotationById(annotation.id) ?: return@synchronized null

            val catalog = activeBooks()
            if (catalog == null) {
                // 即使回退到 raw 模式，也不允许拿伪造的 bookId 改别的书的行。
                if (annotation.bookId in retired) return@synchronized null
                if (annotation.bookId != existing.bookId) return@synchronized null
                val persisted = updateRow(existing, annotation) ?: return@synchronized null
                return@synchronized toAnnotation(persisted)
            }

            // 先验 requested UI id 是否已退休；再用它解析 canonical，最后与真实行身份比对。
            // 不能反过来拿 existing.bookId 查 retired：existing 存的是 canonical，retired 存的是旧 UI id。
            if (annotation.bookId in retired) return@synchronized null
            val requested = requestedBook(catalog, annotation.bookId)
                ?: return@synchronized null
            val canonical = canonicalFor(requested) ?: return@synchronized null
            if (canonical != existing.bookId) return@synchronized null

            val persisted = updateRow(existing, annotation) ?: return@synchronized null
            toAnnotation(persisted, uiBookId = annotation.bookId)
        }
    }

    override fun remove(annotationId: Long): Boolean = synchronized(monitor) {
        if (annotationId <= 0) return@synchronized false
        repository.removeAnnotation(annotationId)
    }

    /**
     * 记录已提交的书架删除，并软删这些书仍在 SQLite 里的未删标注。
     *
     * [removed] 是本次真正从书架移除的提交行；[remaining] 是删除提交后的全部书架行
     * （包含同 stableKey 的存活 alias）。canonical 一律按 stableKey 解析；解析不到就零清理，
     * 绝不拿 raw UI id 去猜。返回实际从「未删」变为「已删」的标注行数。
     *
     * 失败语义：先把 retired/pending 记到内存，再调用 DAO。DAO 抛错时 pending 保留，下一次
     * 非空 [retireBooks] 会重试；retired 不会因重试成功而解除。进程被杀会丢内存状态，
     * 这是既有 best-effort 边界，不宣称 JSON/SQLite 原子。
     */
    fun retireBooks(removed: List<BookRow>, remaining: List<BookRow>): Int = synchronized(monitor) {
        if (removed.isEmpty()) return@synchronized 0

        // 已退休且没有 pending 的 id 是「已清重复」：不再读时钟、不再写库。
        // 同一批新 id 只读一次时钟；已 pending 的组保留首次时间戳。
        val newRows = removed.filter { it.id > 0 && it.id !in retired && it.id !in pending }
        val newStamp = if (newRows.isEmpty()) null else clock()
        newRows.forEach { row ->
            retired += row.id
            pending[row.id] = PendingRemoval(row, checkNotNull(newStamp))
        }
        if (pending.isEmpty()) return@synchronized 0

        val pendingRows = pending.values.toList()
        val activeSnapshot = activeBooks()

        // 只要 UI id 没被退休，它就是活着的 alias，即便 remaining 参数落后于已发布的
        // activeBooks 快照。stableKey 只用于解析 canonical，不能反过来把同 key 的活别名排除。
        val survivors = (activeSnapshot.orEmpty() + remaining)
            .filterNot { it.id in retired }
            .distinctBy { it.id }

        val canonicalByKey = canonicalByStableKey(pendingRows.map { it.row } + survivors)
        val survivingCanonical = survivors.mapNotNull { row ->
            canonicalByKey[row.stableKey.trim()]
        }.toSet()

        val purge = ArrayList<Pair<PendingRemoval, Long>>(pendingRows.size)
        pendingRows.forEach { entry ->
            val canonical = canonicalByKey[entry.row.stableKey.trim()]
            if (canonical == null || canonical in survivingCanonical) {
                // 解析不到 canonical 时不猜 raw；存活 alias 保护同一 canonical。
                // 两种情况都不需要下次重试，清 pending 只保留 retired 的永久拒写语义。
                pending.remove(entry.row.id)
            } else {
                purge += entry to canonical
            }
        }

        // 物理删除的 canonical 不能再留在缓存里：死 id 会被下一次 add 直接拿去插 annotations，
        // 真实 SQLite 抛 FOREIGN KEY constraint failed（表现为重导入后标注写不进去、列表为空）。
        // 按「本次真正 purge、且没有任何存活 alias 引用」的值反向清；存活 alias 的 canonical
        // 仍被 survivingCanonical 引用，必须保留（不是为省一次查询）。
        // 放在 DAO 之前：即使下面 purge 写库抛错，books 行仍可能在 LibraryStore 的清理链里被删，
        // 缓存不能因为 DAO 失败而留着死 id；多查一次 books() 是无害的代价。
        val purgedCanonical = purge.mapTo(HashSet(purge.size)) { it.second }
        val deadCanonical = purgedCanonical - survivingCanonical
        if (deadCanonical.isNotEmpty()) {
            canonicalCache.entries.removeAll { it.value in deadCanonical }
        }

        var changed = 0
        purge.groupBy { it.first.deletedAt }.forEach { (stamp, entries) ->
            changed += repository.removeAnnotationsForBooks(
                entries.mapTo(HashSet(entries.size)) { it.second },
                stamp,
            )
            entries.forEach { pending.remove(it.first.row.id) }
        }
        changed
    }

    /**
     * 物理删行后的兜底失效：把 canonicalCache 里 **value 命中 [ids]** 的条目移除。
     *
     * 正常路径由 [retireBooks] 主动失效；这个入口兜住两种窗口：
     * - retireBooks 在 [canonicalByStableKey] 读库时抛错，缓存来不及清，而书架侧仍会物理删行；
     * - 删除提交前有在途 add 又从 [canonicalByStableKey] 把同一个已删 id 填回缓存。
     *
     * 只动 canonicalCache，不改变 retired/pending，也不读写 DB；空集直接返回。
     * 行其实还活着时失效同样无害：下一次解析会重新查库并回填同一个 id，只是多一次查询。
     */
    fun invalidateCanonicalIds(ids: Set<Long>) {
        if (ids.isEmpty()) return
        synchronized(monitor) {
            canonicalCache.entries.removeAll { it.value in ids }
        }
    }

    private fun insert(annotation: ReaderAnnotation, bookId: Long, now: Long): AnnotationRow {
        val row = rowFor(annotation, bookId, now)
        val id = repository.addAnnotation(row)
        return repository.annotationById(id) ?: row.copy(id = id)
    }

    private fun updateRow(existing: AnnotationRow, annotation: ReaderAnnotation): AnnotationRow? {
        val updated = existing.copy(
            quote = annotation.quote,
            note = annotation.note,
            color = annotation.color,
            updatedAt = clock(),
        )
        if (!repository.updateAnnotation(updated)) return null
        return repository.annotationById(annotation.id) ?: updated
    }

    private fun rowFor(annotation: ReaderAnnotation, bookId: Long, now: Long): AnnotationRow =
        AnnotationRow(
            bookId = bookId,
            kind = kindFor(annotation.type),
            locatorJson = annotation.locator.encode(),
            quote = annotation.quote,
            note = annotation.note,
            color = annotation.color,
            createdAt = annotation.createdAt.takeIf { it > 0 } ?: now,
            updatedAt = annotation.updatedAt.takeIf { it > 0 } ?: now,
        )

    /** BookRow.id 就是当前书架 UI id；legacyId 只是历史 metadata，不能作为路由键。 */
    private fun requestedBook(catalog: List<BookRow>, uiId: Long): BookRow? =
        catalog.firstOrNull { it.id == uiId }

    /** 只解析已经存在的 canonical 行；调用方不得依赖它创建书。 */
    private fun canonicalFor(row: BookRow): Long? =
        canonicalByStableKey(listOf(row))[row.stableKey.trim()]

    /**
     * 批量解析 stableKey → canonical SQLite id。只读现有 books，不 upsert。
     * 正向缓存命中直接返回；miss 的 key 合并成一次 books() 查询，仍未解析到的 key
     * 不写缓存，避免把「书还没同步」固化成错误身份。
     */
    private fun canonicalByStableKey(rows: Collection<BookRow>): Map<String, Long> {
        val result = HashMap<String, Long>()
        val missing = LinkedHashSet<String>()
        rows.forEach { row ->
            val key = row.stableKey.trim()
            if (key.isEmpty()) return@forEach
            val cached = canonicalCache[key]
            if (cached != null) {
                result[key] = cached
            } else {
                missing += key
            }
        }
        if (missing.isEmpty()) return result
        repository.books().forEach { book ->
            val key = book.stableKey.trim()
            if (key in missing) {
                canonicalCache[key] = book.id
                result[key] = book.id
            }
        }
        return result
    }

    private fun toAnnotation(row: AnnotationRow, uiBookId: Long = row.bookId): ReaderAnnotation {
        val type = typeFor(row.kind) ?: ReaderAnnotationType.HIGHLIGHT
        val locator = ReaderLocator.decode(row.locatorJson)
        return ReaderAnnotation(
            id = row.id,
            bookId = uiBookId,
            type = type,
            // A021-6：坏 locator 不再被静默丢弃；占位 Text(0) 只用于满足非空模型，
            // UI 依据 locatorError 显示「位置不可用」，并禁止跳转。
            locator = locator ?: ReaderLocator.Text(0),
            quote = row.quote,
            note = row.note,
            color = row.color,
            createdAt = row.createdAt,
            updatedAt = row.updatedAt,
            locatorError = if (locator == null) "位置不可用" else null,
            rawLocatorJson = if (locator == null) row.locatorJson else null,
        )
    }

    private fun kindFor(type: ReaderAnnotationType): String = when (type) {
        ReaderAnnotationType.BOOKMARK -> "bookmark"
        ReaderAnnotationType.HIGHLIGHT -> "highlight"
        ReaderAnnotationType.NOTE -> "note"
        // DB CHECK 只允许三种 kind；PDF 标注暂时落 highlight，读回为 HIGHLIGHT，P2 再拆分。
        ReaderAnnotationType.PDF -> "highlight"
    }

    private fun typeFor(kind: String): ReaderAnnotationType? = when (kind.trim().lowercase(Locale.ROOT)) {
        "bookmark" -> ReaderAnnotationType.BOOKMARK
        "highlight" -> ReaderAnnotationType.HIGHLIGHT
        "note" -> ReaderAnnotationType.NOTE
        else -> null
    }

    private data class PendingRemoval(
        val row: BookRow,
        val deletedAt: Long,
    )
}

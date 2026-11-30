package app.particlebook.android.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import app.particlebook.android.data.backup.LibraryBackupLayout
import app.particlebook.android.data.backup.RestoreCoordinator
import java.io.File

/**
 * 进程内 SQLite 单例。
 *
 * 用法（P1 接入方）：
 * 1. 在 Application/Activity 启动时调用 [initialize]（内部只打开一次）；
 * 2. 所有读写通过 [repository] 或 [migrateLegacy]；
 * 3. 测试/进程退出时调用 [close]。
 *
 * 约束：
 * - 所有方法同步；repository 的读写由调用方放到 IO dispatcher（主线程零 IO）；
 * - SQLite 仍是单写者模型，写操作应由接入层的单写者队列串行化；
 * - [close] 后再次 [initialize] 会重新打开数据库，但不应在 App 运行期反复 close/open。
 */
object LibraryDatabaseProvider {

    private val lock = Any()

    private var database: LibraryDatabase? = null
    private var repository: SqliteLibraryRepository? = null

    /** 打开数据库并返回单例仓库；重复调用返回同一实例。 */
    fun initialize(context: Context): LibraryRepository = synchronized(lock) {
        openLocked(context.applicationContext)
    }

    /**
     * 跨书全文索引的写入端口：与书架/标注共用同一连接和单例，打开成本仍只有一次。
     * 返回类型收窄到 [SearchIndexStore]，索引器因此看不到无关的写方法。
     */
    fun searchIndexStore(context: Context): SearchIndexStore = synchronized(lock) {
        openLocked(context.applicationContext)
    }

    private fun openLocked(appContext: Context): SqliteLibraryRepository {
        repository?.let { return it }
        // 书库恢复的唯一安全窗口：此刻本进程还没有任何 SQLite 连接，
        // 换入/回滚只能发生在 LibraryDatabase 创建之前。
        applyPendingRestoreLocked(appContext)
        val helper = LibraryDatabase(appContext)
        try {
            val repo = helper.repository()
            database = helper
            repository = repo
            return repo
        } catch (error: Throwable) {
            helper.close()
            throw error
        }
    }

    /**
     * 启动期唯一一次「先换库、后开库」的入口：在任何线程 prewarm/打开数据库之前调用。
     *
     * 只做待恢复标记检查与换入，不创建 LibraryDatabase；重复调用在已初始化后直接返回。
     * 这样 UI 首帧读到的 books.json 与随后打开的 SQLite 一定来自同一份恢复结果，
     * 不会出现「书架已换、DB 还是旧」的进程内分裂。
     */
    fun applyPendingRestoreBeforeStartup(context: Context) = synchronized(lock) {
        if (repository == null) applyPendingRestoreLocked(context.applicationContext)
    }

    /** 未初始化时直接失败，避免调用方静默拿到空库。 */
    fun repository(): LibraryRepository = synchronized(lock) {
        repository ?: error("LibraryDatabaseProvider 未 initialize")
    }

    fun isInitialized(): Boolean = synchronized(lock) { repository != null }

    /** 迁移执行器；复用同一个数据库连接，不单独 open。 */
    fun migrationRunner(
        context: Context,
        preserveSource: Boolean = false,
    ): LegacyMigrationRunner = synchronized(lock) {
        val helper = database ?: error("LibraryDatabaseProvider 未 initialize")
        LegacyMigrationRunner.forContext(context.applicationContext, helper, preserveSource)
    }

    /**
     * A014-3：迁移前把 SQLite 主库复制成 `particlebook.db.pre-migration.bak`。
     *
     * - 只在 books.json 仍存在时调用（没有旧数据就没有迁移风险）；
     * - 先 WAL checkpoint(TRUNCATE)，避免只复制主库而漏掉 -wal 里的已提交页；
     * - 已存在备份不覆盖：保留最早一次「迁移前」快照，重复启动不把好库覆盖成半迁移库。
     * 返回备份文件；库尚未打开或主库不存在时返回 null。
     */
    fun backupBeforeMigration(context: Context): File? = synchronized(lock) {
        val helper = database ?: return@synchronized null
        val appContext = context.applicationContext
        val source = appContext.getDatabasePath(LibrarySchema.DATABASE_NAME)
        if (!source.isFile) return@synchronized null
        runCatching {
            helper.writableDatabase
                .rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null)
                .use { cursor -> cursor.moveToFirst() }
        }
        val backup = File(source.parentFile, source.name + ".pre-migration.bak")
        if (backup.isFile) return@synchronized backup
        return@synchronized runCatching {
            source.copyTo(backup, overwrite = false)
            backup
        }.getOrNull()
    }

    /**
     * 启动期应用待恢复的书库；线程持有 [lock]，异常一律吞掉。
     *
     * 恢复失败绝不能拦住开库：失败详情写进 last-restore.json，由设置页展示，
     * 用户此时看到的是一个完整可用的旧书库。
     */
    private fun applyPendingRestoreLocked(appContext: Context) {
        runCatching {
            RestoreCoordinator(
                LibraryBackupLayout(
                    dataDir = appContext.filesDir,
                    databaseDir = databaseDirectory(appContext),
                ),
            ).applyPendingIfAny()
        }.onFailure { error ->
            Log.w(TAG, "applyPendingRestore failed", error)
        }
    }

    /** SQLite 主库目录：Android 上是 `filesDir/databases`，与 books.json 不是同一层。 */
    private fun databaseDirectory(context: Context): File =
        context.getDatabasePath(LibrarySchema.DATABASE_NAME).parentFile ?: context.filesDir

    /**
     * R8 书库备份：产出一个可以单独打包的数据库快照。
     *
     * 为什么不直接打包 live 主库：框架连接池里可能有活跃读者，此时
     * `PRAGMA wal_checkpoint(TRUNCATE)` 会返回 busy，主库旁边仍留着 -wal；
     * 而备份格式规定不含 -wal/-shm。所以复制一份再在副本上 checkpoint：
     * 副本没有并发读者，checkpoint 必然成功，quick_check 也在这里跑一遍。
     *
     * 快照放在 cacheDir 的独立子目录（前缀 library-backup-db），调用方用完必须整目录删除；
     * 库尚未打开、主库不存在或复制/自检失败时返回 null。
     */
    fun prepareBackupSnapshot(context: Context): File? = synchronized(lock) {
        val appContext = context.applicationContext
        val source = appContext.getDatabasePath(LibrarySchema.DATABASE_NAME)
        if (!source.isFile) return@synchronized null
        database?.let { helper ->
            runCatching {
                helper.writableDatabase
                    .rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null)
                    .use { cursor -> cursor.moveToFirst() }
            }.onFailure { error -> Log.w(TAG, "snapshot live checkpoint failed", error) }
        }
        val directory = File(appContext.cacheDir, SNAPSHOT_DIR_PREFIX + System.currentTimeMillis())
        if (!directory.mkdirs() && !directory.isDirectory) return@synchronized null
        return@synchronized runCatching {
            val copy = File(directory, source.name)
            source.copyTo(copy, overwrite = true)
            listOf("-wal", "-shm").forEach { suffix ->
                val sidecar = File(source.parentFile, source.name + suffix)
                if (sidecar.isFile) sidecar.copyTo(File(directory, sidecar.name), overwrite = true)
            }
            val snapshot = SQLiteDatabase.openDatabase(
                copy.absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            )
            try {
                snapshot.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                snapshot.rawQuery("PRAGMA quick_check", null).use { cursor ->
                    if (cursor.moveToFirst() && cursor.getString(0) != "ok") {
                        error("quick_check 未通过：" + cursor.getString(0))
                    }
                }
            } finally {
                snapshot.close()
            }
            listOf("-wal", "-shm").forEach { suffix ->
                File(directory, source.name + suffix).delete()
            }
            copy
        }.getOrElse { error ->
            Log.w(TAG, "prepareBackupSnapshot failed", error)
            directory.deleteRecursively()
            null
        }
    }

    /** 一次性迁移的便捷入口；语义见 [LegacyMigrationRunner.run]。 */
    fun migrateLegacy(
        context: Context,
        preserveSource: Boolean = false,
    ): LegacyMigrationResult = migrationRunner(context, preserveSource).run()

    /** 关闭连接并清空单例；可安全重复调用。 */
    fun close() = synchronized(lock) {
        database?.close()
        database = null
        repository = null
    }

    private const val TAG = "LibraryDatabaseProvider"
    private const val SNAPSHOT_DIR_PREFIX = "library-backup-db"
}

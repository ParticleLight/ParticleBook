package app.particlebook.android.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * framework SQLite 连接管理。
 *
 * - WAL：构造时 setWriteAheadLoggingEnabled(true)，不再手写 journal_mode（避免和 framework 打架）；
 * - foreign_keys：onConfigure 中开启，必须在任何事务/语句之前；
 * - busy_timeout：5s，降低下载完成、索引写入与 UI 读取并发时的 SQLITE_BUSY；
 * - onCreate 只跑 [LibrarySchema.allStatements]；v1→v2 只做非破坏性 ADD COLUMN，
 *   并在 settings 写独立审计，不触碰 migration_state 的旧 JSON 迁移态。
 */
class LibraryDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    LibrarySchema.DATABASE_NAME,
    null,
    LibrarySchema.VERSION,
) {
    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.rawQuery("PRAGMA busy_timeout = " + LibrarySchema.BUSY_TIMEOUT_MS, null).use { cursor ->
            cursor.moveToFirst()
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        LibrarySchema.allStatements.forEach { sql -> db.execSQL(sql) }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion == 1 && newVersion == 2) {
            // 只增量加列；不 DROP/重建 progress，也不猜测旧数据比例。
            db.execSQL("ALTER TABLE " + LibrarySchema.TABLE_PROGRESS + " ADD COLUMN book_fraction REAL")
            recordUpgradeV2Audit(db, oldVersion, newVersion)
            return
        }
        throw IllegalStateException("未实现的数据库升级: " + oldVersion + " -> " + newVersion)
    }

    private fun recordUpgradeV2Audit(db: SQLiteDatabase, from: Int, to: Int) {
        val now = System.currentTimeMillis()
        val value = "{\"from\":" + from + ",\"to\":" + to +
            ",\"action\":\"add progress.book_fraction\",\"at\":" + now + "}"
        val values = ContentValues().apply {
            put("key", LibrarySchema.UPGRADE_V2_AUDIT_KEY)
            put("value", value)
            put("updated_at", now)
        }
        check(db.insertWithOnConflict(
            LibrarySchema.TABLE_SETTINGS,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        ) >= 0) { "schema upgrade audit write failed" }
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw IllegalStateException("拒绝降级数据库: " + oldVersion + " -> " + newVersion)
    }

    fun repository(): SqliteLibraryRepository = SqliteLibraryRepository(writableDatabase)

    fun deleteDatabase(context: Context) {
        context.applicationContext.deleteDatabase(LibrarySchema.DATABASE_NAME)
    }
}

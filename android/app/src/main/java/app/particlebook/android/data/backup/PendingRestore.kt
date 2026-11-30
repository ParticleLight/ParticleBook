package app.particlebook.android.data.backup

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

private fun markerInvalid(message: String): LibraryBackupException =
    LibraryBackupException(LibraryBackupFailure.MANIFEST_INVALID, message)

private fun BackupJsonValue.Obj.longField(key: String): Long =
    longFieldOrNull(key) ?: throw markerInvalid("pending-restore.json 缺少整数字段：" + key)

private fun BackupJsonValue.Obj.longFieldOrNull(key: String): Long? {
    val literal = (fields[key] as? BackupJsonValue.Num)?.literal ?: return null
    return literal.toLongOrNull()
}

private fun BackupJsonValue.Obj.intField(key: String): Int {
    val value = longField(key)
    if (value < 0L || value > Int.MAX_VALUE.toLong()) {
        throw markerInvalid("pending-restore.json 的字段超出范围：" + key)
    }
    return value.toInt()
}

/**
 * pending-restore 标记的方向。
 *
 * 为什么需要方向：整个应用动作不是一次原子操作，进程可能在"已经把老库挪进 rollback、
 * 新库还没换进来"的任意时刻被杀。标记先写 [APPLY]，失败回滚前先改成 [ROLLBACK]，
 * 下次启动就能根据方向决定是"继续换入"还是"继续换回"，而不是凭文件现状猜。
 */
internal enum class RestoreDirection(val wireName: String) {
    APPLY("apply"),
    ROLLBACK("rollback"),
    ;

    companion object {
        fun fromWire(value: String?): RestoreDirection? = entries.firstOrNull { it.wireName == value }
    }
}

/** pending-restore.json 的内容。 */
internal data class PendingRestoreMarker(
    val direction: RestoreDirection,
    val createdAt: Long,
    val stagedAt: Long,
    val bookCount: Int,
    val fileCount: Int,
) {
    fun toPending(): LibraryPendingRestore = LibraryPendingRestore(
        createdAt = createdAt,
        stagedAt = stagedAt,
        bookCount = bookCount,
        fileCount = fileCount,
    )

    fun encode(): String = BackupJson.write(
        BackupJson.obj(
            KEY_FORMAT_VERSION to BackupJson.num(LibraryBackupFormat.FORMAT_VERSION),
            KEY_DIRECTION to BackupJson.str(direction.wireName),
            KEY_CREATED_AT to BackupJson.num(createdAt),
            KEY_STAGED_AT to BackupJson.num(stagedAt),
            KEY_BOOK_COUNT to BackupJson.num(bookCount),
            KEY_FILE_COUNT to BackupJson.num(fileCount),
        ),
    )

    companion object {
        const val KEY_FORMAT_VERSION = "formatVersion"
        const val KEY_DIRECTION = "direction"
        const val KEY_CREATED_AT = "createdAt"
        const val KEY_STAGED_AT = "stagedAt"
        const val KEY_BOOK_COUNT = "bookCount"
        const val KEY_FILE_COUNT = "fileCount"

        fun decode(text: String): PendingRestoreMarker {
            val obj = try {
                BackupJson.parse(text) as? BackupJsonValue.Obj
            } catch (error: BackupJsonParseException) {
                null
            } ?: throw markerInvalid("pending-restore.json 不是合法 JSON")
            val direction = RestoreDirection.fromWire(
                (obj.fields[KEY_DIRECTION] as? BackupJsonValue.Str)?.value,
            ) ?: throw markerInvalid("pending-restore.json 的 direction 非法")
            return PendingRestoreMarker(
                direction = direction,
                createdAt = obj.longField(KEY_CREATED_AT),
                stagedAt = obj.longField(KEY_STAGED_AT),
                bookCount = obj.intField(KEY_BOOK_COUNT),
                fileCount = obj.intField(KEY_FILE_COUNT),
            )
        }
    }
}

/**
 * 标记与"上次启动期应用结果"的读写。
 *
 * 所有写入都是 tmp + fsync + rename：标记本身半截损坏会让下次启动无法判断方向，
 * 那比丢一个标记危险得多。
 */
internal object PendingRestoreStore {

    /** 没有标记返回 null；标记存在但内容坏了抛 [LibraryBackupFailure.MANIFEST_INVALID]。 */
    fun read(layout: LibraryBackupLayout): PendingRestoreMarker? {
        val file = layout.pendingMarker
        if (!file.isFile) return null
        val text = try {
            file.readText()
        } catch (error: IOException) {
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "读取恢复标记失败：" + failureMessage(error),
                error,
            )
        }
        return PendingRestoreMarker.decode(text)
    }

    fun write(layout: LibraryBackupLayout, marker: PendingRestoreMarker) {
        LibraryBackupLayout.ensureDirectory(layout.workRoot, "备份工作目录")
        writeAtomically(layout.pendingMarker, marker.encode())
    }

    fun clear(layout: LibraryBackupLayout) {
        val file = layout.pendingMarker
        if (file.exists() && !file.delete()) {
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "无法删除恢复标记",
            )
        }
    }

    fun readOutcome(layout: LibraryBackupLayout): LibraryRestoreOutcome? {
        val file = layout.lastOutcome
        if (!file.isFile) return null
        return try {
            val obj = BackupJson.parse(file.readText()) as? BackupJsonValue.Obj ?: return null
            LibraryRestoreOutcome(
                applied = (obj.fields[KEY_APPLIED] as? BackupJsonValue.Bool)?.value ?: return null,
                at = obj.longFieldOrNull(KEY_AT) ?: return null,
                createdAt = obj.longFieldOrNull(KEY_CREATED_AT) ?: return null,
                detail = (obj.fields[KEY_DETAIL] as? BackupJsonValue.Str)?.value,
            )
        } catch (error: BackupJsonParseException) {
            null
        } catch (error: LibraryBackupException) {
            null
        } catch (error: IOException) {
            null
        }
    }

    /** 记录"上次启动期应用结果"，只在应用/回滚真正结束后写一次。 */
    fun writeOutcome(layout: LibraryBackupLayout, outcome: LibraryRestoreOutcome) {
        LibraryBackupLayout.ensureDirectory(layout.workRoot, "备份工作目录")
        val json = BackupJson.write(
            BackupJson.obj(
                KEY_APPLIED to BackupJson.bool(outcome.applied),
                KEY_AT to BackupJson.num(outcome.at),
                KEY_CREATED_AT to BackupJson.num(outcome.createdAt),
                KEY_DETAIL to (outcome.detail?.let { BackupJson.str(it) } ?: BackupJsonValue.Null),
            ),
        )
        writeAtomically(layout.lastOutcome, json)
    }

    private fun writeAtomically(target: File, text: String) {
        val temp = File(target.parentFile, target.name + ".tmp")
        try {
            FileOutputStream(temp).use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
        } catch (error: IOException) {
            LibraryBackupLayout.deleteRecursively(temp)
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "写入 " + target.name + " 失败：" + failureMessage(error),
                error,
            )
        }
        if (target.exists()) LibraryBackupLayout.deleteRecursively(target)
        if (!temp.renameTo(target)) {
            LibraryBackupLayout.deleteRecursively(temp)
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "无法保存 " + target.name,
            )
        }
    }

    private const val KEY_APPLIED = "applied"
    private const val KEY_AT = "at"
    private const val KEY_CREATED_AT = "createdAt"
    private const val KEY_DETAIL = "detail"
}

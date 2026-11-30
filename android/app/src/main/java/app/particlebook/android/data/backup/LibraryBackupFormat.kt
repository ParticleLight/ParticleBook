package app.particlebook.android.data.backup

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 整库备份容器格式 v1。
 *
 * zip 布局（白名单，只有这些条目会被写出/接受）：
 * ```
 * manifest.json                 格式版本、时间、应用版本、计数、每个条目的 size + sha256（最后写）
 * books.json                    书架索引（LibraryStore 的 books.json 原样字节）
 * library_deleted_files.json    已删源文件指纹墓碑（可能为空文件）
 * particlebook.db               SQLite 一致性快照（已 WAL checkpoint，特不带 -wal/-shm）
 * _pb_files/<任意子路径>        filesDir/_pb_files 下的书籍文件
 * ```
 *
 * 不包含：token / Keystore / covers / diagnostics / zlib 缓存 / 任何其它文件 —— 恢复只靠白名单，
 * 导出只遍历 [_pb_files] 一个目录，绝不整目录打包 filesDir。
 *
 * manifest 最后写入：这样每个条目只需要读一遍源文件就能同时完成"写 zip + 算 sha256"，
 * 而半途中断的 zip 也一定没有 manifest，天然被判成"不是本应用的备份"。
 */
internal object LibraryBackupFormat {
    const val FORMAT_VERSION = 1

    const val MANIFEST_ENTRY = "manifest.json"
    const val BOOKS_ENTRY = "books.json"
    const val DELETED_FILES_ENTRY = "library_deleted_files.json"
    const val DATABASE_ENTRY = "particlebook.db"
    const val BOOK_FILES_DIR = "_pb_files"
    const val BOOK_FILES_PREFIX = "_pb_files/"

    /**
     * `_pb_files` 里的"过程文件"后缀：导入中途的 `.tmp`（LibraryStore 的 TMP_SUFFIX）
     * 与隔离掉的 `.deleted`。它们不是书籍，进备份只会在恢复后被冷启扫描误登记成新书。
     */
    val TRANSIENT_BOOK_FILE_SUFFIXES: List<String> = listOf(".tmp", ".deleted")

    /** 书籍目录里这个名字是否属于过程文件（不参与备份）。 */
    fun isTransientBookFile(name: String): Boolean =
        TRANSIENT_BOOK_FILE_SUFFIXES.any { name.endsWith(it) }

    /**
     * 磁盘上还没有 books.json（全新安装、从未导入过书）时导出的空索引。
     * 形状与 LibraryStore 的 JsonLibraryIndexCodec.encode 一致：只有 version + books 数组。
     */
    const val EMPTY_BOOKS_INDEX = "{\"version\":1,\"books\":[]}"

    /** manifest.json 自身的大小上限（防止用一个巨大 manifest 撑爆解析内存）。 */
    const val MANIFEST_MAX_BYTES = 8L * 1024L * 1024L

    /** 条目数上限（含书籍文件）。 */
    const val MAX_ENTRIES = 50_000

    /** 单条目解压后字节上限。 */
    const val MAX_ENTRY_BYTES = 4L * 1024L * 1024L * 1024L

    /** 整包解压后字节上限。 */
    const val MAX_TOTAL_BYTES = 32L * 1024L * 1024L * 1024L

    /** books.json 解析上限：真实书库远小于此值，超过即按损坏处理。 */
    const val MAX_BOOKS_INDEX_BYTES = 64L * 1024L * 1024L

    /** stage 前要求的剩余空间余量。 */
    const val MIN_FREE_BYTES_MARGIN = 128L * 1024L * 1024L

    /** 每个备份都必须有的条目（_pb_files 允许为空，但目录本身会被 stage 出来）。 */
    val REQUIRED_ENTRIES: List<String> = listOf(BOOKS_ENTRY, DELETED_FILES_ENTRY, DATABASE_ENTRY)

    /** SAF 建议文件名：particlebook-library-YYYYMMDD-HHmm.zip（设备本地时区）。 */
    fun suggestedFileName(now: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val formatter = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
        formatter.timeZone = timeZone
        return "particlebook-library-" + formatter.format(Date(now)) + ".zip"
    }
}

/** 条目种类：解析 zip 与 manifest 的唯一判据（白名单由 [BackupEntryNames.classify] 实现）。 */
internal enum class BackupEntryKind {
    Manifest,
    Books,
    DeletedFiles,
    Database,
    BookFile,
    Directory,
    Rejected,
}

/**
 * 条目名安全规则（zip slip / 绝对路径 / 盘符 / 反斜杠 / 重复目录分隔）。
 *
 * 只做字符串判定，不碰文件系统；真正落盘前还会用 [resolveEntryTarget] 再做一次 canonical 包含检查。
 */
internal object BackupEntryNames {
    private const val MAX_PATH_LENGTH = 1024
    private const val MAX_SEGMENT_LENGTH = 255

    fun isSafe(name: String): Boolean {
        if (name.isEmpty() || name.length > MAX_PATH_LENGTH) return false
        if (name.indexOf('\u0000') >= 0 || name.indexOf('\\') >= 0) return false
        if (name.startsWith("/") || name.startsWith("~")) return false
        // Windows 盘符：C:foo / C:/foo 都不能出现。
        if (name.length >= 2 && name[1] == ':' && name[0].isLetter()) return false
        val body = if (name.endsWith("/")) name.substring(0, name.length - 1) else name
        if (body.isEmpty()) return false
        for (segment in body.split('/')) {
            if (segment.isEmpty() || segment == "." || segment == "..") return false
            if (segment.length > MAX_SEGMENT_LENGTH) return false
        }
        return true
    }

    fun classify(name: String): BackupEntryKind {
        if (!isSafe(name)) return BackupEntryKind.Rejected
        if (name.endsWith("/")) {
            return if (name.startsWith(LibraryBackupFormat.BOOK_FILES_PREFIX)) {
                BackupEntryKind.Directory
            } else {
                BackupEntryKind.Rejected
            }
        }
        return when (name) {
            LibraryBackupFormat.MANIFEST_ENTRY -> BackupEntryKind.Manifest
            LibraryBackupFormat.BOOKS_ENTRY -> BackupEntryKind.Books
            LibraryBackupFormat.DELETED_FILES_ENTRY -> BackupEntryKind.DeletedFiles
            LibraryBackupFormat.DATABASE_ENTRY -> BackupEntryKind.Database
            else -> if (name.startsWith(LibraryBackupFormat.BOOK_FILES_PREFIX)) {
                BackupEntryKind.BookFile
            } else {
                BackupEntryKind.Rejected
            }
        }
    }

    /** 错误消息里展示条目名：截断 + 把控制字符换成 '?'，避免把终端/日志搞乱。 */
    fun printable(name: String): String {
        val builder = StringBuilder()
        name.take(160).forEach { char ->
            builder.append(if (char < ' ' || char == '\u007F') '?' else char)
        }
        if (name.length > 160) builder.append('\u2026')
        return builder.toString()
    }
}

/** manifest 里的一个条目：zip 内的名字、解压后字节数、内容的 sha256（小写 hex）。 */
internal data class LibraryBackupEntry(
    val path: String,
    val size: Long,
    val sha256: String,
)

/**
 * manifest.json 的内存表示。
 *
 * 构造即校验（[init]）：不存在"能构造出来但不可信"的 manifest。校验失败抛
 * [LibraryBackupException]，原因码区分 [LibraryBackupFailure.FORMAT_UNSUPPORTED] /
 * [LibraryBackupFailure.MANIFEST_INVALID] / [LibraryBackupFailure.LIMIT_EXCEEDED]。
 */
internal data class LibraryBackupManifest(
    val formatVersion: Int,
    val createdAt: Long,
    val appVersion: String,
    val bookCount: Int,
    val fileCount: Int,
    val totalBytes: Long,
    val entries: List<LibraryBackupEntry>,
) {
    init {
        validate()
    }

    /** 路径 → 条目（校验已保证唯一）。 */
    val byPath: Map<String, LibraryBackupEntry> = entries.associateBy { it.path }

    fun encode(): String = BackupJson.write(
        BackupJson.obj(
            KEY_FORMAT_VERSION to BackupJson.num(formatVersion),
            KEY_CREATED_AT to BackupJson.num(createdAt),
            KEY_APP_VERSION to BackupJson.str(appVersion),
            KEY_BOOK_COUNT to BackupJson.num(bookCount),
            KEY_FILE_COUNT to BackupJson.num(fileCount),
            KEY_TOTAL_BYTES to BackupJson.num(totalBytes),
            KEY_ENTRIES to BackupJson.arr(
                entries.map { entry ->
                    BackupJson.obj(
                        KEY_PATH to BackupJson.str(entry.path),
                        KEY_SIZE to BackupJson.num(entry.size),
                        KEY_SHA256 to BackupJson.str(entry.sha256),
                    )
                },
            ),
        ),
    )

    private fun validate() {
        if (formatVersion > LibraryBackupFormat.FORMAT_VERSION) {
            throw LibraryBackupException(
                LibraryBackupFailure.FORMAT_UNSUPPORTED,
                "备份格式版本 " + formatVersion + " 高于当前应用支持的 " +
                    LibraryBackupFormat.FORMAT_VERSION + "，请先升级应用再恢复",
            )
        }
        if (formatVersion < 1) {
            throw LibraryBackupException(
                LibraryBackupFailure.MANIFEST_INVALID,
                "manifest.json 的 formatVersion 非法：" + formatVersion,
            )
        }
        if (createdAt <= 0L) {
            throw LibraryBackupException(
                LibraryBackupFailure.MANIFEST_INVALID,
                "manifest.json 的 createdAt 非法",
            )
        }
        if (appVersion.isBlank() || appVersion.length > 128) {
            throw LibraryBackupException(
                LibraryBackupFailure.MANIFEST_INVALID,
                "manifest.json 的 appVersion 非法",
            )
        }
        if (bookCount < 0 || fileCount < 0) {
            throw LibraryBackupException(
                LibraryBackupFailure.MANIFEST_INVALID,
                "manifest.json 的 bookCount / fileCount 不能为负",
            )
        }
        if (totalBytes < 0L || totalBytes > LibraryBackupFormat.MAX_TOTAL_BYTES) {
            throw LibraryBackupException(
                LibraryBackupFailure.LIMIT_EXCEEDED,
                "备份声明的大小 " + totalBytes + " 字节超过上限",
            )
        }
        if (entries.isEmpty()) {
            throw LibraryBackupException(
                LibraryBackupFailure.MANIFEST_INVALID,
                "manifest.json 没有任何条目",
            )
        }
        if (entries.size > LibraryBackupFormat.MAX_ENTRIES) {
            throw LibraryBackupException(
                LibraryBackupFailure.LIMIT_EXCEEDED,
                "备份条目数 " + entries.size + " 超过上限 " + LibraryBackupFormat.MAX_ENTRIES,
            )
        }
        val seen = LinkedHashSet<String>(entries.size * 2)
        var sum = 0L
        var bookFiles = 0
        entries.forEach { entry ->
            if (!seen.add(entry.path)) {
                throw LibraryBackupException(
                    LibraryBackupFailure.MANIFEST_INVALID,
                    "manifest.json 条目重复：" + BackupEntryNames.printable(entry.path),
                )
            }
            val kind = BackupEntryNames.classify(entry.path)
            if (kind == BackupEntryKind.Rejected ||
                kind == BackupEntryKind.Manifest ||
                kind == BackupEntryKind.Directory
            ) {
                throw LibraryBackupException(
                    LibraryBackupFailure.MANIFEST_INVALID,
                    "manifest.json 含非法条目：" + BackupEntryNames.printable(entry.path),
                )
            }
            if (entry.size < 0L || entry.size > LibraryBackupFormat.MAX_ENTRY_BYTES) {
                throw LibraryBackupException(
                    LibraryBackupFailure.LIMIT_EXCEEDED,
                    "条目 " + BackupEntryNames.printable(entry.path) + " 的大小 " + entry.size + " 超过上限",
                )
            }
            if (!isSha256Hex(entry.sha256)) {
                throw LibraryBackupException(
                    LibraryBackupFailure.MANIFEST_INVALID,
                    "条目 " + BackupEntryNames.printable(entry.path) + " 的 sha256 非法",
                )
            }
            if (kind == BackupEntryKind.BookFile) bookFiles++
            sum += entry.size
            if (sum > LibraryBackupFormat.MAX_TOTAL_BYTES) {
                throw LibraryBackupException(
                    LibraryBackupFailure.LIMIT_EXCEEDED,
                    "备份条目总大小超过上限",
                )
            }
        }
        LibraryBackupFormat.REQUIRED_ENTRIES.forEach { required ->
            if (!seen.contains(required)) {
                throw LibraryBackupException(
                    LibraryBackupFailure.MANIFEST_INVALID,
                    "manifest.json 缺少必需条目：" + required,
                )
            }
        }
        if (sum != totalBytes) {
            throw LibraryBackupException(
                LibraryBackupFailure.MANIFEST_INVALID,
                "manifest.json 的 totalBytes 与条目大小之和不符（" + totalBytes + " != " + sum + "）",
            )
        }
        if (bookFiles != fileCount) {
            throw LibraryBackupException(
                LibraryBackupFailure.MANIFEST_INVALID,
                "manifest.json 的 fileCount 与书籍文件条目数不符（" + fileCount + " != " + bookFiles + "）",
            )
        }
    }

    companion object {
        const val KEY_FORMAT_VERSION = "formatVersion"
        const val KEY_CREATED_AT = "createdAt"
        const val KEY_APP_VERSION = "appVersion"
        const val KEY_BOOK_COUNT = "bookCount"
        const val KEY_FILE_COUNT = "fileCount"
        const val KEY_TOTAL_BYTES = "totalBytes"
        const val KEY_ENTRIES = "entries"
        const val KEY_PATH = "path"
        const val KEY_SIZE = "size"
        const val KEY_SHA256 = "sha256"

        /** 导出侧构造：计数与总字节由条目推导，避免两处手写对不上。 */
        fun of(
            createdAt: Long,
            appVersion: String,
            bookCount: Int,
            entries: List<LibraryBackupEntry>,
        ): LibraryBackupManifest = LibraryBackupManifest(
            formatVersion = LibraryBackupFormat.FORMAT_VERSION,
            createdAt = createdAt,
            appVersion = appVersion,
            bookCount = bookCount,
            fileCount = entries.count { BackupEntryNames.classify(it.path) == BackupEntryKind.BookFile },
            totalBytes = entries.sumOf { it.size },
            entries = entries.toList(),
        )

        /** 解析 manifest.json；任何字段问题都收敛成中文可读的 [LibraryBackupException]。 */
        fun decode(text: String): LibraryBackupManifest {
            val root = try {
                BackupJson.parse(text)
            } catch (error: BackupJsonParseException) {
                throw LibraryBackupException(
                    LibraryBackupFailure.MANIFEST_INVALID,
                    "manifest.json 不是合法 JSON：" + failureMessage(error),
                    error,
                )
            }
            val obj = root as? BackupJsonValue.Obj ?: throw LibraryBackupException(
                LibraryBackupFailure.MANIFEST_INVALID,
                "manifest.json 根节点必须是对象",
            )
            val entriesValue = obj.fields[KEY_ENTRIES] as? BackupJsonValue.Arr
                ?: throw LibraryBackupException(
                    LibraryBackupFailure.MANIFEST_INVALID,
                    "manifest.json 缺少 entries 数组",
                )
            val entries = entriesValue.items.map { item ->
                val entryObj = item as? BackupJsonValue.Obj ?: throw LibraryBackupException(
                    LibraryBackupFailure.MANIFEST_INVALID,
                    "manifest.json 的 entries 项必须是对象",
                )
                LibraryBackupEntry(
                    path = entryObj.stringField(KEY_PATH),
                    size = entryObj.longField(KEY_SIZE),
                    sha256 = entryObj.stringField(KEY_SHA256),
                )
            }
            return LibraryBackupManifest(
                formatVersion = obj.intField(KEY_FORMAT_VERSION),
                createdAt = obj.longField(KEY_CREATED_AT),
                appVersion = obj.stringField(KEY_APP_VERSION),
                bookCount = obj.intField(KEY_BOOK_COUNT),
                fileCount = obj.intField(KEY_FILE_COUNT),
                totalBytes = obj.longField(KEY_TOTAL_BYTES),
                entries = entries,
            )
        }
    }
}

/** 小写 hex，长度 64。 */
internal fun isSha256Hex(value: String): Boolean {
    if (value.length != 64) return false
    return value.all { it in '0'..'9' || it in 'a'..'f' }
}

private const val BACKUP_HEX_DIGITS = "0123456789abcdef"

/** 字节转小写 hex（sha256 的展示形式）。 */
internal fun toHex(bytes: ByteArray): String {
    val out = StringBuilder(bytes.size * 2)
    bytes.forEach { byte ->
        val value = byte.toInt() and 0xFF
        out.append(BACKUP_HEX_DIGITS[value ushr 4])
        out.append(BACKUP_HEX_DIGITS[value and 0x0F])
    }
    return out.toString()
}

private fun BackupJsonValue.Obj.stringField(key: String): String =
    (fields[key] as? BackupJsonValue.Str)?.value ?: throw LibraryBackupException(
        LibraryBackupFailure.MANIFEST_INVALID,
        "manifest.json 缺少字符串字段：" + key,
    )

private fun BackupJsonValue.Obj.longField(key: String): Long {
    val literal = (fields[key] as? BackupJsonValue.Num)?.literal ?: throw LibraryBackupException(
        LibraryBackupFailure.MANIFEST_INVALID,
        "manifest.json 缺少整数字段：" + key,
    )
    return literal.toLongOrNull() ?: throw LibraryBackupException(
        LibraryBackupFailure.MANIFEST_INVALID,
        "manifest.json 的字段必须是整数：" + key + "=" + literal,
    )
}

private fun BackupJsonValue.Obj.intField(key: String): Int {
    val value = longField(key)
    if (value < Int.MIN_VALUE.toLong() || value > Int.MAX_VALUE.toLong()) {
        throw LibraryBackupException(
            LibraryBackupFailure.MANIFEST_INVALID,
            "manifest.json 的字段超出整数范围：" + key,
        )
    }
    return value.toInt()
}

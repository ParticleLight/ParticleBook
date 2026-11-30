package app.particlebook.android.data.backup

import app.particlebook.android.data.LibrarySchema
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 备份内容自身的健全性校验（与 zip 层校验正交）。
 *
 * 两层各管一件事：
 * - [LibraryBackupStager] 管容器：条目名安全、大小、sha256、必需项齐全。
 * - 本对象管内容语义：books.json 是否还是书库索引、particlebook.db 是否是一个
 *   能打开、且 schema 不比当前应用更新的 SQLite 库。
 *
 * 之所以要读 SQLite 头：否则要等到恢复后重启、[app.particlebook.android.data.LibraryDatabase]
 * 真正打开时才发现库是垃圾——那时用户的书库已经被换掉了。判断必须提前到 stage 阶段。
 */
internal object LibraryBackupContent {

    /** SQLite 数据库文件头固定 100 字节。 */
    const val SQLITE_HEADER_BYTES = 100
    private const val SQLITE_MAGIC = "SQLite format 3"
    private val SQLITE_PAGE_SIZES = setOf(512, 1024, 2048, 4096, 8192, 16384, 32768, 65536)

    /**
     * books.json 的最小形状校验，返回书目数。
     *
     * 只校验"能不能被 LibraryStore 的索引解码器接受"的必要条件：根是对象、books 是数组、
     * 每一项是对象且带非空 filePath（历史数据里也可能是 file_path）。不做字段级穷举——
     * 那是解码器的事，备份层不该复制一份会随版本漂移的 schema。
     *
     * @param expectedCount manifest 声明的书目数；-1 表示不比对。
     */
    fun validateBooksIndex(text: String, expectedCount: Int = -1): Int {
        val root = try {
            BackupJson.parse(text)
        } catch (error: BackupJsonParseException) {
            throw LibraryBackupException(
                LibraryBackupFailure.LIBRARY_INDEX_INVALID,
                "books.json 不是合法 JSON：" + failureMessage(error),
                error,
            )
        }
        val obj = root as? BackupJsonValue.Obj ?: throw indexInvalid("books.json 根节点必须是对象")
        val books = obj.fields[KEY_BOOKS] as? BackupJsonValue.Arr
            ?: throw indexInvalid("books.json 缺少 books 数组")
        books.items.forEachIndexed { index, item ->
            val book = item as? BackupJsonValue.Obj
                ?: throw indexInvalid("books.json 第 " + (index + 1) + " 本书不是对象")
            val filePath = book.fields[KEY_FILE_PATH].asStringOrNull()
                ?: book.fields[KEY_FILE_PATH_LEGACY].asStringOrNull()
            if (filePath.isNullOrBlank()) {
                throw indexInvalid("books.json 第 " + (index + 1) + " 本书缺少 filePath")
            }
        }
        val count = books.items.size
        if (expectedCount >= 0 && count != expectedCount) {
            throw indexInvalid(
                "books.json 有 " + count + " 本书，但 manifest 声明 " + expectedCount + " 本书",
            )
        }
        return count
    }

    fun readBooksIndex(file: File, expectedCount: Int = -1): Int {
        if (!file.isFile) throw indexInvalid("备份里没有 books.json")
        if (file.length() > LibraryBackupFormat.MAX_BOOKS_INDEX_BYTES) {
            throw LibraryBackupException(
                LibraryBackupFailure.LIMIT_EXCEEDED,
                "books.json 超过 " + LibraryBackupFormat.MAX_BOOKS_INDEX_BYTES + " 字节上限",
            )
        }
        val text = try {
            file.readText()
        } catch (error: IOException) {
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "读取 books.json 失败：" + failureMessage(error),
                error,
            )
        }
        return validateBooksIndex(text, expectedCount)
    }

    /** SQLite 文件头里备份层关心的字段。 */
    data class SqliteHeader(
        /** 页大小（字节，已把头部值 1 折算成 65536）。 */
        val pageSize: Int,
        /** 头部声明的页数；文件可能比声明的长，用 [declaredFileBytes] 判下限。 */
        val pageCount: Long,
        /** PRAGMA user_version，对应 LibrarySchema.VERSION。 */
        val userVersion: Int,
        /** 文本编码：1 = UTF-8。 */
        val textEncoding: Int,
        /** 写版本 / 读版本：1 = 传统回滚日志，2 = WAL。 */
        val writeVersion: Int,
        val readVersion: Int,
        val reservedBytesPerPage: Int,
        val schemaFormat: Int,
    ) {
        val declaredFileBytes: Long get() = pageCount * pageSize.toLong()
    }

    /** 校验磁盘上的数据库快照文件（stage 完成后调用）。 */
    fun validateDatabase(file: File, maxUserVersion: Int = LibrarySchema.VERSION): SqliteHeader {
        if (!file.isFile) {
            throw databaseInvalid("备份里没有 particlebook.db")
        }
        val length = file.length()
        if (length < SQLITE_HEADER_BYTES.toLong()) {
            throw databaseInvalid("particlebook.db 只有 " + length + " 字节，连 SQLite 头都不完整")
        }
        return validateHeader(readHeader(file), length, maxUserVersion)
    }

    /** 校验从 zip 流里截下来的前 100 字节（inspect 阶段用，避免为了看头再解压一遍）。 */
    fun validateCapturedHeader(bytes: ByteArray, declaredSize: Long, maxUserVersion: Int = LibrarySchema.VERSION): SqliteHeader {
        if (bytes.size < SQLITE_HEADER_BYTES) {
            throw databaseInvalid("particlebook.db 只有 " + bytes.size + " 字节，连 SQLite 头都不完整")
        }
        return validateHeader(parseHeader(bytes), declaredSize, maxUserVersion)
    }

    fun validateHeader(
        header: SqliteHeader,
        fileLength: Long,
        maxUserVersion: Int = LibrarySchema.VERSION,
    ): SqliteHeader {
        if (header.pageSize !in SQLITE_PAGE_SIZES) {
            throw databaseInvalid("particlebook.db 的页大小非法：" + header.pageSize)
        }
        if (header.pageCount <= 0L) {
            throw databaseInvalid("particlebook.db 的页数为 0")
        }
        if (header.declaredFileBytes > fileLength) {
            throw databaseInvalid(
                "particlebook.db 不完整：头部声明 " + header.declaredFileBytes +
                    " 字节，实际只有 " + fileLength + " 字节",
            )
        }
        if (header.schemaFormat !in 1..4) {
            throw databaseInvalid("particlebook.db 的 schema 格式非法：" + header.schemaFormat)
        }
        if (header.textEncoding != 0 && header.textEncoding != 1) {
            throw databaseInvalid("particlebook.db 的文本编码不是 UTF-8（" + header.textEncoding + "）")
        }
        if (header.userVersion < 0) {
            throw databaseInvalid("particlebook.db 的 user_version 非法")
        }
        if (header.userVersion > maxUserVersion) {
            throw databaseInvalid(
                "备份的数据库 schema 版本是 " + header.userVersion +
                    "，高于当前应用支持的 " + maxUserVersion + "，请先升级应用",
            )
        }
        return header
    }

    /** 磁盘文件 → 头；调用方负责先做长度检查。 */
    fun readHeader(file: File): SqliteHeader {
        val buffer = ByteArray(SQLITE_HEADER_BYTES)
        try {
            FileInputStream(file).use { input ->
                var read = 0
                while (read < buffer.size) {
                    val count = input.read(buffer, read, buffer.size - read)
                    if (count <= 0) break
                    read += count
                }
                if (read < buffer.size) {
                    throw databaseInvalid("particlebook.db 头被截断（只读到 " + read + " 字节）")
                }
            }
        } catch (error: IOException) {
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "读取 particlebook.db 失败：" + failureMessage(error),
                error,
            )
        }
        return parseHeader(buffer)
    }

    /** 100 字节 → 头（不做语义校验，语义在 [validateHeader]）。 */
    fun parseHeader(buffer: ByteArray): SqliteHeader {
        if (buffer.size < SQLITE_HEADER_BYTES) {
            throw databaseInvalid("SQLite 头长度不足：" + buffer.size)
        }
        val magic = String(buffer, 0, 15, Charsets.US_ASCII)
        if (magic != SQLITE_MAGIC) {
            throw LibraryBackupException(
                LibraryBackupFailure.DATABASE_INVALID,
                "particlebook.db 不是 SQLite 数据库（magic 不符）",
            )
        }
        val view = ByteBuffer.wrap(buffer, 0, SQLITE_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        val rawPageSize = view.getShort(16).toInt() and 0xFFFF
        return SqliteHeader(
            pageSize = if (rawPageSize == 1) 65536 else rawPageSize,
            pageCount = view.getInt(28).toLong() and 0xFFFF_FFFFL,
            userVersion = view.getInt(60),
            textEncoding = view.getInt(56),
            writeVersion = buffer[18].toInt() and 0xFF,
            readVersion = buffer[19].toInt() and 0xFF,
            reservedBytesPerPage = buffer[20].toInt() and 0xFF,
            schemaFormat = view.getInt(44),
        )
    }

    /** 逐字节比较两个文件（测试与回滚自检用）。 */
    fun contentEquals(left: File, right: File): Boolean {
        if (!left.isFile || !right.isFile) return false
        if (left.length() != right.length()) return false
        RandomAccessFile(left, "r").use { a ->
            RandomAccessFile(right, "r").use { b ->
                val bufferA = ByteArray(CHUNK_BYTES)
                val bufferB = ByteArray(CHUNK_BYTES)
                while (true) {
                    val readA = a.read(bufferA)
                    if (readA <= 0) return b.read() == -1
                    val readB = b.read(bufferB)
                    if (readA != readB) return false
                    for (index in 0 until readA) {
                        if (bufferA[index] != bufferB[index]) return false
                    }
                }
            }
        }
    }

    private const val KEY_BOOKS = "books"
    private const val KEY_FILE_PATH = "filePath"
    private const val KEY_FILE_PATH_LEGACY = "file_path"
    private const val CHUNK_BYTES = 64 * 1024

    private fun BackupJsonValue?.asStringOrNull(): String? = (this as? BackupJsonValue.Str)?.value

    private fun indexInvalid(message: String): LibraryBackupException =
        LibraryBackupException(LibraryBackupFailure.LIBRARY_INDEX_INVALID, message)

    private fun databaseInvalid(message: String): LibraryBackupException =
        LibraryBackupException(LibraryBackupFailure.DATABASE_INVALID, message)
}

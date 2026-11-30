package app.particlebook.android.data.backup

import app.particlebook.android.data.LibrarySchema
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * 备份测试的共享夹具。
 *
 * 为什么自己写 zip（[TestZip]）而不用 ZipOutputStream：ZipOutputStream 会拒绝重名条目，
 * 而"重复 entry"恰恰是必须被拒绝的攻击面之一。自己拼 STORED 格式才能构造出
 * 重名、路径穿越、绝对路径这些真实世界里的坏包。
 */
internal object BackupTestData {
    const val PAGE_SIZE = 4096
    const val CREATED_AT = 1_700_000_000_000L
    const val APP_VERSION = "9.9-test"

    /** 一个头合法的 SQLite 文件（magic/页大小/页数/schema 版本都能被备份层读到）。 */
    fun sqliteBytes(
        pageCount: Int = 2,
        userVersion: Int = LibrarySchema.VERSION,
        pageSize: Int = PAGE_SIZE,
        magic: String = "SQLite format 3",
    ): ByteArray {
        val bytes = ByteArray(pageSize * pageCount)
        val head = magic.toByteArray(Charsets.US_ASCII)
        head.copyInto(bytes, 0, 0, minOf(head.size, 15))
        bytes[15] = 0
        putShortBe(bytes, 16, if (pageSize == 65536) 1 else pageSize)
        bytes[18] = 2
        bytes[19] = 2
        bytes[20] = 0
        putIntBe(bytes, 28, pageCount.toLong())
        putIntBe(bytes, 44, 4L)
        putIntBe(bytes, 56, 1L)
        putIntBe(bytes, 60, userVersion.toLong())
        return bytes
    }

    fun booksIndex(vararg filePaths: String): ByteArray {
        val items = filePaths.joinToString(separator = ",") { path ->
            "{\"id\":\"" + path.substringBeforeLast('.') + "\",\"title\":\"T\",\"filePath\":\"" + path + "\"}"
        }
        return ("{\"version\":1,\"books\":[" + items + "]}").toByteArray(Charsets.UTF_8)
    }

    fun sha256(bytes: ByteArray): String = toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun entryOf(path: String, bytes: ByteArray): LibraryBackupEntry =
        LibraryBackupEntry(path = path, size = bytes.size.toLong(), sha256 = sha256(bytes))

    fun manifestOf(
        entries: List<LibraryBackupEntry>,
        bookCount: Int = 0,
        createdAt: Long = CREATED_AT,
        appVersion: String = APP_VERSION,
    ): LibraryBackupManifest = LibraryBackupManifest.of(
        createdAt = createdAt,
        appVersion = appVersion,
        bookCount = bookCount,
        entries = entries,
    )

    /** 结构完整的 payload：books.json + 墓碑 + db + 若干书籍文件。 */
    fun payload(
        bookPaths: List<String> = listOf("book-1.epub"),
        bookContents: (String) -> ByteArray = { path -> ("content:" + path).toByteArray(Charsets.UTF_8) },
        deletedFiles: ByteArray = "fp:11-deadbeef".toByteArray(Charsets.UTF_8),
        database: ByteArray = sqliteBytes(),
    ): List<Pair<String, ByteArray>> {
        val list = ArrayList<Pair<String, ByteArray>>()
        list.add(LibraryBackupFormat.BOOKS_ENTRY to booksIndex(*bookPaths.toTypedArray()))
        list.add(LibraryBackupFormat.DELETED_FILES_ENTRY to deletedFiles)
        list.add(LibraryBackupFormat.DATABASE_ENTRY to database)
        bookPaths.forEach { path ->
            list.add((LibraryBackupFormat.BOOK_FILES_PREFIX + path) to bookContents(path))
        }
        return list
    }

    /** payload → manifest（哈希按真实内容算，保证 inspect 能通过）。 */
    fun manifestForPayload(
        payload: List<Pair<String, ByteArray>>,
        bookCount: Int = 1,
    ): LibraryBackupManifest = manifestOf(
        entries = payload.map { (path, bytes) -> entryOf(path, bytes) },
        bookCount = bookCount,
    )

    /** 把 payload 与 manifest 写成一个 zip；manifest 默认放最后（与生产导出顺序一致）。 */
    fun writeArchive(
        target: File,
        payload: List<Pair<String, ByteArray>>,
        manifest: LibraryBackupManifest,
        manifestFirst: Boolean = false,
    ) {
        val manifestEntry = LibraryBackupFormat.MANIFEST_ENTRY to manifest.encode().toByteArray(Charsets.UTF_8)
        val entries = if (manifestFirst) {
            listOf(manifestEntry) + payload
        } else {
            payload + manifestEntry
        }
        TestZip.write(target, entries)
    }
}

/** 手写 STORED zip（可重名、可任意名字），只为构造测试样本。 */
internal object TestZip {

    fun write(target: File, entries: List<Pair<String, ByteArray>>) {
        val local = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        entries.forEach { (name, bytes) ->
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(bytes) }.value
            val offset = local.size().toLong()

            val header = ByteArray(LOCAL_HEADER_BYTES)
            putIntLe(header, 0, LOCAL_SIGNATURE)
            putShortLe(header, 4, 10)
            putShortLe(header, 6, 0)
            putShortLe(header, 8, 0)
            putShortLe(header, 10, 0)
            putShortLe(header, 12, DATE_1980)
            putIntLe(header, 14, crc)
            putIntLe(header, 18, bytes.size.toLong())
            putIntLe(header, 22, bytes.size.toLong())
            putShortLe(header, 26, nameBytes.size)
            putShortLe(header, 28, 0)
            local.write(header)
            local.write(nameBytes)
            local.write(bytes)

            val entry = ByteArray(CENTRAL_HEADER_BYTES)
            putIntLe(entry, 0, CENTRAL_SIGNATURE)
            putShortLe(entry, 4, 20)
            putShortLe(entry, 6, 10)
            putShortLe(entry, 8, 0)
            putShortLe(entry, 10, 0)
            putShortLe(entry, 12, 0)
            putShortLe(entry, 14, DATE_1980)
            putIntLe(entry, 16, crc)
            putIntLe(entry, 20, bytes.size.toLong())
            putIntLe(entry, 24, bytes.size.toLong())
            putShortLe(entry, 28, nameBytes.size)
            putShortLe(entry, 30, 0)
            putShortLe(entry, 32, 0)
            putShortLe(entry, 34, 0)
            putShortLe(entry, 36, 0)
            putIntLe(entry, 38, 0L)
            putIntLe(entry, 42, offset)
            central.write(entry)
            central.write(nameBytes)
        }
        val end = ByteArray(END_BYTES)
        putIntLe(end, 0, END_SIGNATURE)
        putShortLe(end, 4, 0)
        putShortLe(end, 6, 0)
        putShortLe(end, 8, entries.size)
        putShortLe(end, 10, entries.size)
        putIntLe(end, 12, central.size().toLong())
        putIntLe(end, 16, local.size().toLong())
        putShortLe(end, 20, 0)

        FileOutputStream(target).use { output ->
            output.write(local.toByteArray())
            output.write(central.toByteArray())
            output.write(end)
        }
    }

    private const val LOCAL_HEADER_BYTES = 30
    private const val CENTRAL_HEADER_BYTES = 46
    private const val END_BYTES = 22
    private const val LOCAL_SIGNATURE = 0x04034b50L
    private const val CENTRAL_SIGNATURE = 0x02014b50L
    private const val END_SIGNATURE = 0x06054b50L
    private const val DATE_1980 = 0x21
}


/** 断言某个动作以指定原因码失败，并把 message 打进断言失败信息里。 */
internal fun assertBackupFailure(expected: LibraryBackupFailure, block: () -> Unit) {
    try {
        block()
        fail("期望失败 " + expected + "，但调用成功了")
    } catch (error: LibraryBackupException) {
        assertEquals("失败原因不符：" + error.message, expected, error.failure)
    }
}

internal fun putShortLe(buffer: ByteArray, offset: Int, value: Int) {
    buffer[offset] = (value and 0xFF).toByte()
    buffer[offset + 1] = ((value ushr 8) and 0xFF).toByte()
}

internal fun putShortBe(buffer: ByteArray, offset: Int, value: Int) {
    buffer[offset] = ((value ushr 8) and 0xFF).toByte()
    buffer[offset + 1] = (value and 0xFF).toByte()
}

internal fun putIntBe(buffer: ByteArray, offset: Int, value: Long) {
    buffer[offset] = ((value ushr 24) and 0xFF).toByte()
    buffer[offset + 1] = ((value ushr 16) and 0xFF).toByte()
    buffer[offset + 2] = ((value ushr 8) and 0xFF).toByte()
    buffer[offset + 3] = (value and 0xFF).toByte()
}

internal fun putIntLe(buffer: ByteArray, offset: Int, value: Long) {
    buffer[offset] = (value and 0xFF).toByte()
    buffer[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    buffer[offset + 2] = ((value ushr 16) and 0xFF).toByte()
    buffer[offset + 3] = ((value ushr 24) and 0xFF).toByte()
}

package app.particlebook.android.data.backup

import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** 导出产物：临时 zip 文件 + 展示用摘要。调用方负责把它拷贝到 SAF Uri 后删除 [file]。 */
internal class LibraryBackupArchive(val file: File, val export: LibraryBackupExport)

/**
 * 书库 → zip。纯 JVM，没有 Context / ContentResolver 依赖，因此可以直接用临时目录单测。
 *
 * 关键约定：
 * - manifest.json **最后写**：中途失败/进程被杀留下的 zip 一定没有 manifest，
 *   恢复侧就会把它判成"不是本应用的备份"，而不是一个"看起来能恢复"的半截包。
 * - 每个条目只读一遍源文件，同时完成"写入 zip"与"计算 sha256"。
 * - 数据库快照由调用方（Android 层）准备好再传进来：本类不碰 SQLite。
 * - 不读 filesDir 其它任何东西；书籍文件只遍历 `_pb_files` 的直接子文件。
 */
internal class LibraryBackupExporter(
    private val layout: LibraryBackupLayout,
    private val scratchDir: File,
    private val appVersion: String,
    private val now: () -> Long = System::currentTimeMillis,
) {

    /**
     * @param databaseSnapshot 已 checkpoint、已 quick_check 过的数据库副本。
     * @param onProgress 以"已写入 payload 字节 / payload 总字节"报告进度。
     */
    fun export(
        databaseSnapshot: File,
        onProgress: (LibraryBackupProgress) -> Unit = {},
    ): LibraryBackupArchive {
        if (layout.pendingMarkerExists()) {
            throw LibraryBackupException(
                LibraryBackupFailure.PENDING_RESTORE_EXISTS,
                "有已校验、等待重启应用的书库恢复，先重启完成或取消它再做备份",
            )
        }
        if (!databaseSnapshot.isFile) {
            throw LibraryBackupException(
                LibraryBackupFailure.EXPORT_FAILED,
                "数据库快照缺失，无法备份",
            )
        }
        LibraryBackupLayout.ensureDirectory(scratchDir, "临时目录")

        val sources = collectSources(databaseSnapshot)
        val totalBytes = sources.sumOf { it.size }
        if (totalBytes > LibraryBackupFormat.MAX_TOTAL_BYTES) {
            throw LibraryBackupException(
                LibraryBackupFailure.LIMIT_EXCEEDED,
                "书库总大小 " + totalBytes + " 字节超过单个备份的上限",
            )
        }
        sources.forEach { source ->
            if (source.size > LibraryBackupFormat.MAX_ENTRY_BYTES) {
                throw LibraryBackupException(
                    LibraryBackupFailure.LIMIT_EXCEEDED,
                    "文件 " + BackupEntryNames.printable(source.entryPath) + " 超过单文件上限",
                )
            }
        }
        val required = totalBytes + LibraryBackupFormat.MIN_FREE_BYTES_MARGIN
        val usable = scratchDir.usableSpace
        if (usable in 1 until required) {
            throw LibraryBackupException(
                LibraryBackupFailure.NOT_ENOUGH_SPACE,
                "存储空间不足：至少需要 " + (required / (1024 * 1024)) + " MB 可用空间",
            )
        }

        val bookCount = bookCountOf(sources)
        val fileName = LibraryBackupFormat.suggestedFileName(now())
        val archive = File(scratchDir, fileName)
        if (archive.exists()) LibraryBackupLayout.deleteRecursively(archive)

        val entries = ArrayList<LibraryBackupEntry>(sources.size)
        var manifest: LibraryBackupManifest? = null
        val progress = BackupProgressReporter(totalBytes, onProgress)
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(archive), BUFFER_BYTES)).use { zip ->
                sources.forEach { source ->
                    entries.add(writeEntry(zip, source, progress))
                }
                val written = LibraryBackupManifest.of(
                    createdAt = now(),
                    appVersion = appVersion,
                    bookCount = bookCount,
                    entries = entries,
                )
                manifest = written
                writeStream(
                    zip = zip,
                    entryPath = LibraryBackupFormat.MANIFEST_ENTRY,
                    input = ByteArrayInputStream(written.encode().toByteArray(Charsets.UTF_8)),
                    progress = null,
                )
            }
            LibraryBackupLayout.fsync(archive)
            verifyArchive(archive, entries.size + 1)
        } catch (error: Throwable) {
            LibraryBackupLayout.deleteRecursively(archive)
            throw error.asBackupFailure(LibraryBackupFailure.EXPORT_FAILED, "导出失败")
        }

        val completed = manifest ?: throw LibraryBackupException(
            LibraryBackupFailure.EXPORT_FAILED,
            "导出失败：没有生成 manifest",
        )
        return LibraryBackupArchive(
            file = archive,
            export = LibraryBackupExport(
                fileName = fileName,
                bookCount = bookCount,
                fileCount = completed.fileCount,
                totalBytes = completed.totalBytes,
                archiveBytes = archive.length(),
            ),
        )
    }

    private fun collectSources(databaseSnapshot: File): List<Source> {
        val sources = ArrayList<Source>()

        val booksFile = layout.booksIndex
        sources += if (booksFile.isFile) {
            Source.ofFile(LibraryBackupFormat.BOOKS_ENTRY, BackupEntryKind.Books, booksFile, booksFile.length())
        } else {
            Source.ofBytes(
                LibraryBackupFormat.BOOKS_ENTRY,
                BackupEntryKind.Books,
                LibraryBackupFormat.EMPTY_BOOKS_INDEX.toByteArray(Charsets.UTF_8),
            )
        }

        val deletedFiles = layout.deletedFiles
        sources += if (deletedFiles.isFile) {
            Source.ofFile(
                LibraryBackupFormat.DELETED_FILES_ENTRY,
                BackupEntryKind.DeletedFiles,
                deletedFiles,
                deletedFiles.length(),
            )
        } else {
            // 墓碑文件在"没有删过任何文件"时并不存在；备份里保留一个空条目，格式才是固定的。
            Source.ofBytes(LibraryBackupFormat.DELETED_FILES_ENTRY, BackupEntryKind.DeletedFiles, ByteArray(0))
        }

        sources += Source.ofFile(
            LibraryBackupFormat.DATABASE_ENTRY,
            BackupEntryKind.Database,
            databaseSnapshot,
            databaseSnapshot.length(),
        )

        val libraryDir = layout.libraryDir
        if (libraryDir.isDirectory) {
            libraryDir.listFiles().orEmpty()
                // .tmp 是导入中的半截文件、.deleted 是被隔离的孤儿：都不是书籍，不进备份。
                .filter { it.isFile && !LibraryBackupFormat.isTransientBookFile(it.name) }
                .sortedBy { it.name }
                .forEach { child ->
                    val entryPath = LibraryBackupFormat.BOOK_FILES_PREFIX + child.name
                    if (BackupEntryNames.classify(entryPath) != BackupEntryKind.BookFile) {
                        throw LibraryBackupException(
                            LibraryBackupFailure.EXPORT_FAILED,
                            "书籍文件名无法安全地放进备份：" + BackupEntryNames.printable(child.name),
                        )
                    }
                    sources += Source.ofFile(entryPath, BackupEntryKind.BookFile, child, child.length())
                }
        }
        return sources
    }

    private fun writeEntry(
        zip: ZipOutputStream,
        source: Source,
        progress: BackupProgressReporter,
    ): LibraryBackupEntry {
        val bytes = source.bytes
        if (bytes != null) {
            return writeStream(zip, source.entryPath, ByteArrayInputStream(bytes), progress)
        }
        val file = source.file ?: throw LibraryBackupException(
            LibraryBackupFailure.EXPORT_FAILED,
            "备份源缺失：" + BackupEntryNames.printable(source.entryPath),
        )
        if (!file.isFile) {
            throw LibraryBackupException(
                LibraryBackupFailure.EXPORT_FAILED,
                "备份源不存在：" + BackupEntryNames.printable(source.entryPath),
            )
        }
        return writeStream(zip, source.entryPath, FileInputStream(file), progress)
    }

    private fun writeStream(
        zip: ZipOutputStream,
        entryPath: String,
        input: InputStream,
        progress: BackupProgressReporter?,
    ): LibraryBackupEntry {
        val digest = MessageDigest.getInstance("SHA-256")
        zip.putNextEntry(ZipEntry(entryPath).apply { method = ZipEntry.DEFLATED })
        var written = 0L
        try {
            input.use { stream ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    zip.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    written += read.toLong()
                    progress?.advance(read.toLong())
                }
            }
        } catch (error: IOException) {
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "写入备份条目失败：" + BackupEntryNames.printable(entryPath) + "（" + failureMessage(error) + "）",
                error,
            )
        }
        zip.closeEntry()
        return LibraryBackupEntry(path = entryPath, size = written, sha256 = toHex(digest.digest()))
    }

    /** 复读 zip：条目数必须与写入的一致（少一个都说明 close/flush 没做完）。 */
    private fun verifyArchive(archive: File, expectedEntries: Int) {
        val count = try {
            ZipFile(archive).use { zip -> zip.entries().asSequence().count() }
        } catch (error: IOException) {
            throw LibraryBackupException(
                LibraryBackupFailure.EXPORT_FAILED,
                "备份校验失败：" + failureMessage(error),
                error,
            )
        }
        if (count != expectedEntries) {
            throw LibraryBackupException(
                LibraryBackupFailure.EXPORT_FAILED,
                "备份校验失败：条目数 " + count + " 与写入的 " + expectedEntries + " 不一致",
            )
        }
    }

    private fun bookCountOf(sources: List<Source>): Int {
        val booksSource = sources.firstOrNull { it.kind == BackupEntryKind.Books } ?: return 0
        val file = booksSource.file ?: return 0
        if (!file.isFile) return 0
        return try {
            LibraryBackupContent.readBooksIndex(file)
        } catch (error: LibraryBackupException) {
            // 索引损坏时也要能把原始字节备份出去：用户至少拿到数据，恢复侧再给明确报错。
            0
        }
    }

    /** 一个待写入的 payload；[bytes] 非空表示内存里的小条目（空索引 / 空墓碑）。 */
    private class Source private constructor(
        val entryPath: String,
        val kind: BackupEntryKind,
        val file: File?,
        val bytes: ByteArray?,
        val size: Long,
    ) {
        companion object {
            fun ofFile(entryPath: String, kind: BackupEntryKind, file: File, size: Long): Source =
                Source(entryPath, kind, file, null, size)

            fun ofBytes(entryPath: String, kind: BackupEntryKind, bytes: ByteArray): Source =
                Source(entryPath, kind, null, bytes, bytes.size.toLong())
        }
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
    }
}

package app.particlebook.android.data.backup

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * 恢复的"校验 + 暂存"两段。
 *
 * 两段分离是为了确认对话框：用户点"恢复书库"后先 [inspect]（结构 + 每个条目的 sha256
 * 全部过一遍），只有全通过才把摘要给 UI 弹确认；用户确认后才 [stage] 真正解压落盘。
 * [stage] 会把哈希再算一遍——校验与暂存之间那个 zip 文件理论上可能被换掉（cache 文件
 * 也可能被别的进程改写），重复校验的代价远小于恢复一个被篡改的书库。
 *
 * 两条铁律：
 * 1. 校验阶段只读，不碰任何一个 live 文件；
 * 2. 暂存写的是 stage.tmp，全部通过后才 rename 成 stage 并写 pending 标记。
 *    任何一步失败，live 书库一个字节都没动过。
 */
internal class LibraryBackupStager(
    private val layout: LibraryBackupLayout,
    private val now: () -> Long = System::currentTimeMillis,
) {

    /** 结构 + 内容全量校验，只读。 */
    fun inspect(
        archive: File,
        onProgress: (LibraryBackupProgress) -> Unit = {},
    ): LibraryBackupManifest {
        ensureNoPendingRestore()
        val entries = readEntries(archive)
        val manifestEntry = entries[LibraryBackupFormat.MANIFEST_ENTRY]
            ?: throw LibraryBackupException(
                LibraryBackupFailure.NOT_ARCHIVE,
                "这不是本应用的书库备份：压缩包里没有 " + LibraryBackupFormat.MANIFEST_ENTRY,
            )
        if (manifestEntry.size > LibraryBackupFormat.MANIFEST_MAX_BYTES) {
            throw LibraryBackupException(
                LibraryBackupFailure.LIMIT_EXCEEDED,
                LibraryBackupFormat.MANIFEST_ENTRY + " 超过 " + LibraryBackupFormat.MANIFEST_MAX_BYTES + " 字节上限",
            )
        }
        openZip(archive).use { zip ->
            val text = String(
                readEntryBytes(zip, manifestEntry, LibraryBackupFormat.MANIFEST_MAX_BYTES),
                Charsets.UTF_8,
            )
            val manifest = LibraryBackupManifest.decode(text)
            matchArchiveAgainstManifest(entries, manifest)
            verifyAll(zip, entries, manifest, onProgress)
            return manifest
        }
    }

    /**
     * 解压到 stage.tmp，全部校验通过后转正为 stage 并写 pending 标记。
     *
     * 必须在用户确认之后调用；返回时 live 书库仍未改动，等重启后由
     * [RestoreCoordinator] 在数据库打开前换入。
     */
    fun stage(
        archive: File,
        manifest: LibraryBackupManifest,
        onProgress: (LibraryBackupProgress) -> Unit = {},
    ): LibraryRestoreStaged {
        ensureNoPendingRestore()
        val required = manifest.totalBytes + LibraryBackupFormat.MIN_FREE_BYTES_MARGIN
        val usable = layout.dataDir.usableSpace
        if (usable in 1 until required) {
            throw LibraryBackupException(
                LibraryBackupFailure.NOT_ENOUGH_SPACE,
                "存储空间不足：恢复至少需要 " + (required / (1024 * 1024)) + " MB 可用空间",
            )
        }

        // 上一次被中断的 stage.tmp / 没有标记的 stage 都是垃圾：重新来一遍。
        LibraryBackupLayout.deleteRecursively(layout.stage)
        layout.prepareStageDirectory(layout.stageTemp)

        val progress = BackupProgressReporter(manifest.totalBytes, onProgress)
        try {
            openZip(archive).use { zip ->
                manifest.entries.forEach { expected ->
                    val zipEntry = zip.getEntry(expected.path) ?: throw LibraryBackupException(
                        LibraryBackupFailure.MISSING_ENTRY,
                        "备份缺少条目：" + BackupEntryNames.printable(expected.path),
                    )
                    extract(zip, zipEntry, expected, progress)
                }
            }
            val stagedLibrary = File(layout.stageTemp, LibraryBackupFormat.BOOK_FILES_DIR)
            LibraryBackupLayout.ensureDirectory(stagedLibrary, "书籍目录")
            // 解压完再用"落盘的文件"做一次语义校验：这是重启前最后一次能拦住坏数据的机会。
            LibraryBackupContent.readBooksIndex(
                File(layout.stageTemp, LibraryBackupFormat.BOOKS_ENTRY),
                manifest.bookCount,
            )
            LibraryBackupContent.validateDatabase(File(layout.stageTemp, LibraryBackupFormat.DATABASE_ENTRY))

            if (layout.stage.exists() && !LibraryBackupLayout.deleteRecursively(layout.stage)) {
                throw LibraryBackupException(LibraryBackupFailure.RESTORE_FAILED, "无法清理旧的暂存目录")
            }
            if (!layout.stageTemp.renameTo(layout.stage)) {
                throw LibraryBackupException(LibraryBackupFailure.RESTORE_FAILED, "无法把暂存目录转正")
            }
            try {
                PendingRestoreStore.write(
                    layout,
                    PendingRestoreMarker(
                        direction = RestoreDirection.APPLY,
                        createdAt = manifest.createdAt,
                        stagedAt = now(),
                        bookCount = manifest.bookCount,
                        fileCount = manifest.fileCount,
                    ),
                )
            } catch (error: Throwable) {
                LibraryBackupLayout.deleteRecursively(layout.stage)
                throw error
            }
        } catch (error: Throwable) {
            LibraryBackupLayout.deleteRecursively(layout.stageTemp)
            throw error.asBackupFailure(LibraryBackupFailure.RESTORE_FAILED, "恢复校验失败")
        }

        return LibraryRestoreStaged(
            createdAt = manifest.createdAt,
            bookCount = manifest.bookCount,
            fileCount = manifest.fileCount,
            totalBytes = manifest.totalBytes,
        )
    }

    /** 只读打开 zip，并把"不是 zip / 读不动"收敛成中文错误。 */
    private fun openZip(archive: File): ZipFile {
        if (!archive.isFile) {
            throw LibraryBackupException(LibraryBackupFailure.NOT_ARCHIVE, "备份文件不存在")
        }
        return try {
            ZipFile(archive)
        } catch (error: ZipException) {
            throw LibraryBackupException(
                LibraryBackupFailure.NOT_ARCHIVE,
                "这不是有效的 zip 压缩包",
                error,
            )
        } catch (error: IOException) {
            throw LibraryBackupException(
                LibraryBackupFailure.NOT_ARCHIVE,
                "无法读取备份文件：" + failureMessage(error),
                error,
            )
        }
    }

    /** 遍历所有条目做"容器层"校验，返回 名字 → 条目（只含文件条目）。 */
    private fun readEntries(archive: File): Map<String, ZipEntry> {
        val files = LinkedHashMap<String, ZipEntry>()
        var total = 0L
        openZip(archive).use { zip ->
            val enumeration = zip.entries()
            while (enumeration.hasMoreElements()) {
                val entry = enumeration.nextElement()
                val name = entry.name
                when (BackupEntryNames.classify(name)) {
                    BackupEntryKind.Rejected -> throw LibraryBackupException(
                        LibraryBackupFailure.UNSAFE_ENTRY,
                        "备份包含不安全或不允许的条目：" + BackupEntryNames.printable(name),
                    )

                    // 目录条目是打包工具的产物，忽略；真实目录由解压时按需创建。
                    BackupEntryKind.Directory -> Unit

                    else -> {
                        if (files.containsKey(name)) {
                            throw LibraryBackupException(
                                LibraryBackupFailure.DUPLICATE_ENTRY,
                                "备份里有重复条目：" + BackupEntryNames.printable(name),
                            )
                        }
                        if (files.size + 1 > LibraryBackupFormat.MAX_ENTRIES) {
                            throw LibraryBackupException(
                                LibraryBackupFailure.LIMIT_EXCEEDED,
                                "备份条目数超过上限 " + LibraryBackupFormat.MAX_ENTRIES,
                            )
                        }
                        val declared = entry.size
                        if (declared > LibraryBackupFormat.MAX_ENTRY_BYTES) {
                            throw LibraryBackupException(
                                LibraryBackupFailure.LIMIT_EXCEEDED,
                                "条目 " + BackupEntryNames.printable(name) + " 超过单文件上限",
                            )
                        }
                        if (declared > 0L) {
                            total += declared
                            if (total > LibraryBackupFormat.MAX_TOTAL_BYTES) {
                                throw LibraryBackupException(
                                    LibraryBackupFailure.LIMIT_EXCEEDED,
                                    "备份总大小超过上限",
                                )
                            }
                        }
                        files[name] = entry
                    }
                }
            }
        }
        return files
    }

    private fun matchArchiveAgainstManifest(
        entries: Map<String, ZipEntry>,
        manifest: LibraryBackupManifest,
    ) {
        manifest.entries.forEach { expected ->
            if (!entries.containsKey(expected.path)) {
                throw LibraryBackupException(
                    LibraryBackupFailure.MISSING_ENTRY,
                    "备份缺少条目：" + BackupEntryNames.printable(expected.path),
                )
            }
        }
        entries.keys.forEach { name ->
            if (name == LibraryBackupFormat.MANIFEST_ENTRY) return@forEach
            if (!manifest.byPath.containsKey(name)) {
                throw LibraryBackupException(
                    LibraryBackupFailure.MANIFEST_INVALID,
                    "备份里有 manifest 未登记的条目：" + BackupEntryNames.printable(name),
                )
            }
        }
    }

    /** 逐个条目流式核对 size + sha256；不落盘。 */
    private fun verifyAll(
        zip: ZipFile,
        entries: Map<String, ZipEntry>,
        manifest: LibraryBackupManifest,
        onProgress: (LibraryBackupProgress) -> Unit,
    ) {
        val progress = BackupProgressReporter(manifest.totalBytes, onProgress)
        var total = 0L
        manifest.entries.forEach { expected ->
            val zipEntry = entries[expected.path] ?: throw LibraryBackupException(
                LibraryBackupFailure.MISSING_ENTRY,
                "备份缺少条目：" + BackupEntryNames.printable(expected.path),
            )
            scan(zip, zipEntry, expected, progress)
            total += expected.size
            if (total > LibraryBackupFormat.MAX_TOTAL_BYTES) {
                throw LibraryBackupException(LibraryBackupFailure.LIMIT_EXCEEDED, "备份总大小超过上限")
            }
            when (BackupEntryNames.classify(expected.path)) {
                BackupEntryKind.Books -> verifyBooksIndex(zip, zipEntry, expected, manifest)
                BackupEntryKind.Database -> verifyDatabaseHeader(zip, zipEntry, expected)
                else -> Unit
            }
        }
    }

    private fun verifyBooksIndex(
        zip: ZipFile,
        zipEntry: ZipEntry,
        expected: LibraryBackupEntry,
        manifest: LibraryBackupManifest,
    ) {
        if (expected.size > LibraryBackupFormat.MAX_BOOKS_INDEX_BYTES) {
            throw LibraryBackupException(
                LibraryBackupFailure.LIMIT_EXCEEDED,
                "books.json 超过 " + LibraryBackupFormat.MAX_BOOKS_INDEX_BYTES + " 字节上限",
            )
        }
        val text = String(
            readEntryBytes(zip, zipEntry, LibraryBackupFormat.MAX_BOOKS_INDEX_BYTES),
            Charsets.UTF_8,
        )
        LibraryBackupContent.validateBooksIndex(text, manifest.bookCount)
    }

    private fun verifyDatabaseHeader(zip: ZipFile, zipEntry: ZipEntry, expected: LibraryBackupEntry) {
        val head = readEntryBytes(
            zip,
            zipEntry,
            LibraryBackupContent.SQLITE_HEADER_BYTES.toLong(),
            prefix = true,
        )
        LibraryBackupContent.validateCapturedHeader(head, expected.size)
    }

    /**
     * 读条目内容，最多 limit 字节。
     *
     * [prefix] 为 true 时只取前 limit 字节（SQLite 头就是这种情况：DB 整体远大于 100 字节）；
     * 为 false 时要求整个条目不超过 limit，超出即判超限（manifest / books.json 的语义）。
     */
    private fun readEntryBytes(
        zip: ZipFile,
        entry: ZipEntry,
        limit: Long,
        prefix: Boolean = false,
    ): ByteArray {
        if (!prefix && entry.size > limit) {
            throw LibraryBackupException(
                LibraryBackupFailure.LIMIT_EXCEEDED,
                "条目 " + BackupEntryNames.printable(entry.name) + " 超过读取上限",
            )
        }
        val initial = if (prefix) limit.toInt() else if (entry.size in 1..limit) entry.size.toInt() else 8 * 1024
        return inputOf(zip, entry).use { stream ->
            if (prefix) {
                val out = ByteArray(limit.toInt())
                var total = 0
                while (total < out.size) {
                    val read = stream.read(out, total, out.size - total)
                    if (read <= 0) break
                    total += read
                }
                return@use out.copyOf(total)
            }
            val out = ByteArrayOutputStream(initial)
            val buffer = ByteArray(BUFFER_BYTES)
            var total = 0L
            while (true) {
                val read = stream.read(buffer)
                if (read <= 0) break
                total += read
                if (total > limit) {
                    throw LibraryBackupException(
                        LibraryBackupFailure.LIMIT_EXCEEDED,
                        "条目 " + BackupEntryNames.printable(entry.name) + " 超过读取上限",
                    )
                }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
    }

    /** 流式扫描一个条目：边读边算 sha256 与字节数，绝不越过声明大小。 */
    private fun scan(
        zip: ZipFile,
        zipEntry: ZipEntry,
        expected: LibraryBackupEntry,
        progress: BackupProgressReporter,
    ) {
        if (zipEntry.size >= 0L && zipEntry.size != expected.size) {
            throw LibraryBackupException(
                LibraryBackupFailure.SIZE_MISMATCH,
                "条目 " + BackupEntryNames.printable(expected.path) + " 的大小与 manifest 不符",
            )
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        inputOf(zip, zipEntry).use { stream ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val read = stream.read(buffer)
                if (read <= 0) break
                count += read.toLong()
                if (count > expected.size) {
                    throw LibraryBackupException(
                        LibraryBackupFailure.SIZE_MISMATCH,
                        "条目 " + BackupEntryNames.printable(expected.path) + " 解压后比 manifest 声明的更大",
                    )
                }
                digest.update(buffer, 0, read)
                progress.advance(read.toLong())
            }
        }
        if (count != expected.size) {
            throw LibraryBackupException(
                LibraryBackupFailure.SIZE_MISMATCH,
                "条目 " + BackupEntryNames.printable(expected.path) + " 大小与 manifest 不符",
            )
        }
        if (toHex(digest.digest()) != expected.sha256) {
            throw LibraryBackupException(
                LibraryBackupFailure.HASH_MISMATCH,
                "条目 " + BackupEntryNames.printable(expected.path) + " 校验失败（内容与 manifest 不符）",
            )
        }
    }

    /** 解压一个条目到 stage.tmp，并同步再做一次 size + sha256 校验。 */
    private fun extract(
        zip: ZipFile,
        zipEntry: ZipEntry,
        expected: LibraryBackupEntry,
        progress: BackupProgressReporter,
    ) {
        val target = layout.resolveStaged(expected.path, layout.stageTemp)
        if (target.exists()) {
            throw LibraryBackupException(
                LibraryBackupFailure.DUPLICATE_ENTRY,
                "备份里有重复条目：" + BackupEntryNames.printable(expected.path),
            )
        }
        target.parentFile?.let { parent ->
            LibraryBackupLayout.ensureDirectory(parent, "解压目录")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        try {
            FileOutputStream(target).use { output ->
                inputOf(zip, zipEntry).use { stream ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        count += read.toLong()
                        if (count > expected.size) {
                            throw LibraryBackupException(
                                LibraryBackupFailure.SIZE_MISMATCH,
                                "条目 " + BackupEntryNames.printable(expected.path) + " 解压后比声明的更大",
                            )
                        }
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        progress.advance(read.toLong())
                    }
                }
                output.flush()
                output.fd.sync()
            }
        } catch (error: IOException) {
            LibraryBackupLayout.deleteRecursively(target)
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "解压 " + BackupEntryNames.printable(expected.path) + " 失败：" + failureMessage(error),
                error,
            )
        }
        val failure = when {
            count != expected.size -> LibraryBackupFailure.SIZE_MISMATCH
            toHex(digest.digest()) != expected.sha256 -> LibraryBackupFailure.HASH_MISMATCH
            else -> null
        }
        if (failure != null) {
            LibraryBackupLayout.deleteRecursively(target)
            throw LibraryBackupException(
                failure,
                "条目 " + BackupEntryNames.printable(expected.path) + " 与 manifest 不符",
            )
        }
    }

    private fun inputOf(zip: ZipFile, entry: ZipEntry): InputStream = try {
        zip.getInputStream(entry)
    } catch (error: ZipException) {
        throw LibraryBackupException(
            LibraryBackupFailure.MALFORMED_ARCHIVE,
            "压缩包条目损坏：" + BackupEntryNames.printable(entry.name),
            error,
        )
    } catch (error: IOException) {
        throw LibraryBackupException(
            LibraryBackupFailure.IO_FAILED,
            "读取压缩包条目失败：" + BackupEntryNames.printable(entry.name),
            error,
        )
    }

    private fun ensureNoPendingRestore() {
        if (layout.pendingMarkerExists()) {
            throw LibraryBackupException(
                LibraryBackupFailure.PENDING_RESTORE_EXISTS,
                "已经有一个等待重启应用的书库恢复，先重启完成或取消它",
            )
        }
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
    }
}

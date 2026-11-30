package app.particlebook.android.data.backup

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * 书库在磁盘上的布局，以及"换入/换出"需要的文件原语。
 *
 * 布局刻意保持"payload 名字 == live 名字"，只有目录不同（主库由 framework 放在 databases/）：
 * ```
 * filesDir/
 *   books.json                     ← stage/books.json      换入
 *   library_deleted_files.json     ← stage/...             换入
 *   _pb_files/                     ← stage/_pb_files/      换入
 *   library-backup/                ← 本包的工作区，永不被换入，也永不被导出
 *     stage/       已完成校验、等待重启后应用的数据
 *     stage.tmp/   解压中的临时目录（校验通过后才 rename 成 stage/）
 *     rollback/    应用时把当前数据改名进来，供失败回滚 / 成功后删除
 *     pending-restore.json / last-restore.json
 * filesDir/databases/              ← [databaseDir]，Context.getDatabasePath 的位置
 *   particlebook.db                ← stage/particlebook.db 换入
 *   particlebook.db-wal / -shm     ← 换出前单独挪走，之后由 SQLite 重新生成
 * ```
 *
 * 工作区放在 filesDir 内部而不是 cacheDir：stage 必须与 live 同文件系统，
 * rename 才是原子的；cacheDir 在某些设备上可能是另一个分区（或被系统随时清掉）。
 */
internal class LibraryBackupLayout(
    val dataDir: File,
    /**
     * SQLite 主库所在目录：Android 上是 `filesDir/databases`（见 Context.getDatabasePath），
     * 与 books.json 不在同一层。纯 JVM 测试用单目录布局时默认等于 [dataDir]。
     */
    val databaseDir: File = dataDir,
) {

    val booksIndex: File get() = File(dataDir, LibraryBackupFormat.BOOKS_ENTRY)
    val deletedFiles: File get() = File(dataDir, LibraryBackupFormat.DELETED_FILES_ENTRY)
    val database: File get() = File(databaseDir, LibraryBackupFormat.DATABASE_ENTRY)
    val databaseWal: File get() = databaseSidecar("-wal")
    val databaseShm: File get() = databaseSidecar("-shm")
    val libraryDir: File get() = File(dataDir, LibraryBackupFormat.BOOK_FILES_DIR)

    /** SQLite 侧写文件（-wal/-shm）与主库同目录，换库时先单独挪走。 */
    fun databaseSidecar(suffix: String): File =
        File(databaseDir, LibraryBackupFormat.DATABASE_ENTRY + suffix)

    val workRoot: File get() = File(dataDir, WORK_DIR_NAME)
    val stage: File get() = File(workRoot, STAGE_DIR_NAME)
    val stageTemp: File get() = File(workRoot, STAGE_TEMP_DIR_NAME)
    val rollback: File get() = File(workRoot, ROLLBACK_DIR_NAME)
    val pendingMarker: File get() = File(workRoot, PENDING_MARKER_NAME)
    val lastOutcome: File get() = File(workRoot, LAST_OUTCOME_NAME)

    /** 会被整库替换的数据项；顺序固定，便于测试与日志比对。 */
    val items: List<LibraryDataItem> = LibraryDataItem.DEFAULT

    fun liveFile(item: LibraryDataItem): File = File(liveDirectory(item), item.name)

    fun stagedFile(item: LibraryDataItem): File = File(stage, item.name)

    fun rollbackFile(item: LibraryDataItem): File = File(rollback, item.name)

    /** live 侧每一项的真实目录：只有主库在 [databaseDir]，其余都在 [dataDir]。 */
    private fun liveDirectory(item: LibraryDataItem): File =
        if (item.name == LibraryBackupFormat.DATABASE_ENTRY) databaseDir else dataDir

    /**
     * 把 zip 内的条目路径解析成 stage 里的落盘位置，并做一次 canonical 包含检查。
     *
     * 这是 zip slip 的最后一道闸：即使 [BackupEntryNames.isSafe] 的字符串规则被绕过
     * （例如符号链接中间的目录），真实路径也必须仍在 stage 根下。
     */
    fun resolveStaged(entryPath: String, root: File = stage): File {
        val canonicalRoot = try {
            root.canonicalFile
        } catch (error: IOException) {
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "无法解析备份目录：" + failureMessage(error),
                error,
            )
        }
        val target = File(canonicalRoot, entryPath)
        val canonical = try {
            target.canonicalFile
        } catch (error: IOException) {
            throw LibraryBackupException(
                LibraryBackupFailure.IO_FAILED,
                "无法解析备份条目：" + failureMessage(error),
                error,
            )
        }
        val canonicalPath = canonical.toPath()
        if (canonicalPath != canonicalRoot.toPath() && !canonicalPath.startsWith(canonicalRoot.toPath())) {
            throw LibraryBackupException(
                LibraryBackupFailure.UNSAFE_ENTRY,
                "备份条目指到了备份目录之外：" + BackupEntryNames.printable(entryPath),
            )
        }
        return canonical
    }

    fun prepareWorkRoot() {
        ensureDirectory(workRoot, "备份工作目录")
    }

    fun prepareStageDirectory(target: File = stageTemp) {
        ensureDirectory(workRoot, "备份工作目录")
        deleteRecursively(target)
        ensureDirectory(target, "备份暂存目录")
    }

    fun pendingMarkerExists(): Boolean = pendingMarker.isFile

    fun readableLastOutcome(): String? = try {
        if (lastOutcome.isFile) lastOutcome.readText() else null
    } catch (error: IOException) {
        null
    }

    companion object {
        const val WORK_DIR_NAME = "library-backup"
        const val STAGE_DIR_NAME = "stage"
        const val STAGE_TEMP_DIR_NAME = "stage.tmp"
        const val ROLLBACK_DIR_NAME = "rollback"
        const val PENDING_MARKER_NAME = "pending-restore.json"
        const val LAST_OUTCOME_NAME = "last-restore.json"

        fun ensureDirectory(dir: File, label: String) {
            if (dir.isDirectory) return
            if (dir.exists() && !dir.isDirectory) {
                throw LibraryBackupException(
                    LibraryBackupFailure.IO_FAILED,
                    label + "被同名文件占用：" + dir.name,
                )
            }
            if (!dir.mkdirs() && !dir.isDirectory) {
                throw LibraryBackupException(
                    LibraryBackupFailure.IO_FAILED,
                    "无法创建" + label + "：" + dir.name,
                )
            }
        }

        /** 递归删除；不存在视为成功。 */
        fun deleteRecursively(file: File): Boolean {
            if (!file.exists()) return true
            return file.deleteRecursively()
        }

        /**
         * 清空目录内容但保留目录本身；不存在视为成功。
         *
         * 用于 cacheDir 里的过程文件：进程被杀/导出取消后可能留下半截 zip，
         * 下次开始新的导出或校验前必须清掉，否则用户可能把上一次的残包当成本次结果。
         */
        fun clearDirectory(directory: File) {
            directory.listFiles().orEmpty().forEach { child -> deleteRecursively(child) }
        }

        /**
         * 先 rename（原子、零拷贝）；失败才退化成 copy + delete。
         * target 必须不存在——调用方负责先清掉它，避免把两份数据合成一份。
         */
        fun moveOrCopy(source: File, target: File) {
            if (!source.exists()) {
                throw LibraryBackupException(
                    LibraryBackupFailure.IO_FAILED,
                    "待移动的数据不存在：" + source.name,
                )
            }
            target.parentFile?.let { parent -> ensureDirectory(parent, "备份目标目录") }
            if (target.exists()) deleteRecursively(target)
            if (source.renameTo(target)) return
            copyRecursively(source, target)
            if (!deleteRecursively(source)) {
                throw LibraryBackupException(
                    LibraryBackupFailure.IO_FAILED,
                    "复制后无法删除原数据：" + source.name,
                )
            }
        }

        fun copyRecursively(source: File, target: File) {
            if (source.isDirectory) {
                ensureDirectory(target, "备份目录")
                val children = source.listFiles() ?: emptyArray()
                children.forEach { child -> copyRecursively(child, File(target, child.name)) }
                return
            }
            target.parentFile?.let { parent -> ensureDirectory(parent, "备份目录") }
            try {
                FileInputStream(source).use { input ->
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(COPY_BUFFER_BYTES)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                        output.fd.sync()
                    }
                }
            } catch (error: IOException) {
                deleteRecursively(target)
                throw LibraryBackupException(
                    LibraryBackupFailure.IO_FAILED,
                    "复制失败：" + source.name + "（" + failureMessage(error) + "）",
                    error,
                )
            }
            if (source.length() != target.length()) {
                deleteRecursively(target)
                throw LibraryBackupException(
                    LibraryBackupFailure.IO_FAILED,
                    "复制后的字节数不一致：" + source.name,
                )
            }
        }

        /** 把文件内容刷到存储介质；写 zip / 写 stage 之后必须调用，否则断电会留下半截文件。 */
        fun fsync(file: File) {
            if (!file.isFile) return
            try {
                RandomAccessFile(file, "rw").use { handle -> handle.fd.sync() }
            } catch (error: IOException) {
                throw LibraryBackupException(
                    LibraryBackupFailure.IO_FAILED,
                    "刷新文件到磁盘失败：" + file.name + "（" + failureMessage(error) + "）",
                    error,
                )
            }
        }

        /** 目录级 rename 之后的元数据刷新；Android 不允许对目录 fd.sync，失败即忽略。 */
        fun fsyncQuietly(file: File) {
            try {
                if (file.isFile) {
                    FileChannel.open(file.toPath()).force(true)
                }
            } catch (ignored: IOException) {
            } catch (ignored: UnsupportedOperationException) {
            }
        }
    }
}

/** 会被整库替换的项。名字同时是 zip 条目名、stage 内的名字与 live 名字。 */
internal data class LibraryDataItem(val name: String, val isDirectory: Boolean) {

    companion object {
        val BOOKS = LibraryDataItem(LibraryBackupFormat.BOOKS_ENTRY, isDirectory = false)
        val DELETED_FILES = LibraryDataItem(LibraryBackupFormat.DELETED_FILES_ENTRY, isDirectory = false)
        val DATABASE = LibraryDataItem(LibraryBackupFormat.DATABASE_ENTRY, isDirectory = false)
        val BOOK_FILES = LibraryDataItem(LibraryBackupFormat.BOOK_FILES_DIR, isDirectory = true)

        val DEFAULT: List<LibraryDataItem> = listOf(BOOKS, DELETED_FILES, DATABASE, BOOK_FILES)
    }
}

private const val COPY_BUFFER_BYTES = 64 * 1024

@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package app.particlebook.android.ui.data

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.particlebook.android.Assets
import app.particlebook.android.data.StableKey
import app.particlebook.android.reader.epub.EpubMetadata
import app.particlebook.android.reader.epub.parser.EpubParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/** [LibraryStore.importDocument] 的结果：区分「新导入」与「已在书架」的重复导入，供 UI 分文案/跳转。 */
data class ImportOutcome(
    val book: Book,
    /** true：命中已有书架条目（同 SAF URI 或同内容指纹），本次没有新增条目。 */
    val alreadyInLibrary: Boolean,
)

/**
 * 书架数据源：assets/fixtures.json（内置样书）+ filesDir/books.json（用户导入的持久化索引）。
 * - 导入：复制文件到 filesDir/_pb_files → 串行写索引（唯一 tmp → 原子 rename）→ 更新内存。
 * - 启动：Assets.seed + fixtures 解析 + books.json 合并，按 filePath 去重；索引里文件已不存在的条目跳过并清理。
 * - 删除：串行重写索引成功后再删文件。
 * - 并发（P1c U1）：adopt/import/remove/load 的索引写路径全部经 [LibraryIndexStore] 的 Mutex 串行化，
 *   锁内基于**最新已提交列表**合并（不再用进入 IO 前的快照）；写失败不提交内存。
 */
class LibraryStore(
    private val context: Context,
    /**
     * P2-1：下载历史线索（destPath → 书名/作者/zlib tag）。仅在索引缺失/损坏重建时用来回填
     * 默认下载目录里的书；只读 filesDir/zlib_downloads.json，不反向依赖 UI 层的
     * ZlibDownloadManager（便于单测注入空实现）。读不到时返回空列表。
     */
    private val downloadHints: () -> List<LibraryDownloadHint> = {
        readDownloadHistoryHints(File(context.filesDir, DOWNLOAD_HISTORY_FILE_NAME))
    },
) {

    var books by mutableStateOf<List<Book>>(emptyList())
        private set

    var loading by mutableStateOf(true)
        private set

    var error by mutableStateOf<String?>(null)
        private set

    private var loadedOnce = false
    private val loadMutex = Mutex()
    private val stagingSwept = AtomicBoolean(false)

    private val indexStore = LibraryIndexStore(
        dir = context.filesDir,
        log = { message, throwable -> Log.e(TAG, message, throwable) },
    )

    /** task-81：默认下载目录残留文件的持久化指纹墓碑，防止索引补扫复活已删书。 */
    private val deletionTombstoneMutex = Mutex()

    init {
        // Commit callbacks are serialized outside the index data lock; publish identities without IO.
        indexStore.onCommitted = { committed ->
            app.particlebook.android.data.LibraryRuntime.publishAnnotationCatalog(
                LibraryCatalogBridge.bookRows(committed),
            )
            books = committed
        }
    }

    suspend fun ensureLoaded() = loadMutex.withLock {
        if (!loadedOnce) reloadLocked()
    }

    suspend fun reload() = loadMutex.withLock { reloadLocked() }

    private suspend fun reloadLocked() {
        loading = true
        error = null
        val began = SystemClock.elapsedRealtime()
        try {
            val loaded = withContext(Dispatchers.IO) { loadFromDisk() }
            Log.i(
                PERF_TAG,
                "PBPERF|phase=library_load|ms=" + (SystemClock.elapsedRealtime() - began) +
                    "|extra=books:" + loaded.size,
            )
            loadedOnce = true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.e(TAG, "library load failed", throwable)
            error = throwable.message ?: "书架加载失败"
            loadedOnce = true
        } finally {
            loading = false
        }
    }

    /**
     * 通过 SAF 导入一本本地文件：复制文件 → 写索引 → 加入书架。
     *
     * P1 task-70：重复导入同一文件不再生成第二份副本。
     * 1. 先按持久化的 SAF URI tag 认领：同一文档再次导入且文件还在，直接返回已有条目；
     * 2. 复制后按内容指纹 tag 认领（不同 URI 但大小+首尾内容相同），命中则删掉刚复制的副本；
     * 3. 老版本导入的条目还没有指纹 tag，按大小筛一遍现场算指纹兜底；
     * 4. 并发导入的兜底在 registerFile：identity tag 幂等命中已有条目，多复制出来的副本会删掉。
     * 返回 [ImportOutcome]，[ImportOutcome.alreadyInLibrary] 供 UI 提示「已在书架」并跳转。
     */
    suspend fun importDocument(uri: Uri): Result<ImportOutcome> {
        val began = SystemClock.elapsedRealtime()
        val uriTag = safUriTag(uri.toString())
        // task-102 P1-2：复制成功后到索引登记前若被取消，必须回收已 rename 的副本；登记成功后置 null。
        var copiedRef: CopiedFile? = null
        val result = withContext(Dispatchers.IO) {
            try {
                // ① 同一 SAF URI 再次导入：文件还在就直接认领，不复制。
                indexStore.findByTag(uriTag)?.let { existing ->
                    if (isUsableImportedEntry(File(existing.filePath))) {
                        Log.i(TAG, "import skipped, already in library by uri id=" + existing.id)
                        return@withContext Result.success(ImportOutcome(existing, alreadyInLibrary = true))
                    }
                    Log.i(TAG, "import uri tag hit but file missing, re-copy and re-point id=" + existing.id)
                }
                val copied = copyUriToLibrary(uri, prefix = "import")
                copiedRef = copied
                val fingerprintTag = contentFingerprintTag(copied.file)
                // ② 不同 URI 但内容相同：命中已有条目时删掉刚复制出来的多余副本，并补记 URI tag。
                val duplicate = findDuplicateImport(indexStore.books, uriTag, fingerprintTag)
                if (duplicate != null) {
                    runCatching { copied.file.delete() }
                    copiedRef = null
                    mergeImportTags(duplicate.book, listOfNotNull(uriTag, fingerprintTag))
                    Log.i(
                        TAG,
                        "import skipped, already in library by " + duplicate.kind + " id=" + duplicate.book.id,
                    )
                    return@withContext Result.success(
                        ImportOutcome(duplicate.book, alreadyInLibrary = true),
                    )
                }
                // ③ 兼容老版本导入、条目还没有指纹 tag：按大小 + 指纹现场比对一次（最多读 128KiB/本）。
                val legacyDuplicate = if (fingerprintTag != null) {
                    indexStore.books.firstOrNull { book ->
                        book.fileSize == copied.file.length() &&
                            isUsableImportedEntry(File(book.filePath)) &&
                            contentFingerprintTag(File(book.filePath)) == fingerprintTag
                    }
                } else {
                    null
                }
                if (legacyDuplicate != null) {
                    runCatching { copied.file.delete() }
                    copiedRef = null
                    mergeImportTags(legacyDuplicate, listOfNotNull(uriTag, fingerprintTag))
                    Log.i(TAG, "import skipped, legacy entry content matched id=" + legacyDuplicate.id)
                    return@withContext Result.success(
                        ImportOutcome(legacyDuplicate, alreadyInLibrary = true),
                    )
                }
                val tags = buildList {
                    add(uriTag)
                    fingerprintTag?.let(::add)
                }
                // EPUB 的 OPF 元数据比复制文件名可靠；解析失败只回退文件名，不阻断导入。
                val epubMetadata = readImportedEpubMetadata(copied.file)
                coroutineContext.ensureActive()
                val registered = indexStore.registerFile(
                    file = copied.file,
                    title = importTitleFor(epubMetadata?.title, copied.displayName),
                    author = epubMetadata?.author?.takeIf { it.isNotBlank() },
                    tags = tags,
                )
                if (registered.isFailure) {
                    runCatching { copied.file.delete() }
                    copiedRef = null
                    return@withContext Result.failure<ImportOutcome>(
                        registered.exceptionOrNull() ?: IllegalStateException("导入登记失败"),
                    )
                }
                val book = registered.getOrThrow()
                // 并发导入时可能命中已有条目（identity tag 幂等）：刚复制出来的副本是多余的，删掉。
                val deduped = pathKey(book.filePath) != pathKey(copied.file.absolutePath)
                if (deduped) runCatching { copied.file.delete() }
                // 索引已引用这个文件（或副本已删/去重），此后的取消不能再清理它。
                copiedRef = null
                // task-81：导入成功也算「文件回到书架」，清掉同内容旧删除墓碑（删除前算指纹）。
                forgetDeletedFileTombstonesBestEffort(listOf(copied.file))
                Result.success(ImportOutcome(book, alreadyInLibrary = deduped))
            } catch (cancellation: CancellationException) {
                discardCopiedFileOnCancellation(copiedRef)
                throw cancellation
            } catch (throwable: Throwable) {
                discardCopiedFileOnCancellation(copiedRef)
                Result.failure(throwable)
            }
        }
        result.onSuccess { outcome ->
            Log.i(
                PERF_TAG,
                "PBPERF|phase=library_import|ms=" + (SystemClock.elapsedRealtime() - began) +
                    "|extra=books:" + books.size + "|duplicate:" + outcome.alreadyInLibrary,
            )
            if (outcome.alreadyInLibrary) {
                Log.d(TAG, "import deduped id=" + outcome.book.id + " title=" + outcome.book.title)
            } else {
                Log.d(TAG, "imported book id=" + outcome.book.id + " title=" + outcome.book.title)
            }
        }.onFailure { throwable ->
            Log.e(TAG, "import failed uri=" + uri, throwable)
        }
        return result
    }

    /**
     * task-96：列出本次目录授权里可直接作为入口的 HTML 文件（只读根目录直接子项）。
     * 返回空列表表示没有入口；provider 异常通过 Result.failure 返回，不把截断/失败伪装成空目录。
     */
    internal suspend fun htmlDirectoryEntries(treeUri: Uri): Result<List<HtmlTreeEntry>> =
        withContext(Dispatchers.IO) {
            val cancellation = HtmlTreeCancellationController()
            val cancellationHandle = coroutineContext[Job]?.invokeOnCompletion(true, true) { cause ->
                if (cause is CancellationException) cancellation.cancel()
            }
            try {
                val source = SafHtmlTreeSource(context, treeUri, cancellation)
                Result.success(
                    source.children(source.rootId)
                        .filter { !it.isDirectory && isHtmlEntryName(it.name) }
                        .sortedBy { it.name.lowercase(Locale.US) },
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                Log.e(TAG, "list html directory entries failed uri=" + treeUri, throwable)
                Result.failure(throwable)
            } finally {
                cancellationHandle?.dispose()
            }
        }

    /**
     * task-96：复制整棵已授权目录为受管 HTML 包，再按包入口登记。
     *
     * - entryId 必须是本次 root children 里直接可见的 HTML 文件，不能凭外部 id 越权；
     * - 复制/发布由 95 的 copyHtmlTree 完成；登记、去重和回滚在 NonCancellable 中做；
     * - 登记成功且指向本包入口：保留整棵树；命中别人条目：只清本次 root；
     * - 失败/取消：只在本包未被 committed 引用时清本次 root，绝不删去重命中的别人的包。
     */
    suspend fun importHtmlDirectory(treeUri: Uri, entryId: String): Result<ImportOutcome> =
        withContext(Dispatchers.IO) {
            val began = SystemClock.elapsedRealtime()
            var bundleRef: HtmlTreeBundle? = null
            val cancellation = HtmlTreeCancellationController()
            val cancellationHandle = coroutineContext[Job]?.invokeOnCompletion(true, true) { cause ->
                if (cause is CancellationException) cancellation.cancel()
            }
            try {
                if (entryId.isBlank()) {
                    return@withContext Result.failure(IllegalArgumentException("缺少 HTML 入口"))
                }
                val source = SafHtmlTreeSource(context, treeUri, cancellation)
                val entry = source.children(source.rootId).firstOrNull { child ->
                    child.documentId == entryId && !child.isDirectory && isHtmlEntryName(child.name)
                } ?: return@withContext Result.failure(
                    IllegalArgumentException("所选目录没有可导入的 HTML 入口"),
                )
                val sourceTag = htmlTreeSourceTag(treeUri.toString(), entry.documentId)
                // 同一目录入口仍完整时直接认领；损坏的资源包继续复制并由索引修复路径。
                indexStore.findUsableByTag(sourceTag)?.let { existing ->
                    Log.i(TAG, "html import skipped, already in library by uri id=" + existing.id)
                    return@withContext Result.success(ImportOutcome(existing, alreadyInLibrary = true))
                }
                val bundle = copyHtmlTree(
                    source = source,
                    entry = entry,
                    libraryDir = libraryDir(),
                    sourceTag = sourceTag,
                    cancellation = cancellation,
                )
                bundleRef = bundle
                // 发布成功但协程在进入 NonCancellable 登记前被取消：不能再把已取消的导入写进书架。
                coroutineContext.ensureActive()
                val registered = withContext(NonCancellable) {
                    indexStore.registerFile(
                        file = bundle.entryFile,
                        title = entry.name.substringBeforeLast('.', entry.name),
                        author = null,
                        tags = listOf(bundle.metadata.sourceTag, bundle.metadata.fingerprintTag)
                            .filter { it.isNotBlank() }
                            .distinct(),
                    )
                }
                if (registered.isFailure) {
                    releaseUnregisteredBundle(bundle)
                    bundleRef = null
                    return@withContext Result.failure(
                        registered.exceptionOrNull() ?: IllegalStateException("导入登记失败"),
                    )
                }
                val book = registered.getOrThrow()
                val deduped = pathKey(book.filePath) != pathKey(bundle.entryFile.absolutePath)
                if (deduped) {
                    // 命中已有书架条目：本次复制出来的整棵树是多余的，只清本次 root。
                    deleteBundleTree(bundle)
                }
                bundleRef = null
                forgetDeletedFileTombstonesBestEffort(listOf(bundle.entryFile))
                Log.i(
                    PERF_TAG,
                    "PBPERF|phase=library_import_html|ms=" + (SystemClock.elapsedRealtime() - began) +
                        "|extra=books:" + books.size + "|duplicate:" + deduped,
                )
                Result.success(ImportOutcome(book, alreadyInLibrary = deduped))
            } catch (cancellation: CancellationException) {
                bundleRef?.let { releaseUnregisteredBundle(it) }
                throw cancellation
            } catch (throwable: Throwable) {
                bundleRef?.let { releaseUnregisteredBundle(it) }
                Log.e(TAG, "import html directory failed uri=" + treeUri, throwable)
                Result.failure(throwable)
            } finally {
                cancellationHandle?.dispose()
            }
        }

    /** 失败/取消回滚：只有 committed 已引用本次入口才保留；否则只删本次包根。 */
    private suspend fun releaseUnregisteredBundle(bundle: HtmlTreeBundle) {
        withContext(NonCancellable + Dispatchers.IO) {
            val entryPath = pathKey(bundle.entryFile.absolutePath)
            if (indexStore.books.any { pathKey(it.filePath) == entryPath }) {
                Log.i(TAG, "keep html bundle referenced after register failure path=" + entryPath)
                return@withContext
            }
            deleteBundleTree(bundle)
        }
    }

    private fun deleteBundleTree(bundle: HtmlTreeBundle) {
        val deleted = deleteHtmlBundleTree(bundle.root)
        if (!deleted) {
            Log.w(TAG, "delete html bundle tree failed path=" + bundle.root.absolutePath)
        }
    }

    private fun isHtmlEntryName(name: String): Boolean =
        name.isNotBlank() &&
            !name.contains('/') &&
            !name.contains('\\') &&
            isHtmlFile(File(name))

    /** 重复导入命中已有条目后补记新的 URI/指纹 tag（best-effort，失败只记日志不影响返回）。 */
    private suspend fun mergeImportTags(book: Book, tags: List<String>) {
        if (tags.isEmpty()) return
        val file = File(book.filePath)
        // task-83：只给「文件结构确实完整」的条目补 tag，不能把新导入的识别信息挂到坏文件上。
        if (!isUsableImportedEntry(file)) return
        indexStore.registerFile(file = file, title = book.title, author = book.author, tags = tags)
            .onFailure { Log.w(TAG, "merge import tags failed id=" + book.id, it) }
    }

    /**
     * P1b：把已经落盘的下载文件直接登记进书架（不二次复制，文件留在下载目录）。
     * - 同一路径已在书架：幂等返回已有条目；
     * - 与 [importDocument] 共用串行索引写入逻辑，id 在锁内分配。
     * - 文件不存在/不是文件：失败。
     */
    suspend fun adoptLocalFile(
        file: File,
        title: String?,
        author: String?,
        extraTag: String? = null,
        /** task-102：附加身份 tag（例如 SAF URI）；与 [extraTag] 一起写入新条目/rep 后条目。 */
        extraTags: List<String> = emptyList(),
        /**
         * task-79/task-73：可选校验已有书架条目的文件是否完整（例如 zlibInspectBookFile == COMPLETE）。
         * 返回 false 时不会把坏文件当作幂等命中，改为把条目路径修到这次的新文件；默认 null 不改行为。
         */
        existingFileValidator: ((File) -> Boolean)? = null,
    ): Result<Book> {
        if (!file.isFile) {
            return Result.failure(IllegalArgumentException("下载文件不存在或不可读"))
        }
        val began = SystemClock.elapsedRealtime()
        val tags = buildList {
            add(DOWNLOAD_TAG)
            extraTag?.takeIf { it.isNotBlank() && it != DOWNLOAD_TAG }?.let(::add)
            extraTags.forEach { tag ->
                if (tag.isNotBlank() && tag != DOWNLOAD_TAG && tag !in this) add(tag)
            }
        }
        val result = withContext(Dispatchers.IO) {
            indexStore.registerFile(
                file = file,
                title = title,
                author = author,
                tags = tags,
                existingFileValidator = existingFileValidator,
            )
        }
        if (result.isSuccess) {
            val adopted = result.getOrNull()
            forgetDeletedFileTombstonesBestEffort(
                listOfNotNull(file, adopted?.let { File(it.filePath) }),
            )
        }
        result.onSuccess {
            Log.i(
                PERF_TAG,
                "PBPERF|phase=library_adopt|ms=" + (SystemClock.elapsedRealtime() - began) +
                    "|extra=books:" + books.size,
            )
        }.onFailure { throwable ->
            // 索引写失败不删下载文件（下载目录归用户/记录页所有），只作失败返回。
            Log.e(TAG, "adopt local file failed path=" + file.absolutePath, throwable)
        }
        return result
    }

    /** task-81：清删除墓碑（导入/下载成功共用，best-effort；与删书记录串行）。 */
    private suspend fun forgetDeletedFileTombstonesBestEffort(files: List<File>) {
        if (files.isEmpty()) return
        withContext(Dispatchers.IO) {
            deletionTombstoneMutex.withLock {
                runCatching { forgetDeletedFileTombstones(context.filesDir, files) }
                    .onFailure { Log.w(TAG, "forget deleted file tombstone failed", it) }
            }
        }
    }

    /**
     * P1c：下载目录是 SAF 时，下载完成的文档先复制回 filesDir/_pb_files 再登记进书架。
     * 书架索引只接受本地 File（外部 uri 的授权/文档可能在重启后失效），复制后再走 [adoptLocalFile]。
     */
    suspend fun adoptDocument(
        uri: Uri,
        displayName: String?,
        title: String?,
        author: String?,
        extraTag: String? = null,
        /**
         * task-79/task-73：可选校验已有书架条目的文件是否完整；返回 false 时继续复制并重指路径，
         * 不能把 0 字节/截断的旧副本当作「已在书架」。默认 null 不改行为。
         */
        existingFileValidator: ((File) -> Boolean)? = null,
    ): Result<Book> {
        // P2-3：同一本 zlib 书已经在书架（tag 命中）且文件确实还在时直接返回，不再复制第二份。
        // P1-1 task-63：条目文件已缺失时不能提前返回，否则书架继续指向缺失路径、新副本成孤儿；
        // 继续复制并让 registerFile 在锁内把路径改到新文件。
        extraTag?.takeIf { it.startsWith(ZLIB_TAG_PREFIX) }?.let { tag ->
            // task-83/⑧：tag 查询与文件结构校验都可能读磁盘，整体放 IO，避免 Manager 的 main scope 被阻塞。
            val earlyExisting = withContext(Dispatchers.IO) {
                indexStore.findByTag(tag)?.let { existing ->
                    val existingFile = File(existing.filePath)
                    // 必须同时过「文件结构完整」与调用方完整性校验（下载长度等），缺一不可。
                    val existingUsable = existingFile.isFile &&
                        isUsableImportedEntry(existingFile) &&
                        (existingFileValidator == null || existingFileValidator(existingFile))
                    if (existingUsable) {
                        existing
                    } else {
                        Log.i(
                            TAG,
                            "adopt saf document: existing entry unusable (missing/incomplete), re-point id=" +
                                existing.id,
                        )
                        null
                    }
                }
            }
            if (earlyExisting != null) {
                Log.i(TAG, "adopt saf document skipped, already in library id=" + earlyExisting.id)
                return Result.success(earlyExisting)
            }
        }
        var copiedRef: CopiedFile? = null
        val local = try {
            withContext(Dispatchers.IO) {
                val copied = copyUriToLibrary(uri, prefix = "zlib")
                copiedRef = copied
                Result.success(copied)
            }
        } catch (cancellation: CancellationException) {
            // task-102 P1-2：copy 已 rename 但 withContext 退出时被取消，不能让最终文件留在 _pb_files。
            discardCopiedFileOnCancellation(copiedRef)
            throw cancellation
        } catch (throwable: Throwable) {
            Log.e(TAG, "copy saf document failed uri=" + uri, throwable)
            Result.failure(throwable)
        }
        return local.fold(
            onSuccess = { copied ->
                // task-102 P1-2：复制成功后，登记放进 NonCancellable 临界区。否则取消若落在
                // rename 之后、索引登记之前，会留下未登记的最终文件（冷启扫描当孤儿或与已有条目重复）。
                val adopted = withContext(NonCancellable + Dispatchers.IO) {
                    adoptLocalFile(
                        file = copied.file,
                        title = title?.takeIf { it.isNotBlank() }
                            ?: copied.displayName.substringBeforeLast('.', ""),
                        author = author,
                        extraTag = extraTag,
                        extraTags = listOf(safUriTag(uri.toString())),
                        existingFileValidator = existingFileValidator,
                    )
                }
                adopted.onSuccess { book ->
                    // 并发导入时可能命中已有条目（tag 幂等）：刚复制出来的副本是多余的，删掉防重复占空间。
                    if (pathKey(book.filePath) != pathKey(copied.file.absolutePath)) {
                        runCatching { copied.file.delete() }
                    }
                }.onFailure { throwable ->
                    discardCopiedFileOnCancellation(copied)
                    Log.e(TAG, "adopt saf document failed uri=" + uri, throwable)
                }
            },
            onFailure = { throwable -> Result.failure(throwable) },
        )
    }

    /**
     * task-42：给书架条目打分（1..5，超出区间自动 clamp 到 1/5）或清除评分（null）。
     *
     * 只走 [LibraryIndexStore.setRating] 这一条串行索引写路径：与删书/登记共用同一把 Mutex、
     * 同一个唯一 tmp + 原子 rename，落盘成功后才提交内存，所以返回时 [books] 已经能看到新评分
     * （indexStore.onCommitted 同步回写内存态）。
     *
     * 返回 null = 本次没有生效：未知 bookId（不写盘、不动内存），或索引写盘失败（已记日志，
     * 内存与磁盘都保持旧值）。调用方应先 [ensureLoaded]，否则只认索引里的条目、看不到 fixtures 样书。
     */
    suspend fun setRating(bookId: Long, rating: Int?): Book? = withContext(Dispatchers.IO) {
        try {
            indexStore.setRating(bookId, rating)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.e(TAG, "set rating failed id=" + bookId, throwable)
            null
        }
    }

    /**
     * 详情页的「保存元数据」写路径：书名 / 作者 / 用户标签，落盘成功后才提交内存。
     *
     * 返回 null = 本次没有生效：未知 bookId、书名 trim 后为空，或索引写盘失败（已记日志，
     * 内存与磁盘都保持旧值）。调用方据此保留编辑态并提示重试，不能出现「界面已改、磁盘没写」。
     *
     * [userTags] 是用户标签，与身份 tags 分开存：写它不会改动 stableKey，也不会影响导入去重
     * （见 [Book.userTags]）。
     *
     * CatalogSync 不在本链路里：`CatalogSync.syncBooks` 目前没有生产调用方，书架仍是 books.json 单源；
     * 这里硬接一次同步只会多一次没人观察的写。等「books.json → SQLite」的正式同步落地时，
     * 应在这**一个**方法里补 best-effort 同步，而不是散在 UI 回调里。
     */
    suspend fun updateMetadata(
        bookId: Long,
        title: String,
        author: String?,
        userTags: List<String>,
    ): Book? = withContext(Dispatchers.IO) {
        try {
            indexStore.updateMetadata(bookId, title, author, userTags)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.e(TAG, "update metadata failed id=" + bookId, throwable)
            null
        }
    }

    /**
     * 删除选中的书：串行重写索引（成功后再删 _pb_files 里的文件）。
     * 返回 [Result]：成功携带真正移除的条数；写索引失败时返回 failure，内存与磁盘都不变，
     * 由 UI 提示「删除失败，请重试」，不能无条件提示删除成功。
     *
     * task-79：级联通知 [LibraryRemovalBus] 统一切到主线程（并且不可取消）——下载管理器在回调里
     * 读写 history/pending 队列，必须与它的主线程协程串行；否则「先查 historyLoaded=false 入队、
     * 紧接着初始化读盘完成清空队列」会丢删除事件，完成回调还会把刚删的书/记录复活。
     */
    suspend fun removeBooks(ids: Set<Long>): Result<Int> =
        removeBooksInternal(ids, notifyRemovalBus = true)

    /**
     * task-79：墓碑命中后的静默回收——删除下载管理器在删书竞态窗口里补 adopt 的书架条目
     * （索引/文件/进度/封面/样书记录），但**不**再通知 [LibraryRemovalBus]，避免回调递归。
     * 供下载管理器在「删书后完成回调发现墓碑」时调用；返回真正移除的条数。
     */
    suspend fun removeBooksSilently(ids: Set<Long>): Result<Int> =
        removeBooksInternal(ids, notifyRemovalBus = false)

    private suspend fun removeBooksInternal(ids: Set<Long>, notifyRemovalBus: Boolean): Result<Int> {
        if (ids.isEmpty()) return Result.success(0)
        return withContext(Dispatchers.IO) {
            try {
                // 写失败会抛异常：内存与索引都不变，避免「UI 删了但文件索引还在」或反过来的半状态。
                // task-108 P1-1：删除与「删前 id 快照」必须在同一把索引锁内完成，回收阶段只动
                // 本次删除开始后新出现的 id，不能误删删前就已存在的同 zlib tag 合法条目。
                val removal = indexStore.removeWithSnapshot(ids)
                val removed = removal.removed
                if (removed.isNotEmpty()) {
                    // The committed Book identities must reach progress before any later suspend point.
                    val removedIds = removed.mapTo(ArrayList(removed.size)) { it.id }
                    withContext(NonCancellable) {
                        runCatching { clearRemovedProgress(removed) }
                            .onFailure { Log.w(TAG, "clear reading progress failed ids=" + removedIds, it) }
                        runCatching { clearRemovedAnnotations(removed) }
                            .onFailure { Log.w(TAG, "clear annotations failed ids=" + removedIds, it) }
                    }
                    if (notifyRemovalBus) {
                        // task-98 P1-2：bus 必须早于删文件/指纹哈希。下载管理器的 bookId 墓碑是在 bus
                        // 回调里写的；若先做最多 8MiB×N 的 SHA-256，窗口内完成回调 adopt 的新条目会躲过
                        // 墓碑，且在 adopt 成功时把刚写的 LibraryStore 指纹墓碑 forget 掉。
                        // 下载记录按 filePath/zlib tag 关联清理（RECORD_ONLY）；data 层不反向依赖下载管理器。
                        // NonCancellable：索引已经删了，不能因为调用方协程在这一步被取消而漏发级联事件。
                        withContext(NonCancellable) {
                            withContext(Dispatchers.Main.immediate) {
                                runCatching { LibraryRemovalBus.notifyRemoved(removed) }
                                    .onFailure { Log.w(TAG, "notify removed books failed", it) }
                            }
                        }
                    }
                    withContext(NonCancellable) { releaseManagedFiles(removed) }
                    rememberDeletedFileTombstones(removed)
                    if (notifyRemovalBus) {
                        // bus 已让管理器写墓碑；这里再兜一层：把 bus 前后竞态窗口里已经 adopt 成功的
                        // 同 zlib tag 新条目（新 id）静默回收，避免删完书架又冒出一本。
                        // task-108 P1-1：只回收「不在删前快照」的新 id，删前就有的重复条目不陪葬。
                        reclaimAdoptedDuringRemoval(removed, removal.preexistingIds)
                    }
                    // P3-4：清理失败只记日志，避免把已提交的删除误报成失败。
                    runCatching { BookCoverLoader.evict(context, removedIds) }
                        .onFailure { Log.w(TAG, "evict cover cache failed ids=" + removedIds, it) }
                    markDeletedSeeds(removed)
                    // r3 D1-D3：书架条目删掉后，SQLite 的 books 行及其 FK 级联子行（进度/标注/会话/
                    // 搜索文档）也必须消失。只删「本次 committed 身份精确解析到、且已无存活别名引用」的
                    // db id，放在链尾是为了让 bus/reclaim 先跑完、存活集合取到最新 indexStore.books。
                    withContext(NonCancellable) { purgeRemovedBookRows(removed) }
                }
                Result.success(removed.size)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                Log.e(TAG, "remove books failed ids=" + ids, throwable)
                Result.failure(throwable)
            }
        }
    }

    /**
     * r3 D1-D3：清掉已删书架条目对应的 SQLite 身份行。
     *
     * 只认 **exact committed ids**：用 [LibraryCatalogBridge.bookRows] 把 removed 与仍存活的书都
     * 描述成带冻结 stableKey 的 [app.particlebook.android.data.BookRow]，交给
     * [app.particlebook.android.data.CatalogSync.resolveBookIds]（只按 stable_key 精确匹配、缺行不猜、
     * 不插入），得到 uiId → dbId 后交给 [selectRemovedDatabaseIds] 做减法。
     * 绝不按 filePath / legacyId / contentHash 反推身份 —— 旧行可能已被 repoint 改写 tags，
     * 任何猜测都会把另一本活着的书删掉（见 docs/memory/archive/2026-11.md:594、:604）。
     *
     * 为什么放在清理链的末尾：bus 与 [reclaimAdoptedDuringRemoval] 可能改变存活集合（把竞态窗口里
     * 新 adopt 的条目回收掉、或让别名先落库），所以存活集合必须取**此刻最新**的 indexStore.books；
     * 同一个 db 行只要仍被任何存活 UI id 的 stableKey 引用就整行保留（别名保护）。
     *
     * 这不是身份 rekey/backfill：不改 stable_key、不合并双行、不动 books.json，只是把本次删除
     * 已经提交到书架的条目在 SQLite 侧对应行删干净。
     *
     * 两个调用点共用同一条清理规则，不另写 SQL：
     * - [removeBooksInternal] 的清理链末尾（正常删除与 [removeBooksSilently] 都走这里）；
     * - [reclaimAdoptedDuringRemoval] 的 per-book 收尾（删书竞态窗口里被静默回收的新 adopt 条目）。
     * 两处都是在索引提交之后调用，存活集合取当时的 indexStore.books，因此同 stableKey 的存活别名
     * 始终受保护。级联由 Schema 的 FK 完成
     * （book_tags/progress/annotations/reading_sessions/search_documents ON DELETE CASCADE，
     * downloads.book_id ON DELETE SET NULL），deleteBook 另在同一事务里清 index_state。
     *
     * 失败语义：单本失败只记日志并继续（索引删除已经提交，不能因此把整个删除报成失败）；
     * 解析阶段失败同样只记日志，宁可残留也不误删。
     */
    private fun purgeRemovedBookRows(removed: List<Book>) {
        if (removed.isEmpty()) return
        val removedIds = removed.map { it.id }
        runCatching {
            val repository = app.particlebook.android.data.LibraryRuntime.repository(context)
            val surviving = indexStore.books
            val resolved = app.particlebook.android.data.CatalogSync.resolveBookIds(
                repository,
                LibraryCatalogBridge.bookRows(removed) + LibraryCatalogBridge.bookRows(surviving),
            )
            val targets = selectRemovedDatabaseIds(
                removedIds = removedIds,
                remainingIds = surviving.map { it.id },
                uiToDatabaseId = resolved,
            )
            if (targets.isEmpty()) return@runCatching
            targets.forEach { databaseId ->
                // 成功/false/抛异常都要兜底失效标注缓存：
                // - retireBooks 可能在解析 canonical 读库时失败，没来得及清缓存，而这里照样物理删行；
                // - 删除提交前可能有在途 add 又从仓库把同一个 canonical id 填回缓存。
                // 失效只会让下一次解析多查一次 books()，不会误删标注；deleteBook 抛错时行可能还在，
                // 失效同样无害，所以放进 finally。
                try {
                    val deleted = repository.deleteBook(databaseId)
                    // false = 该行本来就不在（更早的删除/迁移已清），不是失败。
                    if (!deleted) Log.d(TAG, "purge book row skipped, already absent dbId=" + databaseId)
                } catch (error: Exception) {
                    Log.w(TAG, "purge book row failed dbId=" + databaseId, error)
                } finally {
                    runCatching {
                        app.particlebook.android.data.LibraryRuntime.invalidateCanonicalIds(setOf(databaseId))
                    }.onFailure {
                        Log.w(TAG, "invalidate annotation canonical cache failed dbId=" + databaseId, it)
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "purge removed book rows failed ids=" + removedIds, it)
        }
    }

    /** task-81：删书成功后给默认下载目录里仍存在的源文件记指纹墓碑（best-effort）。 */
    private suspend fun rememberDeletedFileTombstones(removed: List<Book>) {
        if (removed.isEmpty()) return
        val files = removed.map { File(it.filePath) }
            .filter { it.isFile && !isInsideManagedLibrary(it) }
        if (files.isEmpty()) return
        deletionTombstoneMutex.withLock {
            runCatching { addDeletedFileTombstones(context.filesDir, files) }
                .onFailure { Log.w(TAG, "remember deleted file tombstones failed", it) }
        }
    }

    /**
     * task-98 P1-2：删书与在途下载完成的竞态兜底。
     *
     * bus 已经前移到哈希之前，管理器墓碑会在本方法之前写好；但在「索引 remove 已提交、bus 尚未执行」
     * 的极短窗口里，下载完成回调仍可能 adopt 出同 zlib 书的新 Book.id。这里按本次删书的 zlib tag
     * 再扫一次索引（锁内原子删除），把这类新条目连同文件/进度/封面/墓碑一起静默回收，不再发 bus。
     * [preexistingIds] 是删除开始前索引里的全部 id：只回收不在其中的新条目，避免误删删前已有的
     * 同 tag 重复条目（旧版本并发导入、missing 条目被重下、历史 bug 残留等）。
     */
    private suspend fun reclaimAdoptedDuringRemoval(removed: List<Book>, preexistingIds: Set<Long>) {
        val tags = zlibRemovalTags(removed)
        if (tags.isEmpty()) return
        val removedIds = removed.mapTo(HashSet(removed.size)) { it.id }
        val reclaimed = runCatching { indexStore.removeBooksByTags(tags, removedIds, preexistingIds) }
            .onFailure { Log.w(TAG, "reclaim adopted books after removal failed", it) }
            .getOrDefault(emptyList())
        if (reclaimed.isEmpty()) return
        val reclaimedIds = reclaimed.mapTo(ArrayList(reclaimed.size)) { it.id }
        withContext(NonCancellable) {
            runCatching { clearRemovedProgress(reclaimed) }
                .onFailure { Log.w(TAG, "clear reclaimed reading progress failed ids=" + reclaimedIds, it) }
            runCatching { clearRemovedAnnotations(reclaimed) }
                .onFailure { Log.w(TAG, "clear reclaimed annotations failed ids=" + reclaimedIds, it) }
        }
        withContext(NonCancellable) { releaseManagedFiles(reclaimed) }
        rememberDeletedFileTombstones(reclaimed)
        runCatching { BookCoverLoader.evict(context, reclaimedIds) }
            .onFailure { Log.w(TAG, "evict reclaimed cover cache failed ids=" + reclaimedIds, it) }
        markDeletedSeeds(reclaimed)
        // 与主删除路径同一个 purge：reclaim 掉的条目也已经离开书架，SQLite 行不能留。
        // 存活别名保护同样生效——若 indexStore.books 里仍有同 stableKey 的条目，
        // selectRemovedDatabaseIds 会把对应 db id 减掉，绝不误删活着的行。
        withContext(NonCancellable) { purgeRemovedBookRows(reclaimed) }
        Log.i(TAG, "reclaimed books adopted during removal count=" + reclaimed.size)
    }

    /**
     * task-96：删书/静默回收后的受管文件释放。
     *
     * releaseRemovedFiles 在索引同一把 mutex 内传入 latest committed remaining；期间不会穿插
     * registerFile 的提交，registerFile 自己也会在锁内重查 file.isFile。因此：
     * - remaining 还有同 path alias 或同包内引用 -> 保留，绝不因删一条别名而删共享树；
     * - 只有最后引用消失才删顶层 flat 文件或整棵 html-bundle；
     * - 清单不完整的未知目录保留，不递归猜。
     * 目录删除仍在原有位置（clearProgress/annotations → bus → files），不提前到 bus 之前。
     */
    private suspend fun releaseManagedFiles(removed: List<Book>) {
        if (removed.isEmpty()) return
        val managed = ManagedHtmlBundle(libraryDir())
        indexStore.releaseRemovedFiles(removed) { removedBooks, remaining ->
            val plan = managed.release(removedBooks, remaining)
            executeReleasePlan(plan)
        }
    }

    /** release 回调只做纯文件删除/日志；禁止再进入索引、SQL 或 Main。 */
    private fun executeReleasePlan(plan: HtmlBundleReleasePlan) {
        if (plan.isEmpty) return
        plan.deleteTrees.forEach { tree ->
            val deleted = deleteHtmlBundleTree(tree)
            if (!deleted) Log.w(TAG, "delete html bundle tree failed path=" + tree.absolutePath)
        }
        plan.deleteFiles.forEach { file ->
            val deleted = runCatching { file.delete() }.getOrDefault(false)
            if (!deleted && file.exists()) Log.w(TAG, "delete managed file failed path=" + file.absolutePath)
        }
        if (plan.keepIncomplete.isNotEmpty()) {
            Log.w(
                TAG,
                "keep incomplete html bundle dirs=" + plan.keepIncomplete.joinToString(",") { it.absolutePath },
            )
        }
    }

    /** Pass committed stable identity and all remaining aliases, including before progress initializes. */
    private suspend fun clearRemovedProgress(removed: List<Book>) {
        ReadingProgress.clear(context, removed) { indexStore.books }
    }

    /** Retire only committed shelf identities; live aliases protect their shared SQLite annotations. */
    private fun clearRemovedAnnotations(removed: List<Book>) {
        app.particlebook.android.data.LibraryRuntime.retireBookAnnotations(
            context,
            removed = LibraryCatalogBridge.bookRows(removed),
            remaining = LibraryCatalogBridge.bookRows(indexStore.books),
        )
    }

    /** P3-5：删掉内置样书时记下文件名，之后启动不再复制、fixtures 也不再合并回书架。 */
    private fun markDeletedSeeds(removed: List<Book>) {
        runCatching {
            val seedNames = Assets.seedNames(context)
            if (seedNames.isEmpty()) return
            val deleted = removed.mapNotNull { book ->
                val file = File(book.filePath)
                file.name.takeIf { it in seedNames && file.parentFile?.name == LIBRARY_DIR_NAME }
            }.toSet()
            Assets.markSeedDeleted(context, deleted)
        }.onFailure { Log.w(TAG, "mark deleted seed failed", it) }
    }

    private fun libraryDir(): File = File(context.filesDir, LIBRARY_DIR_NAME).apply { mkdirs() }

    /** 包内文件（含入口/资源）不是默认下载目录的源文件，不能写 zlib 删除墓碑。 */
    private fun isInsideManagedLibrary(file: File): Boolean =
        pathKey(file.absolutePath).startsWith(pathKey(libraryDir().absolutePath) + File.separator)

    private suspend fun loadFromDisk(): List<Book> {
        val dir = libraryDir()
        if (stagingSwept.compareAndSet(false, true)) {
            runCatching { HtmlBundleStaging.sweepStaleHtmlStaging(dir) }
                .onFailure { Log.w(TAG, "sweep html staging failed", it) }
        }
        Assets.seed(context, dir)
        val deletedSeeds = Assets.deletedSeedNames(context)
        val fixtures = filterDeletedSeedBooks(
            parseBooks(Assets.readText(context, "fixtures.json")),
            deletedSeeds,
        ).map { resolveLocal(it, dir) }
        // task-81：补扫必须在 LibraryIndexStore 首次写回之前完成，否则「写回成功、补扫前进程被杀」
        // 会让下一次启动看到有效索引、rebuilt=false，默认下载目录里较新的书永久不补。
        val loaded = indexStore.loadWithRecovery(
            merge = { persisted -> mergePersisted(fixtures, persisted, dir) },
            recover = { info, books -> recoveryCandidates(info, books, deletedSeeds) },
        )
        return loaded
    }

    private fun readDownloadHintsOrEmpty(): List<LibraryDownloadHint> =
        runCatching { downloadHints() }.getOrElse { throwable ->
            Log.e(TAG, "read download history hints failed", throwable)
            emptyList()
        }

    /**
     * task-81：在索引写回前决定并生成默认下载目录候选。
     *
     * 快照恢复路径只接受「有下载记录且记录时间不早于快照」的文件，并过滤删除墓碑；
     * 没有快照（索引真丢）时才保留扫全部文件的兜底，但墓碑仍然生效。
     */
    private fun downloadRecoveryCandidates(
        info: LibraryIndexLoadInfo,
        loaded: List<Book>,
    ): List<LibraryFileCandidate> {
        if (!info.rebuilt) return emptyList()
        val hints = readDownloadHintsOrEmpty()
        val newestHint = hints.maxOfOrNull { it.finishedAt } ?: 0L
        val hasUnknownHint = hints.any { it.finishedAt <= 0L }
        if (!shouldRecoverDownloadedBooks(
                rebuilt = true,
                recoveredSnapshotModified = info.snapshotModified ?: 0L,
                newestDownloadFinishedAt = newestHint,
                hasUnknownFinishedAt = hasUnknownHint,
            )
        ) {
            return emptyList()
        }
        val snapshotModified = info.snapshotModified ?: 0L
        val tombstones = readDeletedFileTombstones(context.filesDir).keys
        val candidates = buildDownloadRecoveryCandidates(
            downloadDir = DownloadLocation.defaultDir(context),
            loaded = loaded,
            hints = hints,
            // 有快照（哪怕是 0/未来 mtime 的异常快照）就不能补无下载记录的孤儿；只有索引真丢（null）才扫全部。
            minFinishedAt = info.snapshotModified?.let { maxOf(1L, it) },
            tombstonedFingerprints = tombstones,
        )
        if (candidates.isNotEmpty()) {
            Log.w(TAG, "recover downloaded candidates count=" + candidates.size)
        }
        return candidates
    }

    /**
     * task-81：所有冷启补扫候选（默认下载目录 + _pb_files 孤儿）都必须在索引写回前交给
     * [LibraryIndexStore.loadWithRecovery]；这样「写回成功、补扫前进程被杀」不会让下一次启动
     * 因为 rebuilt=false 而永久漏掉这些文件。
     */
    private fun recoveryCandidates(
        info: LibraryIndexLoadInfo,
        loaded: List<Book>,
        deletedSeeds: Set<String>,
    ): List<LibraryFileCandidate> {
        val downloads = downloadRecoveryCandidates(info, loaded)
        val orphans = orphanRecoveryCandidates(loaded, deletedSeeds)
        if (downloads.isEmpty()) return orphans
        if (orphans.isEmpty()) return downloads
        val knownPaths = downloads.mapTo(HashSet(downloads.size)) { pathKey(it.file.path) }
        return downloads + orphans.filterNot { pathKey(it.file.path) in knownPaths }
    }

    /**
     * 冷启扫描（数据层兜底）：books.json 丢失/损坏重建后，_pb_files 里仍留着用户的书籍文件。
     * 把索引里没有的、文件头确实像 EPUB/PDF 的文件补登记回来，避免「索引没了 = 书架清空、
     * 文件白占空间且再也打不开」。已知路径（fixtures/索引内条目）跳过；重复调用幂等。
     */
    private fun orphanRecoveryCandidates(
        loaded: List<Book>,
        deletedSeeds: Set<String>,
    ): List<LibraryFileCandidate> {
        val dir = libraryDir()
        val knownPaths = loaded.mapTo(HashSet(loaded.size)) { pathKey(it.filePath) }
        val flat = dir.listFiles().orEmpty()
            .filter { file ->
                file.name !in deletedSeeds &&
                    isRecoverableOrphanLibraryFile(file) &&
                    pathKey(file.absolutePath) !in knownPaths
            }
            .map { LibraryFileCandidate(file = it, tags = listOf(RECOVERED_TAG)) }
        val bundles = htmlBundleRecoveryCandidates(dir, knownPaths, deletedSeeds)
        val byPath = LinkedHashMap<String, LibraryFileCandidate>(flat.size + bundles.size)
        (flat + bundles).forEach { candidate ->
            val key = pathKey(candidate.file.absolutePath)
            if (key !in byPath) byPath[key] = candidate
        }
        return byPath.values.sortedBy { it.file.name }
    }

    /** fixtures 优先，持久化条目按 filePath 去重；缺失文件保留并打 missing 标记（P2-1）。 */
    private fun mergePersisted(fixtures: List<Book>, persisted: List<Book>, dir: File): List<Book> =
        mergePersistedBooks(fixtures, persisted, dir)

    /** task-102：取消时清理已经落盘的复制文件；必须用 NonCancellable，避免清理本身被取消。 */
    private suspend fun discardCopiedFileOnCancellation(copied: CopiedFile?) {
        if (copied == null) return
        withContext(NonCancellable + Dispatchers.IO) {
            val deleted = runCatching { copied.file.delete() }.getOrElse { throwable ->
                Log.w(TAG, "cleanup copied file failed path=" + copied.file.absolutePath, throwable)
                false
            }
            if (!deleted && copied.file.exists()) {
                Log.w(TAG, "cleanup copied file returned false path=" + copied.file.absolutePath)
            }
        }
    }

    /** 把 SAF 文档复制进 _pb_files；临时文件名带 uuid，并发导入不会互踩。 */
    private suspend fun copyUriToLibrary(uri: Uri, prefix: String): CopiedFile {
        val dir = libraryDir()
        // 只有 URI path 末段也不可读（如纯数字 content id、无 path）时才保留占位；file:// 走文件名回退。
        val displayName = queryDisplayName(uri) ?: "未命名"
        val extension = displayName.substringAfterLast('.', "").lowercase()
        // 有的文件选择器不给扩展名，用 MIME 兜底，避免把 PDF 当 EPUB 存下来。
        val mimeType = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        val format = bookFormatForImport(displayName, mimeType)
        val safeExtension = sanitizeCopyExtension(extension, format)
        // 唯一文件名带 uuid：同一毫秒并发导入/下载也不会互相覆盖。
        val destination = File(
            dir,
            libraryCopyFileName(prefix, safeExtension, System.currentTimeMillis(), UUID.randomUUID().toString()),
        )
        // 先写 .tmp 再 rename：复制中途失败（SAF 源被删/进程被杀）不会留下半个「书籍文件」被冷启扫描误登记。
        val temp = File(dir, destination.name + TMP_SUFFIX)
        try {
            val input = context.contentResolver.openInputStream(uri) ?: error("无法读取所选文件")
            input.use { source ->
                copySourceToFile(source, temp, destination)
            }
        } catch (throwable: Throwable) {
            runCatching { temp.delete() }
            throw throwable
        }
        // 无扩展名/未知 MIME 的文本：落地后按内容补回真扩展名，否则冷启孤儿扫描永远漏掉这类书。
        return CopiedFile(retargetUnknownExtension(destination, format), displayName)
    }

    /** provider 的 DISPLAY_NAME 优先；file:// 或 provider 不提供名字时，从 URI path 末段回退。 */
    private fun queryDisplayName(uri: Uri): String? =
        resolveDisplayName(queryProviderDisplayName(uri), uri.toString())

    private fun queryProviderDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()
}

private data class CopiedFile(val file: File, val displayName: String)

/**
 * P3-5：用户删掉的内置样书不再从 fixtures 合并回书架（纯函数，单测用）。
 * 只按文件名匹配：fixtures 里的路径是设备绝对路径，样本文件名本身唯一。
 */
internal fun filterDeletedSeedBooks(fixtures: List<Book>, deletedSeedNames: Set<String>): List<Book> {
    if (deletedSeedNames.isEmpty()) return fixtures
    return fixtures.filterNot { book -> File(book.filePath).name in deletedSeedNames }
}

/**
 * P1 task-63：索引重建后是否要扫默认下载目录补登记（纯函数，单测用）。
 * - 没重建：正常启动不扫，避免复活用户删掉的书；
 * - 重建且没有可解析快照（[recoveredSnapshotModified] <= 0）：索引真的丢了，扫；
 * - 重建且从快照恢复：只有下载记录比快照更新时才扫——最近一次没进快照的登记要补回来，
 *   更早的记录对应快照里已有/已被用户删除，不能重新复活。
 */
internal fun shouldRecoverDownloadedBooks(
    rebuilt: Boolean,
    recoveredSnapshotModified: Long,
    newestDownloadFinishedAt: Long,
    /**
     * task-81：旧版本下载记录可能没有 finishedAt（Read 为 0），无法证明它比快照旧；
     * 此时不能静默漏扫，交给墓碑/记录过滤兜底。
     */
    hasUnknownFinishedAt: Boolean = false,
): Boolean {
    if (!rebuilt) return false
    if (recoveredSnapshotModified <= 0L) return true
    if (hasUnknownFinishedAt) return true
    // task-81：同一毫秒完成的记录不能被快照边界漏掉（之前用 strict >）。
    return newestDownloadFinishedAt >= recoveredSnapshotModified
}

/**
 * P3-4：删书成功事件总线。数据层不能反向依赖 UI 层的 ZlibDownloadManager，
 * 由下载管理器在 init 时注册监听，把与已删书关联的下载记录按 RECORD_ONLY 语义移除。
 * 回调在删除的 IO 线程上同步执行，监听方需自行保证线程安全。
 */
internal object LibraryRemovalBus {
    @Volatile
    var listener: ((List<Book>) -> Unit)? = null

    fun notifyRemoved(books: List<Book>) {
        if (books.isEmpty()) return
        listener?.invoke(books)
    }
}

/**
 * task-102 P1-2：分块复制输入流到临时文件，再原子 rename 成最终文件。
 *
 * 阻塞的 [InputStream.copyTo] 不响应协程取消；这里每块前检查 [coroutineContext] 的 active 状态，
 * 取消时用 NonCancellable 清掉 tmp 与已经 rename 的 destination，避免留下未登记、冷启被当孤儿的最终文件。
 * 非取消异常只清 tmp；destination 只在确认来自本次复制时才删除（调用方传入唯一目标名）。
 */
internal suspend fun copySourceToFile(
    source: InputStream,
    temp: File,
    destination: File,
    bufferSize: Int = 64 * 1024,
) {
    require(bufferSize > 0) { "bufferSize 必须大于 0" }
    try {
        FileOutputStream(temp).use { sink ->
            val buffer = ByteArray(bufferSize)
            while (true) {
                coroutineContext.ensureActive()
                val read = source.read(buffer)
                if (read < 0) break
                if (read > 0) sink.write(buffer, 0, read)
            }
        }
        coroutineContext.ensureActive()
        if (!temp.renameTo(destination)) error("保存导入文件失败")
    } catch (cancellation: CancellationException) {
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { temp.delete() }
            runCatching { destination.delete() }
        }
        throw cancellation
    } catch (throwable: Throwable) {
        runCatching { temp.delete() }
        throw throwable
    }
}

/**
 * D0：把旧索引里未固化的身份一次性 pin 住。
 *
 * 旧 JSON 缺字段时 [Book.stableKey] 为 null；pin 只按当前 tags 派生一次，之后 copy/tag 富化都不再重算。
 * 只有 legacy:<旧id> 是缺字段时的兜底键：同组含未 pin 旧记录且指向不同文件时无法判断归属，
 * 直接报身份冲突并让调用方保留源字节；zlib/sha256/saf-uri/fp 的显式同 key 跨 path 是合法 alias。
 */
internal fun pinBookIdentities(books: List<Book>): List<Book> {
    val byKey = HashMap<String, MutableList<Book>>()
    books.forEach { book ->
        // 未 pin 的旧行先按当前 tags 派生一次；显式 key 原样参与冲突检查，但只有组内存在
        // 未 pin 旧行时才报冲突，纯显式 alias 仍按契约保留。
        val key = book.stableKey ?: StableKey.stableKeyFor(book.id, book.tags)
        byKey.getOrPut(key) { ArrayList() } += book
    }
    byKey.forEach { (key, group) ->
        if (group.none { it.stableKey == null }) return@forEach
        // 只有 legacy:<旧id> 是「旧索引缺字段时按 raw id 派生」的兜底键，跨文件的同名 legacy
        // 无法判定归属；zlib/sha256/saf-uri/fp 是从 tags 得到的确定身份，同 key 多 path 是合法 alias。
        if (!key.startsWith(StableKey.LEGACY_PREFIX)) return@forEach
        val paths = group.mapTo(LinkedHashSet()) { pathKey(it.filePath) }
        if (paths.size > 1) {
            throw IllegalStateException(
                "书籍身份冲突：未 pin 的旧记录共享 " + key + " 但指向多个文件 " + paths,
            )
        }
    }
    return books.map { it.withPinnedIdentity() }
}

/**
 * P2-1 / D0：fixtures + 持久化索引的合并规则（纯函数，可单测）。
 *
 * - 持久索引优先：先 pin 持久行，保留其评分/tags/repoint 结果；fixture 只补 key 尚未出现的条目，id 被占用时让出 handle；
 * - 同一 path 只有 key 也相同才合并；同 path 不同 key 必须保留两条（fixtures 的 id2/3 就是反例）；
 * - 持久行 raw id 冲突时只后一条换 UI handle；fixture 的 id 被占用时同样让出 handle，stableKey 原样保留；
 * - 文件已不存在的持久化条目不丢，保留并打上 [MISSING_TAG]，等文件回来时再清掉标记。
 */
internal fun mergePersistedBooks(fixtures: List<Book>, persisted: List<Book>, dir: File): List<Book> {
    val persistedRows = ArrayList<Book>(persisted.size)
    val persistedPairs = HashSet<Pair<String, String>>(persisted.size)
    val persistedKeys = HashSet<String>(persisted.size)
    val usedIds = HashSet<Long>(persisted.size)
    pinBookIdentities(persisted).forEach { stored ->
        val book = resolveLocal(stored, dir)
        val present = File(book.filePath).exists()
        val normalized = when {
            present && MISSING_TAG in book.tags -> book.copy(tags = book.tags - MISSING_TAG)
            !present && MISSING_TAG !in book.tags -> book.copy(tags = book.tags + MISSING_TAG)
            else -> book
        }
        val pair = pathKey(normalized.filePath) to normalized.identityKey
        if (!persistedPairs.add(pair)) return@forEach
        persistedKeys += normalized.identityKey
        val idFixed = if (usedIds.add(normalized.id)) {
            normalized
        } else {
            // 同 raw id 不同显式 key：只换 UI handle，不重算/改写身份。
            normalized.copy(id = freshBookId(usedIds))
        }
        persistedRows += idFixed
    }

    val fixtureRows = ArrayList<Book>(fixtures.size)
    val fixturePairs = HashSet<Pair<String, String>>(fixtures.size)
    fixtures.forEach { stored ->
        val book = resolveLocal(stored.withPinnedIdentity(), dir)
        val key = book.identityKey
        // fixture 只补持久索引没有的身份；同 key 的 fixture 不能覆盖持久 metadata/评分。
        if (key in persistedKeys) return@forEach
        val pair = pathKey(book.filePath) to key
        if (!fixturePairs.add(pair)) return@forEach
        // fixture 的 raw id 被持久行/更早 fixture 占用时让出 handle（不丢行、不改 key）；
        // 这里只改 UI id，stableKey 仍是 fixture 自己的身份。
        val fixtureId = if (usedIds.add(book.id)) book.id else freshBookId(usedIds)
        fixtureRows += if (fixtureId == book.id) book else book.copy(id = fixtureId)
    }
    return fixtureRows + persistedRows
}

/**
 * fixtures 里的 file_path 是设备绝对路径，换成 _pb_files 下的本地文件（存在才换）。
 *
 * task-96：先保留仍然存在的 declared 路径；只有旧路径缺失时才做 flat 同 basename 兼容重定位。
 * 缺失的 declared 若位于 html-bundle-* 包内，绝不拿顶层同名 flat 文件顶替——那会让一本目录包
 * 悄悄变成另一个入口，甚至让包内资源/真实入口被遮蔽。包入口丢了应走孤儿判定，不是 shadow。
 */
internal fun resolveLocal(book: Book, dir: File): Book {
    val declared = File(book.filePath)
    if (declared.isFile) return book
    if (declared.parentFile?.name?.startsWith(HTML_BUNDLE_PREFIX) == true) return book
    val local = File(dir, declared.name)
    return if (local.isFile) book.copy(filePath = local.absolutePath) else book
}

/** P2-3：书架里按 zlib tag 找已有条目（下载记录重复导入时不再复制/登记第二条）。 */
internal fun findBookByZlibTag(books: List<Book>, tag: String): Book? =
    books.firstOrNull { tag in it.tags }

/**
 * addedAt 解析成毫秒时间戳；空串/非法格式返回 null。
 * task-102 P2-1：不能直接按 ISO 字符串字典序比——空 addedAt、不同时区/格式会让「最新」失真。
 */
internal fun addedAtEpochMillis(addedAt: String?): Long? {
    if (addedAt.isNullOrBlank()) return null
    return runCatching { Instant.parse(addedAt).toEpochMilli() }.getOrNull()
}

/** 按 addedAt 真实时间升序、id 兜底；空/非法 addedAt 视为最旧，合法时间戳的条目优先。 */
internal fun newestBook(books: List<Book>): Book? =
    books.maxWithOrNull(
        compareBy<Book>(
            { addedAtEpochMillis(it.addedAt) ?: Long.MIN_VALUE },
            { it.id },
        ),
    )

/**
 * task-83：按 tag 查已有条目时优先「文件结构完整」的条目，多命中取最新。
 * 全部命中都不可用时仍返回最新一条（调用方据此 repoint 到新文件，保留 Book.id/进度），
 * 而不是直接当成未命中再登记第二条。
 */
internal fun findNewestUsableBookByTag(
    books: List<Book>,
    tag: String,
    isUsable: (Book) -> Boolean = { isUsableImportedEntry(File(it.filePath)) },
): Book? {
    if (tag.isBlank()) return null
    val matches = books.filter { tag in it.tags }
    if (matches.isEmpty()) return null
    val usable = matches.filter(isUsable)
    return newestBook(if (usable.isEmpty()) matches else usable)
}

/** 重复导入识别 tag：zlib 书号 / SAF URI 哈希 / 内容指纹。 */
internal fun isImportIdentityTag(tag: String): Boolean =
    tag.startsWith(ZLIB_TAG_PREFIX) ||
        tag.startsWith(SAF_URI_TAG_PREFIX) ||
        tag.startsWith(CONTENT_FINGERPRINT_TAG_PREFIX)

/**
 * 登记前的幂等命中：先同路径，再按 identity tag。
 * task-70 起 identity tag 覆盖 zlib:<bookId>、saf-uri:<sha256>、fp:<size>-<sha256>：
 * 同一 SAF 文档换路径 / 不同 URI 导入同一内容都能认回已有条目，不再登记第二条。
 */
internal fun findIdempotentBook(
    books: List<Book>,
    filePath: String,
    tags: List<String>,
    isUsable: (Book) -> Boolean = { isUsableImportedEntry(File(it.filePath)) },
): Book? {
    val target = pathKey(filePath)
    // 同路径优先：调用方 registerFile 会按本处文件是否存在/校验器决定是否 repoint，不在查找阶段过滤。
    books.firstOrNull { pathKey(it.filePath) == target }?.let { return it }
    val identityTags = tags.filterTo(HashSet()) { isImportIdentityTag(it) }
    if (identityTags.isEmpty()) return null
    val matches = books.filter { book -> book.tags.any { it in identityTags } }
    if (matches.isEmpty()) return null
    // task-83：多命中时优先仍可用的最新条目；全坏则返回最新条目让 registerFile 修路径。
    val usable = matches.filter(isUsable)
    return newestBook(if (usable.isEmpty()) matches else usable)
}

/** task-70：一次重复导入命中：URI 优先于内容指纹。 */
internal enum class DuplicateImportKind { SAF_URI, CONTENT }

internal data class DuplicateImport(val book: Book, val kind: DuplicateImportKind)

/**
 * task-70：导入前的重复判定（纯函数，单测用）。
 * - 只认「书架条目指向的文件还在」的条目：文件被删了要允许重新导入并由 registerFile 修路径；
 * - URI 命中优先于内容指纹：同一个 SAF 文档再次导入无需读文件；
 * - [fileExists] 可注入，便于 JVM 单测不依赖真实文件。
 */
internal fun findDuplicateImport(
    books: List<Book>,
    uriTag: String,
    fingerprintTag: String?,
    fileExists: (Book) -> Boolean = { isUsableImportedEntry(File(it.filePath)) },
): DuplicateImport? {
    // task-83：命中条目必须是结构完整的文件；同 tag 多命中取最新，避免旧坏条目挡住新副本。
    if (uriTag.isNotBlank()) {
        newestBook(books.filter { uriTag in it.tags && fileExists(it) })?.let {
            return DuplicateImport(it, DuplicateImportKind.SAF_URI)
        }
    }
    if (fingerprintTag != null) {
        newestBook(books.filter { fingerprintTag in it.tags && fileExists(it) })?.let {
            return DuplicateImport(it, DuplicateImportKind.CONTENT)
        }
    }
    return null
}

/**
 * task-70：SAF 文档身份 tag = "saf-uri:<sha256(uriString)>"。
 * 只收 String（不依赖 android.net.Uri），JVM 单测可直接验证；URI 字符串由系统在授权有效期内保持稳定。
 */
internal fun safUriTag(uriString: String): String =
    SAF_URI_TAG_PREFIX + sha256Hex(uriString.toByteArray(Charsets.UTF_8))

/**
 * task-70：内部副本内容指纹 tag = "fp:<size>-<sha256(size + 内容)>"。
 * <=8MiB 全量哈希（常见书籍，避免首尾相同中间不同被误判）；更大的文件只读首尾 64KiB，
 * 导入时不必再全量读一遍。同内容不同 SAF URI 的重复导入靠它判重。
 */
internal fun contentFingerprintTag(file: File): String? {
    if (!file.isFile) return null
    return runCatching {
        val size = file.length()
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(size.toString().toByteArray(Charsets.UTF_8))
        if (size <= FULL_FINGERPRINT_LIMIT_BYTES) {
            // 常见书籍（<=8MiB）全量算，杜绝「大小+首尾相同但中间不同」的误判。
            file.inputStream().use { input ->
                val buffer = ByteArray(FINGERPRINT_CHUNK_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
        } else {
            // 大文件只读首尾块，导入时不必再全量读一遍。
            file.inputStream().use { input ->
                val head = ByteArray(FINGERPRINT_CHUNK_BYTES)
                val read = input.read(head)
                if (read > 0) digest.update(head, 0, read)
            }
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(size - FINGERPRINT_CHUNK_BYTES)
                val tail = ByteArray(FINGERPRINT_CHUNK_BYTES)
                raf.readFully(tail)
                digest.update(tail)
            }
        }
        CONTENT_FINGERPRINT_TAG_PREFIX + size + "-" + sha256Hex(digest.digest())
    }.getOrNull()
}

internal fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val out = StringBuilder(digest.size * 2)
    for (byte in digest) {
        val value = byte.toInt() and 0xFF
        out.append(HEX_DIGITS[value ushr 4])
        out.append(HEX_DIGITS[value and 0x0F])
    }
    return out.toString()
}

/** task-81：默认下载目录已删源文件的持久化指纹墓碑（纯文本，JVM 单测无需 org.json）。 */
internal const val DELETED_FILES_FILE_NAME = "library_deleted_files.json"

/** task-81：墓碑文件格式：每行 "fp:<size>-<sha256>\t<createdAt>"；最多保留 200 条。 */
internal fun readDeletedFileTombstones(filesDir: File): Map<String, Long> {
    val file = File(filesDir, DELETED_FILES_FILE_NAME)
    if (!file.isFile) return emptyMap()
    return runCatching {
        val out = LinkedHashMap<String, Long>()
        file.readLines().forEach { line ->
            val tab = line.indexOf('\t')
            val fingerprint = (if (tab >= 0) line.substring(0, tab) else line).trim()
            if (!fingerprint.startsWith(CONTENT_FINGERPRINT_TAG_PREFIX)) return@forEach
            val createdAt = if (tab >= 0) line.substring(tab + 1).trim().toLongOrNull() ?: 0L else 0L
            out[fingerprint] = createdAt
        }
        out
    }.getOrElse { emptyMap() }
}

/** 记录一组文件的指纹墓碑；返回当前全部指纹，写入失败时抛异常由调用方 best-effort 处理。 */
internal fun addDeletedFileTombstones(
    filesDir: File,
    files: List<File>,
    now: Long = System.currentTimeMillis(),
): Set<String> {
    val tombstones = LinkedHashMap(readDeletedFileTombstones(filesDir))
    files.forEach { file ->
        contentFingerprintTag(file)?.let { tombstones[it] = now }
    }
    while (tombstones.size > MAX_DELETED_FILE_TOMBSTONES) {
        val oldest = tombstones.minByOrNull { it.value } ?: break
        tombstones.remove(oldest.key)
    }
    writeDeletedFileTombstones(filesDir, tombstones)
    return tombstones.keys
}

/** 重新导入/重新下载成功后清掉对应指纹墓碑，避免用户新文件被旧删除记录挡住。 */
internal fun forgetDeletedFileTombstones(filesDir: File, files: List<File>): Boolean {
    val tombstones = LinkedHashMap(readDeletedFileTombstones(filesDir))
    if (tombstones.isEmpty()) return false
    var changed = false
    files.forEach { file ->
        contentFingerprintTag(file)?.let { fingerprint ->
            if (tombstones.remove(fingerprint) != null) changed = true
        }
    }
    if (changed) writeDeletedFileTombstones(filesDir, tombstones)
    return changed
}

private fun writeDeletedFileTombstones(filesDir: File, tombstones: Map<String, Long>) {
    val target = File(filesDir, DELETED_FILES_FILE_NAME)
    if (tombstones.isEmpty()) {
        target.delete()
        return
    }
    filesDir.mkdirs()
    val payload = buildString {
        tombstones.forEach { (fingerprint, createdAt) ->
            append(fingerprint).append('\t').append(createdAt).append('\n')
        }
    }
    val tmp = File(filesDir, DELETED_FILES_FILE_NAME + ".tmp")
    FileOutputStream(tmp).use { output ->
        output.write(payload.toByteArray(Charsets.UTF_8))
        output.flush()
        output.fd.sync()
    }
    if (!tmp.renameTo(target)) {
        target.delete()
        if (!tmp.renameTo(target)) {
            target.writeText(payload)
            tmp.delete()
        }
    }
}

/** 文件回到磁盘后清掉 missing 标记（索引会被回写，避免书架永远显示「文件缺失」）。 */
internal fun clearMissingTag(book: Book): Book =
    if (MISSING_TAG in book.tags) book.copy(tags = book.tags - MISSING_TAG) else book

/** 下载完成时给书架条目打的标记，与下载记录页的 zlibBookTag 保持一致。 */
internal const val ZLIB_TAG_PREFIX = "zlib:"

/** task-70：SAF 文档身份 tag 前缀（值为 safUriTag 生成，见 [safUriTag]）。 */
internal const val SAF_URI_TAG_PREFIX = "saf-uri:"

/** task-70：内容指纹 tag 前缀（值为 contentFingerprintTag 生成，见 [contentFingerprintTag]）。 */
internal const val CONTENT_FINGERPRINT_TAG_PREFIX = "fp:"

private const val FINGERPRINT_CHUNK_BYTES = 64 * 1024

/** 指纹全量哈希的上限：常见 EPUB/PDF 都在此范围内；更大的书才退回首尾块。 */
private const val FULL_FINGERPRINT_LIMIT_BYTES = 8L * 1024 * 1024
private const val HEX_DIGITS = "0123456789abcdef"

/** P2-1：一条下载历史线索（只关心能直接对应的本地 File 记录）。public：作为 LibraryStore 构造参数类型。 */
data class LibraryDownloadHint(
    val destPath: String,
    val title: String?,
    val author: String?,
    val bookId: String,
    val finishedAt: Long = 0L,
)

/**
 * 读 ZlibDownloadManager 持久化的下载历史，只取「COMPLETED 且目标是本地 File」的记录。
 *
 * 只读文件、不依赖 DownloadManager 单例：LibraryStore 在冷启重建索引时需要它，
 * 而 DownloadManager 的 init/history 是异步的，拿不到可靠快照。格式由
 * ZlibDownloadManager.HISTORY_NAME/HISTORY_VERSION 固定（version + downloads[]）。
 */
internal fun readDownloadHistoryHints(filesDir: File): List<LibraryDownloadHint> {
    val file = File(filesDir, DOWNLOAD_HISTORY_FILE_NAME)
    if (!file.isFile) return emptyList()
    return runCatching {
        val array = JSONObject(file.readText()).optJSONArray("downloads") ?: return emptyList()
        val out = ArrayList<LibraryDownloadHint>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val destPath = item.optString("filePath")
            val bookId = item.optString("bookId")
            val status = item.optString("status")
            if (destPath.isBlank() || bookId.isBlank()) continue
            if (destPath.startsWith("content://")) continue // SAF 目标不是本地 File
            if (status.isNotBlank() && status != "COMPLETED") continue
            out += LibraryDownloadHint(
                destPath = destPath,
                title = item.optString("title").takeIf { it.isNotBlank() },
                author = item.optString("author").takeUnless { it.isBlank() || it == "null" },
                bookId = bookId,
                finishedAt = downloadHintFinishedAt(destPath, item.optLong("finishedAt", 0L)),
            )
        }
        out
    }.getOrElse { emptyList() }
}

/** task-81：旧下载记录没有 finishedAt 时回退到目标文件 mtime，避免 0 永远小于快照而漏扫。 */
internal fun downloadHintFinishedAt(destPath: String, rawFinishedAt: Long): Long {
    if (rawFinishedAt > 0L) return rawFinishedAt
    return runCatching { File(destPath).lastModified() }.getOrNull()?.takeIf { it > 0L } ?: 0L
}

/**
 * P2-1/task-81：把默认下载目录里「文件头像书籍、但书架里没有」的文件整理成待登记候选，
 * 并用下载历史按 destPath 回填书名/作者/zlib tag/完成时间（纯函数，可单测）。
 *
 * [minFinishedAt] 非 null 表示这次是从有效快照恢复：只允许「有下载记录且记录时间不早于快照」
 * 的候选，无记录孤儿一律不补，避免索引损坏时复活用户删掉的书。
 * [tombstonedFingerprints] 是已删除默认目录文件的持久化指纹（task-79 墓碑的 LibraryStore 侧扩展）。
 */
internal fun buildDownloadRecoveryCandidates(
    downloadDir: File,
    loaded: List<Book>,
    hints: List<LibraryDownloadHint>,
    minFinishedAt: Long? = null,
    tombstonedFingerprints: Set<String> = emptySet(),
): List<LibraryFileCandidate> {
    if (!downloadDir.isDirectory) return emptyList()
    val knownPaths = loaded.mapTo(HashSet(loaded.size)) { pathKey(it.filePath) }
    val hintsByPath = hints
        .filter { it.destPath.isNotBlank() && !it.destPath.startsWith("content://") }
        .associateBy { pathKey(it.destPath) }
    return downloadDir.listFiles().orEmpty()
        .filter { file -> isRecoverableLibraryFile(file) && pathKey(file.absolutePath) !in knownPaths }
        .sortedBy { it.name }
        .mapNotNull { file ->
            val hint = hintsByPath[pathKey(file.absolutePath)]
            if (minFinishedAt != null) {
                // 无记录孤儿不补；未知 0 允许进入（由墓碑/记录过滤兜底）。
                if (hint == null) return@mapNotNull null
                if (hint.finishedAt > 0L && hint.finishedAt < minFinishedAt) return@mapNotNull null
            }
            if (tombstonedFingerprints.isNotEmpty()) {
                val fingerprint = contentFingerprintTag(file)
                if (fingerprint != null && fingerprint in tombstonedFingerprints) return@mapNotNull null
            }
            val tags = buildList {
                add(DOWNLOAD_TAG)
                hint?.bookId?.takeIf { it.isNotBlank() }?.let { add(zlibBookTag(it)) }
            }
            LibraryFileCandidate(
                file = file,
                title = hint?.title,
                author = hint?.author,
                tags = tags,
                addedAt = hint?.finishedAt?.takeIf { it > 0L }?.let(::isoUtcTimestamp),
            )
        }
}

/** 下载记录的 zlib:<bookId> tag（与下载页 UI 的拼法一致）。 */
internal fun zlibBookTag(bookId: String): String = ZLIB_TAG_PREFIX + bookId

/** task-98：一次删书涉及的书目身份 tag（只取 zlib:<bookId>，不含 SAF URI/内容指纹）。 */
internal fun zlibRemovalTags(removed: List<Book>): Set<String> =
    removed.flatMapTo(LinkedHashSet()) { book ->
        book.tags.filter { tag -> tag.startsWith(ZLIB_TAG_PREFIX) }
    }

/** 复制进书架的本地文件名：prefix-时间戳-uuid 前 8 位.扩展名（uuid 保证并发唯一）。 */
internal fun libraryCopyFileName(prefix: String, extension: String, millis: Long, uuid: String): String =
    prefix + "-" + millis + "-" + uuid.lowercase(Locale.US).take(8) + "." + extension

/**
 * 扩展名只保留字母数字并限长，避免异常/恶意的 SAF DISPLAY_NAME 带出路径分隔符。
 *
 * 原名给不出扩展名时按格式补一个：冷启孤儿扫描是**按扩展名白名单**认书的，
 * 补错（例如新格式一律补 .bin）会让这类文件永远扫不回来。
 */
internal fun sanitizeCopyExtension(rawExtension: String, format: BookFormat): String {
    val safe = rawExtension.lowercase(Locale.US).filter { it.isLetterOrDigit() }.take(8)
    return safe.ifEmpty {
        when (format) {
            BookFormat.Pdf -> "pdf"
            BookFormat.Epub -> "epub"
            BookFormat.Text -> "txt"
            BookFormat.Markdown -> "md"
            BookFormat.Fb2 -> "fb2"
            BookFormat.Html -> "html"
            BookFormat.Mobi -> "mobi"
            BookFormat.Azw3 -> "azw3"
            BookFormat.Docx -> "docx"
            BookFormat.Cbz -> "cbz"
            BookFormat.Cbr -> "cbr"
            BookFormat.Unsupported -> "bin"
        }
    }
}

/** 反斜杠的 ASCII 码；避免在字符串/字符字面量里引入转义。 */
private const val BACKSLASH_CHAR_CODE = 92

/**
 * 导入格式判定：**扩展名优先，MIME 兜底**。
 *
 * 顺序不能反。MIME 是 provider 按自己那张表猜的：同一份 .cbz 在不同 ROM 上会被报成
 * application/zip、application/vnd.comicbook+zip 或 application/octet-stream；而扩展名是用户
 * 看得见、也决定复制进书架后文件名的那一层。旧实现把两者塞进同一个 when 按格式顺序匹配，
 * 于是「MIME 报 text/plain 的 .md」会被前面的分支抢走，也不满足这里要的优先级。
 *
 * 纯字符串函数，JVM 单测不依赖 Android framework。
 */
internal fun bookFormatForImport(displayName: String, mimeType: String?): BookFormat {
    val extension = displayName.substringAfterLast('.', "").lowercase(Locale.US)
    return formatByExtension(extension) ?: formatByMime(mimeType?.lowercase(Locale.US))
}

/**
 * 扩展名 → 格式；未知扩展名返回 null，让调用方决定接着看 MIME 还是看文件内容。
 *
 * 与 [textFormatByExtension] 共用文本类别名（.text / .markdown），避免同一份别名表写两处后分叉。
 */
internal fun formatByExtension(extension: String): BookFormat? {
    textFormatByExtension(extension)?.let { return it }
    return when (extension.lowercase(Locale.US)) {
        "pdf" -> BookFormat.Pdf
        "epub" -> BookFormat.Epub
        "fb2" -> BookFormat.Fb2
        "html", "htm", "xhtml" -> BookFormat.Html
        "mobi" -> BookFormat.Mobi
        // .azw 是同一 PalmDOC 容器的旧扩展名，按 MOBI 读；.azw3 才是 KF8。
        "azw" -> BookFormat.Mobi
        "azw3" -> BookFormat.Azw3
        "docx" -> BookFormat.Docx
        "cbz" -> BookFormat.Cbz
        "cbr" -> BookFormat.Cbr
        else -> null
    }
}

/**
 * MIME → 格式，只在扩展名给不出结论时使用。
 *
 * 刻意不认 application/zip 与 application/vnd.rar：这两个太宽（安装包、普通压缩包都算），
 * 映射成 CBZ/CBR 会把任意 zip 送进漫画阅读器。真漫画有各自专用的 comicbook MIME。
 */
private fun formatByMime(mime: String?): BookFormat = when (mime) {
    "application/pdf" -> BookFormat.Pdf
    "application/epub+zip" -> BookFormat.Epub
    "application/x-fictionbook+xml", "application/fb2" -> BookFormat.Fb2
    // HTML 的通用 MIME 只有 text/html；xhtml 与 html 视为同一格式。
    "text/html", "application/xhtml+xml" -> BookFormat.Html
    "text/markdown", "text/x-markdown" -> BookFormat.Markdown
    "text/plain" -> BookFormat.Text
    "application/x-mobipocket-ebook" -> BookFormat.Mobi
    "application/vnd.amazon.ebook" -> BookFormat.Azw3
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> BookFormat.Docx
    "application/vnd.comicbook+zip", "application/x-cbz" -> BookFormat.Cbz
    "application/vnd.comicbook-rar", "application/x-cbr" -> BookFormat.Cbr
    else -> BookFormat.Unsupported
}

/**
 * provider DISPLAY_NAME 优先；缺失、空白或「未命名」时，从 URI path 末段回退。
 * 纯字符串函数，供 queryDisplayName 调用并可在 JVM 单测直接覆盖。
 */
internal fun resolveDisplayName(providerName: String?, uriString: String?): String? {
    val provider = providerName?.takeIf { it.isNotBlank() && it != "未命名" }
    return provider ?: fallbackDisplayNameFromUri(uriString)
}

/**
 * 从 file:// 或 content:// URI 的 path 末段取文件名并做百分号解码。
 *
 * 只返回可读文件名：解码后取最后一段；空白、点号/双点号、纯数字 content id 都返回 null。
 * 这样 content://.../document/1234 不会被当成书名，file://.../My%20Book.epub 则得到 My Book.epub。
 * 不访问 ContentResolver，避免 JVM 单测落到 not mocked。
 */
internal fun fallbackDisplayNameFromUri(uriString: String?): String? {
    val raw = uriString?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val scheme = raw.substringBefore(':', "").lowercase(Locale.US)
    if (scheme != "file" && scheme != "content") return null
    val afterScheme = raw.substringAfter(':', "")
    val path = when {
        afterScheme.startsWith("//") -> {
            // 跳过 authority：content://authority 本身没有 path，不能把 authority 当文件名。
            val rest = afterScheme.removePrefix("//")
            val slash = rest.indexOf('/')
            if (slash < 0) return null
            rest.substring(slash)
        }
        else -> afterScheme
    }.substringBefore('?').substringBefore('#')
    val encodedLast = path.substringAfterLast('/', "")
    if (encodedLast.isBlank()) return null
    val decoded = decodeUriDisplayNameSegment(encodedLast) ?: return null
    val name = decoded.substringAfterLast('/').substringAfterLast(BACKSLASH_CHAR_CODE.toChar()).trim()
    return name.takeIf(::isUsableDisplayName)
}

private fun decodeUriDisplayNameSegment(value: String): String? = runCatching {
    // URI path 里的 '+' 是字面量，不是空格；先保护再交给 URLDecoder。
    URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
}.getOrNull()

private fun isUsableDisplayName(name: String): Boolean {
    if (name.isBlank() || name == "." || name == ".." || name == "未命名") return false
    // Android 的 path 用 /，但 provider 可能给出反斜杠文件名；NUL 也不能进标题。
    if (name.any { it == '/' || it.code == BACKSLASH_CHAR_CODE || it.code == 0 }) return false
    if (name.all { it.isDigit() }) return false
    return true
}

/** 纯文本类扩展名（大小写不敏感）→ 格式；TXT/Markdown 没有魔数，只能靠扩展名判定。 */
internal fun textFormatByExtension(extension: String): BookFormat? =
    when (extension.lowercase(Locale.US)) {
        "txt", "text" -> BookFormat.Text
        "md", "markdown" -> BookFormat.Markdown
        else -> null
    }

/**
 * 纯文本内容判定：文件非空，且前 8 KiB 没有 NUL 字节（UTF-16 的 NUL 由 BOM 放行）。
 *
 * 只用于「像个文本文件吗」的保守判定——二进制文件几乎必然在前几 KiB 出现 0x00，
 * 反过来 UTF-16 文本很容易被误判，所以看到 FF FE / FE FF 开头也认作文本。
 */
internal fun looksLikePlainText(file: File): Boolean = runCatching {
    if (!file.isFile || file.length() <= 0L) return@runCatching false
    file.inputStream().use { input ->
        val buffer = ByteArray(8 * 1024)
        val read = input.read(buffer)
        if (read <= 0) return@runCatching false
        val utf16Bom = read >= 2 &&
            ((buffer[0] == 0xFF.toByte() && buffer[1] == 0xFE.toByte()) ||
                (buffer[0] == 0xFE.toByte() && buffer[1] == 0xFF.toByte()))
        utf16Bom || (0 until read).none { buffer[it] == 0.toByte() }
    }
}.getOrDefault(false)

/**
 * FB2 内容判定：扩展名是 .fb2 还不够，文件头（跳过 BOM 与空白）必须真是一条 FB2 XML。
 *
 * FB2 是 XML，没有二进制魔数，所以看「前 4 KiB 里有没有 <FictionBook 根元素」：
 * 既能放行带 / 不带 XML 声明的两种写法，也能挡掉「改了后缀的任意文件」进书架。
 * UTF-16 编码的 fb2 极少见，这里按 UTF-8 读；解不出来就当不是 FB2（宁可漏认，不要错认）。
 */
internal fun looksLikeFb2(file: File): Boolean = runCatching {
    if (!file.isFile || file.length() <= 0L) return@runCatching false
    val head = file.inputStream().use { input ->
        val buffer = ByteArray(4 * 1024)
        val read = input.read(buffer)
        if (read <= 0) return@runCatching false
        String(buffer, 0, read, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    }
    val looksLikeXml = head.startsWith("<?xml") || head.startsWith("<FictionBook")
    looksLikeXml && head.contains("<FictionBook")
}.getOrDefault(false)

/**
 * HTML 内容判定：扩展名是 .html / .htm 还不够，文件头得真是一份 HTML。
 *
 * HTML 也没有魔数，所以看「前 4 KiB 里有没有 <!doctype html / <html / <body 这些骨架」，
 * 外加片段式 HTML（直接以 <p> / <div> 开头的单个内容块）也认。
 * 明确排除 FB2 的根元素：XML 冒充 HTML 进书架，打开只会得到一堆看不懂的标签。
 * 纯文本改成 .html 的（没有任何标签）判 false —— 宁可漏认，不要错认。
 */
internal fun looksLikeHtml(file: File): Boolean = runCatching {
    if (!file.isFile || file.length() <= 0L) return@runCatching false
    val head = file.inputStream().use { input ->
        val buffer = ByteArray(4 * 1024)
        val read = input.read(buffer)
        if (read <= 0) return@runCatching false
        // BOM 与空白可能交替出现（导出工具常写「BOM + 空行」），一次剥干净。
        String(buffer, 0, read, Charsets.UTF_8).trimStart { it == '\uFEFF' || it.isWhitespace() }
    }
    if (head.contains("<fictionbook", ignoreCase = true)) return@runCatching false
    HTML_SKELETON.containsMatchIn(head)
}.getOrDefault(false)

/**
 * HTML 骨架：doctype 声明、html / body / head / div 标签、或以 p 开头的片段。
 * 标签名后必须紧跟空白、`/`、`>` 或输入结束 —— `<bodyguard>` / `<divx>` 这种不算 HTML。
 */
private val HTML_SKELETON = Regex(
    "<!doctype\\s+html|<(?:html|body|head|div)(?=[\\s/>]|$)|<p(?=[\\s/>])",
    RegexOption.IGNORE_CASE,
)

/** 扩展名是否属于 HTML 家族：html / htm / xhtml 三种写法视为同一格式。 */
internal fun isHtmlFile(file: File): Boolean {
    val extension = file.extension.lowercase(Locale.US)
    return extension == "html" || extension == "htm" || extension == "xhtml"
}

/** PalmDB 头长度：type/creator 在偏移 60..67，记录数在偏移 76..77，78 字节足够两者。 */
private const val PALM_HEADER_BYTES = 78

/**
 * Kindle 家族内容判定：PalmDB 头的 type/creator（偏移 60 起 8 字节）是 BOOKMOBI 或 TEXtREAd。
 *
 * MOBI、AZW3（KF8）以及未压缩的 PalmDOC 共用这套签名，所以这里只能回答「是 Kindle 容器」，
 * 具体是哪一个由扩展名决定。反过来说，正是有了这条签名，「改了后缀或没有后缀的 .mobi」
 * 才不会被当成 [BookFormat.Unsupported] 挡在书架外。
 */
internal fun looksLikeMobi(file: File): Boolean = runCatching {
    if (!file.isFile || file.length() < PALM_HEADER_BYTES) return@runCatching false
    val head = file.inputStream().use { input ->
        ByteArray(PALM_HEADER_BYTES).also { input.read(it) }
    }
    // "BOOKMOBI"（MOBI / KF8）与 "TEXtREAd"（PalmDOC）都按 Kindle 家族认。
    libraryStartsWithAt(head, 60, 0x42, 0x4F, 0x4F, 0x4B, 0x4D, 0x4F, 0x42, 0x49) ||
        libraryStartsWithAt(head, 60, 0x54, 0x45, 0x58, 0x74, 0x52, 0x45, 0x41, 0x64)
}.getOrDefault(false)

/**
 * RAR 签名（.cbr）：Rar! 0x1A 0x07 —— RAR4 后跟 0x00、RAR5 后跟 0x01 0x00，前 6 字节一致。
 *
 * 只看签名，不解析块结构：漫画包动辄上百 MB，为了「是否完整」把整包块头走一遍不划算。
 */
internal fun libraryIsRar(header: ByteArray): Boolean =
    libraryStartsWith(header, 0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)

/**
 * PalmDB 记录表完整性：记录数必须为正，且每条记录的偏移都落在文件内并单调递增。
 *
 * 截断的 .mobi 往往保留完整的 78 字节头，但最后几条记录的偏移已经越过文件末尾；
 * 只校验偏移落点与单调性就能把这类残包判成 CORRUPT，不必解压正文。
 */
private fun libraryPalmDocLooksComplete(raf: RandomAccessFile, size: Long): Boolean {
    val header = libraryReadBytes(raf, 0L, PALM_HEADER_BYTES)
    if (header.size < PALM_HEADER_BYTES) return false
    // PalmDB 的 numRecords 与记录偏移都是**大端**（ZIP 那套小端读取不能复用）。
    val records = libraryBeU16(header, 76)
    if (records <= 0) return false
    val tableBytes = records * 8
    val table = libraryReadBytes(raf, PALM_HEADER_BYTES.toLong(), tableBytes)
    if (table.size < tableBytes) return false
    var previous = -1L
    for (index in 0 until records) {
        val offset = libraryBeU32(table, index * 8)
        if (offset <= 0L || offset >= size) return false
        if (offset < previous) return false
        previous = offset
    }
    return true
}

/**
 * 读文件头判断书籍类型：扩展名给得出结论就按扩展名校验内容，给不出结论才看魔数。
 *
 * 不能无条件「魔数优先」：内容是 ZIP 的 .txt（或下载中断的残包改错后缀）一旦被魔数抢先判成
 * EPUB 就会进书架、打开必失败。反过来 .epub / .pdf 扩展名但文件头不对的直接否掉，冷启扫描
 * 不会把它登记成书。文本类扩展名不再回退魔数——含 NUL 的 .txt 是伪装，不是 EPUB。
 *
 * 新格式的校验强度按「判错的代价」分档：DOCX / CBZ 只认 zip 容器头（两者内部结构差异要开包才看得
 * 出来，而扩展名已经说明是哪一种）；CBR 认 RAR 签名；MOBI / AZW3 认 PalmDB 的 type/creator。
 */
internal fun sniffBookFormat(file: File): BookFormat? = runCatching {
    val header = file.inputStream().use { input -> ByteArray(8).also { input.read(it) } }
    val isZip = header.size >= 2 && libraryStartsWith(header, 0x50, 0x4B)
    val isPdf = header.size >= 4 && libraryStartsWith(header, 0x25, 0x50, 0x44, 0x46)
    val isRar = libraryIsRar(header)
    val extension = file.extension.lowercase(Locale.US)
    val textFormat = textFormatByExtension(extension)
    when {
        extension == "fb2" -> if (looksLikeFb2(file)) BookFormat.Fb2 else null
        extension == "html" || extension == "htm" || extension == "xhtml" ->
            if (looksLikeHtml(file)) BookFormat.Html else null
        textFormat != null -> if (looksLikePlainText(file)) textFormat else null
        extension == "epub" -> if (isZip) BookFormat.Epub else null
        extension == "pdf" -> if (isPdf) BookFormat.Pdf else null
        extension == "docx" -> if (isZip) BookFormat.Docx else null
        extension == "cbz" -> if (isZip) BookFormat.Cbz else null
        extension == "cbr" -> if (isRar) BookFormat.Cbr else null
        // .azw 与 .mobi 是同一容器；.azw3 的 KF8 也用 PalmDB 签名，靠扩展名区分。
        extension == "mobi" || extension == "azw" -> if (looksLikeMobi(file)) BookFormat.Mobi else null
        extension == "azw3" -> if (looksLikeMobi(file)) BookFormat.Azw3 else null
        isPdf -> BookFormat.Pdf
        isZip -> BookFormat.Epub
        else -> null
    }
}.getOrNull()

/** 冷启扫描候选：_pb_files 下的普通文件、扩展名受支持、且内容确实像对应格式。 */
internal fun isRecoverableLibraryFile(file: File): Boolean {
    if (!file.isFile || file.isHidden) return false
    // 白名单直接复用导入侧的扩展名表：新增格式只改 formatByExtension 一处，
    // 不会再出现「能导入却扫不回来」（.markdown / .text 当年就是这么漏的）。
    if (formatByExtension(file.extension) == null) return false
    return sniffBookFormat(file) != null
}

/**
 * task-83/task-86：冷启孤儿扫描的严格版本——除了扩展名/魔数，还要求 PDF 尾部有 %%EOF、
 * EPUB 中央目录完整。repoint 后残留的旧坏文件（0 字节/截断）因此不会被重新登记成第二条。
 */
internal fun isRecoverableOrphanLibraryFile(file: File): Boolean =
    isRecoverableLibraryFile(file) && isUsableImportedFile(file)

/** task-102：文件结构判定的三态。删除/隔离旧副本前必须能区分「确认损坏」与「读不出来/无法判定」。 */
internal enum class ImportedFileIntegrity {
    /** 确认结构完整（PDF：%PDF 头 + 尾部 %%EOF；EPUB：ZIP 头 + 完整中央目录）。 */
    COMPLETE,

    /** 确认损坏（0 字节、截断、缺少 EOCD/%%EOF 等），内容不可恢复。 */
    CORRUPT,

    /** 未找到文件、读失败、权限问题或格式无法识别；不能据此删除任何旧副本。 */
    UNKNOWN,
}

/**
 * task-83/task-102：identity tag 命中的已有条目文件是否「结构上确实是一本完整的书」。
 *
 * 只做结构完整性判断，不要求下载管理器 `zlibInspectBookFile` 那套额外约束（1KiB 最小体积、
 * expectedBytes 下载长度）；这里回答的是「文件头/尾结构是否像一本完整的书」，供导入去重与 repoint
 * 安全判定使用。两套判定刻意保持独立：数据层不反向依赖 UI 下载管理器。
 *
 * task-102：读失败/未识别格式返回 [ImportedFileIntegrity.UNKNOWN]，不能和确认损坏混为一谈
 * （否则会误删唯一完整的旧副本）。
 */
internal fun classifyImportedFile(file: File): ImportedFileIntegrity {
    if (!file.isFile) return ImportedFileIntegrity.UNKNOWN
    if (file.length() <= 0L) return ImportedFileIntegrity.CORRUPT
    return runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val size = raf.length()
            if (size <= 0L) return@use ImportedFileIntegrity.CORRUPT
            val header = libraryReadBytes(raf, 0L, 8)
            when {
                libraryStartsWith(header, 0x25, 0x50, 0x44, 0x46) ->
                    if (libraryPdfHasEof(raf, size)) {
                        ImportedFileIntegrity.COMPLETE
                    } else {
                        ImportedFileIntegrity.CORRUPT
                    }
                libraryStartsWith(header, 0x50, 0x4B, 0x03, 0x04) ->
                    if (libraryZipCentralDirectoryLooksComplete(raf, size)) {
                        ImportedFileIntegrity.COMPLETE
                    } else {
                        ImportedFileIntegrity.CORRUPT
                    }
                // Kindle（MOBI / AZW3）：PalmDB 记录表本身可做结构校验，截断包通常只剩头部、
                // 记录偏移越过文件末尾，因此这里能像 ZIP 一样给出 CORRUPT，而不只是签名比对。
                looksLikeMobi(file) ->
                    if (libraryPalmDocLooksComplete(raf, size)) {
                        ImportedFileIntegrity.COMPLETE
                    } else {
                        ImportedFileIntegrity.CORRUPT
                    }
                // RAR（.cbr）：没有便宜的尾部校验（RAR4/RAR5 的结束块位置不固定），只认固定签名。
                // 因此永不判 CORRUPT —— 这条规则只用来「承认它可用」，不会被拿去删旧副本。
                libraryIsRar(header) -> ImportedFileIntegrity.COMPLETE
                // FB2 的结构证据就是根元素本身。
                file.extension.lowercase(Locale.US) == "fb2" && looksLikeFb2(file) ->
                    ImportedFileIntegrity.COMPLETE
                // HTML 同样只有「像不像一份网页」这一条可用证据。
                isHtmlFile(file) && looksLikeHtml(file) -> ImportedFileIntegrity.COMPLETE
                // 纯文本没有结构可校验：扩展名受支持且内容没有 NUL 即视为完整。
                textFormatByExtension(file.extension) != null && looksLikePlainText(file) ->
                    ImportedFileIntegrity.COMPLETE
                // 不认识的格式可能是合法但本层无法判定的书；按 UNKNOWN 处理，不能删旧副本。
                else -> ImportedFileIntegrity.UNKNOWN
            }
        }
    }.getOrDefault(ImportedFileIntegrity.UNKNOWN)
}

/** task-83：identity tag 命中是否可以作为「已在书架」的幂等命中（只认结构完整的文件）。 */
internal fun isUsableImportedFile(file: File): Boolean =
    classifyImportedFile(file) == ImportedFileIntegrity.COMPLETE

/**
 * task-83/task-102：repoint 后可以清理的旧文件候选；只动 _pb_files 内、且无其它条目引用的文件。
 *
 * 本函数只做路径/引用守卫，不再代表「可以删」。调用方必须结合 [classifyImportedFile] 的三态：
 * - CORRUPT 且新文件 COMPLETE：删除；
 * - COMPLETE 但 only validator 拒绝：改名为 .deleted 隔离，避免冷启孤儿扫描重新登记；
 * - UNKNOWN：保留，不能因为读失败/格式未知就删掉可能是唯一完整的副本。
 */
internal fun oldRepointedBrokenFile(
    oldFile: File,
    newPath: String,
    booksAfterRepoint: List<Book>,
    existingId: Long,
): File? {
    if (pathKey(oldFile.absolutePath) == pathKey(newPath)) return null
    if (oldFile.parentFile?.name != LIBRARY_DIR_NAME || !oldFile.isFile) return null
    if (booksAfterRepoint.any {
            it.id != existingId && pathKey(it.filePath) == pathKey(oldFile.absolutePath)
        }
    ) {
        return null
    }
    return oldFile
}

/** task-102：删除确认损坏的旧副本；File.delete() 的 Boolean 不能丢（失败要由调用方记日志）。 */
internal fun deleteRepointedFile(file: File): Boolean =
    runCatching { file.delete() }.getOrDefault(false)

/**
 * task-102：结构完整但调用方 validator 拒绝的旧副本不能直接删（可能是唯一完整副本），也不能留在
 * _pb_files（严格孤儿扫描会把它登记成第二条）。改名为 `.deleted` 隔离，数据可人工恢复、扫描会忽略。
 */
internal fun quarantineRepointedCompleteFile(file: File): File? {
    if (file.parentFile?.name != LIBRARY_DIR_NAME || !file.isFile) return null
    val plain = File(file.parentFile, file.name + ".deleted")
    val target = if (plain.exists()) {
        File(file.parentFile, file.name + "." + UUID.randomUUID().toString().take(8) + ".deleted")
    } else {
        plain
    }
    return if (file.renameTo(target)) target else null
}

private fun libraryStartsWith(bytes: ByteArray, vararg prefix: Int): Boolean =
    libraryStartsWithAt(bytes, 0, *prefix)

private fun libraryStartsWithAt(bytes: ByteArray, offset: Int, vararg prefix: Int): Boolean =
    bytes.size >= offset + prefix.size &&
        prefix.indices.all { (bytes[offset + it].toInt() and 0xFF) == prefix[it] }

private fun libraryPdfHasEof(raf: RandomAccessFile, size: Long): Boolean {
    val tailLength = minOf(size, 2_048L).toInt()
    val tail = libraryReadBytes(raf, size - tailLength, tailLength)
    return tail.isNotEmpty() && String(tail, Charsets.ISO_8859_1).contains("%%EOF")
}

/** EPUB 中央目录完整性：截断包通常仍有 ZIP 头，但末尾没有 EOCD 或中央目录越界。 */
private fun libraryZipCentralDirectoryLooksComplete(raf: RandomAccessFile, size: Long): Boolean {
    val tailLength = minOf(size, 65_557L + 22L).toInt()
    val tail = libraryReadBytes(raf, size - tailLength, tailLength)
    if (tail.size < 22) return false
    var eocd = -1
    for (index in tail.size - 22 downTo 0) {
        if (tail[index] == 0x50.toByte() &&
            tail[index + 1] == 0x4B.toByte() &&
            tail[index + 2] == 0x05.toByte() &&
            tail[index + 3] == 0x06.toByte()
        ) {
            eocd = index
            break
        }
    }
    if (eocd < 0) return false
    val totalEntries = libraryU16(tail, eocd + 10)
    val centralDirSize = libraryU32(tail, eocd + 12)
    val centralDirOffset = libraryU32(tail, eocd + 16)
    val commentLength = libraryU16(tail, eocd + 20)
    if (eocd + 22 + commentLength > tail.size) return false
    if (totalEntries == 0 || centralDirSize <= 0L) return false
    val eocdAbsolute = size - tailLength + eocd
    if (centralDirOffset + centralDirSize > eocdAbsolute) return false
    val signature = libraryReadBytes(raf, centralDirOffset, 4)
    return signature.size == 4 &&
        signature[0] == 0x50.toByte() &&
        signature[1] == 0x4B.toByte() &&
        signature[2] == 0x01.toByte() &&
        signature[3] == 0x02.toByte()
}

private fun libraryReadBytes(raf: RandomAccessFile, position: Long, length: Int): ByteArray {
    if (position < 0L || length <= 0) return ByteArray(0)
    val size = runCatching { raf.length() }.getOrDefault(0L)
    if (position >= size) return ByteArray(0)
    val toRead = minOf(length.toLong(), size - position).toInt()
    if (toRead <= 0) return ByteArray(0)
    val bytes = ByteArray(toRead)
    raf.seek(position)
    raf.readFully(bytes)
    return bytes
}

private fun libraryU16(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

/** PalmDB（MOBI / AZW3）的字段是大端；与 ZIP 的小端读取分开，避免把记录数读成天文数字。 */
private fun libraryBeU16(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

private fun libraryBeU32(bytes: ByteArray, offset: Int): Long =
    ((bytes[offset].toLong() and 0xFFL) shl 24) or
        ((bytes[offset + 1].toLong() and 0xFFL) shl 16) or
        ((bytes[offset + 2].toLong() and 0xFFL) shl 8) or
        (bytes[offset + 3].toLong() and 0xFFL)

private fun libraryU32(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xFFL) or
        ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
        ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
        ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

/** 导入时读 EPUB OPF 元数据；解析失败/非 EPUB 返回 null，由调用方回退文件名。 */
internal fun readImportedEpubMetadata(file: File): EpubMetadata? {
    if (!file.extension.equals("epub", ignoreCase = true)) return null
    return runCatching { EpubParser.open(file).use { it.book.metadata } }
        .onFailure { Log.w(TAG, "epub metadata parse failed: " + file.name, it) }
        .getOrNull()
}

private const val UNNAMED_EPUB_TITLE = "未命名"

/**
 * OPF 标题进入书架前的边界：解析器用「未命名」表示缺失，这里不能把占位符当真实书名。
 * 真实标题保留；空白/「未命名」回退到复制的显示名去扩展名，保持原有文件名语义。
 */
internal fun importTitleFor(metadataTitle: String?, displayName: String): String {
    val title = metadataTitle?.trim()
    return if (title != null && title.isNotEmpty() && title != UNNAMED_EPUB_TITLE) {
        title
    } else {
        displayName.substringBeforeLast('.', displayName)
    }
}

/** 冷启恢复条目的标题：复制用的「prefix-时间戳-uuid」没有语义，统一用可读占位。 */
internal fun recoveredBookTitle(file: File): String {
    val base = file.nameWithoutExtension
    val generated = base.matches(Regex("^(import|zlib)-\\d{10,}(-[0-9a-f]{8})?$", RegexOption.IGNORE_CASE))
    return if (generated || base.isBlank()) "恢复的书籍" else base
}

/** 文件 lastModified → fixtures/索引同款的 ISO-8601 UTC 字符串（书架按 addedAt 倒序）。 */
internal fun isoUtcTimestamp(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date(millis))

internal data class LibraryRecoveryResult(val adopted: List<Book>, val all: List<Book>)

/**
 * 待补登记的文件候选（P2-1）：冷启扫描 _pb_files / 默认下载目录时携带元数据，
 * 由 [LibraryIndexStore.recoverCandidates] 在锁内一次写盘。
 */
internal data class LibraryFileCandidate(
    val file: File,
    val title: String? = null,
    val author: String? = null,
    val tags: List<String> = emptyList(),
    val addedAt: String? = null,
    /** 完整容器的校验证据；散文件留空，继续嗅探内容。 */
    val bundle: HtmlBundleEntry? = null,
)

/** 清单已验证的片段 HTML 按容器格式恢复，不再用网页骨架筛掉合法入口。 */
internal fun htmlBundleRecoveryCandidates(
    libraryDir: File,
    knownPaths: Set<String> = emptySet(),
    deletedNames: Set<String> = emptySet(),
): List<LibraryFileCandidate> {
    val normalizedKnownPaths = knownPaths.mapTo(HashSet(knownPaths.size)) {
        canonicalRecoveryPathKey(File(it))
    }
    return ManagedHtmlBundle(libraryDir).completeEntries { entry ->
        canonicalRecoveryPathKey(entry) !in normalizedKnownPaths &&
            entry.name !in deletedNames && isHtmlFile(entry) && entry.length() > 0L
    }.map { bundle ->
        LibraryFileCandidate(
            file = bundle.entryFile,
            tags = listOf(bundle.metadata.sourceTag, bundle.metadata.fingerprintTag, RECOVERED_TAG).distinct(),
            bundle = bundle,
        )
    }
}

private fun canonicalRecoveryPathKey(file: File): String =
    runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

// -------------------------------------------------------------------- 索引持久化

/** task-42：评分的合法区间（1..5 星）；null 表示未评分。 */
internal const val MIN_BOOK_RATING = 1
internal const val MAX_BOOK_RATING = 5

/** task-42：写入侧 clamp —— 调用方给 0/9 也只会落成 1/5；null 保持「清除评分」。 */
internal fun clampBookRating(rating: Int?): Int? = rating?.coerceIn(MIN_BOOK_RATING, MAX_BOOK_RATING)

/**
 * task-42：读取侧判定 —— 索引里的原始 rating 值 → 1..5 或 null。
 *
 * 缺字段 / JSON null（调用方先用 isNull 判掉）、越界（0、6）、非整数（2.5）、非数字（"4"）
 * 一律按未评分处理：脏数据既不能让整份索引解析失败，也不能冒充一个用户没打过的分。
 * 纯 JVM 函数：本地单测里 org.json 是 not mocked，[JsonLibraryIndexCodec] 跑不起来，
 * 解码规则必须能在不依赖 org.json 的层面被覆盖（见 LibraryRatingTest）。
 */
internal fun readBookRating(raw: Any?): Int? {
    val number = raw as? Number ?: return null
    val whole = number.toLong()
    if (whole < MIN_BOOK_RATING || whole > MAX_BOOK_RATING) return null
    return if (number.toDouble() == whole.toDouble()) whole.toInt() else null
}

/**
 * 用户标签的规范化：trim → 去空 → 去重（保留首次出现顺序）。
 *
 * 只处理「用户自己写的标签」。身份 tags（SAF URI / 内容指纹 / zlib id）不经过这里，
 * 因此 [StableKey] 与导入去重都不受用户标签影响。
 *
 * 纯 JVM 函数：写入侧（[LibraryStore.updateMetadata]）、解码侧
 * （[JsonLibraryIndexCodec.decode]）与详情页输入解析共用同一份规则，单测直接打。
 */
internal fun normalizeUserTags(raw: List<String>): List<String> {
    val out = ArrayList<String>(raw.size)
    raw.forEach { value ->
        val tag = value.trim()
        if (tag.isNotEmpty() && tag !in out) out += tag
    }
    return out
}

/**
 * 详情页保存时书名的规范化：trim 后为空 = 非法。
 *
 * 返回 null 表示「这次写入不该发生」：界面据此禁用保存按钮，写侧据此拒绝落盘 ——
 * 两层用同一个判据，不会出现「按钮亮着但写入被静默丢掉」。
 */
internal fun normalizeBookTitle(raw: String): String? = raw.trim().takeIf { it.isNotEmpty() }

/** 作者：trim 后为空统一存 null，与「导入时没有作者」同一形态，界面显示「未知作者」。 */
internal fun normalizeBookAuthor(raw: String?): String? =
    raw?.trim()?.takeIf { it.isNotEmpty() }

/**
 * 索引里 userTags 数组的读取：非字符串项丢弃，其余交给 [normalizeUserTags]。
 * 脏值（手改的 books.json、旧字段残留）只影响该字段，不让整份索引解析失败。
 */
internal fun readUserTags(raw: List<Any?>): List<String> =
    normalizeUserTags(raw.mapNotNull { it as? String })

/** books.json 的编解码；抽成接口便于 JVM 单测注入（本地单测里 android.jar 的 org.json 是 not mocked）。 */
internal interface LibraryIndexCodec {
    fun encode(books: List<Book>): String

    /** 解析索引；格式非法时抛异常（调用方据此判定损坏并留 .bad）。 */
    fun decode(json: String): List<Book>
}

/** 生产实现：JSON 只有 version + books 数组，字段与 [Book] 一一对应；损坏检测依赖 org.json 的严格解析。 */
internal class JsonLibraryIndexCodec : LibraryIndexCodec {

    override fun encode(books: List<Book>): String = JSONObject()
        .put("version", INDEX_VERSION)
        .put("books", JSONArray().apply { books.forEach { put(bookToJson(it)) } })
        .toString()

    override fun decode(json: String): List<Book> {
        // 根节点 / books 数组非法即视为损坏：JSONObject 构造抛 JSONException，缺数组抛 IllegalStateException。
        val root = JSONObject(json)
        val array = root.optJSONArray("books")
            ?: throw IllegalStateException("books.json 缺少 books 数组")
        val out = ArrayList<Book>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            // 兼容 camelCase（本版写法）与 snake_case（万一有人手改）。
            val filePath = item.optString("filePath").ifBlank { item.optString("file_path") }
            if (filePath.isBlank()) continue
            val title = item.optString("title").takeIf { it.isNotBlank() } ?: "未命名"
            val author = item.optString("author").takeUnless { it.isBlank() || it == "null" }
            val tags = buildList {
                item.optJSONArray("tags")?.let { tagArray ->
                    for (tagIndex in 0 until tagArray.length()) {
                        tagArray.optString(tagIndex).takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }
            // 用户标签与身份 tags 分属两个字段；旧索引没有 userTags 时是空列表，不是「读到 tags」。
            // optJSONArray 对缺失/非数组都返回 null，脏条目只丢这个字段。
            val userTags = item.optJSONArray("userTags")?.let { tagArray ->
                (0 until tagArray.length()).map { tagIndex -> tagArray.optString(tagIndex) }
            }.orEmpty()
            // D0：旧索引缺字段/脏字段显式 null，交给 load/ensure 阶段 pin；不能在这里按 tags 重猜。
            val stableKey = StableKey.readPersistedIdentity(item.opt("stableKey"))
                ?: StableKey.readPersistedIdentity(item.opt("stable_key"))
            out += Book(
                id = item.optLong("id", 0L),
                title = title,
                author = author,
                format = BookFormat.fromRaw(item.optString("format")),
                filePath = filePath,
                fileSize = item.optLong("fileSize", item.optLong("file_size", 0L)),
                addedAt = item.optString("addedAt").ifBlank { item.optString("added_at") }
                    .takeUnless { it.isBlank() || it == "null" },
                tags = tags,
                // task-42：旧索引没有该字段 / JSON null / 越界脏值都按「未评分」读入，不让整份索引解析失败。
                rating = readIndexRating(item),
                stableKey = stableKey,
                userTags = readUserTags(userTags),
            )
        }
        return out
    }

    /**
     * task-42：索引 rating 字段的读取。字段缺失与 JSON null 在 org.json 里都走 [JSONObject.isNull]，
     * 一律视为未评分；数值越界/非整数/非数字交给纯函数 [readBookRating] 归 null。
     */
    private fun readIndexRating(item: JSONObject): Int? =
        if (item.isNull("rating")) null else readBookRating(item.opt("rating"))

    private fun bookToJson(book: Book): JSONObject = JSONObject()
        .put("id", book.id)
        .put("title", book.title)
        .put("author", book.author ?: JSONObject.NULL)
        .put("format", book.format.raw)
        .put("filePath", book.filePath)
        .put("fileSize", book.fileSize)
        .put("addedAt", book.addedAt ?: JSONObject.NULL)
        .put("tags", JSONArray(book.tags))
        // 用户标签单独一个字段：不会写回 tags，也就不会影响 stableKey 与去重。
        .put("userTags", JSONArray(book.userTags))
        // task-42：null 必须落成 JSON null——org.json 的 put(name, null) 是「删键」，
        // 会让「清除评分」写成字段缺失（读回语义相同，但索引文本要与约定一致、便于排查）。
        .put("rating", book.rating ?: JSONObject.NULL)
        // D0：身份在创建时固化；写出前兜底 pin 一次，不允许把 null 身份持久化成缺失字段。
        .put("stableKey", book.withPinnedIdentity().identityKey)
}

/** task-81：LibraryIndexStore.load 的读结果，供 LibraryStore 在写回前决定下载补扫。 */
internal data class LibraryIndexLoadInfo(
    val rebuilt: Boolean,
    val snapshotModified: Long?,
    val corrupted: Boolean,
    /**
     * task-108 P2-3：空书架只由 books.json.empty 的 marker 证据恢复，并没有解析到真实的空快照。
     * 这种「marker-only」不是已提交空状态，不能用来抑制默认下载目录补扫（lastLoadLostIndex）。
     */
    val markerOnly: Boolean = false,
)

/**
 * task-108 P1-1：一次删书的原子结果。
 * [preexistingIds] 是删除开始前索引里的全部 id；随后按 zlib tag 回收竞态 adopt 时，只有
 * 不在该集合里的 id 才是删除开始后新出现的条目（删前已存在的同 tag 合法重复条目必须保留）。
 */
internal data class LibraryRemovalSnapshot(
    val removed: List<Book>,
    val preexistingIds: Set<Long>,
)

/**
 * books.json 的串行化持久层（纯 JVM，可单测）。
 *
 * P1c U1 修复点：
 * 1. 所有写路径共用同一把 [Mutex]，锁内基于 [committed]（最新已提交列表）合并，
 *    不再使用 suspend 进入 IO 前的快照，并发 adopt 不会互相覆盖；
 * 2. 每次写用唯一临时名 books.json.<uuid>.tmp，fsync 后原子 rename，并发写不共用一个 tmp；
 * 3. 解析失败时先把原文件留成 .bad 备份再重建（旧 .bad 用时间戳保留），日志走注入的 [log]；
 *    备份失败则停止重建并抛错，绝不覆盖唯一一份数据；
 * 4. 写失败不提交内存（[committed]/[onCommitted]），避免内存与磁盘不一致；
 * 5. 写 API 自带「先读」保护：首次 registerFile/remove 前在锁内读入磁盘索引（[loadedOnce]），
 *    即使调用方没先 load，也不会把已有的书覆盖成「空索引 + 新书」；
 * 6. 索引损坏/丢失时按快照文件 mtime 从新到旧挑第一个可解析的 .bad/.bak1/.bak2（允许空快照），
 *    恢复不了才重建空索引，配合 LibraryStore 的冷启文件扫描把 _pb_files 里的书补回来；
 * 7. onCommitted 数据锁外串行回调：落盘/内存提交完成后才调用，回调里同步写 API 不再死锁。
 */
internal class LibraryIndexStore(
    private val dir: File,
    private val codec: LibraryIndexCodec = JsonLibraryIndexCodec(),
    private val log: (message: String, throwable: Throwable?) -> Unit = { _, _ -> },
    /** task-81：快照选源/空标记使用可注入时钟，便于同 mtime/未来时间单测。 */
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()

    /** 回调串行化锁：只保护 [onCommitted]，与数据锁分开；回调里同步写 API 不会死锁。 */
    private val callbackLock = Any()

    /** 是否已在锁内读入过磁盘索引；写 API 据此做「先读后写」保护。只在锁内读写。 */
    private var loadedOnce = false

    @Volatile
    private var committed: List<Book> = emptyList()

    /** 已提交版本号：每次 commitLocked +1；数据锁外据此丢弃「已被更新提交覆盖」的旧回调。 */
    @Volatile
    private var committedVersion = 0L

    /** 本次 load 的索引是否来自「缺失/损坏后的重建」（供 LibraryStore 决定是否扫下载目录）。 */
    @Volatile
    var lastLoadWasRebuilt: Boolean = false
        private set

    /**
     * P1 task-63：索引被重建，而且连一个可解析的快照都没有（等同于索引丢了）。
     * 从备份恢复出（哪怕为空）快照时以快照为准；是否再扫下载目录由
     * [shouldRecoverDownloadedBooks] 结合「下载记录是否比快照新」决定，避免复活已删书。
     */
    @Volatile
    var lastLoadLostIndex: Boolean = false
        private set

    /** 本次重建实际选中的快照 mtime（0 = 没有快照）；供上层比较下载记录是否比快照更新。 */
    @Volatile
    var lastRecoveredSnapshotModified: Long = 0L
        private set

    /** 最新已提交列表（与最后一次成功落盘的内容一致）。 */
    val books: List<Book>
        get() = committed

    /** 每次提交成功后回调（数据锁外，已串行化），供 UI 内存态与落盘顺序对齐。 */
    @Volatile
    var onCommitted: ((List<Book>) -> Unit)? = null

    /** 仅供单测：回调执行期间数据锁是否仍被持有（回归「锁内回调」）。 */
    internal val isDataLockHeldForTest: Boolean
        get() = mutex.isLocked

    fun indexFile(): File = File(dir, INDEX_FILE_NAME)

    /** 一次提交（或幂等命中）的结果：value 给调用方，books/version 用于数据锁外回调。 */
    private data class Committed<T>(val value: T, val books: List<Book>, val version: Long)

    /**
     * 读索引并交给 [merge] 整理（启动时的 fixtures 合并由调用方提供）；
     * 索引损坏或整理结果与磁盘不一致时回写。返回最终列表。
     * 回调在数据锁释放后执行，拿到的快照若已被更新提交覆盖会被丢弃。
     */
    /**
     * 兼容原有单回调调用：正常 load 不做下载补扫。
     * task-81 需要补扫前置于写回时改用 [loadWithRecovery]。
     */
    suspend fun load(merge: (persisted: List<Book>) -> List<Book>): List<Book> =
        loadInternal(merge, recover = { _, _ -> emptyList() })

    /**
     * task-81：索引读完之后、写回之前调用 recover；返回的候选与 merged 一起只写一次盘。
     * 回调抛异常时本次不写盘/不提交，下一次 load 会重新走 rebuilt 分支并重试补扫。
     */
    suspend fun loadWithRecovery(
        merge: (persisted: List<Book>) -> List<Book>,
        recover: (LibraryIndexLoadInfo, List<Book>) -> List<LibraryFileCandidate>,
    ): List<Book> = loadInternal(merge, recover)

    private suspend fun loadInternal(
        merge: (persisted: List<Book>) -> List<Book>,
        recover: (LibraryIndexLoadInfo, List<Book>) -> List<LibraryFileCandidate>,
    ): List<Book> {
        val outcome = mutex.withLock {
            cleanupStaleTmpLocked()
            val read = readIndexLocked()
            throwIfQuarantineFailedLocked(read)
            val merged = merge(read.books)
            // D0：merge 后、recover 前固化旧 JSON 缺省的身份；pin 失败/冲突时本次不写盘也不提交。
            val pinned = pinBookIdentities(merged)
            val candidates = recover(
                LibraryIndexLoadInfo(
                    rebuilt = read.rebuilt,
                    snapshotModified = read.snapshotModified,
                    corrupted = read.corrupted,
                    markerOnly = read.markerOnly,
                ),
                pinned,
            )
            val final = adoptCandidatesLocked(pinned, candidates)
            if (read.corrupted || final != read.books) {
                // 回写失败直接抛（与写路径一致）：不提交内存，由调用方提示错误并允许重试；
                // 否则会出现「内存有书、磁盘还是旧/损坏内容」的不一致。
                writeIndexLocked(final)
            } else {
                // 索引本身有效但可能是空书架：补写/清理空快照证据，供下次恢复判断。
                syncEmptyMarkerLocked(final.isEmpty())
            }
            val version = commitLocked(final)
            loadedOnce = true
            lastLoadWasRebuilt = read.rebuilt
            // P1 task-63：只有「一个可解析快照都没有」才算索引真丢了；从备份恢复出（可能是空的）
            // 快照时以快照为准，不能因为它是空书架就回头扫下载目录复活已删书。
            // task-108 P2-3：marker-only 只证明「曾经想清空书架」，不是已提交空快照。它必须保留
            // 补扫资格，否则 marker 是未提交删除或旧 marker 残留时，下载目录里较新的书会永久丢条目。
            lastLoadLostIndex = read.rebuilt && (read.snapshotModified == null || read.markerOnly)
            lastRecoveredSnapshotModified = read.snapshotModified ?: 0L
            Committed(final, final, version)
        }
        dispatchCommitted(outcome.books, outcome.version)
        return outcome.value
    }

    /** task-102：repoint 后对旧文件的安全清理动作，等索引提交成功后再执行。 */
    private data class RepointCleanup(
        val oldFile: File,
        val oldIntegrity: ImportedFileIntegrity,
        val newFile: File,
    )

    /**
     * 登记一个已落盘文件（下载完成 / 导入）：同路径或同 identity tag（zlib/SAF URI/内容指纹）幂等，
     * 幂等命中时把本次的新 tag 合并进已有条目（重复导入不同 URI 时补记新 URI，下次直接认领）。
     * id 在锁内分配。
     */
    suspend fun registerFile(
        file: File,
        title: String?,
        author: String?,
        tags: List<String>,
        /**
         * task-79/task-73：可选校验 idempotent 命中的已有条目文件是否仍可用。
         * 返回 false 时按「文件缺失」处理：把条目路径/大小修到本次落盘的文件，而不是继续指向坏文件。
         * 默认 null 保持原行为。
         */
        existingFileValidator: ((File) -> Boolean)? = null,
    ): Result<Book> {
        if (!file.isFile) return Result.failure(IllegalArgumentException("文件不存在或不可读"))
        return try {
            var repointCleanup: RepointCleanup? = null
            var repointedBundle: Pair<Book, File>? = null
            val outcome = mutex.withLock {
                ensureLoadedLocked()
                // task-96：预检之后、拿锁之前文件可能刚被 release 删除；锁内必须再查一次，
                // 否则会把已不存在的入口写进索引，让书架指向空洞。
                if (!file.isFile) throw IllegalArgumentException("文件不存在或不可读")
                // 幂等命中：同路径优先；否则按 identity tag（zlib:<bookId> / SAF URI / 内容指纹）。
                val usability = HashMap<String, Boolean>()
                fun usable(candidate: File): Boolean = usability.getOrPut(pathKey(candidate.absolutePath)) {
                    isUsableImportedEntry(candidate)
                }
                val existing = findIdempotentBook(committed, file.absolutePath, tags) {
                    usable(File(it.filePath))
                }
                if (existing != null) {
                    // P1-1 task-63：tag 命中但书架条目指向的文件已不存在（旧下载文件被移走/清掉）时，
                    // 把路径更新到这次真正落盘的文件并清 missing；否则书架会永远指向缺失路径，新文件成孤儿。
                    // task-83/task-102：identity tag 命中还要求文件结构完整；同路径命中不额外校验。
                    val hitByPath = pathKey(existing.filePath) == pathKey(file.absolutePath)
                    val existingFile = File(existing.filePath)
                    // task-102：区分「确认损坏 / 读失败或无法判定」；UNKNOWN 绝不能据此删旧文件。
                    val oldIntegrity = if (hitByPath) null else classifyImportedFile(existingFile)
                    val structurallyUsable = if (hitByPath) {
                        // 包入口同路径命中也要整棵树校验；普通 flat 文件保持旧的 isFile 语义。
                        if (isHtmlBundleEntry(existingFile)) usable(existingFile) else existingFile.isFile
                    } else {
                        usable(existingFile)
                    }
                    val missingFile = !structurallyUsable ||
                        (existingFileValidator != null && !existingFileValidator(existingFile))
                    // task-83/P2-1：repoint 到新文件时，旧的 SAF URI/内容指纹 tag 已不再描述这个文件，
                    // 清掉避免下次导入被旧身份误认领；zlib tag 是书目身份，保留。
                    val baseTags = if (missingFile && !hitByPath) {
                        existing.tags.filterNot { tag ->
                            isImportIdentityTag(tag) && !tag.startsWith(ZLIB_TAG_PREFIX)
                        }
                    } else {
                        existing.tags
                    }
                    val repointed = if (missingFile) {
                        existing.copy(
                            filePath = file.absolutePath,
                            fileSize = file.length(),
                            tags = baseTags,
                        )
                    } else {
                        existing
                    }
                    // task-70：重复导入命中时合并新的识别 tag（例如第二次用不同 SAF URI 导入同一内容），
                    // 以后再选这个 URI 就能在第一道判重直接命中。
                    val addedTags = tags.filterNot { it in repointed.tags }.distinct().toMutableList()
                    // task-102 P2-2：repoint 到新文件后补内容指纹；旧 fp 已清掉，不补的话换 URI 再导入
                    // 无法走指纹快路径。只在 repoint 分支计算，正常同路径登记不额外读大文件。
                    // 95 的目录包 fp 描述整棵树（hash 含 entryName），不能在 repoint 时补成入口单文件 fp；
                    // 仅 incoming 与 repointed 的 base tags 都没有 fp 时补普通内容指纹。
                    val hasIncomingFingerprint = tags.any { it.startsWith(CONTENT_FINGERPRINT_TAG_PREFIX) }
                    val hasBaseFingerprint = repointed.tags.any { it.startsWith(CONTENT_FINGERPRINT_TAG_PREFIX) }
                    if (missingFile && !hitByPath && !hasIncomingFingerprint && !hasBaseFingerprint) {
                        contentFingerprintTag(file)?.takeIf { it !in repointed.tags && it !in addedTags }
                            ?.let(addedTags::add)
                    }
                    val tagged = if (addedTags.isEmpty()) {
                        repointed
                    } else {
                        repointed.copy(tags = repointed.tags + addedTags)
                    }
                    // 文件回来了：清掉 missing 标记并回写；否则原样返回已有条目。
                    val healed = clearMissingTag(tagged)
                    if (healed != existing) {
                        val next = committed.map { if (it.id == existing.id) healed else it }
                        writeIndexLocked(next)
                        val version = commitLocked(next)
                        // task-102：索引写成功后只记录清理候选，不在锁内做删文件/改名/大文件校验。
                        if (missingFile && !hitByPath) {
                            if (isHtmlBundleEntry(existingFile)) repointedBundle = existing to file
                            oldRepointedBrokenFile(existingFile, file.absolutePath, next, existing.id)?.let { old ->
                                repointCleanup = RepointCleanup(
                                    oldFile = old,
                                    oldIntegrity = oldIntegrity ?: ImportedFileIntegrity.UNKNOWN,
                                    newFile = file,
                                )
                            }
                        }
                        return@withLock Committed(healed, next, version)
                    }
                    return@withLock Committed(existing, committed, committedVersion)
                }
                val book = Book(
                    id = freshBookId(committed.mapTo(HashSet(committed.size)) { it.id }),
                    title = title?.takeIf { it.isNotBlank() }
                        ?: file.nameWithoutExtension.takeIf { it.isNotBlank() }
                        ?: "未命名",
                    author = author?.takeIf { it.isNotBlank() },
                    format = detectBookFormat(file),
                    filePath = file.absolutePath,
                    fileSize = file.length(),
                    tags = tags,
                )
                val next = committed + book
                writeIndexLocked(next)
                val version = commitLocked(next)
                Committed(book, next, version)
            }
            dispatchCommitted(outcome.books, outcome.version)
            // task-102：索引提交后再清理旧副本；删除/隔离/保留由三态判定，绝不先删后写。
            repointCleanup?.let(::performRepointCleanup)
            repointedBundle?.let { (oldBook, newFile) -> releaseRepointedHtmlBundle(oldBook, newFile) }
            Result.success(outcome.value)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Result.failure(throwable)
        }
    }

    /** 校验放锁外；提交后用最新引用快照决定能否释放已确认损坏的旧资源树。 */
    private suspend fun releaseRepointedHtmlBundle(oldBook: Book, newFile: File) {
        val oldFile = File(oldBook.filePath)
        val oldRoot = oldFile.parentFile ?: return
        val newRoot = newFile.parentFile ?: return
        val managed = ManagedHtmlBundle(File(dir, LIBRARY_DIR_NAME))
        val oldEntry = managed.entryPoint(oldRoot) ?: return
        val newEntry = managed.completeEntry(newRoot) ?: return
        if (pathKey(oldEntry.path) != pathKey(oldFile.path) ||
            pathKey(newEntry.path) != pathKey(newFile.path)) return
        if (HtmlBundleManifest.classifyContents(newRoot) != HtmlBundleIntegrity.COMPLETE) return
        val oldIntegrity = HtmlBundleManifest.classifyContents(oldRoot)
        if (oldIntegrity == HtmlBundleIntegrity.UNKNOWN) return
        mutex.withLock {
            if (!newFile.isFile || committed.none { pathKey(it.filePath) == pathKey(newFile.path) }) return@withLock
            val plan = managed.release(listOf(oldBook), committed)
            log("repoint html release candidates=" + plan.deleteTrees.size +
                " referenced=" + plan.keepReferenced.size + " unknown=" + plan.keepIncomplete.size, null)
            plan.deleteTrees.forEach { tree ->
                if (oldIntegrity == HtmlBundleIntegrity.CORRUPT) {
                    val deleted = deleteHtmlBundleTree(tree)
                    log("repoint html tree deleted=" + deleted + " path=" + tree.absolutePath, null)
                } else {
                    // 完整但被额外 validator 否决的旧副本保留字节，同时移出孤儿扫描命名空间。
                    val target = File(tree.parentFile, ".deleted-" + tree.name + "-" + UUID.randomUUID())
                    val renamed = runCatching { tree.renameTo(target) }.getOrDefault(false)
                    log("repoint html tree quarantined=" + renamed + " path=" + tree.absolutePath, null)
                }
            }
        }
    }

    /**
     * task-102 P1-1：repoint 后旧文件的安全清理。
     * - 新文件必须 COMPLETE；新文件 UNKNOWN/CORRUPT 时不动旧文件（避免把条目指向坏文件后连旧副本也没了）；
     * - 旧文件 CORRUPT：可删；delete() 返回 false/抛异常都记日志；
     * - 旧文件 COMPLETE（仅调用方 validator 拒绝）：改名 .deleted 隔离，保留数据且不被孤儿扫描复活；
     * - 旧文件 UNKNOWN：原样保留，读失败/格式无法判定不能作为删除依据。
     */
    private fun performRepointCleanup(cleanup: RepointCleanup) {
        val newIntegrity = classifyImportedFile(cleanup.newFile)
        if (newIntegrity != ImportedFileIntegrity.COMPLETE) {
            log(
                "skip repoint file cleanup: new file integrity=" + newIntegrity +
                    " path=" + cleanup.newFile.absolutePath,
                null,
            )
            return
        }
        when (cleanup.oldIntegrity) {
            ImportedFileIntegrity.CORRUPT -> {
                if (deleteRepointedFile(cleanup.oldFile)) {
                    log("deleted repointed corrupt file path=" + cleanup.oldFile.absolutePath, null)
                } else {
                    log("delete repointed broken file failed path=" + cleanup.oldFile.absolutePath, null)
                }
            }
            ImportedFileIntegrity.COMPLETE -> {
                val quarantined = quarantineRepointedCompleteFile(cleanup.oldFile)
                if (quarantined != null) {
                    log(
                        "quarantined repointed complete file path=" + cleanup.oldFile.absolutePath +
                            " to=" + quarantined.absolutePath,
                        null,
                    )
                } else {
                    log("quarantine repointed complete file failed path=" + cleanup.oldFile.absolutePath, null)
                }
            }
            ImportedFileIntegrity.UNKNOWN -> {
                log("keep repointed old file with unknown integrity path=" + cleanup.oldFile.absolutePath, null)
            }
        }
    }

    /**
     * task-98 P1-2 / task-108 P1-1：删书竞态回收——一次锁内删除所有带指定 tag、
     * 且不在 [excludeIds] 与 [preexistingIds] 里的条目。
     *
     * [preexistingIds] 必须是「本次删书开始前索引里的全部 id」。只有不在其中的条目才是删除开始后
     * 竞态 adopt 出来的新书；删前已有的同 tag 重复条目（旧版本并发导入、missing 条目被重下、
     * 历史 bug 残留）不能因为 tag 相同就一起删。默认空集合仅保留给旧调用/单测，生产路径必须传入快照。
     */
    suspend fun removeBooksByTags(
        tags: Set<String>,
        excludeIds: Set<Long> = emptySet(),
        preexistingIds: Set<Long> = emptySet(),
    ): List<Book> {
        if (tags.isEmpty()) return emptyList()
        val outcome = mutex.withLock {
            ensureLoadedLocked()
            val removed = committed.filter { book ->
                book.id !in excludeIds &&
                    book.id !in preexistingIds &&
                    book.tags.any { it in tags }
            }
            if (removed.isEmpty()) {
                return@withLock Committed(emptyList<Book>(), committed, committedVersion)
            }
            val removedIds = removed.mapTo(HashSet(removed.size)) { it.id }
            val next = committed.filterNot { it.id in removedIds }
            writeIndexLocked(next) // 写失败直接抛：内存/磁盘都不动，调用方下一轮/下次冷启还能补救。
            val version = commitLocked(next)
            Committed(removed, next, version)
        }
        dispatchCommitted(outcome.books, outcome.version)
        return outcome.value
    }

    /**
     * task-108 P1-1：按 id 删除并回写索引，同时返回删除开始前的完整 id 快照。
     * 快照与删除在同一把锁内取得，竞态 adopt 在之后提交的 id 一定不在快照里，回收阶段才能安全区分
     * 「删前已有」与「删除开始后新出现」。
     */
    suspend fun removeWithSnapshot(ids: Set<Long>): LibraryRemovalSnapshot {
        if (ids.isEmpty()) return LibraryRemovalSnapshot(emptyList(), emptySet())
        val outcome = mutex.withLock {
            ensureLoadedLocked()
            val preexistingIds = committed.mapTo(HashSet(committed.size)) { it.id }
            val removed = committed.filter { it.id in ids }
            if (removed.isEmpty()) {
                return@withLock Committed(
                    LibraryRemovalSnapshot(emptyList(), preexistingIds),
                    committed,
                    committedVersion,
                )
            }
            val next = committed.filterNot { it.id in ids }
            writeIndexLocked(next) // 写失败直接抛给调用方：内存/磁盘都不动。
            val version = commitLocked(next)
            Committed(LibraryRemovalSnapshot(removed, preexistingIds), next, version)
        }
        dispatchCommitted(outcome.books, outcome.version)
        return outcome.value
    }

    /**
     * task-96：在索引同一把 mutex 内，把 latest committed 的 remaining 交给纯文件 release。
     * 调用方必须已经把本次删除/回收提交进索引；本方法不写盘、不提交、不回调。
     * 回调禁止再进入索引/SQL/Main（会等待同一把锁）；删除失败由回调自行记录，不回滚索引。
     */
    internal suspend fun releaseRemovedFiles(
        removed: List<Book>,
        release: (removed: List<Book>, remaining: List<Book>) -> Unit,
    ) {
        if (removed.isEmpty()) return
        mutex.withLock {
            ensureLoadedLocked()
            release(removed, committed)
        }
    }

    /** 按 id 删除并回写索引，返回真正被移除的条目（供调用方删文件）。 */
    suspend fun remove(ids: Set<Long>): List<Book> = removeWithSnapshot(ids).removed

    /**
     * task-42：设置/清除单个条目的用户评分（1..5，null = 清除），返回更新后的条目。
     *
     * - 复用本类唯一的串行写路径：同一把 [mutex]、锁内基于最新 [committed] 合并、唯一 tmp 名 +
     *   fsync + 原子 rename，写成功后才提交内存并回调（与 [removeWithSnapshot] 同款），不另造并行写入口；
     * - 未知 id 直接返回 null：不写盘、不提交内存、不动 [committed]；
     * - 评分没有变化时是幂等命中：不重写索引，仍返回当前条目；
     * - 写盘失败直接抛给调用方，此时内存与磁盘都保持旧值。
     */
    suspend fun setRating(bookId: Long, rating: Int?): Book? {
        val normalized = clampBookRating(rating)
        val outcome = mutex.withLock {
            ensureLoadedLocked()
            val existing = committed.firstOrNull { it.id == bookId }
            when {
                existing == null -> Committed<Book?>(null, committed, committedVersion)
                existing.rating == normalized -> Committed<Book?>(existing, committed, committedVersion)
                else -> {
                    val updated = existing.copy(rating = normalized)
                    val next = committed.map { if (it.id == bookId) updated else it }
                    writeIndexLocked(next) // 写失败直接抛：内存/磁盘都不动，UI 保持旧评分。
                    val version = commitLocked(next)
                    Committed<Book?>(updated, next, version)
                }
            }
        }
        dispatchCommitted(outcome.books, outcome.version)
        return outcome.value
    }

    /**
     * 详情页元数据的写入口：书名 / 作者 / 用户标签。
     *
     * 与 [setRating] 完全同一条串行写路径（同一把 [mutex]、锁内以最新 [committed] 为基准、
     * 唯一 tmp + fsync + 原子 rename、写成功后才 [commitLocked]）：
     * - 书名 trim 后为空 → 返回 null，不写盘（界面侧用同一个 [normalizeBookTitle] 禁用保存）；
     * - 未知 id → 返回 null，不写盘、不提交内存；
     * - 与现有值完全相同 → 幂等命中，不重写索引，仍返回当前条目；
     * - 写盘失败直接抛给调用方：内存与磁盘都保持旧值，不会留下半写状态。
     */
    suspend fun updateMetadata(
        bookId: Long,
        title: String,
        author: String?,
        userTags: List<String>,
    ): Book? {
        val normalizedTitle = normalizeBookTitle(title) ?: return null
        val normalizedAuthor = normalizeBookAuthor(author)
        val normalizedTags = normalizeUserTags(userTags)
        val outcome = mutex.withLock {
            ensureLoadedLocked()
            val existing = committed.firstOrNull { it.id == bookId }
                ?: return@withLock Committed<Book?>(null, committed, committedVersion)
            val updated = existing.copy(
                title = normalizedTitle,
                author = normalizedAuthor,
                userTags = normalizedTags,
            )
            if (updated == existing) {
                Committed<Book?>(existing, committed, committedVersion)
            } else {
                val next = committed.map { if (it.id == bookId) updated else it }
                writeIndexLocked(next) // 写失败直接抛：内存/磁盘都不动，编辑态保留在原值上。
                val version = commitLocked(next)
                Committed<Book?>(updated, next, version)
            }
        }
        dispatchCommitted(outcome.books, outcome.version)
        return outcome.value
    }

    /**
     * 冷启扫描：把 _pb_files 里「文件头像 EPUB/PDF 但索引中没有」的文件批量补登记。
     * 只在锁内基于最新已提交列表去重（路径幂等），一次写盘而不是每本写一次。
     */
    suspend fun recoverFiles(
        candidates: List<File>,
        tags: List<String> = emptyList(),
    ): LibraryRecoveryResult = recoverCandidates(
        candidates.map { LibraryFileCandidate(file = it, tags = tags) },
    )

    /**
     * 批量补登记文件候选（P2-1）：可在候选里带 title/author/tags/addedAt（下载历史回填），
     * 锁内按最新 committed 去重，一次写盘；返回本次真正新增的条目。
     */
    suspend fun recoverCandidates(candidates: List<LibraryFileCandidate>): LibraryRecoveryResult {
        val outcome = mutex.withLock {
            ensureLoadedLocked()
            val next = adoptCandidatesLocked(committed, candidates)
            if (next.size == committed.size) {
                return@withLock Committed(LibraryRecoveryResult(emptyList(), committed), committed, committedVersion)
            }
            val adopted = next.drop(committed.size)
            writeIndexLocked(next)
            val version = commitLocked(next)
            Committed(LibraryRecoveryResult(adopted, next), next, version)
        }
        dispatchCommitted(outcome.books, outcome.version)
        return outcome.value
    }

    /** 锁内把候选映射成 Book 列表（不写盘）；load 与 recoverCandidates 共用。 */
    private fun adoptCandidatesLocked(
        base: List<Book>,
        candidates: List<LibraryFileCandidate>,
    ): List<Book> {
        if (candidates.isEmpty()) return base
        val knownPaths = base.mapTo(HashSet(base.size)) { pathKey(it.filePath) }
        val usedIds = base.mapTo(HashSet(base.size)) { it.id }
        val adopted = ArrayList<Book>(candidates.size)
        candidates.forEach { candidate ->
            val file = candidate.file
            if (!file.isFile || file.isHidden || file.length() <= 0L) return@forEach
            val format = candidate.bundle?.takeIf { bundle ->
                pathKey(bundle.entryFile.path) == pathKey(file.path) &&
                    runCatching {
                        bundle.bundleDir.parentFile?.canonicalFile == File(dir, LIBRARY_DIR_NAME).canonicalFile
                    }.getOrDefault(false)
            }?.let { BookFormat.Html } ?: run {
                if (!isRecoverableLibraryFile(file)) return@forEach
                sniffBookFormat(file) ?: return@forEach
            }
            if (!knownPaths.add(pathKey(file.absolutePath))) return@forEach
            adopted += Book(
                id = freshBookId(usedIds),
                title = candidate.title?.takeIf { it.isNotBlank() } ?: recoveredBookTitle(file),
                author = candidate.author?.takeIf { it.isNotBlank() },
                format = format,
                filePath = file.absolutePath,
                fileSize = file.length(),
                addedAt = candidate.addedAt ?: isoUtcTimestamp(file.lastModified()),
                tags = candidate.tags,
            )
        }
        return if (adopted.isEmpty()) base else base + adopted
    }

    /**
     * 按 tag 查已有书架条目（P2-3 下载记录的 zlib tag；task-70 SAF URI/内容指纹 tag 也走这里）。
     * 命中不代表文件还在，调用方仍需自行检查 filePath（缺失时继续复制并由 registerFile 修路径）。
     */
    suspend fun findByTag(tag: String): Book? {
        if (tag.isBlank()) return null
        return mutex.withLock {
            ensureLoadedLocked()
            // task-83：多命中取「最新且文件结构完整」的条目；全坏时返回最新条目供调用方 repoint。
            findNewestUsableBookByTag(committed, tag)
        }
    }

    /** 取不可变候选快照后在锁外校验；仅返回完整条目，不返回用于修复的坏文件。 */
    suspend fun findUsableByTag(tag: String): Book? {
        if (tag.isBlank()) return null
        val candidates = mutex.withLock {
            ensureLoadedLocked()
            committed.filter { tag in it.tags }
        }
        return newestBook(candidates.filter { isUsableImportedEntry(File(it.filePath)) })
    }

    /**
     * 写 API 的「先读」保护：还没 load 时先在锁内读入磁盘索引。
     * 否则 committed 初始为空，第一次 registerFile/remove 会把 books.json 重写成
     * 「空 + 新书」，已导入的其它书从索引消失（文件成孤儿）。
     * 这里只同步磁盘上的原始索引；fixtures 合并仍由 [load] 的 merge 全量负责。
     */
    private fun ensureLoadedLocked() {
        if (loadedOnce) return
        cleanupStaleTmpLocked()
        val read = readIndexLocked()
        throwIfQuarantineFailedLocked(read)
        // D0：旧索引缺省 stableKey 时先 pin；字段确有变化就先成功写回，再提交内存。
        // 写回/身份冲突失败都不 commit，避免 UI 看到无法持久化的身份。
        val pinned = pinBookIdentities(read.books)
        if (pinned != read.books) writeIndexLocked(pinned)
        commitLocked(pinned)
        syncEmptyMarkerLocked(pinned.isEmpty())
        loadedOnce = true
        lastLoadWasRebuilt = read.rebuilt
        // task-108 P2-3：marker-only 不能算「索引真丢」之外的可信空快照，保留补扫资格。
        lastLoadLostIndex = read.rebuilt && (read.snapshotModified == null || read.markerOnly)
        lastRecoveredSnapshotModified = read.snapshotModified ?: 0L
    }

    /** 损坏索引连备份都没留下时，宁可报错也绝不回写覆盖唯一一份原文件。 */
    private fun throwIfQuarantineFailedLocked(read: ReadResult) {
        if (read.quarantineFailed) {
            throw IOException("索引损坏且无法备份原文件，已停止重建（原文件未覆盖）")
        }
    }

    /**
     * 提交内存态（锁内调用，只做内存赋值 + 版本号，不做任何外部回调）。
     * 返回版本号，调用方出锁后用 [dispatchCommitted] 通知 UI。
     */
    private fun commitLocked(books: List<Book>): Long {
        committed = books
        val version = committedVersion + 1L
        committedVersion = version
        return version
    }

    /**
     * 数据锁外回调 UI：此时落盘与内存提交都已完成。并发提交时只把最新版本交给回调，
     * 已被更新提交覆盖的旧版本直接丢弃（否则 UI 可能被旧快照覆盖）；[callbackLock] 串行化
     * 回调执行，保证最终状态一定是最后提交的列表。回调异常吞掉并记日志，不能让写 API 误判失败。
     * onCommitted 约定：不得同步重入本索引的写 API（会等待 callbackLock 而死锁）。
     */
    private fun dispatchCommitted(books: List<Book>, version: Long) {
        synchronized(callbackLock) {
            if (version != committedVersion) return
            try {
                onCommitted?.invoke(books)
            } catch (throwable: Throwable) {
                log("onCommitted callback failed (ignored after commit)", throwable)
            }
        }
    }

    // ------------------------------------------------------------ 文件读写（锁内调用）

    private data class ReadResult(
        val books: List<Book>,
        val corrupted: Boolean,
        /** 损坏但连 .bad 备份都没能落下：调用方必须停止重建，避免覆盖原文件。 */
        val quarantineFailed: Boolean = false,
        /** 索引来自重建（文件缺失/损坏），不是一次正常读取。 */
        val rebuilt: Boolean = false,
        /** 重建时实际选中的快照 mtime；null 表示没有任何可解析的快照（索引真的丢了）。 */
        val snapshotModified: Long? = null,
        /** task-108 P2-3：仅由空书架 marker 恢复，没有解析到真实空快照；不能抑制下载补扫。 */
        val markerOnly: Boolean = false,
    )

    private fun readIndexLocked(): ReadResult {
        val file = indexFile()
        if (!file.exists()) {
            // 上次损坏隔离后没来得及重建（或重建写盘失败）：先按快照 mtime 选最新可解析的备份。
            val snapshot = recoverFromSnapshotLocked()
            return if (snapshot == null) {
                ReadResult(emptyList(), corrupted = false, rebuilt = true)
            } else {
                ReadResult(
                    snapshot.books,
                    corrupted = true,
                    rebuilt = true,
                    snapshotModified = snapshot.modified,
                    markerOnly = snapshot.markerOnly,
                )
            }
        }
        val text = try {
            file.readText()
        } catch (throwable: Throwable) {
            // 读失败也按损坏处理：绝不把「读不出来」的索引直接当成空索引覆盖掉（用户的书不能丢）。
            log("read index failed path=" + file.absolutePath + ", keep .bad and rebuild", throwable)
            return corruptedReadResultLocked(quarantineCorruptLocked(file))
        }
        return try {
            ReadResult(codec.decode(text), corrupted = false)
        } catch (throwable: Throwable) {
            log("index parse failed path=" + file.absolutePath + ", keep .bad and rebuild", throwable)
            corruptedReadResultLocked(quarantineCorruptLocked(file))
        }
    }

    /**
     * 损坏索引的收尾：隔离失败必须停止重建（原文件还在，不能覆盖唯一一份数据）；
     * 隔离成功后先尝试从历史 .bad 备份恢复条目（读失败类损坏的原内容可能仍可解析），
     * 恢复不了才交给空索引重建 + LibraryStore 冷启文件扫描兜底。
     */
    private fun corruptedReadResultLocked(quarantined: Boolean): ReadResult {
        if (!quarantined) {
            return ReadResult(emptyList(), corrupted = true, quarantineFailed = true, rebuilt = true)
        }
        val snapshot = recoverFromSnapshotLocked()
        if (snapshot != null) {
            return ReadResult(
                snapshot.books,
                corrupted = true,
                rebuilt = true,
                snapshotModified = snapshot.modified,
                markerOnly = snapshot.markerOnly,
            )
        }
        return ReadResult(emptyList(), corrupted = true, rebuilt = true)
    }

    /** 从备份恢复出来的一份索引快照。 */
    private data class SnapshotRecovery(
        val books: List<Book>,
        val source: String,
        val modified: Long,
        /** true = 只有空书架 marker 证据，没有任何真实空快照；见 task-108 P2-3。 */
        val markerOnly: Boolean = false,
    )

    /**
     * P1 task-63：统一按「快照文件 mtime 从新到旧」选恢复源，而不是固定 .bad → bak1 → bak2。
     * - 损坏现场 .bad 的 mtime 来自被隔离的原文件；陈旧 .bad 不再压过更新的 bak1，避免复活已删书；
     * - 允许最新快照是空书架（用户确实删光了书时不能拿旧的非空快照复活）；
     * - 解析不了的快照（截断/0 字节）跳过，继续看下一旧的有效快照；
     * - 只读，不移动/删除任何快照（保留损坏现场）。
     */
    private data class SnapshotCandidate(
        val file: File,
        val books: List<Book>,
        val modified: Long,
        val future: Boolean,
    )

    private fun recoverFromSnapshotLocked(): SnapshotRecovery? {
        val current = now()
        val candidates = dir.listFiles().orEmpty()
            .filter { it.isFile && isIndexSnapshotName(it.name) }
            .mapNotNull { file -> snapshotCandidate(file, current) }
            .sortedWith(
                // 未来 mtime 视为可疑：排在所有正常时间快照之后；只有它是唯一候选时才用它。
                compareByDescending<SnapshotCandidate> { !it.future }
                    .thenByDescending { it.modified }
                    .thenBy { snapshotPriority(it.file) },
            )
        val markerTime = readEmptyMarkerTimeLocked()
        var staleByEmptyMarker = false
        for (candidate in candidates) {
            // task-108 P2-2：未来 mtime 快照被钳成 current 后可能大于旧 marker，从而绕过 marker
            // 复活删前旧数据。有 marker 时未来快照一律不可信，跳过并保留 marker-only 判定。
            if (markerTime != null && candidate.future) {
                staleByEmptyMarker = true
                log("skip future snapshot while empty marker exists " + candidate.file.name, null)
                continue
            }
            // task-98 P1-1 / task-108 P2-2：marker 是最近一次「空书架提交」的证据。明显早于 marker
            // （超过与空快照一致的 2s 容差）的非空快照属于删前旧数据，即使它是唯一可解析的快照也不能恢复；
            // 否则删光书后 main 损坏会把旧书复活。同毫秒/时钟回拨 2s 内的合法新快照不受影响。
            if (markerTime != null && candidate.books.isNotEmpty()) {
                val stale = candidate.modified == Long.MIN_VALUE ||
                    markerTime - candidate.modified > EMPTY_MARKER_TOLERANCE_MS
                if (stale) {
                    staleByEmptyMarker = true
                    log("skip snapshot older than empty marker " + candidate.file.name, null)
                    continue
                }
            }
            if (candidate.books.isEmpty() && !isTrustedEmptySnapshotLocked(candidate, candidates, markerTime)) {
                log("skip empty index snapshot " + candidate.file.name + " (no fresh empty marker)", null)
                continue
            }
            val label = if (candidate.file.name.endsWith(BAD_SUFFIX)) ".bad" else candidate.file.name
            log("index recovered from " + label + " backup entries=" + candidate.books.size, null)
            return SnapshotRecovery(candidate.books, candidate.file.name, candidate.modified)
        }
        if (staleByEmptyMarker && markerTime != null) {
            // 所有可恢复快照都被 marker 判为删前旧数据：空书架是当前状态，但这里只有 marker 证据，
            // 没有解析到真实空快照。marker 可能来自「未提交的删除」或删除失败残留（task-108 P2-1/P2-3），
            // 因此标记 markerOnly，让 LibraryStore 保留下载补扫资格（按 markerTime 有界）。
            log("index recovered from empty marker (all snapshots older than marker)", null)
            return SnapshotRecovery(emptyList(), EMPTY_MARKER_NAME, markerTime, markerOnly = true)
        }
        return null
    }

    private fun snapshotCandidate(file: File, current: Long): SnapshotCandidate? {
        val books = runCatching { codec.decode(file.readText()) }.getOrNull() ?: return null
        val raw = file.lastModified()
        val future = raw > current + SNAPSHOT_FUTURE_TOLERANCE_MS
        if (raw <= 0L) log("index snapshot has zero mtime " + file.name, null)
        if (future) log("index snapshot mtime in future, deprioritized " + file.name, null)
        val modified = when {
            raw <= 0L -> Long.MIN_VALUE
            future -> current
            else -> raw
        }
        return SnapshotCandidate(file, books, modified, future)
    }

    /** task-81：同 mtime 时优先 bak1（最近一次成功提交），其次 bak2，最后 .bad 损坏现场。 */
    private fun snapshotPriority(file: File): Int = when (file.name) {
        BAK1_NAME -> 0
        BAK2_NAME -> 1
        else -> 2
    }

    /**
     * task-81：空快照必须有“空书架提交证据”才信任。
     * - 有标记：标记时间不早于候选 mtime（容差 2s）；
     * - 无标记：仅当所有可解析快照都为空（迁移场景）才信任；否则回退旧非空快照。
     */
    private fun isTrustedEmptySnapshotLocked(
        candidate: SnapshotCandidate,
        all: List<SnapshotCandidate>,
        markerTime: Long?,
    ): Boolean {
        if (markerTime != null) {
            if (candidate.modified == Long.MIN_VALUE) return false
            return markerTime >= candidate.modified - EMPTY_MARKER_TOLERANCE_MS
        }
        return all.none { it.books.isNotEmpty() }
    }

    /** books.json.bad(含时间戳版) / books.json.bak1 / books.json.bak2 都是候选快照。 */
    private fun isIndexSnapshotName(name: String): Boolean =
        name == BAK1_NAME || name == BAK2_NAME ||
            (name.startsWith(INDEX_FILE_NAME + ".") && name.endsWith(BAD_SUFFIX))

    /**
     * 损坏索引留 .bad 备份后再重建，返回是否已安全备份。
     * - 旧 .bad 不再删除，默认名被占用时改用带时间戳的新备份名，保留全部损坏现场；
     * - 改名失败才退回复制，且只有备份长度与原文件一致后才删原文件；
     * - 返回 false 表示备份没成功，调用方据此停止重建（原文件保持不动）。
     */
    private fun quarantineCorruptLocked(file: File): Boolean {
        val backup = nextBadFileLocked()
        if (runCatching { file.renameTo(backup) }.getOrDefault(false)) return true
        return runCatching {
            file.copyTo(backup, overwrite = false)
            if (backup.length() == file.length()) {
                file.delete()
                true
            } else {
                runCatching { backup.delete() }
                false
            }
        }.onFailure {
            runCatching { backup.delete() }
            log("quarantine corrupt index failed path=" + file.absolutePath, it)
        }.getOrDefault(false)
    }

    /** 旧 .bad 保留：默认名被占用时用时间戳（同一毫秒再加序号）。 */
    private fun nextBadFileLocked(): File {
        val plain = File(dir, INDEX_FILE_NAME + ".bad")
        if (!plain.exists()) return plain
        val stamp = now().toString()
        var candidate = File(dir, INDEX_FILE_NAME + "." + stamp + ".bad")
        var suffix = 2
        while (candidate.exists()) {
            candidate = File(dir, INDEX_FILE_NAME + "." + stamp + "-" + suffix + ".bad")
            suffix += 1
        }
        return candidate
    }

    private fun writeIndexLocked(books: List<Book>) {
        dir.mkdirs()
        val payload = codec.encode(books)
        // task-98 P1-1：空书架提交必须先把 marker 落盘（fsync），再写空 main/备份。
        // 这样任何「main 空 + bak 仍是删前旧数据」的崩溃窗口里 marker 都已存在，恢复时能据此否决旧快照；
        // marker 写失败直接抛（写 API 返回失败），宁可不删也不能留下无法证明的空索引。
        if (books.isEmpty()) {
            writePayloadLocked(File(dir, EMPTY_MARKER_NAME), now().toString())
        }
        writePayloadLocked(indexFile(), payload)
        // P2-1：A/B 轮换备份 = 本次成功提交（bak1）与上一次（bak2）。
        // 主索引被删除/损坏时优先恢复备份，避免「索引没了 = 默认下载目录的书永久丢条目」。
        writeLastGoodBackupLocked(payload)
        // 非空提交必须删掉空证据；空提交的 marker 已在写 main 之前落盘，不再重写（避免 marker 晚于快照的窗口）。
        if (books.isNotEmpty()) syncEmptyMarkerLocked(false)
    }

    /** task-81：空快照证据。只在本次提交确实是空书架时写；非空提交必须删除。 */
    private fun syncEmptyMarkerLocked(empty: Boolean) {
        if (empty) {
            runCatching {
                val marker = File(dir, EMPTY_MARKER_NAME)
                dir.mkdirs()
                writePayloadLocked(marker, now().toString())
            }.onFailure { log("write empty index marker failed", it) }
            return
        }
        deleteEmptyMarkerLocked()
    }

    /**
     * task-108 P2-4：非空提交删除空书架 marker。删除失败会静默留下旧证据，后续 main 损坏时
     * 可能把新快照误判成删前数据；这里有限次重试并记录失败日志（不因 marker 残留让本次写失败）。
     */
    private fun deleteEmptyMarkerLocked() {
        val marker = File(dir, EMPTY_MARKER_NAME)
        if (!marker.exists()) return
        repeat(EMPTY_MARKER_DELETE_ATTEMPTS) {
            runCatching { marker.delete() }
            if (!marker.exists()) return
        }
        log("delete empty index marker failed after " + EMPTY_MARKER_DELETE_ATTEMPTS + " attempts path=" + marker.absolutePath, null)
    }

    /**
     * task-108 P2-2：marker 时间必须可解析、为正，且不能明显来自未来；非法/未来 marker 会永久压制
     * 所有非空快照，宁可当作没有证据，也不让它否决真实数据。
     */
    private fun readEmptyMarkerTimeLocked(): Long? = runCatching {
        val marker = File(dir, EMPTY_MARKER_NAME)
        if (!marker.isFile) return@runCatching null
        val parsed = marker.readText().trim().toLongOrNull()
        if (parsed == null || parsed <= 0L) {
            log("ignore invalid empty index marker content", null)
            return@runCatching null
        }
        val current = now()
        if (parsed > current + SNAPSHOT_FUTURE_TOLERANCE_MS) {
            log("ignore future empty index marker time=" + parsed + " now=" + current, null)
            return@runCatching null
        }
        parsed
    }.getOrNull()

    /** 唯一临时名 + fsync + rename：同目录 rename 原子，读者只会看到旧/新的完整文件。 */
    private fun writePayloadLocked(target: File, payload: String) {
        val tmp = File(dir, target.name + "." + UUID.randomUUID() + TMP_SUFFIX)
        try {
            FileOutputStream(tmp).use { output ->
                output.write(payload.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) {
                    // 个别文件系统不支持 rename 覆盖：最后退回直写（此时已无并发写者，锁内串行）。
                    target.writeText(payload)
                    tmp.delete()
                }
            }
        } catch (throwable: Throwable) {
            runCatching { tmp.delete() }
            throw throwable
        }
    }

    /** 备份是 best-effort：主索引已写成功，备份失败只记日志，不能让写 API 误报失败。 */
    private fun writeLastGoodBackupLocked(payload: String) {
        runCatching {
            val bak1 = File(dir, BAK1_NAME)
            val bak2 = File(dir, BAK2_NAME)
            if (bak1.isFile) {
                bak2.delete()
                if (!bak1.renameTo(bak2)) {
                    bak1.copyTo(bak2, overwrite = true)
                    bak1.delete()
                }
            }
            writePayloadLocked(bak1, payload)
        }.onFailure { log("write index backup failed", it) }
    }

    /** 上次进程被杀留下的唯一临时文件：加载时（锁内）清掉，避免越积越多。 */
    private fun cleanupStaleTmpLocked() {
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith(INDEX_FILE_NAME + ".") && file.name.endsWith(TMP_SUFFIX)) {
                runCatching { file.delete() }
            }
        }
    }
}

// -------------------------------------------------------------------- 纯函数工具

internal fun pathKey(path: String): String = runCatching { File(path).absolutePath }.getOrDefault(path)

/** 时间戳 id + 冲突时 +1（比 maxOfOrNull+1 更抗「fixture 重新出现」导致的重复）。 */
internal fun freshBookId(used: MutableSet<Long>): Long {
    var candidate = System.currentTimeMillis()
    while (!used.add(candidate)) candidate += 1L
    return candidate
}

/**
 * 登记书籍时的格式判定：扩展名优先，扩展名给不出结论才看内容。
 *
 * 内容兜底不是可选项。SAF 有时根本给不出扩展名（DISPLAY_NAME 是「未命名」或纯数字），这类文件
 * 复制进书架时只能补成 .bin，只按扩展名判就会被打成 [BookFormat.Unsupported] ——
 * 一本完全正常的 TXT 在书架上变成「暂不支持」，这正是本轮要修的缺陷。改了后缀的 .mobi /
 * .docx 也顺带能被救回来。
 *
 * 兜底顺序按「误判代价」排：先认绝不可能同时是文本的媒体签名，再按 Kindle、PDF、zip 容器
 * （开包看结构）、FB2、HTML 依次判，最后才落到纯文本 —— 纯文本的判据最松（前 8 KiB 无 NUL），
 * 放在前面会把什么二进制都吃掉。
 */
internal fun detectBookFormat(file: File): BookFormat {
    formatByExtension(file.extension)?.let { return it }
    val header = runCatching {
        file.inputStream().use { input -> ByteArray(8).also { input.read(it) } }
    }.getOrNull() ?: return BookFormat.Unsupported
    if (libraryStartsWith(header, 0x25, 0x50, 0x44, 0x46)) return BookFormat.Pdf
    if (libraryIsRar(header)) return BookFormat.Cbr
    if (looksLikeMobi(file)) return BookFormat.Mobi
    if (libraryLooksLikeMediaBinary(header)) return BookFormat.Unsupported
    if (libraryStartsWith(header, 0x50, 0x4B)) {
        return libraryZipBookFormat(file) ?: BookFormat.Unsupported
    }
    if (looksLikeFb2(file)) return BookFormat.Fb2
    if (looksLikeHtml(file)) return BookFormat.Html
    if (looksLikePlainText(file)) return BookFormat.Text
    return BookFormat.Unsupported
}

/**
 * 已知的图片/音频/视频签名：命中就不该再往文本兜底。
 *
 * 纯文本判据只看「前 8 KiB 有没有 NUL」，而 JPEG / PNG / MP3 的头几 KiB 里经常一个 0x00 都没有；
 * 少了这道闸，一张没有扩展名的封面图会被登记成一本书，打开是一屏乱码。
 */
private fun libraryLooksLikeMediaBinary(header: ByteArray): Boolean =
    libraryStartsWith(header, 0xFF, 0xD8, 0xFF) || // JPEG
        libraryStartsWith(header, 0x89, 0x50, 0x4E, 0x47) || // PNG
        libraryStartsWith(header, 0x47, 0x49, 0x46, 0x38) || // GIF8
        libraryStartsWith(header, 0x42, 0x4D) || // BMP
        libraryStartsWith(header, 0x52, 0x49, 0x46, 0x46) || // RIFF（wav / webp / avi）
        libraryStartsWith(header, 0x49, 0x44, 0x33) || // ID3（mp3）
        libraryStartsWith(header, 0x4F, 0x67, 0x67, 0x53) || // OggS
        libraryStartsWith(header, 0x66, 0x4C, 0x61, 0x43) || // fLaC
        libraryStartsWith(header, 0x37, 0x7A, 0xBC, 0xAF) // 7z

/** 漫画包里认的页图片后缀；判断「这个 zip 是不是一包图」用。 */
private val COMIC_IMAGE_SUFFIXES =
    listOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".avif")

/**
 * 扩展名给不出结论的 zip：开包按内部结构认。
 *
 * 三种书共用 zip 容器，判据都便宜：DOCX 必有 word/document.xml，EPUB 必有 META-INF/container.xml，
 * CBZ 则是「前两者都没有、但装的基本都是图片」。都不像时退回 EPUB —— 保持旧行为，
 * 下载残包改错后缀的历史数据仍按 EPUB 处理，由完整性校验负责拦下。
 */
private fun libraryZipBookFormat(file: File): BookFormat? = runCatching {
    ZipFile(file).use { zip ->
        val names = zip.entries().asSequence().map { it.name }.toList()
        val hasDocx = names.any { it == "word/document.xml" }
        val hasEpub = names.any { it == "META-INF/container.xml" }
        val images = names.count { name ->
            val lower = name.lowercase(Locale.US)
            COMIC_IMAGE_SUFFIXES.any { lower.endsWith(it) }
        }
        when {
            hasDocx -> BookFormat.Docx
            hasEpub -> BookFormat.Epub
            // 允许夹一个 mimetype / ComicInfo.xml 之类的非图片条目。
            images > 0 && images >= names.size - 1 -> BookFormat.Cbz
            else -> BookFormat.Epub
        }
    }
}.getOrNull()

/**
 * 复制时只能补 .bin 的文件（原名没扩展名、MIME 也不认识）落地后按内容改名成真扩展名。
 *
 * 冷启孤儿扫描按扩展名白名单认书：留着 .bin 的话，索引一旦丢失，这本完全正常的 TXT 就再也
 * 扫不回来。只在内容能认出格式时改名；改名失败就保留 .bin，不影响阅读。
 */
internal fun retargetUnknownExtension(file: File, format: BookFormat): File {
    if (format != BookFormat.Unsupported || !file.isFile) return file
    val sniffed = detectBookFormat(file)
    if (sniffed == BookFormat.Unsupported) return file
    val renamed = File(file.parentFile, file.nameWithoutExtension + "." + sanitizeCopyExtension("", sniffed))
    return if (renamed != file && file.renameTo(renamed)) renamed else file
}

private const val TAG = "PBLibrary"
private const val PERF_TAG = "PBPERF"
private const val INDEX_FILE_NAME = "books.json"
private const val TMP_SUFFIX = ".tmp"
private const val INDEX_VERSION = 1
private const val LIBRARY_DIR_NAME = "_pb_files"
private const val DOWNLOAD_TAG = "zlib-download"
private const val RECOVERED_TAG = "recovered"
private const val BAD_SUFFIX = ".bad"
private const val BAK1_NAME = "books.json.bak1"
private const val BAK2_NAME = "books.json.bak2"
private const val EMPTY_MARKER_NAME = "books.json.empty"
private const val EMPTY_MARKER_TOLERANCE_MS = 2_000L
private const val EMPTY_MARKER_DELETE_ATTEMPTS = 3
private const val SNAPSHOT_FUTURE_TOLERANCE_MS = 5 * 60_000L
private const val MAX_DELETED_FILE_TOMBSTONES = 200
private const val MISSING_TAG = "missing"
private const val DOWNLOAD_HISTORY_FILE_NAME = "zlib_downloads.json"

/**
 * r3 D1-D3：从「本次删掉的 UI id」和「仍存活的 UI id」各自的 stableKey 解析结果里，
 * 选出真正可以从 SQLite 删掉的数据库 id。
 *
 * 输入只接受 [CatalogSync.resolveBookIds] 产出的 uiId → dbId 精确映射：
 * - 解析不到 dbId 的 removed（DB 里没有这个 stable_key、或身份尚未 pin）→ 什么都不删，宁可残留；
 * - 同一 dbId 仍被任一 surviving UI id 引用（同 stable_key 的别名/双条）→ 整行保留；
 * - 不做 filePath / legacyId / contentHash 推断，也不做合并或 rekey。
 *
 * 纯函数，便于 JVM 直接锁住「存活别名保护」这条语义。
 */
internal fun selectRemovedDatabaseIds(
    removedIds: Collection<Long>,
    remainingIds: Collection<Long>,
    uiToDatabaseId: Map<Long, Long>,
): Set<Long> {
    val removedDatabaseIds = removedIds.mapNotNullTo(HashSet()) { uiToDatabaseId[it] }
    if (removedDatabaseIds.isEmpty()) return emptySet()
    val survivingDatabaseIds = remainingIds.mapNotNullTo(HashSet()) { uiToDatabaseId[it] }
    return removedDatabaseIds - survivingDatabaseIds
}

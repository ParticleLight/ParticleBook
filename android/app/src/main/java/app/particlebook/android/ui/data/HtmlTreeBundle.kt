@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package app.particlebook.android.ui.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.Properties
import java.util.UUID
import kotlin.coroutines.coroutineContext

/**
 * task-95：HTML 目录包的纯 JVM 复制/发布契约。
 *
 * 这里不依赖 Android SAF 类型；SafHtmlTreeSource 只负责把已授权 tree 变成
 * HtmlTreeSource。调用方拿到 HtmlTreeBundle 后还没写索引，失败/取消由调用方
 * 决定是否保留已完整发布的包。
 */
internal data class HtmlTreeEntry(
    val documentId: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long? = null,
)

internal interface HtmlTreeSource {
    val rootId: String
    fun children(documentId: String): List<HtmlTreeEntry>
    fun open(documentId: String): InputStream
}

/**
 * task-97：可注入的被动取消信号。
 *
 * [HtmlTreeSource.children] / [HtmlTreeSource.open] 是同步阻塞调用，协程的
 * `ensureActive()` 在阻塞期间根本得不到执行。调用方把一个由 UI/协程取消驱动的
 * 信号传给 [copyHtmlTree]（生产环境同时传给 SafHtmlTreeSource，让它把信号转成
 * provider 的 CancellationSignal），阻塞前后与读取期间都能观察到取消。
 *
 * 约定：这里只承诺「可观察 + 尽力中止」，不假装能打断任意 provider。
 */
internal interface HtmlTreeCancellationSignal {
    val isCancelled: Boolean

    /** 已取消则抛 [HtmlTreeImportCancelledException]；未取消直接返回。 */
    fun throwIfCancelled()

    /**
     * 注册取消回调；返回幂等的注销函数。正常完成/异常退出时调用方必须注销。
     * 注册时已取消则立即回调一次，并返回空注销函数。
     */
    fun onCancel(listener: () -> Unit): () -> Unit

    companion object {
        /** 默认信号：永不取消；既有调用方语义保持不变。 */
        val NONE: HtmlTreeCancellationSignal = object : HtmlTreeCancellationSignal {
            override val isCancelled: Boolean get() = false

            override fun throwIfCancelled() = Unit

            override fun onCancel(listener: () -> Unit): () -> Unit = {}
        }
    }
}

/**
 * 用户取消（不是失败）。继承 [CancellationException]，让协程把它当取消处理：
 * UI 复位忙碌态、不显示「读取失败」。
 */
internal class HtmlTreeImportCancelledException(
    message: String = "html directory import cancelled",
) : CancellationException(message)

/**
 * 可被主动取消的信号。[copyHtmlTree] 在自身协程被取消时调用 [cancel]，从而让
 * 生产侧的 provider CancellationSignal 立刻中止正在阻塞的 query。
 */
internal interface HtmlTreeCancellableSignal : HtmlTreeCancellationSignal {
    fun cancel()
}

/**
 * 线程安全、可主动取消的信号实现；[cancel] 幂等，监听器各自最多回调一次。
 * 正常完成时调用方只需注销监听器，不需要 [cancel]，因此不会误伤后续操作。
 */
internal class HtmlTreeCancellationController : HtmlTreeCancellableSignal {
    // cancelled 与监听器表在同一把锁内变更，保证「注册」与「取消」之间没有丢失窗口：
    // 要么注册先发生（取消时的快照必然包含它），要么注册看到已取消并立即回调。
    private val listeners = ArrayList<() -> Unit>()

    @Volatile
    private var cancelled = false

    override val isCancelled: Boolean get() = cancelled

    override fun throwIfCancelled() {
        if (cancelled) throw HtmlTreeImportCancelledException()
    }

    override fun onCancel(listener: () -> Unit): () -> Unit {
        val alreadyCancelled = synchronized(listeners) {
            if (cancelled) {
                true
            } else {
                listeners += listener
                false
            }
        }
        if (alreadyCancelled) {
            runCatching { listener() }
            return {}
        }
        return { synchronized(listeners) { listeners -= listener } }
    }

    override fun cancel() {
        val snapshot = synchronized(listeners) {
            if (cancelled) return
            cancelled = true
            val pending = ArrayList(listeners)
            listeners.clear()
            pending
        }
        snapshot.forEach { listener -> runCatching { listener() } }
    }
}

/**
 * 给任意 [HtmlTreeSource] 加取消检查，不改 [HtmlTreeSource] 的既有签名：
 *
 * - children：调用前后各查一次；query 阻塞返回后立刻发现取消，不再往下建 stage；
 * - open：调用前查一次，流建立后立刻再查一次，已取消就关掉这条流并抛取消；
 * - 读取期间每次 read 前查一次：即使只取消信号、不取消协程，复制也会中止。
 */
internal class CancellationGuardedHtmlTreeSource(
    private val delegate: HtmlTreeSource,
    private val cancellation: HtmlTreeCancellationSignal,
) : HtmlTreeSource {

    override val rootId: String get() = delegate.rootId

    override fun children(documentId: String): List<HtmlTreeEntry> {
        cancellation.throwIfCancelled()
        val children = delegate.children(documentId)
        cancellation.throwIfCancelled()
        return children
    }

    override fun open(documentId: String): InputStream {
        cancellation.throwIfCancelled()
        val stream = delegate.open(documentId)
        if (cancellation.isCancelled) {
            runCatching { stream.close() }
            throw HtmlTreeImportCancelledException()
        }
        return CancellationAwareInputStream(stream, cancellation)
    }
}

private class CancellationAwareInputStream(
    private val delegate: InputStream,
    private val cancellation: HtmlTreeCancellationSignal,
) : InputStream() {

    override fun read(): Int {
        cancellation.throwIfCancelled()
        return delegate.read()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        cancellation.throwIfCancelled()
        return delegate.read(buffer, offset, length)
    }

    override fun skip(byteCount: Long): Long {
        cancellation.throwIfCancelled()
        return delegate.skip(byteCount)
    }

    override fun available(): Int = delegate.available()

    override fun close() = delegate.close()
}

internal data class HtmlImportLimits(
    val maxEntries: Int = 1024,
    val maxTotalBytes: Long = 64L * 1024L * 1024L,
    val maxDepth: Int = 8,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxTotalBytes >= 0L) { "maxTotalBytes must not be negative" }
        require(maxDepth > 0) { "maxDepth must be positive" }
    }
}

internal data class HtmlBundleMetadata(
    val entryName: String,
    val sourceTag: String,
    val fingerprintTag: String,
)

internal data class HtmlTreeBundle(
    val root: File,
    val entryFile: File,
    val metadata: HtmlBundleMetadata,
    val totalBytes: Long,
    val fileCount: Int,
)

/** 目录包内容校验三态：释放/隔离旧副本前必须区分「确认内容不符」与「读不出来」。 */
internal enum class HtmlBundleIntegrity {
    /** 实际整树指纹与清单一致。 */
    COMPLETE,

    /** 清单合法，但能确定内容与清单不符（缺图/多文件/大小或 SHA 不符/入口缺失等）。 */
    CORRUPT,

    /** 清单不合法、读不出、权限/IO 异常：不能据此判定内容好坏，一律保留。 */
    UNKNOWN,
}

internal object HtmlBundleManifest {
    const val FILE_NAME: String = ".pb-html-bundle.properties"

    private const val MAX_MANIFEST_BYTES = 4096
    private const val VERSION = "1"
    private val REQUIRED_KEYS = setOf("version", "entry", "sourceTag", "fingerprintTag")
    private val SOURCE_TAG = Regex("^saf-uri:[0-9a-f]{64}$")
    private val FINGERPRINT_TAG = Regex("^fp:[0-9]+-[0-9a-f]{64}$")

    /**
     * 只严格解析 marker；不要求 entry 文件仍存在。
     * 这样入口被用户移除后，仍可按 marker 释放目录；完整性由 matchesContents 另验。
     */
    fun read(root: File): HtmlBundleMetadata? = runCatching { readUnchecked(root) }.getOrNull()

    /**
     * URI 快路径专用：按磁盘上的实际文件重算 total/SHA，和 marker 的 fingerprintTag 比较。
     * 入口必须仍是真实 regular file；marker 排除在内容记录外；有界、拒 symlink/越界。
     */
    internal fun matchesContents(root: File): Boolean =
        classifyContents(root) == HtmlBundleIntegrity.COMPLETE

    /**
     * task-96/F4：内容校验三态，供「旧包坏 → 新包好」时安全释放旧树使用。
     *
     * - 清单不合法、读不出、权限/IO 异常：UNKNOWN，调用方一律保留；
     * - 清单合法且能确定内容不符（缺图/多文件/大小或 SHA 不符/入口缺失、树内 symlink、越界路径、
     *   嵌套 marker、非常规文件、超出上限）：CORRUPT；
     * - 实际指纹与清单一致：COMPLETE。
     *
     * 清单只读一次、整树只哈希一遍；[matchesContents] 复用本函数，不重复读盘。
     */
    internal fun classifyContents(root: File): HtmlBundleIntegrity {
        if (!root.isDirectory) return HtmlBundleIntegrity.UNKNOWN
        if (Files.isSymbolicLink(root.toPath())) return HtmlBundleIntegrity.UNKNOWN
        val metadata = try {
            readUnchecked(root)
        } catch (error: Exception) {
            return HtmlBundleIntegrity.UNKNOWN
        }
        return try {
            verifyContentsUnchecked(root, metadata)
            HtmlBundleIntegrity.COMPLETE
        } catch (mismatch: HtmlBundleContentMismatch) {
            HtmlBundleIntegrity.CORRUPT
        } catch (error: Exception) {
            HtmlBundleIntegrity.UNKNOWN
        }
    }

    private fun readUnchecked(root: File): HtmlBundleMetadata {
        if (!root.isDirectory) throw IOException("bundle root is not a directory")
        val marker = File(root, FILE_NAME)
        if (!marker.isFile) throw IOException("manifest missing")
        val markerBytes = readManifestBytes(marker)
        val properties = Properties()
        InputStreamReader(ByteArrayInputStream(markerBytes), Charsets.UTF_8).use { reader ->
            properties.load(reader)
        }
        if (properties.size != REQUIRED_KEYS.size ||
            !properties.stringPropertyNames().containsAll(REQUIRED_KEYS)
        ) {
            throw IOException("manifest keys are not exact")
        }
        if (properties.getProperty("version") != VERSION) throw IOException("manifest version")
        val entryName = properties.getProperty("entry") ?: throw IOException("manifest entry")
        val sourceTag = properties.getProperty("sourceTag") ?: throw IOException("manifest sourceTag")
        val fingerprintTag = properties.getProperty("fingerprintTag")
            ?: throw IOException("manifest fingerprintTag")
        if (!isValidEntryName(entryName)) throw IOException("manifest entryName")
        if (!SOURCE_TAG.matches(sourceTag)) throw IOException("manifest sourceTag")
        if (!FINGERPRINT_TAG.matches(fingerprintTag)) throw IOException("manifest fingerprintTag")
        val entryFile = File(root, entryName)
        val rootCanonical = root.canonicalFile
        val entryCanonical = entryFile.canonicalFile
        if (entryCanonical.parentFile != rootCanonical) throw IOException("manifest entry escapes")
        return HtmlBundleMetadata(entryName, sourceTag, fingerprintTag)
    }

    private fun readManifestBytes(marker: File): ByteArray {
        if (marker.length() > MAX_MANIFEST_BYTES) throw IOException("manifest too large")
        val output = ByteArrayOutputStream()
        FileInputStream(marker).use { input ->
            val buffer = ByteArray(1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_MANIFEST_BYTES) throw IOException("manifest too large")
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray()
    }

    /** 确定性内容不符：指纹在机械上不可能与清单一致，可据此判 CORRUPT。 */
    private class HtmlBundleContentMismatch(message: String) : IOException(message)

    /**
     * 清单已合法的前提下核对整树。
     *
     * 确定性不符抛 [HtmlBundleContentMismatch]（可判 CORRUPT）；列目录/读文件失败等
     * 无法判定的情况抛普通 IOException，由 [classifyContents] 判 UNKNOWN，绝不据此删数据。
     */
    private fun verifyContentsUnchecked(root: File, metadata: HtmlBundleMetadata) {
        val entryFile = File(root, metadata.entryName)
        if (!isDirectRegularFile(root, entryFile)) {
            throw HtmlBundleContentMismatch("bundle entry is missing: " + metadata.entryName)
        }

        val limits = HtmlImportLimits()
        val records = ArrayList<TreeFileRecord>()
        var entries = 0
        var totalBytes = 0L
        val rootCanonical = root.canonicalFile

        fun walkDirectory(directory: File, depth: Int): Unit {
            val children = directory.listFiles() ?: throw IOException("cannot list bundle")
            for (child in children) {
                val childPath = child.toPath()
                if (Files.isSymbolicLink(childPath)) {
                    throw HtmlBundleContentMismatch("bundle contains symlink")
                }
                if (child.canonicalFile.parentFile != directory.canonicalFile) {
                    throw HtmlBundleContentMismatch("bundle path escapes")
                }
                if (child.name.equals(FILE_NAME, ignoreCase = true)) {
                    if (directory == root) continue
                    throw HtmlBundleContentMismatch("nested bundle marker")
                }
                val childDepth = depth + 1
                if (childDepth > limits.maxDepth) {
                    throw HtmlBundleContentMismatch("bundle exceeds maxDepth")
                }
                entries += 1
                if (entries > limits.maxEntries) {
                    throw HtmlBundleContentMismatch("bundle exceeds maxEntries")
                }
                if (child.isDirectory) {
                    walkDirectory(child, childDepth)
                } else if (child.isFile) {
                    val remaining = limits.maxTotalBytes - totalBytes
                    if (remaining < 0L || child.length() > remaining) {
                        throw HtmlBundleContentMismatch("bundle exceeds maxTotalBytes")
                    }
                    val relativePath = rootCanonical.toPath()
                        .relativize(child.canonicalFile.toPath())
                        .toString()
                        .replace(File.separatorChar, '/')
                    val record = hashFile(relativePath, child, remaining)
                    totalBytes += record.bytes
                    records += record
                } else {
                    throw HtmlBundleContentMismatch("bundle contains non-file")
                }
            }
        }

        walkDirectory(root, 0)
        val actual = fingerprintTag(metadata.entryName, records, totalBytes)
        if (actual != metadata.fingerprintTag) {
            throw HtmlBundleContentMismatch("bundle fingerprint mismatch")
        }
    }

    private fun isDirectRegularFile(root: File, file: File): Boolean {
        if (!file.isFile) return false
        if (Files.isSymbolicLink(file.toPath())) return false
        return file.canonicalFile.parentFile == root.canonicalFile
    }
}

/** 目录树身份 tag；入口是 tree 根的直接子文档，必须带上入口 docId。 */
internal fun htmlTreeSourceTag(treeUri: String, entryDocumentId: String): String {
    require(treeUri.isNotBlank()) { "treeUri must not be blank" }
    require(entryDocumentId.isNotBlank()) { "entryDocumentId must not be blank" }
    return safUriTag("html-tree-v1\u0000" + treeUri + "\u0000" + entryDocumentId)
}

/**
 * 复制整棵已授权子树并发布为 HtmlTreeBundle。
 *
 * - source 只读；本函数不会删除/修改源树。
 * - 只有完整 stage、清单写入并 fsync 后才 rename；返回的目录已完整但尚未登记 index。
 * - 任何失败/取消只清本次 stage；只有本函数成功 rename 后才拥有 final 的清理权。
 * - cancellation 覆盖 query/open 的阻塞边界；协程取消时会同时取消可取消的信号，
 *   让 provider 的 CancellationSignal 有机会真正中止阻塞调用。
 */
internal suspend fun copyHtmlTree(
    source: HtmlTreeSource,
    entry: HtmlTreeEntry,
    libraryDir: File,
    sourceTag: String,
    limits: HtmlImportLimits = HtmlImportLimits(),
    cancellation: HtmlTreeCancellationSignal = HtmlTreeCancellationSignal.NONE,
): HtmlTreeBundle {
    require(libraryDir.isDirectory) { "libraryDir must be a directory" }
    require(sourceTag.matches(Regex("^saf-uri:[0-9a-f]{64}$"))) {
        "sourceTag must be saf-uri:<sha256>"
    }
    // 校验（classifyContents）用默认策略限额判定「内容是否可信」；发布侧只允许收紧。
    // 放宽配额会造出必被判定为 CORRUPT 的包，进而在释放/隔离路径上被当成坏文件丢掉。
    val policyLimits = HtmlImportLimits()
    require(limits.maxEntries <= policyLimits.maxEntries) { "maxEntries must not exceed policy" }
    require(limits.maxDepth <= policyLimits.maxDepth) { "maxDepth must not exceed policy" }
    require(limits.maxTotalBytes <= policyLimits.maxTotalBytes) {
        "maxTotalBytes must not exceed policy"
    }
    validateEntry(entry)
    val bundleId = UUID.randomUUID().toString()

    // 所有权状态必须留在 withContext 外：块已 rename 后，若 prompt cancellation
    // 发生在返回给调用方之前，内层块不会抛异常，只有外层 catch 能看见并清理 final。
    var stage: File? = null
    var finalDir: File? = null
    var stageCreated = false
    var renamed = false

    // 取消通道：外部信号取消 → guard 取消；协程取消 → guard 取消，并把取消转发给
    // 可取消的外部信号（生产侧据此 cancel provider 的 CancellationSignal）。
    val cancellationGuard = HtmlTreeCancellationController()
    val unlinkCancellation = cancellation.onCancel { cancellationGuard.cancel() }
    val job = coroutineContext[Job]
    // invokeOnCompletion(onCancelling = true, invokeImmediately = true)：job 一进入
    // cancelling 就回调（不是等它真正完成）；注册时已取消则立即回调。等到阻塞调用
    // 返回才算完成，那时再取消 provider 已经太晚了。用位置参数避免依赖参数名。
    val cancellationHandle = job?.invokeOnCompletion(true, true) { cause ->
        if (cause is CancellationException) {
            cancellationGuard.cancel()
            (cancellation as? HtmlTreeCancellableSignal)?.cancel()
        }
    }
    val guardedSource = CancellationGuardedHtmlTreeSource(source, cancellationGuard)
    try {
        cancellationGuard.throwIfCancelled()
        val bundle = withContext(Dispatchers.IO) {
            if (guardedSource.rootId.isBlank()) throw IOException("source rootId is blank")
            val rootChildren = guardedSource.children(guardedSource.rootId)
            if (rootChildren.size > limits.maxEntries) {
                throw IOException(htmlImportEntryLimitMessage(limits.maxEntries))
            }
            val authoritative = rootChildren.firstOrNull { it.documentId == entry.documentId }
                ?: throw IOException("entry is not a direct child of source root")
            if (authoritative.isDirectory || authoritative.name != entry.name) {
                throw IOException("entry snapshot does not match source root")
            }
            if (!isValidEntryName(authoritative.name)) throw IOException("entry is not HTML")

            val canonicalLibrary = libraryDir.canonicalFile
            val stageDir = HtmlBundleStaging.newStagingDirectory(canonicalLibrary, bundleId)
            stage = stageDir
            if (stageDir.exists()) throw IOException("staging bundle already exists")
            if (!stageDir.mkdirs()) throw IOException("cannot create staging bundle")
            stageCreated = true

            val walk = BundleWalker(guardedSource, stageDir, entry, limits).walk(rootChildren)
            val metadata = HtmlBundleMetadata(
                entryName = authoritative.name,
                sourceTag = sourceTag,
                fingerprintTag = walk.fingerprintTag,
            )
            writeManifest(stageDir, metadata)
            if (HtmlBundleManifest.read(stageDir) == null) {
                throw IOException("written manifest is invalid")
            }

            // 目标已存在时只清自己的 stage，绝不把 UUID 前缀相同的已有 final 当成自己的。
            val finalDirPath = File(canonicalLibrary, HtmlBundleStaging.publishedDirectoryName(bundleId))
            finalDir = finalDirPath
            if (finalDirPath.exists()) throw IOException("bundle target already exists")
            if (!stageDir.renameTo(finalDirPath)) throw IOException("cannot publish bundle")
            renamed = true

            val readBack = HtmlBundleManifest.read(finalDirPath)
                ?: throw IOException("published manifest is invalid")
            val entryFile = File(finalDirPath, readBack.entryName)
            if (!entryFile.isFile) throw IOException("published entry missing")
            HtmlTreeBundle(
                root = finalDirPath,
                entryFile = entryFile,
                metadata = readBack,
                totalBytes = walk.totalBytes,
                fileCount = walk.fileCount,
            )
        }
        // 发布完成后再确认一次信号：只有协程被取消时 ensureActive 才生效，而用户可能
        // 只取消了信号；此时必须带走刚发布的 final，不能让「已取消」的导入落到书架。
        cancellationGuard.throwIfCancelled()
        coroutineContext.ensureActive()
        return bundle
    } catch (throwable: Throwable) {
        val owned = ArrayList<File>()
        if (renamed) finalDir?.let { owned.add(it) }
        if (!renamed && stageCreated) stage?.let { owned.add(it) }
        cleanupOwned(owned, throwable)
        throw throwable
    } finally {
        // 只注销本函数注册的监听；正常完成时绝不 cancel 调用方的信号。
        cancellationHandle?.dispose()
        unlinkCancellation()
    }
}

/**
 * 复制上限的用户可读文案：只报本次实际配置的额度，不复述默认值。
 * 内部变量名（maxEntries/maxDepth/maxTotalBytes）不进文案，Ui 直接把 message 显示给用户。
 */
internal fun htmlImportEntryLimitMessage(maxEntries: Int): String =
    "这个文件夹的项目太多：最多 " + maxEntries + " 项（含子文件夹），请精简后再导入"

internal fun htmlImportDepthLimitMessage(maxDepth: Int): String =
    "这个文件夹的层级太深：最多 " + maxDepth + " 层子文件夹，请整理后再导入"

internal fun htmlImportByteLimitMessage(maxTotalBytes: Long): String =
    "这个文件夹的内容太大：最多 " + formatByteLimit(maxTotalBytes) + "，请精简后再导入"

/** 额度显示：能整除就用 MiB/KiB，否则按字节；避免把自定义额度渲染成默认值。 */
internal fun formatByteLimit(bytes: Long): String = when {
    bytes <= 0L -> "0 字节"
    bytes % BYTES_PER_MIB == 0L -> (bytes / BYTES_PER_MIB).toString() + " MiB"
    bytes % BYTES_PER_KIB == 0L -> (bytes / BYTES_PER_KIB).toString() + " KiB"
    else -> bytes.toString() + " 字节"
}

private const val BYTES_PER_KIB = 1024L
private const val BYTES_PER_MIB = 1024L * 1024L

private fun validateEntry(entry: HtmlTreeEntry) {
    if (entry.documentId.isBlank()) throw IOException("entry documentId is blank")
    if (entry.isDirectory) throw IOException("entry must be a file")
    validateSegment(entry.name)
    if (!isHtmlEntryName(entry.name)) throw IOException("entry must be .html/.htm/.xhtml")
    if (entry.sizeBytes != null && entry.sizeBytes < 0L) {
        throw IOException("entry size is negative")
    }
}

private fun validateSegment(name: String) {
    if (name == "." || name == ".." || name.isEmpty()) throw IOException("invalid dot segment")
    if (name.any { it == '/' || it == '\\' || it.code < 0x20 || it.code == 0x7f }) {
        throw IOException("invalid path segment")
    }
    if (name.toByteArray(Charsets.UTF_8).size > 255) throw IOException("path segment too long")
    if (name.equals(HtmlBundleManifest.FILE_NAME, ignoreCase = true)) {
        throw IOException("source uses reserved bundle marker name")
    }
}

private fun isHtmlEntryName(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase(Locale.ROOT) in setOf("html", "htm", "xhtml")

private fun isValidEntryName(name: String): Boolean =
    isValidSegment(name) && isHtmlEntryName(name)

private fun isValidSegment(name: String): Boolean =
    name.isNotEmpty() &&
        name != "." &&
        name != ".." &&
        name.none { it == '/' || it == '\\' || it.code < 0x20 || it.code == 0x7f } &&
        name.toByteArray(Charsets.UTF_8).size <= 255 &&
        !name.equals(HtmlBundleManifest.FILE_NAME, ignoreCase = true)

private fun collisionKey(relativePath: String): String =
    Normalizer.normalize(relativePath, Normalizer.Form.NFC).lowercase(Locale.ROOT)

private fun writeManifest(root: File, metadata: HtmlBundleMetadata) {
    val properties = Properties()
    properties.setProperty("version", "1")
    properties.setProperty("entry", metadata.entryName)
    properties.setProperty("sourceTag", metadata.sourceTag)
    properties.setProperty("fingerprintTag", metadata.fingerprintTag)
    val output = FileOutputStream(File(root, HtmlBundleManifest.FILE_NAME))
    try {
        OutputStreamWriter(output, Charsets.UTF_8).use { writer ->
            properties.store(writer, null)
            writer.flush()
            output.fd.sync()
        }
    } finally {
        output.close()
    }
}

private data class TreeFileRecord(
    val relativePath: String,
    val bytes: Long,
    val sha256Hex: String,
)

private data class TreeWalkResult(
    val totalBytes: Long,
    val fileCount: Int,
    val fingerprintTag: String,
)

private class BundleWalker(
    private val source: HtmlTreeSource,
    private val stage: File,
    private val entry: HtmlTreeEntry,
    private val limits: HtmlImportLimits,
) {
    private val seenDocumentIds = HashMap<String, String>()
    private val seenPaths = HashMap<String, Boolean>()
    private val files = ArrayList<TreeFileRecord>()
    private var entryCount = 0
    private var totalBytes = 0L

    suspend fun walk(rootChildren: List<HtmlTreeEntry>): TreeWalkResult {
        seenDocumentIds[source.rootId] = "<root>"
        copyChildren(
            children = rootChildren,
            parentDir = stage,
            depth = 1,
            relativeDir = "",
        )
        if (files.none { it.relativePath == entry.name }) {
            throw IOException("entry was not copied")
        }
        return TreeWalkResult(
            totalBytes = totalBytes,
            fileCount = files.size,
            fingerprintTag = fingerprintTag(entry.name, files, totalBytes),
        )
    }

    private suspend fun copyChildren(
        children: List<HtmlTreeEntry>,
        parentDir: File,
        depth: Int,
        relativeDir: String,
    ) {
        if (children.isEmpty()) return
        if (depth > limits.maxDepth) throw IOException(htmlImportDepthLimitMessage(limits.maxDepth))
        if (children.size > limits.maxEntries - entryCount) {
            throw IOException(htmlImportEntryLimitMessage(limits.maxEntries))
        }
        for (child in children) {
            coroutineContext.ensureActive()
            validateChild(child)
            entryCount += 1
            if (entryCount > limits.maxEntries) throw IOException(htmlImportEntryLimitMessage(limits.maxEntries))
            val relativePath = if (relativeDir.isEmpty()) child.name else relativeDir + "/" + child.name
            val pathKey = collisionKey(relativePath)
            if (seenPaths.putIfAbsent(pathKey, child.isDirectory) != null) {
                throw IOException("duplicate or case-colliding path: " + relativePath)
            }
            val target = File(parentDir, child.name)
            ensureUnderStage(target)

            if (child.isDirectory) {
                if (!target.mkdirs() && !target.isDirectory) {
                    throw IOException("cannot create directory: " + relativePath)
                }
                val grandchildren = source.children(child.documentId)
                copyChildren(
                    children = grandchildren,
                    parentDir = target,
                    depth = depth + 1,
                    relativeDir = relativePath,
                )
            } else {
                if (depth > limits.maxDepth) throw IOException(htmlImportDepthLimitMessage(limits.maxDepth))
                copyFile(child, target, relativePath)
            }
        }
    }

    private fun validateChild(child: HtmlTreeEntry) {
        if (child.documentId.isBlank()) throw IOException("blank documentId")
        val priorPath = seenDocumentIds.putIfAbsent(child.documentId, child.name)
        if (priorPath != null) {
            throw IOException("duplicate/cyclic documentId " + child.documentId)
        }
        validateSegment(child.name)
        if (child.sizeBytes != null && child.sizeBytes < 0L) {
            throw IOException("negative size for " + child.name)
        }
    }

    private suspend fun copyFile(child: HtmlTreeEntry, target: File, relativePath: String) {
        if (target.exists()) throw IOException("target already exists: " + target.name)
        val digest = MessageDigest.getInstance("SHA-256")
        var fileBytes = 0L
        try {
            source.open(child.documentId).use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        if (read.toLong() > limits.maxTotalBytes - totalBytes) {
                            throw IOException(htmlImportByteLimitMessage(limits.maxTotalBytes))
                        }
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        fileBytes += read
                        totalBytes += read
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
        } catch (throwable: Throwable) {
            target.delete()
            throw throwable
        }
        files += TreeFileRecord(
            relativePath = relativePath,
            bytes = fileBytes,
            sha256Hex = digestHex(digest.digest()),
        )
    }

    private fun ensureUnderStage(target: File) {
        val root = stage.canonicalFile.toPath()
        val child = target.canonicalFile.toPath()
        if (child == root || !child.startsWith(root)) {
            throw IOException("path escaped bundle root: " + target.name)
        }
    }
}

private fun fingerprintTag(
    entryName: String,
    files: List<TreeFileRecord>,
    totalBytes: Long,
): String {
    val sorted = files.sortedBy { it.relativePath }
    val entryBytes = entryName.toByteArray(Charsets.UTF_8)
    val payload = ByteArrayOutputStream()
    DataOutputStream(payload).use { data ->
        data.write("html-tree-v1".toByteArray(Charsets.UTF_8))
        data.writeByte(0)
        data.writeInt(entryBytes.size)
        data.write(entryBytes)
        for (file in sorted) {
            val path = file.relativePath.toByteArray(Charsets.UTF_8)
            data.writeInt(path.size)
            data.write(path)
            data.writeLong(file.bytes)
            data.write(file.sha256Hex.toByteArray(Charsets.US_ASCII))
        }
    }
    return "fp:" + totalBytes + "-" + sha256Hex(payload.toByteArray())
}

private fun hashFile(relativePath: String, file: File, maxBytes: Long): TreeFileRecord {
    if (maxBytes < 0L) throw IOException("bundle exceeds maxTotalBytes")
    if (file.length() > maxBytes) throw IOException("bundle exceeds maxTotalBytes")
    val digest = MessageDigest.getInstance("SHA-256")
    var bytes = 0L
    FileInputStream(file).use { input ->
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            if (read.toLong() > maxBytes - bytes) throw IOException("bundle exceeds maxTotalBytes")
            digest.update(buffer, 0, read)
            bytes += read
        }
    }
    return TreeFileRecord(relativePath, bytes, digestHex(digest.digest()))
}

/** Hex of an already-computed digest; hashing it again would double-hash the file. */
private fun digestHex(md: ByteArray): String {
    val out = StringBuilder(md.size * 2)
    for (byte in md) {
        val value = byte.toInt() and 0xFF
        out.append(HEX[value ushr 4])
        out.append(HEX[value and 0x0F])
    }
    return out.toString()
}

private suspend fun cleanupOwned(paths: List<File>, cause: Throwable) {
    try {
        withContext(NonCancellable) {
            for (path in paths) {
                if (!path.exists()) continue
                if (!deleteHtmlBundleTree(path)) {
                    cause.addSuppressed(IOException("cannot clean up " + path.name))
                }
            }
        }
    } catch (cleanup: Throwable) {
        cause.addSuppressed(cleanup)
    }
}

private const val COPY_BUFFER_BYTES = 64 * 1024
private const val HEX = "0123456789abcdef"

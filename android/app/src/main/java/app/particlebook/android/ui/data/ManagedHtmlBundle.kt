package app.particlebook.android.ui.data

import java.io.File

/** 目录包在 _pb_files 下的直接子目录前缀；暂存目录以 . 开头，不会被当成已发布包。 */
internal const val HTML_BUNDLE_PREFIX = "html-bundle-"

/** 与 LibraryStore 的受管根同名；该常量在 LibraryStore.kt 为文件私有，这里保持同值以防跨包引用。 */
private const val MANAGED_LIBRARY_DIR_NAME = "_pb_files"

/** 一个已经发布、清单可读的 HTML 目录包。entryFile 必须真实存在且是包根下的单段 HTML 文件。 */
internal data class HtmlBundleEntry(
    val bundleDir: File,
    val entryFile: File,
    val metadata: HtmlBundleMetadata,
)

/**
 * 删书时对受管文件做的纯计划：只描述应当删除/保留什么，不执行 IO，也不读取索引或 SQL。
 *
 * - deleteTrees：完整 bundle 根目录，调用方可递归删除；
 * - deleteFiles：_pb_files 顶层直接文件；
 * - keepReferenced：仍被 latest committed 条目引用的树/文件；
 * - keepExternal：不在 _pb_files/包内的源文件（例如下载目录原件），绝不删除；
 * - keepIncomplete：清单缺失/损坏/入口名不合法的目录，按未知数据保留。
 */
internal data class HtmlBundleReleasePlan(
    val deleteTrees: List<File>,
    val deleteFiles: List<File>,
    val keepReferenced: List<File>,
    val keepExternal: List<File>,
    val keepIncomplete: List<File>,
) {
    val isEmpty: Boolean
        get() = deleteTrees.isEmpty() &&
            deleteFiles.isEmpty() &&
            keepReferenced.isEmpty() &&
            keepExternal.isEmpty() &&
            keepIncomplete.isEmpty()
}

/**
 * HTML 目录包所有权判定（纯 JVM，无 Android 依赖）。
 *
 * 目录包是 [libraryDir] 的直接子目录 `html-bundle-<UUID>`；入口由包根 marker
 * `.pb-html-bundle.properties` 的 entry 指定，必须是单段 HTML/HTM/XHTML 文件名。
 * 清单可读但入口丢失时，仍视为「已知包」：只要没有 remaining 引用就可以释放整棵树，
 * 不能因为入口缺失而永久保留（那会把已删书的整棵资源树留在设备上）。
 * 清单缺失/损坏/入口名非法才是未知目录，必须保留，不猜、不递归把资源当书。
 */
internal class ManagedHtmlBundle(private val libraryDir: File) {

    private val rootPath: String = canonicalPath(libraryDir)

    /** 完整包入口；清单不可读、入口名非法、入口不存在或越出包根时返回 null。 */
    fun completeEntry(bundleDir: File): File? {
        val entry = entryPoint(bundleDir) ?: return null
        return if (entry.isFile) entry else null
    }

    /** 清单可读且入口名合法时的入口路径（即使文件当前不存在）。用于 release 判断引用。 */
    fun entryPoint(bundleDir: File): File? {
        if (!isBundleDir(bundleDir)) return null
        val metadata = readManifest(bundleDir) ?: return null
        val name = metadata.entryName
        if (!isSafeEntryName(name) || !isHtmlFile(File(name))) return null
        val entry = File(bundleDir, name)
        return if (samePath(entry.parentFile, bundleDir)) entry else null
    }

    /**
     * 清单与实际树内容是否一致（95 的 HtmlBundleManifest.matchesContents；含所有文件/大小/SHA，
     * 不只看入口可读）。删掉包内一张图片后必须返回 false，不能被「入口 HTML 仍可读」骗过。
     */
    fun matchesContents(bundleDir: File): Boolean =
        isBundleDir(bundleDir) &&
            runCatching { HtmlBundleManifest.matchesContents(bundleDir) }.getOrDefault(false)

    /**
     * 先筛选待恢复入口，再校验整棵资源树。已在索引中的包可跳过大文件哈希；
     * 未知候选仍必须通过完整校验，缺失入口或资源损坏的包不登记成书。
     */
    fun completeEntries(shouldRecover: (File) -> Boolean = { true }): List<HtmlBundleEntry> =
        bundleDirectories().mapNotNull { bundleDir ->
            val entry = completeEntry(bundleDir) ?: return@mapNotNull null
            if (!shouldRecover(entry)) return@mapNotNull null
            if (!matchesContents(bundleDir)) return@mapNotNull null
            val metadata = readManifest(bundleDir) ?: return@mapNotNull null
            HtmlBundleEntry(bundleDir = bundleDir, entryFile = entry, metadata = metadata)
        }

    /**
     * 根据 removed / latest committed remaining 生成释放计划；不执行任何删除。
     * 同一 bundle 的多个 removed 行只计划一次；remaining 中任一 canonicalPath 指向入口
     * 或位于该树内，都保留整棵树。顶层 flat 文件按 canonicalPath 等值保留。
     */
    fun release(removed: List<Book>, remaining: List<Book>): HtmlBundleReleasePlan {
        if (removed.isEmpty()) {
            return HtmlBundleReleasePlan(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        }
        val remainingPaths = remaining.mapTo(LinkedHashSet(remaining.size)) { canonicalPath(File(it.filePath)) }
        val plannedBundles = HashSet<String>()
        val deleteTrees = LinkedHashSet<File>()
        val deleteFiles = LinkedHashSet<File>()
        val keepReferenced = LinkedHashSet<File>()
        val keepExternal = LinkedHashSet<File>()
        val keepIncomplete = LinkedHashSet<File>()

        removed.forEach { book ->
            val file = File(book.filePath)
            val bundleDir = bundleFor(file)
            if (bundleDir != null) {
                val key = canonicalPath(bundleDir)
                if (!plannedBundles.add(key)) return@forEach
                val entry = entryPoint(bundleDir)
                if (entry == null) {
                    // 清单缺失/损坏/入口名非法：未知目录，保留，绝不递归删除。
                    keepIncomplete += bundleDir
                } else {
                    val entryPath = canonicalPath(entry)
                    val referenced = remainingPaths.any { path ->
                        path == entryPath || path.startsWith(key + File.separator)
                    }
                    if (referenced) keepReferenced += bundleDir else deleteTrees += bundleDir
                }
            } else if (isDirectChildOfRoot(file)) {
                if (canonicalPath(file) in remainingPaths) keepReferenced += file else deleteFiles += file
            } else {
                keepExternal += file
            }
        }
        return HtmlBundleReleasePlan(
            deleteTrees = deleteTrees.toList(),
            deleteFiles = deleteFiles.toList(),
            keepReferenced = keepReferenced.toList(),
            keepExternal = keepExternal.toList(),
            keepIncomplete = keepIncomplete.toList(),
        )
    }

    private fun bundleDirectories(): List<File> =
        libraryDir.listFiles()
            .orEmpty()
            .filter { isBundleDir(it) }
            .sortedBy { it.name }

    private fun isBundleDir(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val parent = dir.parentFile ?: return false
        if (canonicalPath(parent) != rootPath) return false
        val name = dir.name
        return name.startsWith(BUNDLE_PREFIX) && name.length > BUNDLE_PREFIX.length
    }

    private fun bundleFor(file: File): File? {
        val parent = file.parentFile ?: return null
        return if (isBundleDir(parent)) parent else null
    }

    private fun isDirectChildOfRoot(file: File): Boolean {
        val parent = file.parentFile ?: return false
        return samePath(parent, libraryDir)
    }

    private fun readManifest(bundleDir: File): HtmlBundleMetadata? =
        runCatching { HtmlBundleManifest.read(bundleDir) }.getOrNull()

    private fun isSafeEntryName(name: String): Boolean =
        name.isNotBlank() &&
            name != "." &&
            name != ".." &&
            !name.contains('/') &&
            !name.contains('\\') &&
            !name.contains('\u0000')

    private fun samePath(left: File?, right: File?): Boolean {
        if (left == null || right == null) return false
        return canonicalPath(left) == canonicalPath(right)
    }

    private companion object {
        const val BUNDLE_PREFIX = HTML_BUNDLE_PREFIX
    }
}

private fun canonicalPath(file: File): String =
    runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

/** 路径是否位于已发布 HTML 目录包内（只看直接父目录名，不递归）。 */
internal fun isHtmlBundleEntry(file: File): Boolean =
    file.parentFile?.name?.startsWith(HTML_BUNDLE_PREFIX) == true

/**
 * identity/import 快路径与 validator 的「文件仍可用」判定。
 * 目录包必须整棵树内容校验通过；只检查入口 HTML 可读会把删过资源的残缺包当成完整书。
 */
internal fun isUsableImportedEntry(file: File): Boolean {
    if (!isHtmlBundleEntry(file)) return isUsableImportedFile(file)
    val bundleDir = file.parentFile ?: return false
    val libraryDir = bundleDir.parentFile ?: return false
    // 只认 _pb_files 下的 bundle；外部同名父目录不是受管包，不能走完整树快路径。
    if (libraryDir.name != MANAGED_LIBRARY_DIR_NAME) return false
    val managed = ManagedHtmlBundle(libraryDir)
    val entry = managed.completeEntry(bundleDir) ?: return false
    return pathKey(entry.absolutePath) == pathKey(file.absolutePath) && managed.matchesContents(bundleDir)
}

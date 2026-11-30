package app.particlebook.android.ui.data

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.UUID

/**
 * task-96/F4：目录包 staging 的进程所有权与冷启清扫。
 *
 * 命名 `.html-bundle-<token>-<uuid>.tmp`：token 是每进程一次的随机值，把「谁创建」写进名字本身。
 * 冷启清扫只删「不可能是本进程创建」的 staging，因此在途 copy 与清扫以任意顺序交错都不会误删——
 * 既不需要等 Job 完成，也不需要看时钟或额外加锁。
 *
 * 老版本留下的 `.html-bundle-<uuid>.tmp` 没有 token 段，只可能来自另一个进程，可以清。
 *
 * 名字解析是严格的：两段都必须是合法 UUID、中间必须正好是 `-`，解析结果统一小写；
 * token 比较忽略大小写。删除一律走 [deleteHtmlBundleTree]，不跟随目录符号链接。
 */
internal object HtmlBundleStaging {

    /** staging 名前缀：以点开头，所以发布包判定（[HTML_BUNDLE_PREFIX]）永远不会把它当成正式包。 */
    const val PREFIX: String = ".html-bundle-"

    /** staging 名后缀。冷启孤儿扫描只看普通文件，目录本来就不会被登记成书。 */
    const val SUFFIX: String = ".tmp"

    private const val UUID_LENGTH = 36

    /** 每进程一次：类加载时确定，进程重启后换新值；旧值对应的 staging 即「上个进程遗留」。 */
    val processToken: String = UUID.randomUUID().toString().lowercase(Locale.US)

    /** 本进程这次复制使用的 staging 目录（尚未创建，由调用方 mkdirs）。 */
    fun newStagingDirectory(
        libraryDir: File,
        bundleId: String = UUID.randomUUID().toString().lowercase(Locale.US),
    ): File = File(libraryDir, PREFIX + processToken + "-" + bundleId + SUFFIX)

    /** staging 对应的发布目录名（去掉 token 段）；发布 rename 用这个名字。 */
    fun publishedDirectoryName(bundleId: String): String = "html-bundle-" + bundleId

    /** staging 名里的 bundleId；不是本方案的 staging 名时返回 null。 */
    fun bundleIdOf(stagingName: String): String? = parseStagingName(stagingName)?.second

    /** staging 名里的创建者 token；解析不出返回 null。 */
    fun ownerTokenOf(stagingName: String): String? = parseStagingName(stagingName)?.first

    /** 名字是否形如本方案的 staging 名（不含老格式）。 */
    fun isStagingName(name: String): Boolean = parseStagingName(name) != null

    /**
     * 冷启清扫：删除「不可能是本进程创建」的 staging 目录，返回本次清理的路径（按名字排序，并发时可能重复）。
     *
     * 规则，宁可不删也不误删：
     * 1. 名字带本进程 token：保留（本进程的在途复制或崩溃残留，留给下次启动）；
     * 2. 名字带其它 token：删除（别的进程遗留）；
     * 3. 老格式 `.html-bundle-<uuid>.tmp`：删除（本方案的 staging 一定带 token）；
     * 4. 名字解析不出、不是目录、符号链接：保留。
     *
     * 并发 / 多实例安全：删除是幂等的，同一目录被两个 sweep 同时处理时两边都算「已清理」，
     * 返回值因此可能重复——它只用于日志/测试，不要据此计数；任何情况都不抛异常。
     * 并发列出目录时可能看到正在创建的 staging，但那是本进程 token，规则 1 会保留它。
     */
    fun sweepStaleHtmlStaging(
        libraryDir: File,
        currentToken: String = processToken,
    ): List<File> {
        val children = libraryDir.listFiles() ?: return emptyList()
        val deleted = ArrayList<File>()
        for (child in children) {
            val name = child.name
            if (!name.startsWith(PREFIX) || !name.endsWith(SUFFIX)) continue
            if (!child.isDirectory) continue
            if (isSymbolicLink(child)) continue
            if (!isStale(name, currentToken)) continue
            if (deleteHtmlBundleTree(child)) deleted.add(child)
        }
        return deleted.sortedBy { it.name }
    }

    private fun isStale(name: String, currentToken: String): Boolean {
        val parsed = parseStagingName(name)
        if (parsed != null) return !parsed.first.equals(currentToken, ignoreCase = true)
        return isLegacyStagingName(name)
    }

    /** `.html-bundle-<token>-<uuid>.tmp` -> (token, uuid)；两段都必须是不带花样的 UUID。 */
    private fun parseStagingName(name: String): Pair<String, String>? {
        if (!name.startsWith(PREFIX) || !name.endsWith(SUFFIX)) return null
        val body = name.substring(PREFIX.length, name.length - SUFFIX.length)
        if (body.length != UUID_LENGTH + 1 + UUID_LENGTH) return null
        if (body[UUID_LENGTH] != SEPARATOR) return null
        val token = body.substring(0, UUID_LENGTH).lowercase(Locale.US)
        val bundleId = body.substring(UUID_LENGTH + 1).lowercase(Locale.US)
        if (!isCanonicalUuid(token) || !isCanonicalUuid(bundleId)) return null
        return token to bundleId
    }

    /** 老方案 `.html-bundle-<uuid>.tmp`：body 只有一段 UUID。 */
    private fun isLegacyStagingName(name: String): Boolean {
        if (!name.startsWith(PREFIX) || !name.endsWith(SUFFIX)) return false
        val body = name.substring(PREFIX.length, name.length - SUFFIX.length)
        return body.length == UUID_LENGTH && isCanonicalUuid(body)
    }

    private fun isCanonicalUuid(value: String): Boolean =
        runCatching { UUID.fromString(value).toString() == value.lowercase(Locale.US) }.getOrDefault(false)

    /** 读不出或判定失败时按「是链接」处理：宁可留垃圾，也不顺着链接删到别处。 */
    private fun isSymbolicLink(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)

    private const val SEPARATOR = '-'
}

/**
 * 删除整整一棵受管目录树，**绝不跟随符号链接**：链接只删链接本身，链接目标里的文件保持原样。
 *
 * 不能用 [File.deleteRecursively]：它按 `File.isDirectory` 决定要不要下降，而该判断跟随符号链接，
 * 遇到「指向别处的目录链接」会进入目标目录把真实文件删掉。这里用 `Files.walkFileTree` 默认的
 * `NOFOLLOW_LINKS`：目录链接按普通文件访问，只会 `deleteIfExists` 链接自己。
 *
 * 返回「调用后这棵树是否已不存在」：路径本来就不存在也算 true（清扫幂等），删不掉返回 false。
 * 任何异常都不外抛——清理只是尽力而为。
 *
 * 判定「不存在」只看 `NoSuchFileException`，不用 [Files.exists]：后者在权限拒绝/IO 错误时同样
 * 返回 false，会把「删不掉」谎报成「已清理」。悬空符号链接（`File.exists() == false` 但链接本身
 * 存在）在 NOFOLLOW 下被 `readAttributes` 读到、按普通文件删掉，不会去碰它指向的路径。
 */
internal fun deleteHtmlBundleTree(root: File): Boolean {
    val path = runCatching { root.absoluteFile.toPath() }.getOrElse { return false }
    if (isAbsent(path)) return true
    val walker = object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            Files.deleteIfExists(file)
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, error: IOException): FileVisitResult = throw error

        override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
            if (error != null) throw error
            Files.deleteIfExists(dir)
            return FileVisitResult.CONTINUE
        }
    }
    runCatching { Files.walkFileTree(path, walker) }
    return isAbsent(path)
}

/**
 * 只在「能确定不存在」时返回 true。权限拒绝、IO 错误等无法判定的情况返回 false：
 * 清扫列表宁可漏报已清理，也不能把还存在的目录算成删掉了。
 */
private fun isAbsent(path: Path): Boolean =
    runCatching {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }.exceptionOrNull() is NoSuchFileException

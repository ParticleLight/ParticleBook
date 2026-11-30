package app.particlebook.android.reader.comic

import com.github.junrar.Archive
import com.github.junrar.exception.BadRarArchiveException
import com.github.junrar.exception.NotRarArchiveException
import com.github.junrar.exception.RarException
import com.github.junrar.exception.UnsupportedRarV5Exception
import com.github.junrar.rarfile.FileHeader
import java.io.File
import java.io.IOException

/**
 * CBR（RAR4）漫画包，基于 junrar 的流式解压。
 *
 * 设计约束：
 * - **只解当前页**：junrar 按条目解压，不整本展开，几百 MB 的包也只有一页的内存开销。
 * - **必须串行读**：junrar 的 `Archive` 共享同一个 `ComprDataIO` 和内部解压线程池
 *   （`getInputStream` 把解压丢给 executor，自己返回 PipedInputStream），并发调 `getInputStream`
 *   会让两页抢同一份解压状态、互相写坏数据。Pager 的 beyondViewportPageCount 预取天然会并发请求
 *   相邻页，所以这里的锁是**正确性要求**，不是性能优化。
 * - **长度校验**：junrar 在解压线程里把 `RarException` 吞掉再关闭管道（Archive.java 的 Runnable），
 *   坏页只会表现为「流提前结束」。因此必须把读到的字节数和 [FileHeader.getFullUnpackSize] 对齐，
 *   否则半张图会交给 BitmapFactory，解码出残图而不是走错误页。
 * - **固实（solid）包顺序推进**：solid 包的每页依赖前一页的解压字典，跳过中间页直接解会得到花屏。
 *   这里用游标记录「已解压到第几页」，向后翻只补读中间页，回退则从头再跑；代价写进报告。
 * - **加密包整体拒绝**：阅读器没有密码输入这条路，打开时就说清楚比每页抛错好。
 * - **RAR5 提前拦截**：junrar 7.5.5 不支持 RAR5，异常本身没有 message，映射成
 *   [ComicArchiveOpener.RAR5_MESSAGE]，用户才知道该转格式而不是以为文件坏了。
 */
internal class RarComicArchive private constructor(
    private val file: File,
    private val archive: Archive,
    private val pages: List<FileHeader>,
    private val infoHeaders: List<FileHeader>,
    private val solid: Boolean,
) : ComicArchive, ComicMetadataSource {

    private val lock = Any()

    /** 固实包已顺序解压到的最远页下标；-1 表示需要从头开始。只在 [lock] 内读写。 */
    private var solidCursor = -1

    override val pageCount: Int get() = pages.size

    override fun pageName(index: Int): String = pages.getOrNull(index)?.fileName ?: ""

    override fun pageBytes(index: Int): ByteArray? {
        val header = pages.getOrNull(index) ?: return null
        return synchronized(lock) {
            if (!solid) {
                readBytesLocked(header)
            } else {
                readSolidPageLocked(index)
            }
        }
    }

    /**
     * 固实包：先丢弃式顺序解压 [solidCursor] 之后的页，再读目标页。
     * 顺序向后翻时游标连续，整本只多跑一遍；向后跳页才会重解压（rare）。
     */
    private fun readSolidPageLocked(index: Int): ByteArray? {
        if (index < solidCursor) solidCursor = -1
        for (skip in (solidCursor + 1) until index) {
            // 只做字典预热，读完即弃。中间页坏掉说明后续页的字典不可信，直接放弃。
            if (readBytesLocked(pages[skip]) == null) {
                solidCursor = -1
                return null
            }
            solidCursor = skip
        }
        val bytes = readBytesLocked(pages[index])
        // 读失败时解压状态未知，下次必须从头来。
        solidCursor = if (bytes == null) -1 else index
        return bytes
    }

    private fun readBytesLocked(header: FileHeader): ByteArray? {
        return try {
            // junrar 的流由解压线程喂数据，必须读到 EOF 或 close，线程才会退出。
            archive.getInputStream(header).use { stream ->
                val bytes = ComicStreams.readCapped(stream, ComicArchive.MAX_PAGE_BYTES) ?: return null
                val expected = header.fullUnpackSize
                if (bytes.isEmpty()) return null
                if (expected in 1..Int.MAX_VALUE.toLong() && bytes.size.toLong() != expected) return null
                bytes
            }
        } catch (error: RarException) {
            null
        } catch (error: IOException) {
            null
        }
    }

    override fun readComicInfoXml(): ByteArray? {
        val candidate = infoHeaders.firstOrNull { ComicInfoParser.isRootComicInfoEntry(it.fileName) }
            ?: infoHeaders.firstOrNull()
            ?: return null
        return synchronized(lock) {
            try {
                archive.getInputStream(candidate).use { stream ->
                    ComicStreams.readCapped(stream, ComicStreams.MAX_METADATA_BYTES)
                }
            } catch (error: RarException) {
                null
            } catch (error: IOException) {
                null
            }
        }
    }

    override fun close() {
        try {
            archive.close()
        } catch (error: IOException) {
            // 关闭失败不外抛：此时界面已经在退出，能做的只有不打断。
        }
    }

    override fun toString(): String =
        "RarComicArchive(" + file.name + ", " + pageCount + " pages, solid=" + solid + ")"

    companion object {

        fun open(file: File): ComicArchive {
            val archive = try {
                Archive(file)
            } catch (error: UnsupportedRarV5Exception) {
                throw ComicParseException(ComicArchiveOpener.RAR5_MESSAGE, error)
            } catch (error: NotRarArchiveException) {
                throw ComicParseException("COMIC_PARSE: 不是 RAR 压缩包", error)
            } catch (error: BadRarArchiveException) {
                throw ComicParseException("COMIC_PARSE: RAR 结构损坏，无法打开", error)
            } catch (error: RarException) {
                throw ComicParseException("COMIC_PARSE: 打开 RAR 失败（" + error.javaClass.simpleName + "）", error)
            } catch (error: IOException) {
                throw ComicParseException("COMIC_PARSE: 无法读取 RAR 文件", error)
            }
            try {
                // isPasswordProtected 会走主头，残缺包可能抛 MainHeaderNullException；
                // 那种包后面也读不出页，交给页数校验去报错，不让它在这里炸掉。
                if (runCatching { archive.isPasswordProtected() }.getOrDefault(false)) {
                    throw ComicParseException("COMIC_PARSE: 该 CBR 已加密，请先移除密码")
                }
                val headers = archive.fileHeaders
                val pages = headers
                    .filter { isUsablePage(it) }
                    .sortedWith(compareBy<FileHeader, String>(ComicEntries.NATURAL_ORDER) { it.fileName })
                    .take(ComicEntries.MAX_PAGES)
                val infoHeaders = headers.filter { ComicInfoParser.isComicInfoEntry(it.fileName) }
                val solid = pages.any { it.isSolid }
                return RarComicArchive(file, archive, pages, infoHeaders, solid)
            } catch (error: Throwable) {
                runCatching { archive.close() }
                throw error
            }
        }

        private fun isUsablePage(header: FileHeader): Boolean {
            if (header.isDirectory) return false
            if (!ComicEntries.isPageEntry(header.fileName)) return false
            val size = header.fullUnpackSize
            // <= 0：空条目或没写尺寸，都不进索引。
            if (size <= 0L) return false
            if (size > ComicArchive.MAX_PAGE_BYTES) return false
            return true
        }
    }
}

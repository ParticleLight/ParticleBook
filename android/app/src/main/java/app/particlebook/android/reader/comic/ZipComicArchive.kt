package app.particlebook.android.reader.comic

import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * CBZ（ZIP）漫画包。
 *
 * 设计约束：
 * - **索引在打开时一次建好**：只读 central directory、不碰数据区，几千条目也是毫秒级；
 *   索引是排序后的不可变 List，读页时不再枚举、不再加锁找条目。
 * - **坏条目在打开时过滤**：目录、隐藏文件、非图片、解压后 0 字节、超过
 *   [ComicArchive.MAX_PAGE_BYTES] 的条目都不进索引。「能打开」就意味着有页可翻，
 *   而不是翻到第 3 页才发现是坏的。
 * - **打开时不读数据区**：单页字节按需取（[pageBytes]），打开 800 MB 扫描包不必等全量 IO。
 * - **读必须串行**：`ZipFile.getInputStream` 共用内部 inflater 状态，不是线程安全的；
 *   用私有锁而不是 `this`，避免把同步语义暴露给外部。
 */
internal class ZipComicArchive private constructor(
    private val file: File,
    private val zip: ZipFile,
    private val pages: List<ZipEntry>,
    private val infoEntries: List<ZipEntry>,
) : ComicArchive, ComicMetadataSource {

    private val lock = Any()

    override val pageCount: Int get() = pages.size

    override fun pageName(index: Int): String = pages.getOrNull(index)?.name ?: ""

    override fun pageBytes(index: Int): ByteArray? {
        val entry = pages.getOrNull(index) ?: return null
        return synchronized(lock) {
            try {
                zip.getInputStream(entry).use { stream ->
                    val bytes = ComicStreams.readCapped(stream, ComicArchive.MAX_PAGE_BYTES)
                    // central directory 的 size 可能是谎报（截断、0），以实际读到的字节为准再兜一层。
                    if (bytes == null || bytes.isEmpty()) null else bytes
                }
            } catch (error: IOException) {
                // 单页坏掉只是这一页空着，不该让整本书崩掉。
                null
            } catch (error: IllegalStateException) {
                // 归档已 close：ZipFile.getInputStream 在关闭后抛 IllegalStateException 而不是 IOException。
                // 退出阅读页时 pager 还可能在组合，最后几帧的取页必须安静地落空。
                null
            }
        }
    }

    /**
     * ComicInfo.xml：同名多份时优先包根目录那份。
     * 有的工具会在每个章节目录各塞一份，只有根目录那份描述整本。
     */
    override fun readComicInfoXml(): ByteArray? {
        val candidate = infoEntries.firstOrNull { ComicInfoParser.isRootComicInfoEntry(it.name) }
            ?: infoEntries.firstOrNull()
            ?: return null
        return synchronized(lock) {
            try {
                zip.getInputStream(candidate).use { stream ->
                    ComicStreams.readCapped(stream, ComicStreams.MAX_METADATA_BYTES)
                }
            } catch (error: IOException) {
                null
            } catch (error: IllegalStateException) {
                // 与 pageBytes 同理：close 之后的元数据读取只是静默失效。
                null
            }
        }
    }

    override fun close() {
        try {
            zip.close()
        } catch (error: IOException) {
            // 关闭失败不影响已读数据，也不该打断界面退出。
        }
    }

    override fun toString(): String = "ZipComicArchive(" + file.name + ", " + pageCount + " pages)"

    companion object {

        fun open(file: File): ComicArchive {
            val zip = try {
                ZipFile(file)
            } catch (error: ZipException) {
                throw ComicParseException("COMIC_PARSE: ZIP 结构损坏，无法打开", error)
            } catch (error: IOException) {
                throw ComicParseException("COMIC_PARSE: 无法读取 ZIP 文件", error)
            }
            try {
                val entries = zip.entries().toList()
                val pages = entries
                    .filter { isUsablePage(it) }
                    // ZipFile.entries() 的顺序就是 central directory 顺序；sortedWith 是稳定排序，
                    // 因此同名/同号条目保持原始顺序，不同平台打包的结果可复现。
                    .sortedWith(compareBy(ComicEntries.NATURAL_ORDER) { entry -> entry.name })
                    .take(ComicEntries.MAX_PAGES)
                val infoEntries = entries.filter { ComicInfoParser.isComicInfoEntry(it.name) }
                return ZipComicArchive(file, zip, pages, infoEntries)
            } catch (error: Throwable) {
                runCatching { zip.close() }
                throw error
            }
        }

        private fun isUsablePage(entry: ZipEntry): Boolean {
            if (entry.isDirectory) return false
            if (!ComicEntries.isPageEntry(entry.name)) return false
            val size = entry.size
            // -1：central directory 没写尺寸（少见），仍尝试读，读时再限额。
            if (size == 0L) return false
            if (size > ComicArchive.MAX_PAGE_BYTES) return false
            return true
        }
    }
}

package app.particlebook.android.reader.comic

import java.io.Closeable
import java.io.File

/**
 * 漫画容器（CBZ = ZIP、CBR = RAR）的只读分页视图。
 *
 * 设计约束：
 * - **不落盘解包**：按页取字节，读完即弃，避免整本解压占用双份空间；
 * - 页序是「自然排序」（page2 < page10），并过滤目录、隐藏文件与非图片扩展名；
 * - [pageBytes] 返回原始压缩包内字节（JPEG/PNG/WebP/GIF），解码与采样交给 UI 层，
 *   解析层不依赖 Android BitmapFactory，便于 JVM 单测。
 */
internal interface ComicArchive : Closeable {

    /** 可显示的页数；0 表示没有可用图片（调用方按坏书处理）。 */
    val pageCount: Int

    /** 第 [index] 页在压缩包内的条目名，用于稳定缓存键与诊断。 */
    fun pageName(index: Int): String

    /** 第 [index] 页的原始字节；越界返回 null。单页超过 [MAX_PAGE_BYTES] 时返回 null。 */
    fun pageBytes(index: Int): ByteArray?

    companion object {
        /** 单页上限：扫描版漫画一页通常 < 5 MB；超过 32 MB 视为异常/压缩炸弹。 */
        const val MAX_PAGE_BYTES: Int = 32 * 1024 * 1024
    }
}

/** 打开后的漫画书：容器 + 元数据。 */
internal class ComicBook(
    /**
     * 书名，只承载包内真实元数据（ComicInfo.xml 的 Title）。
     *
     * 没有元数据时保持 null，**不要**用文件名兜底：导入时文件名常被改成
     * 「import-1796026810050-811f8713」这类副本名，拿它当书名会把书架书名顶掉。
     * 展示层的兜底顺序是 ComicInfo → 书架书名 → 文件名。
     */
    val title: String?,
    val archive: ComicArchive,
) : Closeable by archive

/** 漫画解析/打开失败；message 统一以 "COMIC_PARSE: " 开头。 */
internal class ComicParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 按文件头选 ZIP / RAR 实现（扩展名只作兜底，不能只信 .cbz/.cbr）。 */
internal object ComicArchiveFactory {

    fun open(file: File): ComicBook = ComicArchiveOpener.open(file)
}

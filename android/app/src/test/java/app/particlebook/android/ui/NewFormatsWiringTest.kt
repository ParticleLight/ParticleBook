package app.particlebook.android.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * task-4：新格式（MOBI / AZW3 / DOCX / CBZ / CBR）在 UI 与搜索链路上的接线守卫。
 *
 * 没有 compose-ui-test，沿用 [ImportPipelineWiringTest] 的源码锚点做法：这些分支是
 * `when` 里的**新增消费点**，删掉任何一个都会让「能导入但打不开 / 搜不到」，而纯函数测试看不见。
 */
class NewFormatsWiringTest {

    private fun source(relative: String): String {
        val candidates = ArrayList<File>()
        candidates += File(relative)
        candidates += File("app/" + relative)
        var dir: File? = File(System.getProperty("user.dir") ?: "").absoluteFile
        repeat(6) {
            val current = dir
            if (current != null) {
                candidates += File(current, "android/app/" + relative)
                candidates += File(current, "app/" + relative)
                candidates += File(current, relative)
                dir = current.parentFile
            }
        }
        val found = candidates.firstOrNull { it.isFile }
        assumeTrue(
            "找不到 " + relative + "（工作目录=" + System.getProperty("user.dir") + "），跳过结构守卫",
            found != null,
        )
        return found!!.readText()
    }

    @Test
    fun readerScreenDispatchesTheNewFormats() {
        val reader = source("src/main/java/app/particlebook/android/ui/ReaderScreen.kt")

        assertTrue(
            "文本链路必须收下 MOBI / AZW3 / DOCX，否则它们会掉进「暂不支持」",
            reader.contains("BookFormat.Mobi, BookFormat.Azw3, BookFormat.Docx,"),
        )
        assertTrue(
            "漫画必须走 ComicReaderScreen，不能落进文本阅读器",
            reader.contains("BookFormat.Cbz, BookFormat.Cbr -> ComicReaderScreen(book = book, onBack = onBack)"),
        )
        assertTrue(
            "「暂不支持」页的格式清单要从枚举派生，不能手写一份会过期的清单",
            reader.contains("nativeReadableFormats()"),
        )
    }

    @Test
    fun textReaderParsesContainersInsteadOfDecodingThemAsText() {
        val textReader = source("src/main/java/app/particlebook/android/ui/TextReaderScreen.kt")

        assertTrue("MOBI / AZW3 走 MobiParser", textReader.contains("MobiParser.parse(file).paragraphs"))
        assertTrue("DOCX 走 DocxParser", textReader.contains("DocxParser.parse(file).paragraphs"))
        assertTrue("错误屏必须经 describeOpenFailure 分类", textReader.contains("describeOpenFailure("))
    }

    @Test
    fun importPickerAndShelfCopyFollowTheEnum() {
        val appRoot = source("src/main/java/app/particlebook/android/ui/AppRoot.kt")
        val library = source("src/main/java/app/particlebook/android/ui/LibraryScreen.kt")

        assertTrue(
            "选择器的 MIME 清单必须由 BookFormat 派生（手写清单加格式时必漏）",
            appRoot.contains("BookFormat.importMimeTypes().toTypedArray()"),
        )
        assertTrue(
            "「支持的格式」弹窗文案必须派生，不能手写",
            library.contains("nativeReadableFormats()"),
        )
        assertTrue(
            "格式筛选要能筛到新格式",
            library.contains("Cbr(BookFormat.Cbr),"),
        )
    }

    @Test
    fun searchPipelineIndexesTheTextFormatsButNotComics() {
        val indexing = source("src/main/java/app/particlebook/android/reader/search/SearchIndexing.kt")
        val sources = source("src/main/java/app/particlebook/android/reader/search/StructuredSearchDocumentSources.kt")

        listOf("Mobi", "Azw3", "Docx").forEach { format ->
            assertTrue(
                "SearchIndexing 必须给 " + format + " 分派索引器，否则 when 不穷尽",
                indexing.contains("SearchIndexFormat." + format + " ->"),
            )
        }
        assertTrue("MOBI 的抽取器", sources.contains("internal object MobiSearchDocumentSource"))
        assertTrue("AZW3 的抽取器", sources.contains("internal object Azw3SearchDocumentSource"))
        assertTrue("DOCX 的抽取器", sources.contains("internal object DocxSearchDocumentSource"))
    }

    @Test
    fun comicCoversComeFromTheArchive() {
        val loader = source("src/main/java/app/particlebook/android/ui/data/BookCoverLoader.kt")

        assertTrue(
            "CBZ / CBR 的封面要取压缩包首页",
            loader.contains("BookFormat.Cbz, BookFormat.Cbr -> renderComicCover(file)"),
        )
    }

    /**
     * 仓库根为基准取文件：更新日志在 `src/renderer` 下，不在 android 模块里，
     * [source] 的 "android/app/" 前缀拼法对它无效，所以单独走一遍祖先目录。
     */
    private fun repoFile(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: "").absoluteFile
        repeat(8) {
            val current = dir
            if (current != null) {
                val candidate = File(current, relative)
                if (candidate.isFile) return candidate.readText()
                dir = current.parentFile
            }
        }
        assumeTrue("找不到 " + relative + "，跳过更新日志守卫", false)
        error("unreachable")
    }

    @Test
    fun changelogMentionsTheNewFormatsInBothLocales() {
        val zh = repoFile("src/renderer/data/changelog.ts")
        val en = repoFile("src/renderer/i18n/locales/changelog.en.ts")

        listOf(
            "安卓版新增 MOBI、AZW3、DOCX 与漫画 CBZ、CBR 支持",
            "安卓版漫画书架封面取压缩包第一页",
            "安卓版漫画阅读进度按页记录",
            "修复安卓版导入无扩展名或 MIME 未知的文本文件",
            "修复安卓版文本阅读器打开新格式失败时的提示",
        ).forEach { line ->
            assertTrue("中文更新日志缺少：" + line, zh.contains(line))
            // 英文文件以中文原文为键：键在，说明翻译没漏。
            assertTrue("英文更新日志缺少键：" + line, en.contains("'" + line))
        }
        assertTrue("英文译文缺失", en.contains("Android now supports MOBI, AZW3, DOCX"))
    }
}

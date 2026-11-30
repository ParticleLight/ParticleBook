package app.particlebook.android.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 导入链路的接线守卫（没有 compose-ui-test，沿用 ZlibAppRootStructureTest 的源码锚点做法）。
 *
 * 纯函数测试只能证明「汇总/回填计划」的语义；这几条接线是纯函数覆盖不到的：
 * 1. 选择器必须是多选（OpenMultipleDocuments），退回单选就没有批量导入；
 * 2. 导入成功与书架首载都必须真的把书交给 SearchIndexRequests（canonical id + DB 行），否则文案说自动建索引、
 *    实际仍然要打开书；
 * 3. 详情弹层的元数据写路径必须接在书架数据源上（跨 agent 的接线点，靠源码锚点防回归）。
 */
class ImportPipelineWiringTest {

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

    private fun appRoot(): String = source("src/main/java/app/particlebook/android/ui/AppRoot.kt")

    @Test
    fun pickerUsesMultipleDocuments() {
        val source = appRoot()

        assertTrue(
            "批量导入必须用 OpenMultipleDocuments：单选合同拿不到 List<Uri>",
            source.contains("ActivityResultContracts.OpenMultipleDocuments()"),
        )
        assertFalse(
            "不能退回单选合同（OpenDocument 后紧跟括号）",
            source.contains("ActivityResultContracts.OpenDocument()"),
        )
    }

    @Test
    fun importAndShelfLoadBothFeedTheSearchIndexer() {
        val source = appRoot()

        assertTrue(
            "导入成功路径必须调用统一的 SearchIndexRequests.request",
            source.contains("SearchIndexRequests.request("),
        )
        assertTrue(
            "回填必须走纯函数 SearchIndexBackfill.plan 选书",
            source.contains("SearchIndexBackfill.plan("),
        )
        assertTrue(
            "导入成功与回填共用同一个 checkpoint 判定入口",
            source.contains("requestIndexIfNeeded("),
        )
        assertTrue(
            "批量导入必须仍然逐本调用 LibraryStore.importDocument",
            source.contains("store.importDocument(uris[index])"),
        )
        assertTrue(
            "批量结果必须经纯函数汇总（新增 / 已在书架 / 失败）",
            source.contains("summarizeBatchImport("),
        )
    }

    @Test
    fun detailSheetWiresTheShelfMetadataSaver() {
        val source = appRoot()
        val libraryScreen = source("src/main/java/app/particlebook/android/ui/LibraryScreen.kt")

        assertTrue(
            "详情弹层的元数据写路径必须接在书架数据源上",
            source.contains("onSaveMetadata = libraryMetadataSaver(store)"),
        )
        assertFalse(
            "AppRoot 不能复制一份实现：唯一实现在 LibraryScreen.kt",
            source.contains("fun libraryMetadataSaver("),
        )
        assertTrue(
            "libraryMetadataSaver 必须仍由 LibraryScreen.kt 提供",
            libraryScreen.contains("internal fun libraryMetadataSaver(store: LibraryStore): BookMetadataSaver"),
        )
    }

    @Test
    fun searchCopyNoLongerClaimsOpenedBooksAreRequired() {
        val copy = source("src/main/java/app/particlebook/android/ui/SearchScreen.kt")

        assertFalse("文案不能再把「打开过」当索引前提", copy.contains("打开过"))
        assertTrue("要说明导入的书会自动建索引", copy.contains("已导入书籍会自动建索引"))
        assertTrue(
            "要写清参与跨书搜索的格式（与 SearchIndexFormat 一致）",
            copy.contains("支持 EPUB / PDF / TXT / Markdown / FB2 / HTML"),
        )
        assertTrue(
            "要说明索引完成前的空窗期",
            copy.contains("索引完成前这本书暂时搜不到"),
        )
        assertFalse(
            "不能再声称某些格式未纳入跨书搜索",
            copy.contains("暂未纳入跨书搜索"),
        )
    }
}

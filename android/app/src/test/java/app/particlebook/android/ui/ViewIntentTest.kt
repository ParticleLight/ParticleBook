package app.particlebook.android.ui

import app.particlebook.android.ViewIntentState
import app.particlebook.android.restoreViewIntentState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 系统「打开方式」的静态契约。
 *
 * 单测跑在 JVM 上，没有 Robolectric，不能真的发一个 ACTION_VIEW Intent；所以这里钉三件事：
 * 1) Manifest 确实声明了 VIEW/DEFAULT/BROWSABLE + content/file + 十四种 MIME（含别名与新格式），且 launchMode
 *    能让已存在的 Activity 收到 onNewIntent（standard 会新建实例，token 就丢了）；
 * 2) token 消费是幂等的：同一个 token 只导入一次，新 token 必导入；
 * 3) Activity 覆盖了 onNewIntent，并把 token 存进 savedInstanceState，重建不重复消费。
 */
class ViewIntentTest {

    @Test
    fun manifestDeclaresSystemOpenWithFilter() {
        val manifest = parseXml(sourceFile("src/main/AndroidManifest.xml"))
        val activity = manifest.getElementsByTagName("activity")
            .let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }
            .single { it.android("name") == ".MobileActivity" }

        assertEquals("singleTask", activity.android("launchMode"))
        assertEquals("true", activity.android("exported"))

        val filters = activity.getElementsByTagName("intent-filter")
            .let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }
        val actions = filters.map { filter -> filter.childText("action", "name") }
        assertTrue("启动入口必须保留", actions.any { "android.intent.action.MAIN" in it })
        assertTrue("必须声明系统打开方式", actions.any { "android.intent.action.VIEW" in it })

        val viewFilter = filters.single { "android.intent.action.VIEW" in it.childText("action", "name") }
        val categories = viewFilter.childText("category", "name")
        assertTrue("DEFAULT 才能被隐式 Intent 匹配", "android.intent.category.DEFAULT" in categories)
        assertTrue("BROWSABLE 才能从浏览器/下载器打开", "android.intent.category.BROWSABLE" in categories)

        val schemes = viewFilter.childAttr("data", "scheme")
        assertTrue("content:// 是 SAF/下载器主路径", "content" in schemes)
        assertTrue("file:// 兼容本地文件管理器", "file" in schemes)

        val mimeTypes = viewFilter.childAttr("data", "mimeType")
        listOf(
            "application/epub+zip",
            "application/pdf",
            "text/plain",
            "text/markdown",
            "text/x-markdown",
            "application/x-fictionbook+xml",
            "application/fb2",
            "text/html",
            "application/xhtml+xml",
            // 新格式：MOBI / AZW3 / DOCX / CBZ / CBR。少一个，系统「打开方式」里就不会出现本应用。
            "application/x-mobipocket-ebook",
            "application/vnd.amazon.ebook",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.comicbook+zip",
            "application/vnd.comicbook-rar",
        ).forEach { mime ->
            assertTrue("缺少 MIME：$mime", mime in mimeTypes)
        }
    }

    @Test
    fun viewIntentTokenIsConsumedExactlyOnce() {
        val last = Long.MIN_VALUE
        assertFalse("没有 URI 不消费", shouldConsumeViewIntent(null, 1L, last))
        assertFalse("空白 URI 不消费", shouldConsumeViewIntent("   ", 1L, last))
        assertTrue("首个 VIEW 必消费", shouldConsumeViewIntent("content://books/a.epub", 1L, last))
        assertFalse(
            "同一 token 在重组/重建后再次出现时不得重复导入",
            shouldConsumeViewIntent("content://books/a.epub", 1L, 1L),
        )
        assertTrue(
            "新的 onNewIntent 会 +1，必须再次消费",
            shouldConsumeViewIntent("content://books/a.epub", 2L, 1L),
        )
    }

    @Test
    fun newViewIntentReplacesUriAndAdvancesToken() {
        val initial = ViewIntentState.fromIntent(null, null)
        assertEquals(ViewIntentState(), initial)

        val first = initial.withNewIntent(ViewIntentState.ACTION_VIEW, "content://books/a.epub")
        assertEquals("content://books/a.epub", first.uri)
        assertEquals(1L, first.token)

        val repeat = first.withNewIntent(ViewIntentState.ACTION_VIEW, "content://books/a.epub")
        assertEquals("重复打开同一文件也要换 token，才能再次展示已在书架", 2L, repeat.token)
        assertEquals(first.uri, repeat.uri)

        val second = repeat.withNewIntent(ViewIntentState.ACTION_VIEW, "content://books/b.pdf")
        assertEquals("content://books/b.pdf", second.uri)
        assertEquals(3L, second.token)

        assertSame(
            "非 VIEW action 不得覆盖已有 URI",
            second,
            second.withNewIntent("android.intent.action.MAIN", "content://books/c.txt"),
        )
        assertSame(
            "空 data 不得覆盖已有 URI",
            second,
            second.withNewIntent(ViewIntentState.ACTION_VIEW, " "),
        )
    }

    @Test
    fun recreationKeepsTokenUnlessANewerViewArrived() {
        val normalRecreate = restoreViewIntentState(
            hasSavedState = true,
            savedUri = "content://books/a.epub",
            savedToken = 5L,
            action = null,
            data = null,
        )
        assertEquals(ViewIntentState("content://books/a.epub", 5L), normalRecreate)

        val sameIntentRecreate = restoreViewIntentState(
            hasSavedState = true,
            savedUri = "content://books/a.epub",
            savedToken = 5L,
            action = ViewIntentState.ACTION_VIEW,
            data = "content://books/a.epub",
        )
        assertEquals("同一个 VIEW 在重建后必须沿用 token", 5L, sameIntentRecreate.token)

        val newerView = restoreViewIntentState(
            hasSavedState = true,
            savedUri = "content://books/a.epub",
            savedToken = 5L,
            action = ViewIntentState.ACTION_VIEW,
            data = "content://books/b.pdf",
        )
        assertEquals("保存状态之后到达的新文件不能被旧 URI 吞掉", "content://books/b.pdf", newerView.uri)
        assertEquals(6L, newerView.token)

        val coldStart = restoreViewIntentState(
            hasSavedState = false,
            savedUri = null,
            savedToken = 0L,
            action = ViewIntentState.ACTION_VIEW,
            data = "content://books/a.epub",
        )
        assertEquals(1L, coldStart.token)
    }

    @Test
    fun mobileActivityOverridesOnNewIntentAndRestoresToken() {
        val activity = sourceFile("src/main/java/app/particlebook/android/MobileActivity.kt").readText()
        assertTrue("必须覆盖 onNewIntent 才能接住已存在任务的新 VIEW", "override fun onNewIntent(intent: Intent)" in activity)
        assertTrue("新 Intent 必须写回 Activity", "setIntent(intent)" in activity)
        assertTrue("新 Intent 必须推进 token", "withNewIntent(intent.action, intent.dataString)" in activity)
        assertTrue("重建必须恢复 token", "savedInstanceState?.containsKey(KEY_VIEW_TOKEN)" in activity)
        assertTrue("重建必须保存 token", "outState.putLong(KEY_VIEW_TOKEN" in activity)
    }

    private fun sourceFile(relative: String): File {
        val cwd = File(System.getProperty("user.dir")).absoluteFile
        return generateSequence(cwd) { it.parentFile }
            .take(6)
            .flatMap { dir -> sequenceOf(File(dir, relative), File(dir, "android/app/$relative")) }
            .firstOrNull { it.isFile }
            ?: error("找不到 $relative（user.dir=$cwd）")
    }

    private fun parseXml(file: File) =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(file)

    private fun Element.android(name: String): String =
        getAttributeNS("http://schemas.android.com/apk/res/android", name)

    private fun Element.childElements(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.childText(tag: String, attribute: String): List<String> =
        childElements(tag).map { it.android(attribute) }

    private fun Element.childAttr(tag: String, attribute: String): List<String> =
        childElements(tag).map { it.android(attribute) }
}

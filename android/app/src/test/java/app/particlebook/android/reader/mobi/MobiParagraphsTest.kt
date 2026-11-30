package app.particlebook.android.reader.mobi

import app.particlebook.android.reader.text.TextParagraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobiParagraphsTest {

    private fun part(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    private fun kf8Chapter(title: String, body: String): ByteArray = part(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>灯塔</title></head><body>" +
            "<h1 class=\"calibre1\">" + title + "</h1>" +
            "<p class=\"calibre2\">" + body + "</p></body></html>"
    )

    /** calibre 的 MOBI6 章节头形状，没有 h1，只有大字号加粗。 */
    private fun kf7Chapter(title: String, body: String): ByteArray = part(
        "<p height=\"1em\" width=\"0pt\"><font size=\"7\"><b>" + title + "</b></font></p>" +
            "<p height=\"1em\" width=\"0pt\">" + body + "</p>"
    )

    // ------------------------------------------------------- ① KF8 分片

    @Test
    fun kf8PartsKeepHeadingsAndParagraphOrder() {
        val paragraphs = MobiParagraphs.project(
            listOf(kf8Chapter("第一章", "正文一。"), kf8Chapter("第二章", "正文二。")),
            flavor = "kf8",
        )

        assertEquals(
            listOf(
                TextParagraph("第一章", 1),
                TextParagraph("正文一。", 0),
                TextParagraph("第二章", 1),
                TextParagraph("正文二。", 0),
            ),
            paragraphs,
        )
    }

    @Test
    fun kf8HeadMetadataIsDropped() {
        // <title> 属于丢弃元素：书名不该混进正文第一段。
        val paragraphs = MobiParagraphs.project(listOf(kf8Chapter("第一章", "正文。")), flavor = "kf8")

        assertTrue(paragraphs.none { it.text.contains("灯塔") })
    }

    // --------------------------------------------------- ② MOBI6 标题修复

    @Test
    fun mobi6CalibreHeadingsBecomeHeadings() {
        val paragraphs = MobiParagraphs.project(
            listOf(kf7Chapter("第一章 起风", "海面起风了。")),
            flavor = "mobi6",
        )

        assertEquals(TextParagraph("第一章 起风", 1), paragraphs.first())
        assertEquals(TextParagraph("海面起风了。", 0), paragraphs[1])
    }

    @Test
    fun hybridMarkupIsNotRewritten() {
        // hybrid 走的是 KF8 那一半 markup：里面的 <font size="7"> 是正文强调，不是标题。
        val markup = part("<p><font size=\"7\"><b>强调</b></font></p>")

        val paragraphs = MobiParagraphs.project(listOf(markup), flavor = "hybrid")

        assertEquals(listOf(TextParagraph("强调", 0)), paragraphs)
    }

    // ------------------------------------------------------- ③ 插图段落

    @Test
    fun imageParagraphGoesThroughResolver() {
        val markup = part(
            "<p>图前。</p><p><img src=\"resource00001.jpg\" alt=\"插图一\"/></p><p>图后。</p>"
        )
        val resolver = MobiImageResolver(source = MobiResourceSource { uid -> if (uid == 1) byteArrayOf(1, 2, 3) else null })

        val paragraphs = MobiParagraphs.project(listOf(markup), flavor = "kf8", imageResolver = resolver)

        assertEquals(3, paragraphs.size)
        assertEquals("图前。", paragraphs[0].text)
        assertEquals("", paragraphs[1].text)
        val image = paragraphs[1].image
        assertNotNull(image)
        assertEquals("mobi:uid:00001", image!!.key)
        assertEquals("插图一", image.alt)
        assertEquals("图后。", paragraphs[2].text)
    }

    @Test
    fun unresolvedImageDoesNotSplitParagraph() {
        // 解析不出来的图按「没有这张图」处理：不该把一段连续文字劈成两段。
        val markup = part("<p>前半段<img src=\"resource00009.jpg\"/>后半段。</p>")
        val resolver = MobiImageResolver(source = MobiResourceSource { null })

        val paragraphs = MobiParagraphs.project(listOf(markup), flavor = "kf8", imageResolver = resolver)

        assertEquals(listOf(TextParagraph("前半段后半段。", 0)), paragraphs)
        assertNull(paragraphs.single().image)
    }

    // ----------------------------------------------------------- ④ 预算

    @Test
    fun budgetStopsProjectionAtParagraphBoundary() {
        val paragraphs = MobiParagraphs.project(
            listOf(part("<p>第一段。</p><p>第二段。</p><p>第三段。</p>")),
            flavor = "kf8",
            budgetChars = 4,
        )

        // 第一段正好 4 个字符，用完预算就停；不允许把一段切成半个。
        assertEquals(listOf(TextParagraph("第一段。", 0)), paragraphs)
    }

    @Test
    fun budgetAppliesAcrossParts() {
        val paragraphs = MobiParagraphs.project(
            listOf(part("<p>甲段。</p>"), part("<p>乙段。</p>"), part("<p>丙段。</p>")),
            flavor = "kf8",
            budgetChars = 5,
        )

        assertEquals(listOf(TextParagraph("甲段。", 0)), paragraphs)
    }

    // ------------------------------------------------------- ⑤ 容错

    @Test
    fun invalidUtf8IsReplacedInsteadOfThrowing() {
        val bytes = byteArrayOf(0x3C, 0x70, 0x3E, 0x41, 0xFF.toByte(), 0x42, 0x3C, 0x2F, 0x70, 0x3E)

        val paragraphs = MobiParagraphs.project(listOf(bytes), flavor = "kf8")

        assertEquals(1, paragraphs.size)
        assertTrue(paragraphs.single().text.contains('\uFFFD'))
    }

    @Test
    fun emptyInputGivesEmptyList() {
        assertTrue(MobiParagraphs.project(emptyList(), flavor = "kf8").isEmpty())
        assertTrue(MobiParagraphs.project(listOf(ByteArray(0)), flavor = "mobi6").isEmpty())
        assertTrue(MobiParagraphs.project(listOf(part("<p>正文。</p>")), flavor = "kf8", budgetChars = 0).isEmpty())
    }
}

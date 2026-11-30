package app.particlebook.android.reader.mobi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobiMarkupNormalizerTest {

    /** calibre 的 MOBI6 输出形状：标题被写成「一个段 + 一个大字号加粗 run」，没有 h1。 */
    private fun calibreParagraph(size: Int, text: String): String =
        "<p height=\"1em\" width=\"0pt\"><font size=\"$size\"><b>$text</b></font></p>"

    // ------------------------------------------------------- ① 标题还原

    @Test
    fun fontSizeSevenBecomesHeadingOne() {
        val markup = calibreParagraph(7, "第一章 起风")

        assertEquals("<h1>第一章 起风</h1>", MobiMarkupNormalizer.normalize(markup))
    }

    @Test
    fun fontSizeFiveBecomesHeadingTwo() {
        // 实测：calibre 把 h1 写成 size=7、h2 写成 size=5，所以 5 必须落在 h2 上。
        assertEquals(
            "<h2>第一节 潮线</h2>",
            MobiMarkupNormalizer.normalize(calibreParagraph(5, "第一节 潮线")),
        )
    }

    @Test
    fun fontSizeFourBecomesHeadingThree() {
        assertEquals(
            "<h3>第二节 礁石</h3>",
            MobiMarkupNormalizer.normalize(calibreParagraph(4, "第二节 礁石")),
        )
    }

    @Test
    fun realCalibreLadderIsMappedInOrder() {
        // 一份 h1..h6 齐全的 HTML 经 calibre --mobi-file-type old 转换后的真实阶梯。
        val markup = calibreParagraph(7, "一级标题") + calibreParagraph(5, "二级标题") +
            calibreParagraph(4, "三级标题") + "<p height=\"1em\" width=\"0pt\"><b>四级标题</b></p>"

        val normalized = MobiMarkupNormalizer.normalize(markup)

        assertTrue(normalized.contains("<h1>一级标题</h1>"))
        assertTrue(normalized.contains("<h2>二级标题</h2>"))
        assertTrue(normalized.contains("<h3>三级标题</h3>"))
        // h4 的字号在 MOBI6 里就丢了，只剩加粗：退化成普通段落，不硬猜层级。
        assertTrue(normalized.contains("<p height=\"1em\" width=\"0pt\"><b>四级标题</b></p>"))
    }

    @Test
    fun headingWithoutBoldIsStillRecognized() {
        val markup = "<p><font size=\"7\">第三章</font></p>"

        assertEquals("<h1>第三章</h1>", MobiMarkupNormalizer.normalize(markup))
    }

    @Test
    fun unquotedSizeAndSingleQuotesWork() {
        assertEquals(
            "<h1>标题</h1>",
            MobiMarkupNormalizer.normalize("<p><font size=7><b>标题</b></font></p>"),
        )
        assertEquals(
            "<h1>标题</h1>",
            MobiMarkupNormalizer.normalize("<p><font size='7'><b>标题</b></font></p>"),
        )
    }

    @Test
    fun realCalibreChapterKeepsSurroundingParagraphs() {
        val markup = "<html><body>" + calibreParagraph(7, "第一章") +
            "<p>正文一。</p><mbp:pagebreak></mbp:pagebreak>" + calibreParagraph(7, "第二章") +
            "<p>正文二。</p></body></html>"

        val normalized = MobiMarkupNormalizer.normalize(markup)

        assertTrue(normalized.contains("<h1>第一章</h1>"))
        assertTrue(normalized.contains("<h1>第二章</h1>"))
        assertTrue(normalized.contains("<p>正文一。</p>"))
        // pagebreak 由抽取器当未知标签忽略，normalizer 不该动它。
        assertTrue(normalized.contains("<mbp:pagebreak>"))
    }

    // ------------------------------------------------- ② 不该动的形状

    @Test
    fun ambiguousFontSizesAreLeftAlone() {
        // size 6 calibre 从不产出；size 2 被 h5 与 h6 共用且比正文还小。两档都不猜。
        val sizeSix = calibreParagraph(6, "来路不明的字号")
        val sizeTwo = calibreParagraph(2, "小号注释")

        assertEquals(sizeSix, MobiMarkupNormalizer.normalize(sizeSix))
        assertEquals(sizeTwo, MobiMarkupNormalizer.normalize(sizeTwo))
    }

    @Test
    fun paragraphWithTrailingTextIsNotAHeading() {
        val markup = "<p><font size=\"7\"><b>前半句</b></font>后面还跟着正文。</p>"

        assertEquals(markup, MobiMarkupNormalizer.normalize(markup))
    }

    @Test
    fun inlineFontInLongParagraphIsNotAHeading() {
        val markup = "<p>开头一句话，<font size=\"7\"><b>中间强调</b></font>，结尾。</p>"

        assertEquals(markup, MobiMarkupNormalizer.normalize(markup))
    }

    @Test
    fun veryLongBoldRunIsNotAHeading() {
        val longText = "很长的加粗正文".repeat(40)
        val markup = calibreParagraph(7, longText)

        assertEquals(markup, MobiMarkupNormalizer.normalize(markup))
        assertFalse(MobiMarkupNormalizer.normalize(markup).contains("<h1>"))
    }

    @Test
    fun emptyInputIsReturnedAsIs() {
        assertEquals("", MobiMarkupNormalizer.normalize(""))
    }

    @Test
    fun markupWithoutHeadingsIsUnchanged() {
        val markup = "<html><body><p>只有正文。</p><p><img src=\"resource00001.jpg\"/></p></body></html>"

        assertEquals(markup, MobiMarkupNormalizer.normalize(markup))
    }
}

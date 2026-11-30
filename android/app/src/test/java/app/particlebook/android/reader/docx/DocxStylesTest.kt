package app.particlebook.android.reader.docx

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 样式表投影：DOCX 的标题级别只存在于 styles.xml 的 outlineLvl 与样式名里，
 * 正文里只写一个 styleId。这里把判定顺序（直接 outlineLvl → 样式链 → 样式名 → styleId）逐条钉住。
 */
internal class DocxStylesTest {

    @Test
    fun outlineLevelOnStyleBecomesHeading() {
        val styles = parse(DocxFixtures.style("Heading2", "heading 2", outlineLevel = 1))

        assertEquals(2, styles.headingLevel("Heading2", null))
    }

    @Test
    fun directOutlineLevelWins() {
        val styles = parse(DocxFixtures.style("Heading2", "heading 2", outlineLevel = 1))

        assertEquals(4, styles.headingLevel("Heading2", 3))
    }

    @Test
    fun bodyTextOutlineLevelIsNotAHeading() {
        val styles = parse(DocxFixtures.style("Body", "Body Text", outlineLevel = 9))

        assertEquals(0, styles.headingLevel("Body", null))
    }

    @Test
    fun outlineLevelsSevenAndEightAreCappedAtSix() {
        val styles = parse(
            DocxFixtures.style("Deep7", "Deep 7", outlineLevel = 6),
            DocxFixtures.style("Deep8", "Deep 8", outlineLevel = 7),
        )

        assertEquals(6, styles.headingLevel("Deep7", null))
        assertEquals(6, styles.headingLevel("Deep8", null))
    }

    @Test
    fun styleNameIsUsedWhenOutlineLevelIsMissing() {
        val styles = parse(
            DocxFixtures.style("5", "标题 3"),
            DocxFixtures.style("6", "HEADING 4"),
        )

        assertEquals(3, styles.headingLevel("5", null))
        assertEquals(4, styles.headingLevel("6", null))
    }

    @Test
    fun titleWithoutNumberIsTheTopHeading() {
        val styles = parse(
            DocxFixtures.style("Title", "Title"),
            DocxFixtures.style("10", "标题"),
        )

        assertEquals(1, styles.headingLevel("Title", null))
        assertEquals(1, styles.headingLevel("10", null))
    }

    @Test
    fun nameWithTrailingWordsIsNotAHeading() {
        val styles = parse(
            DocxFixtures.style("Quoted", "Heading 1 Char"),
            DocxFixtures.style("Note", "标题 1 注释"),
        )

        assertEquals(0, styles.headingLevel("Quoted", null))
        assertEquals(0, styles.headingLevel("Note", null))
    }

    @Test
    fun basedOnChainIsWalked() {
        val styles = parse(
            DocxFixtures.style("MyHeading", "My Heading", basedOn = "Base"),
            DocxFixtures.style("Base", "heading 5"),
        )

        assertEquals(5, styles.headingLevel("MyHeading", null))
    }

    @Test
    fun basedOnCycleTerminates() {
        val styles = parse(
            DocxFixtures.style("A", "A Style", basedOn = "B"),
            DocxFixtures.style("B", "B Style", basedOn = "A"),
        )

        assertEquals(0, styles.headingLevel("A", null))
        assertEquals(0, styles.headingLevel("B", null))
    }

    @Test
    fun unknownStyleFallsBackToStyleId() {
        assertEquals(4, DocxStyles.EMPTY.headingLevel("Heading4", null))
        assertEquals(1, DocxStyles.EMPTY.headingLevel("Heading1", null))
        assertEquals(0, DocxStyles.EMPTY.headingLevel("正文", null))
        assertEquals(0, DocxStyles.EMPTY.headingLevel(null, null))
        assertEquals(0, DocxStyles.EMPTY.headingLevel("", null))
    }

    @Test
    fun numberingIsInheritedWithLevelFromChildStyle() {
        val styles = parse(
            "<w:style w:type=\"paragraph\" w:styleId=\"Child\"><w:basedOn w:val=\"Parent\"/>" +
                "<w:pPr><w:numPr><w:ilvl w:val=\"2\"/></w:numPr></w:pPr></w:style>",
            "<w:style w:type=\"paragraph\" w:styleId=\"Parent\">" +
                "<w:pPr><w:numPr><w:numId w:val=\"7\"/></w:numPr></w:pPr></w:style>",
        )

        assertEquals(DocxNumberingRef("7", 2), styles.numbering("Child"))
        assertEquals(DocxNumberingRef("7", 0), styles.numbering("Parent"))
        assertNull(styles.numbering("Missing"))
        assertNull(styles.numbering(null))
    }

    @Test
    fun duplicateStyleIdKeepsFirstDefinition() {
        val styles = parse(
            DocxFixtures.style("Heading1", "heading 1"),
            DocxFixtures.style("Heading1", "Body Text"),
        )

        assertEquals(1, styles.headingLevel("Heading1", null))
    }

    private fun parse(vararg styles: String): DocxStyles =
        DocxStyles.parse(ByteArrayInputStream(DocxFixtures.styles(*styles).toByteArray(Charsets.UTF_8)))
}

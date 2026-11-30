package app.particlebook.android.reader.docx

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 编号表：阅读器只需要一个「• 」/「1. 」前缀，但计数器必须跟着段落走——
 * 同一个 numId 递增、换一个 numId 重新开始、回到浅层时深层归零。
 */
internal class DocxNumberingTest {

    @Test
    fun bulletLevelUsesBulletPrefix() {
        val numbering = parse(
            DocxFixtures.abstractNum("1", DocxFixtures.level(0, "bullet", "\u2022")),
            DocxFixtures.num("1", "1"),
        )

        assertEquals("\u2022 ", numbering.prefix("1", 0))
        assertEquals("\u2022 ", numbering.prefix("1", 0))
    }

    @Test
    fun decimalLevelCountsUp() {
        val numbering = parse(
            DocxFixtures.abstractNum("1", DocxFixtures.level(0, "decimal", "%1.")),
            DocxFixtures.num("1", "1"),
        )

        assertEquals("1. ", numbering.prefix("1", 0))
        assertEquals("2. ", numbering.prefix("1", 0))
        assertEquals("3. ", numbering.prefix("1", 0))
    }

    @Test
    fun startValueIsRespected() {
        val numbering = parse(
            DocxFixtures.abstractNum("1", DocxFixtures.level(0, "decimal", "%1.", start = 5)),
            DocxFixtures.num("1", "1"),
        )

        assertEquals("5. ", numbering.prefix("1", 0))
        assertEquals("6. ", numbering.prefix("1", 0))
    }

    @Test
    fun separateNumIdsCountIndependently() {
        val numbering = parse(
            DocxFixtures.abstractNum("1", DocxFixtures.level(0, "decimal", "%1.")),
            DocxFixtures.num("1", "1"),
            DocxFixtures.num("2", "1"),
        )

        assertEquals("1. ", numbering.prefix("1", 0))
        assertEquals("2. ", numbering.prefix("1", 0))
        assertEquals("1. ", numbering.prefix("2", 0))
    }

    @Test
    fun nestedLevelsComposeAndResetDeeperCounters() {
        val numbering = parse(
            DocxFixtures.abstractNum(
                "1",
                DocxFixtures.level(0, "decimal", "%1."),
                DocxFixtures.level(1, "decimal", "%1.%2."),
            ),
            DocxFixtures.num("1", "1"),
        )

        assertEquals("1. ", numbering.prefix("1", 0))
        assertEquals("1.1. ", numbering.prefix("1", 1))
        assertEquals("1.2. ", numbering.prefix("1", 1))
        assertEquals("2. ", numbering.prefix("1", 0))
        assertEquals("2.1. ", numbering.prefix("1", 1))
    }

    @Test
    fun unknownLevelFallsBackToFirstLevel() {
        val numbering = parse(
            DocxFixtures.abstractNum("1", DocxFixtures.level(0, "decimal", "%1.")),
            DocxFixtures.num("1", "1"),
        )

        assertEquals("1. ", numbering.prefix("1", 3))
    }

    @Test
    fun formatNoneYieldsNoPrefix() {
        val numbering = parse(
            DocxFixtures.abstractNum("1", DocxFixtures.level(0, "none", null)),
            DocxFixtures.num("1", "1"),
        )

        assertNull(numbering.prefix("1", 0))
    }

    @Test
    fun unknownNumIdYieldsNoPrefix() {
        val numbering = parse(
            DocxFixtures.abstractNum("1", DocxFixtures.level(0, "decimal", "%1.")),
            DocxFixtures.num("1", "1"),
        )

        assertNull(numbering.prefix("9", 0))
        assertNull(DocxNumbering.EMPTY.prefix("1", 0))
    }

    @Test
    fun templateWithoutPlaceholderIsUsedVerbatim() {
        val numbering = parse(
            DocxFixtures.abstractNum("1", DocxFixtures.level(0, "decimal", "-")),
            DocxFixtures.num("1", "1"),
        )

        assertEquals("- ", numbering.prefix("1", 0))
    }

    @Test
    fun formatsAreRenderedThroughTheNumberFormatHelper() {
        assertEquals("05", DocxNumberFormat.render("decimalZero", 5))
        assertEquals("12", DocxNumberFormat.render("decimalZero", 12))
        assertEquals("a", DocxNumberFormat.render("lowerLetter", 1))
        assertEquals("z", DocxNumberFormat.render("lowerLetter", 26))
        assertEquals("aa", DocxNumberFormat.render("lowerLetter", 27))
        assertEquals("A", DocxNumberFormat.render("upperLetter", 1))
        assertEquals("IV", DocxNumberFormat.render("upperRoman", 4))
        assertEquals("ix", DocxNumberFormat.render("lowerRoman", 9))
        assertEquals("MCMXCIV", DocxNumberFormat.render("upperRoman", 1994))
        assertEquals("三", DocxNumberFormat.render("chineseCounting", 3))
        assertEquals("十", DocxNumberFormat.render("chineseCounting", 10))
        assertEquals("十一", DocxNumberFormat.render("chineseCounting", 11))
        assertEquals("二十", DocxNumberFormat.render("chineseCounting", 20))
        assertEquals("九十九", DocxNumberFormat.render("chineseCounting", 99))
    }

    @Test
    fun unsupportedFormatsFallBackToDecimal() {
        assertEquals("7", DocxNumberFormat.render("ordinal", 7))
        assertEquals("7", DocxNumberFormat.render("decimal", 7))
        assertEquals("4000", DocxNumberFormat.render("upperRoman", 4000))
        assertEquals("100", DocxNumberFormat.render("chineseCounting", 100))
    }

    private fun parse(vararg parts: String): DocxNumbering =
        DocxNumbering.parse(ByteArrayInputStream(DocxFixtures.numbering(*parts).toByteArray(Charsets.UTF_8)))
}

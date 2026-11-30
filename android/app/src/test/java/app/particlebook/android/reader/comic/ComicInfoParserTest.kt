package app.particlebook.android.reader.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ComicInfo.xml 标题解析。
 *
 * 只取 Title，外加两条安全约束：DOCTYPE 必须被拒（外部实体 = XXE）、坏 XML 只能返回 null
 * 而不能把头信息解析变成打开失败 —— 元数据是增强信息，不是打开漫画的前提。
 */
internal class ComicInfoParserTest {

    @Test
    fun titleIsReadFromComicInfo() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <ComicInfo>
                <Title>我的漫画</Title>
                <Series>系列</Series>
            </ComicInfo>
        """.trimIndent().toByteArray()

        assertEquals("我的漫画", ComicInfoParser.parseTitle(xml))
    }

    @Test
    fun titleTagAndContentAreTrimmedAndCaseInsensitive() {
        val xml = "<comicinfo><title>  Vol.1  </title></comicinfo>".toByteArray()
        assertEquals("Vol.1", ComicInfoParser.parseTitle(xml))
    }

    @Test
    fun cdataTitleIsUnwrapped() {
        val xml = "<ComicInfo><Title><![CDATA[A & B <C>]]></Title></ComicInfo>".toByteArray()
        assertEquals("A & B <C>", ComicInfoParser.parseTitle(xml))
    }

    @Test
    fun missingOrBlankTitleYieldsNull() {
        assertNull(ComicInfoParser.parseTitle("<ComicInfo><Series>S</Series></ComicInfo>".toByteArray()))
        assertNull(ComicInfoParser.parseTitle("<ComicInfo><Title>   </Title></ComicInfo>".toByteArray()))
        assertNull(ComicInfoParser.parseTitle(ByteArray(0)))
    }

    @Test
    fun malformedXmlYieldsNullInsteadOfThrowing() {
        assertNull(ComicInfoParser.parseTitle("<ComicInfo><Title>oops".toByteArray()))
        assertNull(ComicInfoParser.parseTitle("not xml at all".toByteArray()))
    }

    @Test
    fun doctypeAndExternalEntitiesAreRejected() {
        // XXE 载荷：解析必须被拒，而不是把 /etc/passwd 之类的内容塞进标题。
        val xml = """
            <?xml version="1.0"?>
            <!DOCTYPE ComicInfo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <ComicInfo><Title>&xxe;</Title></ComicInfo>
        """.trimIndent().toByteArray()

        assertNull(ComicInfoParser.parseTitle(xml))
    }

    @Test
    fun comicInfoEntryNameMatching() {
        assertEquals(true, ComicInfoParser.isComicInfoEntry("ComicInfo.xml"))
        assertEquals(true, ComicInfoParser.isComicInfoEntry("comicinfo.XML"))
        assertEquals(true, ComicInfoParser.isComicInfoEntry("chapter/ComicInfo.xml"))
        assertEquals(false, ComicInfoParser.isComicInfoEntry("OtherInfo.xml"))
        assertEquals(false, ComicInfoParser.isComicInfoEntry("ComicInfo.xml.bak"))
    }

    @Test
    fun rootComicInfoIsDistinguishedFromNestedOne() {
        assertEquals(true, ComicInfoParser.isRootComicInfoEntry("ComicInfo.xml"))
        assertEquals(false, ComicInfoParser.isRootComicInfoEntry("chapter/ComicInfo.xml"))
        assertEquals(false, ComicInfoParser.isRootComicInfoEntry("chapter\\ComicInfo.xml"))
    }
}

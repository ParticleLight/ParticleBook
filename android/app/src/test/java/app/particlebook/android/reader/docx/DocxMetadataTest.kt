package app.particlebook.android.reader.docx

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * core.xml 投影：只取 dc:title / dc:creator 的第一次出现，值 trim 后为空按缺失处理——
 * 导出工具经常留下空元素，空书名会把书库里的文件名兜底覆盖掉。
 */
internal class DocxMetadataTest {

    @Test
    fun titleAndCreatorAreRead() {
        val metadata = parse(DocxFixtures.core(title = " 书名 ", creator = " 作者 "))

        assertEquals("书名", metadata.title)
        assertEquals("作者", metadata.author)
    }

    @Test
    fun firstOccurrenceWins() {
        val metadata = parse(
            coreProperties(
                "<dc:title>第一</dc:title><dc:title>第二</dc:title>" +
                    "<dc:creator>甲</dc:creator><dc:creator>乙</dc:creator>",
            ),
        )

        assertEquals("第一", metadata.title)
        assertEquals("甲", metadata.author)
    }

    @Test
    fun blankValuesBecomeNull() {
        val metadata = parse(coreProperties("<dc:title>   </dc:title><dc:creator/>"))

        assertNull(metadata.title)
        assertNull(metadata.author)
    }

    @Test
    fun missingPropertiesYieldNull() {
        val metadata = parse(DocxFixtures.core())

        assertNull(metadata.title)
        assertNull(metadata.author)
    }

    private fun parse(xml: String): DocxMetadata =
        DocxMetadata.parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))

    /** 自定义 core.xml：fixture 的 core() 只能拼单值，重复元素要自己写。 */
    private fun coreProperties(body: String): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<cp:coreProperties " +
            "xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\">" +
            body +
            "</cp:coreProperties>"
}

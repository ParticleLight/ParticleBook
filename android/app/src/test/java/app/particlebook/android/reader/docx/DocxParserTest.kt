package app.particlebook.android.reader.docx

import app.particlebook.android.reader.text.TextImage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [DocxParser] 的端到端单测：每个用例现场打一个最小 docx，只固化它关心的那几个元素。
 *
 * 断言口径以契约（DocxTypes 的 KDoc）为准：标题级别 0..6、图片占独立段落、表格按行拍成
 * 制表符连接的段落、坏包抛 DOCX_PARSE。文档顺序一律用 texts() 比较整串，避免只断言首段
 * 却在中间悄悄插了一个空段。
 */
internal class DocxParserTest {

    @get:Rule
    val temporary = TemporaryFolder()

    // ------------------------------------------------------------ 最小文档

    @Test
    fun minimalDocumentYieldsParagraphsAndMetadata() {
        val document = parse(
            body = DocxFixtures.paragraph("第一段") + DocxFixtures.paragraph("第二段"),
            extras = mapOf(DocxFixtures.CORE_PART to DocxFixtures.core(title = "书名", creator = "作者")),
        )

        assertEquals("书名", document.title)
        assertEquals("作者", document.author)
        assertEquals(listOf("第一段", "第二段"), texts(document))
    }

    @Test
    fun missingCorePropertiesYieldsNullMetadata() {
        val document = parse(DocxFixtures.paragraph("正文"))

        assertNull(document.title)
        assertNull(document.author)
    }

    @Test
    fun emptyBodyYieldsNoParagraphs() {
        val document = parse("")

        assertTrue(document.paragraphs.isEmpty())
    }

    @Test
    fun whitespaceOnlyParagraphIsDropped() {
        val document = parse(DocxFixtures.paragraph("   ") + DocxFixtures.paragraph("正文"))

        assertEquals(listOf("正文"), texts(document))
    }

    // ------------------------------------------------------------ 标题

    @Test
    fun headingComesFromStyleOutlineLevel() {
        val document = parse(
            body = DocxFixtures.paragraph("第一章", DocxFixtures.styleProperty("Heading1")) +
                DocxFixtures.paragraph("正文"),
            extras = mapOf(
                DocxFixtures.STYLES_PART to DocxFixtures.styles(
                    DocxFixtures.style("Heading1", "heading 1", outlineLevel = 0),
                ),
            ),
        )

        assertEquals(1, document.paragraphs[0].headingLevel)
        assertEquals(0, document.paragraphs[1].headingLevel)
    }

    @Test
    fun headingComesFromChineseStyleName() {
        val document = parse(
            body = DocxFixtures.paragraph("第二章", DocxFixtures.styleProperty("3")),
            extras = mapOf(
                DocxFixtures.STYLES_PART to DocxFixtures.styles(
                    DocxFixtures.style("3", "标题 2"),
                ),
            ),
        )

        assertEquals(2, document.paragraphs[0].headingLevel)
    }

    @Test
    fun headingIsInheritedThroughBasedOn() {
        val document = parse(
            body = DocxFixtures.paragraph("小节", DocxFixtures.styleProperty("MyHeading")),
            extras = mapOf(
                DocxFixtures.STYLES_PART to DocxFixtures.styles(
                    DocxFixtures.style("MyHeading", "My Heading", basedOn = "Heading3"),
                    DocxFixtures.style("Heading3", "heading 3"),
                ),
            ),
        )

        assertEquals(3, document.paragraphs[0].headingLevel)
    }

    @Test
    fun directOutlineLevelOverridesStyle() {
        val document = parse(
            body = DocxFixtures.paragraph(
                "手工提纲",
                DocxFixtures.styleProperty("Heading1") + DocxFixtures.outlineProperty(2),
            ),
            extras = mapOf(
                DocxFixtures.STYLES_PART to DocxFixtures.styles(
                    DocxFixtures.style("Heading1", "heading 1", outlineLevel = 0),
                ),
            ),
        )

        assertEquals(3, document.paragraphs[0].headingLevel)
    }

    @Test
    fun headingFallsBackToStyleIdWhenStylesPartMissing() {
        val document = parse(DocxFixtures.paragraph("第三章", DocxFixtures.styleProperty("Heading3")))

        assertEquals(3, document.paragraphs[0].headingLevel)
    }

    @Test
    fun headingLevelIsCappedAtSix() {
        val document = parse(DocxFixtures.paragraph("很深的标题", DocxFixtures.outlineProperty(8)))

        assertEquals(6, document.paragraphs[0].headingLevel)
    }

    @Test
    fun outlineLevelNineIsBodyText() {
        val document = parse(DocxFixtures.paragraph("正文", DocxFixtures.outlineProperty(9)))

        assertEquals(0, document.paragraphs[0].headingLevel)
    }

    @Test
    fun titleStyleBecomesFirstLevelHeading() {
        val document = parse(
            body = DocxFixtures.paragraph("书名页", DocxFixtures.styleProperty("Title")),
            extras = mapOf(
                DocxFixtures.STYLES_PART to DocxFixtures.styles(DocxFixtures.style("Title", "Title")),
            ),
        )

        assertEquals(1, document.paragraphs[0].headingLevel)
    }

    // ------------------------------------------------------------ 段内文字

    @Test
    fun runsAreConcatenatedAndSpacingPreserved() {
        val document = parse(
            DocxFixtures.paragraphOf(
                DocxFixtures.run("Hello"),
                DocxFixtures.run(" "),
                DocxFixtures.run("World"),
            ),
        )

        assertEquals(listOf("Hello World"), texts(document))
    }

    @Test
    fun tabsBreaksAndNoBreakHyphensBecomeCharacters() {
        val document = parse(
            DocxFixtures.paragraphOf(
                DocxFixtures.run("a"),
                DocxFixtures.runOf("<w:tab/>"),
                DocxFixtures.run("b"),
                DocxFixtures.runOf("<w:br/>"),
                DocxFixtures.run("c"),
                DocxFixtures.runOf("<w:noBreakHyphen/>"),
                DocxFixtures.run("d"),
            ),
        )

        assertEquals(listOf("a\tb\nc\u2011d"), texts(document))
    }

    @Test
    fun tabStopDefinitionIsNotText() {
        val document = parse(
            DocxFixtures.paragraphOf(
                DocxFixtures.run("缩进"),
                properties = "<w:tabs><w:tab w:val=\"left\" w:pos=\"420\"/></w:tabs>",
            ),
        )

        assertEquals(listOf("缩进"), texts(document))
    }

    // ------------------------------------------------------------ 修订

    @Test
    fun deletedAndMovedContentIsDroppedInsertedContentKept() {
        val document = parse(
            DocxFixtures.paragraphOf(
                DocxFixtures.run("保留"),
                "<w:del w:id=\"1\" w:author=\"a\"><w:r><w:delText>删除</w:delText></w:r></w:del>",
                "<w:moveFrom w:id=\"2\" w:author=\"a\"><w:r><w:delText>移走</w:delText></w:r></w:moveFrom>",
                "<w:ins w:id=\"3\" w:author=\"a\">" + DocxFixtures.run("插入") + "</w:ins>",
            ),
        )

        assertEquals(listOf("保留插入"), texts(document))
    }

    // ------------------------------------------------------------ 域

    @Test
    fun fieldInstructionIsNotTextButResultIs() {
        val document = parse(
            DocxFixtures.paragraphOf(
                DocxFixtures.run("第"),
                "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r>",
                "<w:r><w:instrText> PAGE </w:instrText></w:r>",
                "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r>",
                DocxFixtures.run("7"),
                "<w:r><w:fldChar w:fldCharType=\"end\"/></w:r>",
                DocxFixtures.run("页"),
            ),
        )

        assertEquals(listOf("第7页"), texts(document))
    }

    @Test
    fun tableOfContentsFieldIsDropped() {
        val document = parse(
            DocxFixtures.paragraphOf(
                "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r>",
                "<w:r><w:instrText> TOC \\o \"1-3\" \\h </w:instrText></w:r>",
                "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r>",
                DocxFixtures.run("第一章 .......... 1"),
                "<w:r><w:fldChar w:fldCharType=\"end\"/></w:r>",
                DocxFixtures.run("正文"),
            ),
        )

        assertEquals(listOf("正文"), texts(document))
    }

    // ------------------------------------------------------------ 表格

    @Test
    fun tableRowsAreFlattenedWithTabs() {
        val document = parse(
            DocxFixtures.table(
                DocxFixtures.row(DocxFixtures.cell(DocxFixtures.paragraph("A1")), DocxFixtures.cell(DocxFixtures.paragraph("B1"))),
                DocxFixtures.row(DocxFixtures.cell(DocxFixtures.paragraph("A2")), DocxFixtures.cell(DocxFixtures.paragraph("B2"))),
            ),
        )

        assertEquals(listOf("A1\tB1", "A2\tB2"), texts(document))
    }

    @Test
    fun emptyTableRowsAreDropped() {
        val document = parse(
            DocxFixtures.table(
                DocxFixtures.row(DocxFixtures.cell(DocxFixtures.paragraph("")), DocxFixtures.cell(DocxFixtures.paragraph(""))),
                DocxFixtures.row(DocxFixtures.cell(DocxFixtures.paragraph("有字"))),
            ),
        )

        assertEquals(listOf("有字"), texts(document))
    }

    @Test
    fun paragraphsInsideCellAreJoinedWithSpace() {
        val document = parse(
            DocxFixtures.table(
                DocxFixtures.row(
                    DocxFixtures.cell(DocxFixtures.paragraph("行一"), DocxFixtures.paragraph("行二")),
                ),
            ),
        )

        assertEquals(listOf("行一 行二"), texts(document))
    }

    @Test
    fun nestedTableRowsMergeIntoOuterCell() {
        val document = parse(
            DocxFixtures.table(
                DocxFixtures.row(
                    DocxFixtures.cell(
                        DocxFixtures.paragraph("外"),
                        DocxFixtures.table(
                            DocxFixtures.row(
                                DocxFixtures.cell(DocxFixtures.paragraph("内一")),
                                DocxFixtures.cell(DocxFixtures.paragraph("内二")),
                            ),
                        ),
                    ),
                ),
            ),
        )

        assertEquals(listOf("外 内一\t内二"), texts(document))
    }

    // ------------------------------------------------------------ 图片

    @Test
    fun drawingBecomesImageParagraph() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val document = parseWithMedia(
            body = DocxFixtures.paragraph("前") +
                DocxFixtures.paragraphOf(DocxFixtures.drawing("rId5", alt = "插图")) +
                DocxFixtures.paragraph("后"),
            media = mapOf("media/image1.png" to bytes),
            relationships = DocxFixtures.relationships("rId5" to "media/image1.png"),
        )

        assertEquals(listOf("前", "", "后"), texts(document))
        val image = document.paragraphs[1].image
        assertNotNull(image)
        assertArrayEquals(bytes, image!!.bytes)
        assertEquals("docx:word/media/image1.png", image.key)
        assertEquals("插图", image.alt)
    }

    @Test
    fun repeatedImageKeepsStableKeyAndSharedBytes() {
        val bytes = byteArrayOf(9, 8, 7)
        val document = parseWithMedia(
            body = DocxFixtures.paragraphOf(DocxFixtures.drawing("rId5")) +
                DocxFixtures.paragraphOf(DocxFixtures.drawing("rId5")),
            media = mapOf("media/image1.png" to bytes),
            relationships = DocxFixtures.relationships("rId5" to "media/image1.png"),
        )

        val first = document.paragraphs[0].image
        val second = document.paragraphs[1].image
        assertNotNull(first)
        assertNotNull(second)
        assertEquals(first!!.key, second!!.key)
        assertSame(first.bytes, second.bytes)
    }

    @Test
    fun oversizedImageIsDropped() {
        val tooBig = ByteArray(TextImage.MAX_BYTES + 1)
        val document = parseWithMedia(
            body = DocxFixtures.paragraph("前") + DocxFixtures.paragraphOf(DocxFixtures.drawing("rId5")),
            media = mapOf("media/huge.png" to tooBig),
            relationships = DocxFixtures.relationships("rId5" to "media/huge.png"),
        )

        assertEquals(listOf("前"), texts(document))
    }

    @Test
    fun legacyPictureBecomesImageParagraph() {
        val bytes = byteArrayOf(5, 5)
        val document = parseWithMedia(
            body = DocxFixtures.paragraphOf(DocxFixtures.legacyPicture("rId9")),
            media = mapOf("media/legacy.jpg" to bytes),
            relationships = DocxFixtures.relationships("rId9" to "media/legacy.jpg"),
        )

        assertEquals(1, document.paragraphs.size)
        assertEquals("docx:word/media/legacy.jpg", document.paragraphs[0].image?.key)
    }

    @Test
    fun imageInsideTableIsDropped() {
        val document = parseWithMedia(
            body = DocxFixtures.table(
                DocxFixtures.row(DocxFixtures.cell(DocxFixtures.paragraphOf(DocxFixtures.drawing("rId5")))),
            ),
            media = mapOf("media/image1.png" to byteArrayOf(1)),
            relationships = DocxFixtures.relationships("rId5" to "media/image1.png"),
        )

        assertTrue(document.paragraphs.isEmpty())
    }

    @Test
    fun unsupportedVectorImageIsIgnored() {
        val document = parseWithMedia(
            body = DocxFixtures.paragraphOf(DocxFixtures.drawing("rId5")),
            media = mapOf("media/image1.emf" to byteArrayOf(1, 2)),
            relationships = DocxFixtures.relationships("rId5" to "media/image1.emf"),
        )

        assertTrue(document.paragraphs.isEmpty())
    }

    // ------------------------------------------------------------ 编号

    @Test
    fun bulletAndNumberedPrefixes() {
        val document = parse(
            body = DocxFixtures.paragraph("要点一", DocxFixtures.numberingProperty("1")) +
                DocxFixtures.paragraph("要点二", DocxFixtures.numberingProperty("1")) +
                DocxFixtures.paragraph("第一步", DocxFixtures.numberingProperty("2")) +
                DocxFixtures.paragraph("第二步", DocxFixtures.numberingProperty("2")),
            extras = mapOf(DocxFixtures.NUMBERING_PART to numberingXml()),
        )

        assertEquals(listOf("\u2022 要点一", "\u2022 要点二", "1. 第一步", "2. 第二步"), texts(document))
    }

    @Test
    fun numberingRestartsPerNumId() {
        val document = parse(
            body = DocxFixtures.paragraph("甲", DocxFixtures.numberingProperty("2")) +
                DocxFixtures.paragraph("乙", DocxFixtures.numberingProperty("2")) +
                DocxFixtures.paragraph("丙", DocxFixtures.numberingProperty("3")) +
                DocxFixtures.paragraph("丁", DocxFixtures.numberingProperty("3")),
            extras = mapOf(
                DocxFixtures.NUMBERING_PART to DocxFixtures.numbering(
                    DocxFixtures.abstractNum("10", DocxFixtures.level(0, "decimal", "%1.")),
                    DocxFixtures.num("2", "10"),
                    DocxFixtures.num("3", "10"),
                ),
            ),
        )

        assertEquals(listOf("1. 甲", "2. 乙", "1. 丙", "2. 丁"), texts(document))
    }

    @Test
    fun brokenNumberingFallsBackToPlainParagraph() {
        val document = parse(
            body = DocxFixtures.paragraph("正文", DocxFixtures.numberingProperty("1")),
            extras = mapOf(DocxFixtures.NUMBERING_PART to "<w:numbering><w:abstractNum"),
        )

        assertEquals(listOf("正文"), texts(document))
    }

    @Test
    fun numberingInheritedFromStyleIsApplied() {
        val document = parse(
            body = DocxFixtures.paragraph("样式编号", DocxFixtures.styleProperty("ListParagraph")),
            extras = mapOf(
                DocxFixtures.STYLES_PART to DocxFixtures.styles(
                    "<w:style w:type=\"paragraph\" w:styleId=\"ListParagraph\">" +
                        "<w:name w:val=\"List Paragraph\"/>" +
                        "<w:pPr><w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"2\"/></w:numPr></w:pPr>" +
                        "</w:style>",
                ),
                DocxFixtures.NUMBERING_PART to numberingXml(),
            ),
        )

        assertEquals(listOf("1. 样式编号"), texts(document))
    }

    @Test
    fun explicitNumIdZeroCancelsStyleNumbering() {
        val document = parse(
            body = DocxFixtures.paragraph("取消编号", DocxFixtures.numberingProperty("0")),
            extras = mapOf(
                DocxFixtures.STYLES_PART to DocxFixtures.styles(
                    "<w:style w:type=\"paragraph\" w:styleId=\"ListParagraph\">" +
                        "<w:pPr><w:numPr><w:numId w:val=\"2\"/></w:numPr></w:pPr></w:style>",
                ),
                DocxFixtures.NUMBERING_PART to numberingXml(),
            ),
        )

        assertEquals(listOf("取消编号"), texts(document))
    }

    // ------------------------------------------------------- 文本框与注音

    @Test
    fun textBoxParagraphIsKept() {
        val document = parse(
            DocxFixtures.paragraphOf(
                "<w:r><w:pict><v:shape><v:textbox><w:txbxContent>" +
                    DocxFixtures.paragraph("框内") +
                    "</w:txbxContent></v:textbox></v:shape></w:pict></w:r>",
                DocxFixtures.run("外圈"),
            ),
        )

        assertEquals(listOf("框内", "外圈"), texts(document))
    }

    @Test
    fun rubyGuideTextIsDropped() {
        val document = parse(
            DocxFixtures.paragraphOf(
                "<w:ruby><w:rubyPr><w:rubyAlign w:val=\"distributeSpace\"/></w:rubyPr>" +
                    "<w:rt>" + DocxFixtures.run("とう") + "</w:rt>" +
                    "<w:rubyBase>" + DocxFixtures.run("東") + "</w:rubyBase></w:ruby>",
            ),
        )

        assertEquals(listOf("東"), texts(document))
    }

    // ------------------------------------------------------------ 坏包

    @Test
    fun missingDocumentPartThrows() {
        val file = DocxFixtures.fileOfParts(
            temporary.root,
            mapOf(DocxFixtures.STYLES_PART to DocxFixtures.styles().toByteArray()),
        )

        val error = assertThrows(DocxParseException::class.java) { DocxParser.parse(file) }
        assertTrue(error.message!!.startsWith("DOCX_PARSE: "))
        assertTrue(error.message!!.contains("word/document.xml"))
    }

    @Test
    fun notAZipFileThrows() {
        val file = java.io.File(temporary.root, "broken.docx")
        file.writeText("这不是 zip")

        val error = assertThrows(DocxParseException::class.java) { DocxParser.parse(file) }
        assertTrue(error.message!!.startsWith("DOCX_PARSE: "))
    }

    @Test
    fun missingFileThrows() {
        val file = java.io.File(temporary.root, "absent.docx")

        val error = assertThrows(DocxParseException::class.java) { DocxParser.parse(file) }
        assertTrue(error.message!!.startsWith("DOCX_PARSE: "))
    }

    @Test
    fun malformedDocumentXmlThrows() {
        val file = DocxFixtures.fileOfParts(
            temporary.root,
            mapOf(DocxFixtures.DOCUMENT_PART to "<w:document><w:body><w:p>".toByteArray()),
        )

        val error = assertThrows(DocxParseException::class.java) { DocxParser.parse(file) }
        assertTrue(error.message!!.startsWith("DOCX_PARSE: "))
    }

    @Test
    fun doctypeAndExternalEntitiesAreRejected() {
        val file = DocxFixtures.fileOfParts(
            temporary.root,
            mapOf(
                DocxFixtures.DOCUMENT_PART to
                    DocxFixtures.documentWithDoctype(DocxFixtures.paragraph("&xxe;")).toByteArray(),
            ),
        )

        val error = assertThrows(DocxParseException::class.java) { DocxParser.parse(file) }
        assertTrue(error.message!!.startsWith("DOCX_PARSE: "))
        assertTrue(!error.message!!.contains("root:"))
    }

    // ------------------------------------------------------------ 规模

    @Test
    fun largeDocumentKeepsDocumentOrder() {
        val count = 5000
        val body = StringBuilder(count * 80)
        for (index in 0 until count) {
            body.append(DocxFixtures.paragraph("段落" + index))
        }

        val document = parse(body.toString())

        assertEquals(count, document.paragraphs.size)
        assertEquals("段落0", document.paragraphs.first().text)
        assertEquals("段落" + (count - 1), document.paragraphs.last().text)
    }

    // --------------------------------------------------- 容器与兼容性

    @Test
    fun simpleFieldTableOfContentsIsDropped() {
        val document = parse(
            DocxFixtures.paragraphOf(
                "<w:fldSimple w:instr=\" TOC \\o &quot;1-3&quot; \">" + DocxFixtures.run("第一章 1") + "</w:fldSimple>",
                DocxFixtures.run("正文"),
            ),
        )

        assertEquals(listOf("正文"), texts(document))
    }

    @Test
    fun simpleFieldKeepsItsResult() {
        val document = parse(
            DocxFixtures.paragraphOf(
                "<w:fldSimple w:instr=\" PAGE \">" + DocxFixtures.run("7") + "</w:fldSimple>",
            ),
        )

        assertEquals(listOf("7"), texts(document))
    }

    @Test
    fun markupCompatibilityFallbackIsIgnored() {
        val document = parse(
            DocxFixtures.paragraphOf(
                "<mc:AlternateContent>" +
                    "<mc:Choice Requires=\"wps\">" + DocxFixtures.run("新版文字") + "</mc:Choice>" +
                    "<mc:Fallback>" + DocxFixtures.run("旧版文字") + "</mc:Fallback>" +
                    "</mc:AlternateContent>",
            ),
        )

        assertEquals(listOf("新版文字"), texts(document))
    }

    @Test
    fun hyperlinkAndContentControlTextAreKept() {
        val document = parse(
            DocxFixtures.paragraphOf(
                "<w:hyperlink r:id=\"rId9\">" + DocxFixtures.run("链接文字") + "</w:hyperlink>",
                "<w:sdt><w:sdtContent>" + DocxFixtures.run("控件文字") + "</w:sdtContent></w:sdt>",
            ),
        )

        assertEquals(listOf("链接文字控件文字"), texts(document))
    }

    @Test
    fun headingInsideTableIsFlattenedWithoutLevel() {
        val document = parse(
            body = DocxFixtures.table(
                DocxFixtures.row(
                    DocxFixtures.cell(DocxFixtures.paragraph("表内标题", DocxFixtures.styleProperty("Heading1"))),
                ),
            ),
            extras = mapOf(
                DocxFixtures.STYLES_PART to DocxFixtures.styles(
                    DocxFixtures.style("Heading1", "heading 1", outlineLevel = 0),
                ),
            ),
        )

        assertEquals(listOf("表内标题"), texts(document))
        assertEquals(0, document.paragraphs[0].headingLevel)
    }

    @Test
    fun deeplyNestedTablesDoNotOverflowAndKeepInnerText() {
        var body = DocxFixtures.paragraph("最内层")
        repeat(12) {
            body = DocxFixtures.table(DocxFixtures.row(DocxFixtures.cell(body)))
        }

        val document = parse(body)

        assertEquals(1, document.paragraphs.size)
        assertTrue(document.paragraphs[0].text.contains("最内层"))
    }

    @Test
    fun deeplyNestedTextBoxesDoNotOverflow() {
        var body = DocxFixtures.paragraph("最内层")
        repeat(40) {
            body = DocxFixtures.paragraphOf(
                "<w:r><w:pict><v:shape><v:textbox><w:txbxContent>" +
                    body +
                    "</w:txbxContent></v:textbox></v:shape></w:pict></w:r>",
            )
        }

        val document = parse(body)

        assertTrue(texts(document).joinToString(" ").contains("最内层"))
    }

    @Test
    fun veryLongSingleParagraphIsKeptIntact() {
        val text = "长".repeat(200_000)

        val document = parse(DocxFixtures.paragraph(text))

        assertEquals(1, document.paragraphs.size)
        assertEquals(text, document.paragraphs[0].text)
    }

    // ------------------------------------------------------------ 工具

    private fun parse(body: String, extras: Map<String, String> = emptyMap()): DocxDocument =
        DocxParser.parse(DocxFixtures.file(temporary.root, body, extras))

    private fun parseWithMedia(
        body: String,
        media: Map<String, ByteArray>,
        relationships: String? = null,
    ): DocxDocument {
        val parts = LinkedHashMap<String, ByteArray>()
        parts[DocxFixtures.DOCUMENT_PART] = DocxFixtures.document(body).toByteArray(Charsets.UTF_8)
        if (relationships != null) {
            parts[DocxFixtures.RELATIONSHIPS_PART] = relationships.toByteArray(Charsets.UTF_8)
        }
        for ((entryName, bytes) in media) {
            parts["word/" + entryName] = bytes
        }
        return DocxParser.parse(DocxFixtures.fileOfParts(temporary.root, parts))
    }

    private fun texts(document: DocxDocument): List<String> = document.paragraphs.map { it.text }

    /** 项目符号 + 十进制两套编号，两套 abstractNum 各配一个 numId。 */
    private fun numberingXml(): String = DocxFixtures.numbering(
        DocxFixtures.abstractNum("0", DocxFixtures.level(0, "bullet", "\u2022")),
        DocxFixtures.abstractNum("1", DocxFixtures.level(0, "decimal", "%1.")),
        DocxFixtures.num("1", "0"),
        DocxFixtures.num("2", "1"),
    )
}

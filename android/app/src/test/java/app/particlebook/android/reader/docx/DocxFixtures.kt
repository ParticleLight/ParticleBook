package app.particlebook.android.reader.docx

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 现场构造最小 docx 的测试夹具。
 *
 * 为什么用代码拼而不是提交二进制 fixture：二进制包在 review 里不可读、改一个标签要重新打包，
 * 而且 zip 的压缩参数一变，历史用例就悄悄换了输入。这里每个用例只写它关心的那几个元素，
 * 其余骨架由本文件补齐。
 */
internal object DocxFixtures {

    const val DOCUMENT_PART = "word/document.xml"
    const val STYLES_PART = "word/styles.xml"
    const val NUMBERING_PART = "word/numbering.xml"
    const val RELATIONSHIPS_PART = "word/_rels/document.xml.rels"
    const val CORE_PART = "docProps/core.xml"

    private const val XML_DECLARATION =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"

    private const val NAMESPACES =
        "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" " +
            "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" " +
            "xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\" " +
            "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" " +
            "xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\" " +
            "xmlns:v=\"urn:schemas-microsoft-com:vml\" " +
            "xmlns:mc=\"http://schemas.openxmlformats.org/markup-compatibility/2006\""

    // ------------------------------------------------------------------ 正文

    fun document(body: String): String =
        XML_DECLARATION + "<w:document " + NAMESPACES + "><w:body>" + body + "</w:body></w:document>"

    /** 根元素前带 DOCTYPE 的正文：XXE 用例专用。 */
    fun documentWithDoctype(body: String): String =
        XML_DECLARATION +
            "<!DOCTYPE w:document [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>" +
            "<w:document " + NAMESPACES + "><w:body>" + body + "</w:body></w:document>"

    /** 单个文字段落。[properties] 是 w:pPr 的子元素。 */
    fun paragraph(text: String, properties: String = ""): String =
        "<w:p>" + paragraphProperties(properties) + (if (text.isEmpty()) "" else run(text)) + "</w:p>"

    /** 段落内容自己拼（多个 run、图片、嵌套段落都走这里）。 */
    fun paragraphOf(vararg children: String, properties: String = ""): String =
        "<w:p>" + paragraphProperties(properties) + children.joinToString("") + "</w:p>"

    private fun paragraphProperties(properties: String): String =
        if (properties.isEmpty()) "" else "<w:pPr>" + properties + "</w:pPr>"

    fun run(text: String): String = "<w:r><w:t xml:space=\"preserve\">" + escape(text) + "</w:t></w:r>"

    /** 不经转义的 run：用来塞 w:tab / w:br / w:noBreakHyphen 这类空元素。 */
    fun runOf(vararg children: String): String = "<w:r>" + children.joinToString("") + "</w:r>"

    fun styleProperty(styleId: String): String =
        "<w:pStyle w:val=\"" + escape(styleId) + "\"/>"

    fun outlineProperty(level: Int): String = "<w:outlineLvl w:val=\"" + level + "\"/>"

    fun numberingProperty(numId: String, ilvl: Int = 0): String =
        "<w:numPr><w:ilvl w:val=\"" + ilvl + "\"/><w:numId w:val=\"" + numId + "\"/></w:numPr>"

    fun table(vararg rows: String): String =
        "<w:tbl><w:tblPr><w:tblW w:w=\"0\" w:type=\"auto\"/></w:tblPr>" + rows.joinToString("") + "</w:tbl>"

    fun row(vararg cells: String): String = "<w:tr>" + cells.joinToString("") + "</w:tr>"

    fun cell(vararg paragraphs: String): String = "<w:tc>" + paragraphs.joinToString("") + "</w:tc>"

    /** DrawingML 图片（Word 2007+ 的默认形状）。 */
    fun drawing(relationshipId: String, alt: String? = null): String {
        val description = if (alt == null) "" else " descr=\"" + escape(alt) + "\""
        return "<w:r><w:drawing><wp:inline>" +
            "<wp:docPr id=\"1\" name=\"Picture 1\"" + description + "/>" +
            "<a:graphic><a:graphicData uri=\"http://schemas.openxmlformats.org/drawingml/2006/picture\">" +
            "<pic:pic><pic:blipFill><a:blip r:embed=\"" + escape(relationshipId) + "\"/></pic:blipFill></pic:pic>" +
            "</a:graphicData></a:graphic></wp:inline></w:drawing></w:r>"
    }

    /** 兼容模式的老式图片（VML），Word 97-2003 文档升级后仍会保留。 */
    fun legacyPicture(relationshipId: String): String =
        "<w:r><w:pict><v:shape style=\"width:10pt;height:10pt\">" +
            "<v:imagedata r:id=\"" + escape(relationshipId) + "\"/></v:shape></w:pict></w:r>"

    // ---------------------------------------------------------------- 样式表

    fun style(
        styleId: String,
        name: String?,
        outlineLevel: Int? = null,
        basedOn: String? = null,
    ): String {
        val children = StringBuilder()
        if (name != null) children.append("<w:name w:val=\"").append(escape(name)).append("\"/>")
        if (basedOn != null) children.append("<w:basedOn w:val=\"").append(escape(basedOn)).append("\"/>")
        if (outlineLevel != null) {
            children.append("<w:pPr><w:outlineLvl w:val=\"").append(outlineLevel).append("\"/></w:pPr>")
        }
        return "<w:style w:type=\"paragraph\" w:styleId=\"" + escape(styleId) + "\">" +
            children + "</w:style>"
    }

    fun styles(vararg styles: String): String =
        XML_DECLARATION + "<w:styles " +
            "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
            styles.joinToString("") + "</w:styles>"

    // ---------------------------------------------------------------- 编号表

    fun level(ilvl: Int, format: String, text: String? = null, start: Int? = null): String {
        val body = StringBuilder()
        if (start != null) body.append("<w:start w:val=\"").append(start).append("\"/>")
        body.append("<w:numFmt w:val=\"").append(escape(format)).append("\"/>")
        if (text != null) body.append("<w:lvlText w:val=\"").append(escape(text)).append("\"/>")
        return "<w:lvl w:ilvl=\"" + ilvl + "\">" + body + "</w:lvl>"
    }

    fun abstractNum(abstractNumberId: String, vararg levels: String): String =
        "<w:abstractNum w:abstractNumId=\"" + escape(abstractNumberId) + "\">" +
            levels.joinToString("") + "</w:abstractNum>"

    fun num(numId: String, abstractNumberId: String): String =
        "<w:num w:numId=\"" + escape(numId) + "\">" +
            "<w:abstractNumId w:val=\"" + escape(abstractNumberId) + "\"/></w:num>"

    fun numbering(vararg parts: String): String =
        XML_DECLARATION + "<w:numbering " +
            "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
            parts.joinToString("") + "</w:numbering>"

    // ------------------------------------------------------------ 关系与元数据

    fun relationships(vararg entries: Pair<String, String>): String {
        val body = StringBuilder()
        for ((id, target) in entries) {
            body.append("<Relationship Id=\"").append(escape(id))
                .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\"")
                .append(" Target=\"").append(escape(target)).append("\"/>")
        }
        return relationshipsXml(body.toString())
    }

    fun relationshipsXml(body: String): String =
        XML_DECLARATION + "<Relationships " +
            "xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
            body + "</Relationships>"

    fun core(title: String? = null, creator: String? = null): String {
        val body = StringBuilder()
        if (title != null) body.append("<dc:title>").append(escape(title)).append("</dc:title>")
        if (creator != null) body.append("<dc:creator>").append(escape(creator)).append("</dc:creator>")
        return XML_DECLARATION + "<cp:coreProperties " +
            "xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\">" + body + "</cp:coreProperties>"
    }

    // ------------------------------------------------------------------ 落盘

    fun file(folder: File, body: String, extras: Map<String, String> = emptyMap(), name: String = "book.docx"): File {
        val parts = LinkedHashMap<String, ByteArray>()
        parts[DOCUMENT_PART] = document(body).toByteArray(Charsets.UTF_8)
        for ((partName, value) in extras) {
            parts[partName] = value.toByteArray(Charsets.UTF_8)
        }
        return fileOfParts(folder, parts, name)
    }

    fun fileOfParts(folder: File, parts: Map<String, ByteArray>, name: String = "book.docx"): File {
        val file = File(folder, name)
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            for ((entryName, bytes) in parts) {
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }

    fun escape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}

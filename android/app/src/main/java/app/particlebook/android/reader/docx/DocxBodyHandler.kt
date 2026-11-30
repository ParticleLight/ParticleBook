package app.particlebook.android.reader.docx

import app.particlebook.android.reader.text.TextParagraph
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

/**
 * word/document.xml → 段落流。
 *
 * 投影规则（阅读器只有「标题 + 正文 + 插图」三种块，表格没有专用 UI）：
 * - 每个 w:p 产出一个文字段落，段内 w:t 直接拼接，w:tab → 制表符，w:br / w:cr → 换行；
 * - 段落里出现图片时，图片前的那截文字先落成一段，图片自己再占一段（TextParagraph.image），
 *   这样滚动位置、进度、目录都还能按段落下标算；
 * - w:tbl 按行拍平：单元格文本用制表符连接，整行空白的行丢弃，嵌套表格的行并入外层单元格；
 *   表格里不产出图片段（一张图会把「一行一段」的序号关系打碎）；
 * - 删除 / 移动前的内容（w:del / w:moveFrom）整棵子树丢弃，插入 / 移动后的内容（w:ins / w:moveTo）保留；
 * - 域代码（w:instrText）不产出文字，只保留域结果；目录域（TOC）的结果整块丢弃——
 *   它是标题的重复清单，还会带上页码，混进正文只会让读者以为书里多了几十行；
 * - 空白段落不产出（阅读器自己会给段间距，留着就是一串空行）。
 *
 * 深度都用显式栈 + 上限，不用递归：document.xml 来自外部文件，嵌套可以任意深，递归一定炸栈。
 */
internal class DocxBodyHandler(
    private val styles: DocxStyles,
    private val numbering: DocxNumbering,
    private val media: DocxMedia,
) : DefaultHandler() {

    /** 按文档顺序铺平的正文块。 */
    val paragraphs = ArrayList<TextParagraph>()

    /** 段落栈：文本框（w:txbxContent）里的 w:p 会套在外层 w:p 内部。 */
    private val paragraphStates = ArrayDeque<ParagraphState>()

    private val tables = ArrayDeque<TableState>()
    private val fields = ArrayDeque<FieldState>()

    private var skippedParagraphDepth = 0
    private var ignoredTableDepth = 0
    private var paragraphPropertiesDepth = 0
    private var numberingPropertiesDepth = 0
    private var textDepth = 0
    private var deletedDepth = 0
    private var fallbackDepth = 0
    private var rubyDepth = 0
    private var instructionDepth = 0
    private var skippingFieldDepth = 0
    private var drawingDepth = 0
    private var pictureDepth = 0
    private var fillDepth = 0
    private var alternativeText: String? = null

    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
        when (DocxXml.elementName(localName, qName)) {
            "p" -> beginParagraph()

            "pPr" -> paragraphPropertiesDepth++
            "pStyle" -> if (paragraphPropertiesDepth > 0) {
                paragraphStates.lastOrNull()?.styleId = DocxXml.attribute(attributes, "val")
            }

            "outlineLvl" -> if (paragraphPropertiesDepth > 0) {
                paragraphStates.lastOrNull()?.outlineLevel = DocxXml.attribute(attributes, "val")?.toIntOrNull()
            }

            "numPr" -> if (paragraphPropertiesDepth > 0) numberingPropertiesDepth++
            "numId" -> if (numberingPropertiesDepth > 0) {
                paragraphStates.lastOrNull()?.numberId = DocxXml.attribute(attributes, "val")
            }

            "ilvl" -> if (numberingPropertiesDepth > 0) {
                paragraphStates.lastOrNull()?.numberLevel = DocxXml.attribute(attributes, "val")?.toIntOrNull()
            }

            // 只有 w:t 里的字符是正文；w:delText / w:instrText 由 characters 里的 textDepth 挡掉。
            "t" -> textDepth++

            // w:tab 在 pPr 里是制表位定义（w:tabs/w:tab），不能变成正文里的制表符。
            "tab" -> if (paragraphPropertiesDepth == 0 && !isSuppressed()) appendText(TAB)
            "br", "cr" -> if (!isSuppressed()) appendText(NEW_LINE)
            "noBreakHyphen" -> if (!isSuppressed()) appendText(NO_BREAK_HYPHEN)

            "del", "moveFrom" -> deletedDepth++
            "rt" -> rubyDepth++
            "Fallback" -> fallbackDepth++

            "instrText" -> instructionDepth++
            "fldChar" -> onFieldCharacter(DocxXml.attribute(attributes, "fldCharType"))
            "fldSimple" -> beginSimpleField(DocxXml.attribute(attributes, "instr"))

            "tbl" -> beginTable()
            "tc" -> tables.lastOrNull()?.let { if (ignoredTableDepth == 0) it.cell.setLength(0) }
            "tr" -> Unit

            "drawing", "pict" -> {
                drawingDepth++
                if (drawingDepth == 1) alternativeText = null
            }

            // wp:docPr 是图片的替代文本来源（无障碍描述），拿不到时退回条目名。
            "docPr" -> if (drawingDepth > 0) {
                alternativeText = DocxXml.attribute(attributes, "descr")?.takeIf { it.isNotBlank() }
                    ?: DocxXml.attribute(attributes, "title")?.takeIf { it.isNotBlank() }
                    ?: alternativeText
            }

            "shape" -> if (drawingDepth > 0 && alternativeText == null) {
                alternativeText = DocxXml.attribute(attributes, "alt")?.takeIf { it.isNotBlank() }
            }

            "pic" -> pictureDepth++
            // v:fill 里的 imagedata 是形状的填充图，不是插图；pic:blipFill 不会命中这里（本地名不同）。
            "fill" -> fillDepth++
            "blip" -> if (pictureDepth > 0) emitImage(DocxXml.attribute(attributes, "embed"))
            "imagedata" -> if (fillDepth == 0) emitImage(DocxXml.attribute(attributes, "id"))
        }
    }

    override fun endElement(uri: String?, localName: String?, qName: String?) {
        when (DocxXml.elementName(localName, qName)) {
            "p" -> endParagraph()

            "pPr" -> if (paragraphPropertiesDepth > 0) paragraphPropertiesDepth--
            "numPr" -> if (numberingPropertiesDepth > 0) numberingPropertiesDepth--
            "t" -> if (textDepth > 0) textDepth--

            "del", "moveFrom" -> if (deletedDepth > 0) deletedDepth--
            "rt" -> if (rubyDepth > 0) rubyDepth--
            "Fallback" -> if (fallbackDepth > 0) fallbackDepth--

            "instrText" -> if (instructionDepth > 0) instructionDepth--
            "fldSimple" -> endSimpleField()

            "tbl" -> endTable()
            "tc" -> endCell()
            "tr" -> endRow()

            "drawing", "pict" -> {
                if (drawingDepth > 0) drawingDepth--
                if (drawingDepth == 0) alternativeText = null
            }

            "pic" -> if (pictureDepth > 0) pictureDepth--
            "fill" -> if (fillDepth > 0) fillDepth--
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (length <= 0) return
        if (instructionDepth > 0) {
            fields.lastOrNull()?.instruction?.append(ch, start, length)
            return
        }
        if (textDepth <= 0 || isSuppressed()) return
        paragraphStates.lastOrNull()?.text?.append(ch, start, length)
    }

    // ------------------------------------------------------------------ 段落

    private fun beginParagraph() {
        if (paragraphStates.size >= MAX_PARAGRAPH_DEPTH) {
            skippedParagraphDepth++
            return
        }
        paragraphStates.addLast(ParagraphState())
    }

    private fun endParagraph() {
        if (skippedParagraphDepth > 0) {
            skippedParagraphDepth--
            return
        }
        val state = paragraphStates.removeLastOrNull() ?: return
        flushParagraph(state)
    }

    private fun flushParagraph(state: ParagraphState) {
        if (state.text.isNotEmpty()) {
            val raw = state.text.toString()
            state.text.setLength(0)
            emitBlock(raw, state)
            return
        }
        // 空段不产出段落，但 Word 里空的项目符号段照样占一个号：这里把计数器推进，
        // 免得后面正文的序号凭空跳一位。
        takePrefix(state)
    }

    private fun emitBlock(raw: String, state: ParagraphState) {
        val body = raw.trim()
        val prefix = takePrefix(state)
        if (tables.isNotEmpty()) {
            if (body.isNotEmpty()) tables.last().appendCell(prefix + body)
            return
        }
        if (body.isEmpty()) return
        paragraphs += TextParagraph(prefix + body, styles.headingLevel(state.styleId, state.outlineLevel))
    }

    /** 编号前缀；每个段落只取一次（图片把一段切成两截时，前缀只挂在前半截）。 */
    private fun takePrefix(state: ParagraphState): String {
        if (state.prefixTaken) return ""
        state.prefixTaken = true
        val inherited = if (state.numberId == null) styles.numbering(state.styleId) else null
        val numberId = state.numberId ?: inherited?.numId ?: return ""
        // numId 0 是 Word 里「显式取消编号」的写法，不能退回样式继承。
        if (numberId == "0") return ""
        return numbering.prefix(numberId, state.numberLevel ?: inherited?.ilvl ?: 0) ?: ""
    }

    // ------------------------------------------------------------------ 表格

    private fun beginTable() {
        if (tables.size >= MAX_TABLE_DEPTH) {
            // 超过上限的表格不再单独建帧：它的文字继续流进当前单元格，结构退化但不会丢字。
            ignoredTableDepth++
            return
        }
        tables.addLast(TableState())
    }

    private fun endTable() {
        if (ignoredTableDepth > 0) {
            ignoredTableDepth--
            return
        }
        tables.removeLastOrNull()
    }

    private fun endCell() {
        if (ignoredTableDepth > 0) return
        val table = tables.lastOrNull() ?: return
        table.cells.add(table.cell.toString().trim())
        table.cell.setLength(0)
    }

    /** 一行结束：单元格用制表符连成一行；整行空白丢弃；嵌套表格的行并进外层单元格。 */
    private fun endRow() {
        if (ignoredTableDepth > 0) return
        val table = tables.lastOrNull() ?: return
        val row = table.cells.joinToString(CELL_SEPARATOR).trim()
        table.cells.clear()
        if (row.isEmpty()) return
        if (tables.size >= 2) {
            tables[tables.size - 2].appendCell(row)
        } else {
            paragraphs += TextParagraph(row)
        }
    }

    // ------------------------------------------------------------------ 图片

    private fun emitImage(relationshipId: String?) {
        if (relationshipId.isNullOrBlank() || isSuppressed()) return
        // 表格里只拍平文字：一张图会打断「一行一段」的对应关系，阅读顺序反而更乱。
        if (tables.isNotEmpty()) return
        val state = paragraphStates.lastOrNull() ?: return
        if (state.text.isNotEmpty()) {
            val raw = state.text.toString()
            state.text.setLength(0)
            emitBlock(raw, state)
        }
        val image = media.image(relationshipId, alternativeText ?: "") ?: return
        paragraphs += TextParagraph("", image = image)
    }

    // ------------------------------------------------------------------ 域

    private fun onFieldCharacter(type: String?) {
        when (type?.lowercase()) {
            "begin" -> {
                if (fields.size >= MAX_FIELD_DEPTH) return
                fields.addLast(FieldState())
            }

            "separate" -> {
                val field = fields.lastOrNull() ?: return
                if (!field.skipped && isTableOfContents(field.instruction)) {
                    field.skipped = true
                    skippingFieldDepth++
                }
            }

            "end" -> popField()
        }
    }

    private fun beginSimpleField(instruction: String?) {
        if (fields.size >= MAX_FIELD_DEPTH) return
        val field = FieldState()
        if (instruction != null) field.instruction.append(instruction)
        if (isTableOfContents(field.instruction)) {
            field.skipped = true
            skippingFieldDepth++
        }
        fields.addLast(field)
    }

    private fun endSimpleField() {
        popField()
    }

    private fun popField() {
        val field = fields.removeLastOrNull() ?: return
        if (field.skipped && skippingFieldDepth > 0) skippingFieldDepth--
    }

    // ------------------------------------------------------------------ 工具

    private fun appendText(value: String) {
        paragraphStates.lastOrNull()?.text?.append(value)
    }

    /** 整棵子树都不该产出文字的容器：删除/移动前内容、mc:Fallback 副本、拼音注音、被跳过的域结果。 */
    private fun isSuppressed(): Boolean =
        deletedDepth > 0 || fallbackDepth > 0 || rubyDepth > 0 || skippingFieldDepth > 0

    private class ParagraphState {
        val text = StringBuilder()
        var styleId: String? = null
        var outlineLevel: Int? = null
        var numberId: String? = null
        var numberLevel: Int? = null
        var prefixTaken: Boolean = false
    }

    private class TableState {
        val cells = ArrayList<String>()
        val cell = StringBuilder()

        fun appendCell(text: String) {
            if (text.isEmpty()) return
            if (cell.isNotEmpty()) cell.append(' ')
            cell.append(text)
        }
    }

    private class FieldState {
        val instruction = StringBuilder()
        var skipped: Boolean = false
    }

    private companion object {
        private const val TAB = "\t"
        private const val NEW_LINE = "\n"

        /** U+2011：w:noBreakHyphen 是不可断行的硬连字符，用普通 '-' 会让「e-mail」被折行拆开。 */
        private const val NO_BREAK_HYPHEN = "\u2011"
        private const val CELL_SEPARATOR = "\t"

        /** 表格嵌套上限：Word 自己最多三层，超过就说明是异常文档，退化成文字流。 */
        private const val MAX_TABLE_DEPTH = 8

        /** 段落嵌套上限（文本框套文本框）。 */
        private const val MAX_PARAGRAPH_DEPTH = 32

        /** 域嵌套上限：域可以套域，但真实文档不会超过几层。 */
        private const val MAX_FIELD_DEPTH = 32

        /** 目录域的指令以 TOC 开头（可能带前导空格）：它的结果是一份标题清单，不是正文。 */
        private fun isTableOfContents(instruction: CharSequence): Boolean {
            val trimmed = instruction.toString().trimStart()
            if (trimmed.length < 3) return false
            if (!trimmed.regionMatches(0, "TOC", 0, 3, ignoreCase = true)) return false
            return trimmed.length == 3 || trimmed[3].isWhitespace()
        }
    }
}

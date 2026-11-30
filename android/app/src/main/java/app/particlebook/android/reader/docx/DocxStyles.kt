package app.particlebook.android.reader.docx

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream

/** 段落编号引用（numId + ilvl）：pPr 直接写的，或沿 basedOn 链从样式继承来的。 */
internal data class DocxNumberingRef(val numId: String, val ilvl: Int)

/**
 * word/styles.xml 的最小投影：样式名、basedOn 链、outlineLvl、编号。
 *
 * 为什么必须先把样式表读成映射：DOCX 的标题不是段落上的标记，而是「样式 → outlineLvl」的间接关系，
 * 正文里只写 styleId（中文 Word 的 styleId 常常就是一个数字）。正文是单遍流式扫描，没有回头补算的机会。
 *
 * [headingLevel] 的判定顺序（先命中先返回）：
 * 1. 段落 pPr 里直接的 outlineLvl —— 作者手工调过大纲级别，最权威；
 * 2. 样式链上的 outlineLvl（含 basedOn 继承，带环检测）；
 * 3. 样式名里的编号（Heading 1 / heading 2 / 标题 1 / Title / 标题）；
 * 4. 样式表里根本没有这个 styleId 时，直接拿 styleId 本身猜——styles.xml 缺失或损坏的兜底。
 */
internal class DocxStyles private constructor(private val styles: Map<String, Style>) {

    /** 标题级别：0 = 普通段落，1..6 对应一级到六级。 */
    fun headingLevel(styleId: String?, directOutlineLevel: Int?): Int {
        if (directOutlineLevel != null) return levelOfOutline(directOutlineLevel)
        if (styleId.isNullOrEmpty()) return 0
        val visited = HashSet<String>()
        var currentId: String? = styleId
        var hops = 0
        while (currentId != null && hops < MAX_BASED_ON_DEPTH && visited.add(currentId)) {
            val style = styles[currentId] ?: break
            style.outlineLevel?.let { return levelOfOutline(it) }
            levelOfName(style.name)?.let { return it }
            currentId = style.basedOn
            hops++
        }
        return levelOfName(styleId) ?: 0
    }

    /** 样式链上的编号：直接 numPr 没写 numId 时用，返回第一个带 numId 的祖先样式。 */
    fun numbering(styleId: String?): DocxNumberingRef? {
        if (styleId.isNullOrEmpty()) return null
        val visited = HashSet<String>()
        var currentId: String? = styleId
        var hops = 0
        var level: Int? = null
        while (currentId != null && hops < MAX_BASED_ON_DEPTH && visited.add(currentId)) {
            val style = styles[currentId] ?: break
            if (level == null) level = style.numberLevel
            style.numberId?.let { return DocxNumberingRef(it, level ?: 0) }
            currentId = style.basedOn
            hops++
        }
        return null
    }

    companion object {
        val EMPTY = DocxStyles(emptyMap())

        /** basedOn 链长度上限：样式表来自外部文件，可以自环，也可以环成几百层。 */
        private const val MAX_BASED_ON_DEPTH = 16

        private const val MAX_HEADING_LEVEL = 6

        /** Word 的 outlineLvl 9 表示「正文文本」，任何 9 及以上的值都按无标题处理。 */
        private const val BODY_OUTLINE_LEVEL = 9

        private val HEADING_NAME =
            Regex("^\\s*(?:heading|标题)\\s*([1-9])\\s*$", RegexOption.IGNORE_CASE)

        /** 无编号的 Title / 标题样式：整本书的标题按一级标题铺开，目录里才有它的位置。 */
        private val TITLE_NAME = Regex("^\\s*(?:title|标题)\\s*$", RegexOption.IGNORE_CASE)

        fun parse(input: InputStream): DocxStyles {
            val handler = Handler()
            DocxXml.parse(input, handler)
            return DocxStyles(handler.styles)
        }

        /** 0..8 → 1..6（超过 6 级的标题没有排版意义，封顶）；9 及以上 → 0。 */
        private fun levelOfOutline(outlineLevel: Int): Int = when {
            outlineLevel in 0 until MAX_HEADING_LEVEL -> outlineLevel + 1
            outlineLevel in MAX_HEADING_LEVEL until BODY_OUTLINE_LEVEL -> MAX_HEADING_LEVEL
            else -> 0
        }

        /** 从样式名猜级别；中文 Word 的样式名可能是「标题 1」，WPS 生成的是「heading 1」。 */
        private fun levelOfName(name: String?): Int? {
            if (name.isNullOrEmpty()) return null
            HEADING_NAME.matchEntire(name)?.let { match ->
                return match.groupValues[1].toIntOrNull()?.coerceIn(1, MAX_HEADING_LEVEL)
            }
            return if (TITLE_NAME.matches(name)) 1 else null
        }
    }

    /**
     * styles.xml 的 SAX 收集器：只认 w:style 及其直接子元素。
     *
     * w:style 不嵌套，所以用一个字段就够了；[DocxStyles] 里再把「按 id 覆盖」定成 putIfAbsent——
     * 同一 id 重复定义时保留第一次出现的，后面的（通常是修订残留）不再参与判定。
     */
    private class Handler : DefaultHandler() {

        val styles = HashMap<String, Style>()

        private var builder: Builder? = null

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
            when (DocxXml.elementName(localName, qName)) {
                "style" -> builder = DocxXml.attribute(attributes, "styleId")
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { Builder(it) }

                "name" -> builder?.name = DocxXml.attribute(attributes, "val")
                "basedOn" -> builder?.basedOn = DocxXml.attribute(attributes, "val")
                "outlineLvl" -> builder?.outlineLevel = DocxXml.attribute(attributes, "val")?.toIntOrNull()
                "numId" -> builder?.numberId = DocxXml.attribute(attributes, "val")
                "ilvl" -> builder?.numberLevel = DocxXml.attribute(attributes, "val")?.toIntOrNull()
            }
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            if (DocxXml.elementName(localName, qName) != "style") return
            val current = builder ?: return
            builder = null
            styles.putIfAbsent(current.id, current.build())
        }
    }

    private class Builder(val id: String) {
        var name: String? = null
        var basedOn: String? = null
        var outlineLevel: Int? = null
        var numberId: String? = null
        var numberLevel: Int? = null

        fun build(): Style = Style(id, name, basedOn, outlineLevel, numberId, numberLevel)
    }

    private class Style(
        val id: String,
        val name: String?,
        val basedOn: String?,
        val outlineLevel: Int?,
        val numberId: String?,
        val numberLevel: Int?,
    )
}

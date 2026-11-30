package app.particlebook.android.reader.docx

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream

/**
 * word/numbering.xml 的最小投影：numId → abstractNum → 每个 ilvl 的格式与编号模板。
 *
 * 阅读器不画真正的列表（不缩进、不分栏），只需要给段落加一个「• 」或「1. 」前缀，
 * 让读者看得出这是列表而不是一段散文。因此这里只做两件事：
 * 1. 按 numId 维护每一级的计数器（同一个 numId 连续递增，第二个 numId 重新从 start 开始）；
 * 2. 把 lvlText 模板（"%1." / "%1.%2."）里的占位符换成当前计数。
 *
 * 解析失败或编号表缺失时由调用方降级成普通段落——列表退化成正文，但书还能读。
 */
internal class DocxNumbering private constructor(
    private val levelsByAbstractNumber: Map<String, Map<Int, Level>>,
    private val abstractNumberByNum: Map<String, String>,
) {

    /** 每个 numId 的分级计数器；0 表示这一级还没出现过。 */
    private val counters = HashMap<String, IntArray>()

    /**
     * 段落编号前缀（已带尾随空格），无法判定时返回 null。
     *
     * 调用即推进计数器：同一个段落只该取一次前缀，重复调用会让序号跳号。
     */
    fun prefix(numId: String, ilvl: Int): String? {
        val abstractNumberId = abstractNumberByNum[numId] ?: return null
        val levels = levelsByAbstractNumber[abstractNumberId] ?: return null
        val level = levels[ilvl] ?: levels[LEVEL_ZERO] ?: return null
        val format = level.format.lowercase()
        if (format == FORMAT_NONE) return null
        advance(numId, ilvl, level.start)
        if (format == FORMAT_BULLET) return BULLET_PREFIX
        val pattern = level.text ?: ("%" + (ilvl + 1) + ".")
        val rendered = StringBuilder(pattern.length + PREFIX_MARGIN)
        var index = 0
        while (index < pattern.length) {
            val symbol = pattern[index]
            val slot = if (symbol == PLACEHOLDER && index + 1 < pattern.length) {
                pattern[index + 1] - '1'
            } else {
                -1
            }
            if (slot in 0 until MAX_LEVELS) {
                rendered.append(renderSlot(numId, slot, levels, format))
                index += 2
            } else {
                rendered.append(symbol)
                index++
            }
        }
        val text = rendered.toString().trim()
        if (text.isEmpty()) return null
        return if (text.last().isWhitespace()) text else text + " "
    }

    /** 推进 [ilvl] 的计数并把更深层归零；Word 的「新一级开始，子级重新计数」就是这个规则。 */
    private fun advance(numId: String, ilvl: Int, start: Int) {
        val values = counters.getOrPut(numId) { IntArray(MAX_LEVELS) }
        val level = ilvl.coerceIn(0, MAX_LEVELS - 1)
        val current = values[level]
        values[level] = if (current < start) start else current + 1
        for (deeper in level + 1 until MAX_LEVELS) {
            values[deeper] = 0
        }
    }

    private fun renderSlot(
        numId: String,
        slot: Int,
        levels: Map<Int, Level>,
        fallbackFormat: String,
    ): String {
        val level = levels[slot]
        val counted = counters[numId]?.getOrNull(slot) ?: 0
        val value = if (counted > 0) counted else level?.start ?: 0
        if (value <= 0) return ""
        return DocxNumberFormat.render(level?.format ?: fallbackFormat, value)
    }

    companion object {
        val EMPTY = DocxNumbering(emptyMap(), emptyMap())

        private const val MAX_LEVELS = 9
        private const val LEVEL_ZERO = 0
        private const val PREFIX_MARGIN = 4
        private const val PLACEHOLDER = '%'
        private const val FORMAT_BULLET = "bullet"
        private const val FORMAT_NONE = "none"
        private const val BULLET_PREFIX = "\u2022 "

        fun parse(input: InputStream): DocxNumbering {
            val handler = Handler()
            DocxXml.parse(input, handler)
            return DocxNumbering(handler.levels, handler.abstractNumbers)
        }
    }

    /** 单级定义：起始值、格式、编号模板。 */
    private class Level(val start: Int, val format: String, val text: String?)

    /**
     * numbering.xml 的 SAX 收集器。
     *
     * w:lvlOverride 里的 w:lvl（带 startOverride）只覆盖起始值，没有新的格式定义：
     * 这里只在 abstractNum 内部收 lvl，覆盖项按「忽略」处理——序号可能从 1 起，但格式不会错。
     */
    private class Handler : DefaultHandler() {

        val levels = HashMap<String, MutableMap<Int, Level>>()
        val abstractNumbers = HashMap<String, String>()

        private var abstractNumberId: String? = null
        private var numId: String? = null
        private var levelBuilder: LevelBuilder? = null

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
            when (DocxXml.elementName(localName, qName)) {
                "abstractNum" -> abstractNumberId = DocxXml.attribute(attributes, "abstractNumId")

                "lvl" -> levelBuilder = if (abstractNumberId == null) {
                    null
                } else {
                    LevelBuilder(DocxXml.attribute(attributes, "ilvl")?.toIntOrNull() ?: 0)
                }

                "start" -> levelBuilder?.start = DocxXml.attribute(attributes, "val")?.toIntOrNull() ?: 1
                "numFmt" -> DocxXml.attribute(attributes, "val")?.let { value ->
                    levelBuilder?.format = value
                }
                "lvlText" -> levelBuilder?.text = DocxXml.attribute(attributes, "val")

                "num" -> numId = DocxXml.attribute(attributes, "numId")

                // w:num 里引用 abstractNum 的是元素（不是属性），且每次 w:num 只出现一次。
                "abstractNumId" -> {
                    val owner = numId
                    val value = DocxXml.attribute(attributes, "val")
                    if (owner != null && value != null) abstractNumbers.putIfAbsent(owner, value)
                }
            }
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            when (DocxXml.elementName(localName, qName)) {
                "lvl" -> {
                    val builder = levelBuilder
                    val owner = abstractNumberId
                    if (builder != null && owner != null) {
                        levels.getOrPut(owner) { HashMap() }.putIfAbsent(
                            builder.ilvl.coerceIn(0, MAX_LEVELS - 1),
                            builder.build(),
                        )
                    }
                    levelBuilder = null
                }

                "abstractNum" -> {
                    abstractNumberId = null
                    levelBuilder = null
                }

                "num" -> numId = null
            }
        }
    }

    private class LevelBuilder(val ilvl: Int) {
        var start: Int = 1
        var format: String = "decimal"
        var text: String? = null

        fun build(): Level = Level(start, format, text)
    }
}

/**
 * 序号渲染：Word 的 numFmt 有几十种，这里只覆盖西文与中文文档里真实出现的几种，
 * 其余按十进制输出——序号的用途是「看得出这是第几条」，格式近似不影响阅读。
 */
internal object DocxNumberFormat {

    fun render(format: String, value: Int): String = when (format.lowercase()) {
        "decimalzero" -> if (value < 10) "0" + value else value.toString()
        "lowerletter" -> letters(value).lowercase()
        "upperletter" -> letters(value).uppercase()
        "lowerroman" -> roman(value).lowercase()
        "upperroman" -> roman(value)
        "chinesecounting", "chinesecountingthousand", "ideographdigital" -> chinese(value)
        else -> value.toString()
    }

    /** Word 的字母编号：1..26 → a..z，27..52 → aa..zz，不是 Excel 的 a..z,aa,ab。 */
    private fun letters(value: Int): String {
        if (value <= 0) return ""
        val symbol = (('a' + (value - 1) % 26))
        val repeat = (value - 1) / 26 + 1
        return symbol.toString().repeat(repeat)
    }

    /** 罗马数字：超出 1..3999 没有标准写法，退回十进制。 */
    private fun roman(value: Int): String {
        if (value !in 1..3999) return value.toString()
        val table = arrayOf(
            1000 to "M", 900 to "CM", 500 to "D", 400 to "CD",
            100 to "C", 90 to "XC", 50 to "L", 40 to "XL",
            10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I",
        )
        var remainder = value
        val out = StringBuilder()
        for ((weight, symbol) in table) {
            while (remainder >= weight) {
                out.append(symbol)
                remainder -= weight
            }
        }
        return out.toString()
    }

    /** 中文编号只覆盖 1..99：再长的列表用阿拉伯数字，读者也不会误会。 */
    private fun chinese(value: Int): String {
        if (value !in 1..99) return value.toString()
        val digits = "零一二三四五六七八九"
        val tens = value / 10
        val ones = value % 10
        return when {
            tens == 0 -> digits[ones].toString()
            // 十位是 1 时中文不写「一十」，10..19 直接以「十」开头。
            ones == 0 -> if (tens == 1) "十" else digits[tens].toString() + "十"
            tens == 1 -> "十" + digits[ones]
            else -> digits[tens].toString() + "十" + digits[ones]
        }
    }
}

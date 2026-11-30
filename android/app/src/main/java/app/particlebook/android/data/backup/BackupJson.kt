package app.particlebook.android.data.backup

/**
 * 备份格式专用的小型 JSON 读写器（纯 JVM，不依赖 org.json / kotlinx.serialization）。
 *
 * 为什么手写：
 * - 本地单测里 android.jar 的 org.json 是 not mocked，而 manifest 与 pending 标记必须被 JVM 单测直接锁住；
 * - 备份是安全边界（决定要不要解压一个外来 zip），解析器必须可审计：拒绝重复键、拒绝尾随内容、
 *   限制嵌套深度与字符串长度，宁可比通用解析器严格。
 *
 * 只实现 JSON 的一个子集，但该子集是 RFC 8259 的完整取值集合（对象/数组/字符串/数字/布尔/null）。
 */
internal sealed interface BackupJsonValue {
    data class Obj(val fields: LinkedHashMap<String, BackupJsonValue>) : BackupJsonValue
    data class Arr(val items: List<BackupJsonValue>) : BackupJsonValue
    data class Str(val value: String) : BackupJsonValue

    /** 数字保留原始字面量：尺寸/时间戳必须是整数字面量，`1.0` 不算合法尺寸。 */
    data class Num(val literal: String) : BackupJsonValue
    data class Bool(val value: Boolean) : BackupJsonValue
    object Null : BackupJsonValue
}

internal class BackupJsonParseException(message: String) : Exception(message)

internal object BackupJson {
    private const val MAX_DEPTH = 24
    private const val MAX_STRING_LENGTH = 1 shl 20
    private const val MAX_INPUT_LENGTH = 64 shl 20

    fun parse(text: String): BackupJsonValue {
        if (text.length > MAX_INPUT_LENGTH) throw BackupJsonParseException("JSON 过大")
        val parser = Parser(text)
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.atEnd()) throw BackupJsonParseException("JSON 结尾有多余内容")
        return value
    }

    fun write(value: BackupJsonValue): String = StringBuilder().also { append(it, value) }.toString()

    fun obj(vararg fields: Pair<String, BackupJsonValue>): BackupJsonValue.Obj {
        val map = LinkedHashMap<String, BackupJsonValue>(fields.size * 2)
        fields.forEach { (key, value) -> map[key] = value }
        return BackupJsonValue.Obj(map)
    }

    fun arr(items: List<BackupJsonValue>): BackupJsonValue.Arr = BackupJsonValue.Arr(items)

    fun str(value: String): BackupJsonValue.Str = BackupJsonValue.Str(value)

    fun num(value: Long): BackupJsonValue.Num = BackupJsonValue.Num(value.toString())

    fun num(value: Int): BackupJsonValue.Num = BackupJsonValue.Num(value.toString())

    fun bool(value: Boolean): BackupJsonValue.Bool = BackupJsonValue.Bool(value)

    private fun append(out: StringBuilder, value: BackupJsonValue) {
        when (value) {
            is BackupJsonValue.Obj -> {
                out.append('{')
                var first = true
                value.fields.forEach { (key, item) ->
                    if (!first) out.append(',')
                    first = false
                    appendString(out, key)
                    out.append(':')
                    append(out, item)
                }
                out.append('}')
            }
            is BackupJsonValue.Arr -> {
                out.append('[')
                value.items.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    append(out, item)
                }
                out.append(']')
            }
            is BackupJsonValue.Str -> appendString(out, value.value)
            is BackupJsonValue.Num -> out.append(value.literal)
            is BackupJsonValue.Bool -> out.append(if (value.value) "true" else "false")
            BackupJsonValue.Null -> out.append("null")
        }
    }

    private fun appendString(out: StringBuilder, value: String) {
        out.append('"')
        value.forEach { char ->
            when (char) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (char < ' ') {
                    out.append("\\u")
                    out.append(HEX[char.code shr 12 and 0x0F])
                    out.append(HEX[char.code shr 8 and 0x0F])
                    out.append(HEX[char.code shr 4 and 0x0F])
                    out.append(HEX[char.code and 0x0F])
                } else {
                    out.append(char)
                }
            }
        }
        out.append('"')
    }

    private const val HEX = "0123456789abcdef"

    private fun isHexDigit(char: Char): Boolean =
        char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F'

    private class Parser(private val text: String) {
        private var index = 0

        fun atEnd(): Boolean = index >= text.length

        fun skipWhitespace() {
            while (index < text.length) {
                val char = text[index]
                if (char == ' ' || char == '\t' || char == '\n' || char == '\r') index++ else return
            }
        }

        fun parseValue(depth: Int): BackupJsonValue {
            if (depth > MAX_DEPTH) throw BackupJsonParseException("JSON 嵌套过深")
            skipWhitespace()
            if (index >= text.length) throw BackupJsonParseException("JSON 意外结束")
            val char = text[index]
            return when {
                char == '{' -> parseObject(depth)
                char == '[' -> parseArray(depth)
                char == '"' -> BackupJsonValue.Str(parseString())
                char == 't' -> {
                    expect("true")
                    BackupJsonValue.Bool(true)
                }
                char == 'f' -> {
                    expect("false")
                    BackupJsonValue.Bool(false)
                }
                char == 'n' -> {
                    expect("null")
                    BackupJsonValue.Null
                }
                char == '-' || char in '0'..'9' -> BackupJsonValue.Num(parseNumber())
                else -> throw BackupJsonParseException("JSON 非法字符：" + char)
            }
        }

        private fun parseObject(depth: Int): BackupJsonValue.Obj {
            index++ // '{'
            val fields = LinkedHashMap<String, BackupJsonValue>()
            skipWhitespace()
            if (index < text.length && text[index] == '}') {
                index++
                return BackupJsonValue.Obj(fields)
            }
            while (true) {
                skipWhitespace()
                if (index >= text.length || text[index] != '"') {
                    throw BackupJsonParseException("JSON 对象的键必须是字符串")
                }
                val key = parseString()
                skipWhitespace()
                if (index >= text.length || text[index] != ':') {
                    throw BackupJsonParseException("JSON 对象缺少冒号")
                }
                index++
                val value = parseValue(depth + 1)
                if (fields.put(key, value) != null) {
                    throw BackupJsonParseException("JSON 对象存在重复键：" + key)
                }
                skipWhitespace()
                if (index >= text.length) throw BackupJsonParseException("JSON 对象没有结束")
                when (text[index]) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return BackupJsonValue.Obj(fields)
                    }
                    else -> throw BackupJsonParseException("JSON 对象缺少 , 或 }")
                }
            }
        }

        private fun parseArray(depth: Int): BackupJsonValue.Arr {
            index++ // '['
            val items = ArrayList<BackupJsonValue>()
            skipWhitespace()
            if (index < text.length && text[index] == ']') {
                index++
                return BackupJsonValue.Arr(items)
            }
            while (true) {
                items += parseValue(depth + 1)
                skipWhitespace()
                if (index >= text.length) throw BackupJsonParseException("JSON 数组没有结束")
                when (text[index]) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return BackupJsonValue.Arr(items)
                    }
                    else -> throw BackupJsonParseException("JSON 数组缺少 , 或 ]")
                }
            }
        }

        private fun parseString(): String {
            index++ // 起始引号
            val builder = StringBuilder()
            while (true) {
                if (index >= text.length) throw BackupJsonParseException("JSON 字符串没有结束")
                val char = text[index++]
                when {
                    char == '"' -> return builder.toString()
                    char == '\\' -> {
                        if (index >= text.length) throw BackupJsonParseException("JSON 转义不完整")
                        when (val escape = text[index++]) {
                            '"' -> builder.append('"')
                            '\\' -> builder.append('\\')
                            '/' -> builder.append('/')
                            'b' -> builder.append('\b')
                            'f' -> builder.append('\u000C')
                            'n' -> builder.append('\n')
                            'r' -> builder.append('\r')
                            't' -> builder.append('\t')
                            'u' -> {
                                if (index + 4 > text.length) {
                                    throw BackupJsonParseException("JSON 的 \\u 转义不完整")
                                }
                                val hex = text.substring(index, index + 4)
                                if (!hex.all { isHexDigit(it) }) {
                                    throw BackupJsonParseException("JSON 的 \\u 转义非法")
                                }
                                index += 4
                                builder.append(hex.toInt(16).toChar())
                            }
                            else -> throw BackupJsonParseException("JSON 非法转义：\\" + escape)
                        }
                    }
                    char < ' ' -> throw BackupJsonParseException("JSON 字符串含未转义控制字符")
                    else -> builder.append(char)
                }
                if (builder.length > MAX_STRING_LENGTH) throw BackupJsonParseException("JSON 字符串过长")
            }
        }

        private fun parseNumber(): String {
            val start = index
            if (index < text.length && text[index] == '-') index++
            if (index >= text.length) throw BackupJsonParseException("JSON 数字不完整")
            if (text[index] == '0') {
                index++
            } else {
                if (text[index] !in '1'..'9') throw BackupJsonParseException("JSON 数字格式非法")
                while (index < text.length && text[index] in '0'..'9') index++
            }
            if (index < text.length && text[index] == '.') {
                index++
                if (index >= text.length || text[index] !in '0'..'9') {
                    throw BackupJsonParseException("JSON 小数格式非法")
                }
                while (index < text.length && text[index] in '0'..'9') index++
            }
            if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
                index++
                if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
                if (index >= text.length || text[index] !in '0'..'9') {
                    throw BackupJsonParseException("JSON 指数格式非法")
                }
                while (index < text.length && text[index] in '0'..'9') index++
            }
            return text.substring(start, index)
        }

        private fun expect(literal: String) {
            if (!text.startsWith(literal, index)) {
                throw BackupJsonParseException("JSON 期望字面量：" + literal)
            }
            index += literal.length
        }
    }
}

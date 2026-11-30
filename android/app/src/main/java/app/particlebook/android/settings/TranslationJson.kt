package app.particlebook.android.settings

/**
 * 翻译请求/响应用的最小 JSON 读写器（纯 Kotlin，无 org.json）。
 *
 * 为什么不用 org.json：framework 的 org.json 在 JVM 单测里是 "not mocked"，
 * 请求体拼装与响应解析必须能在 `testDebugUnitTest` 里真实执行（与 SettingsTransferJson 同因）。
 *
 * 与 SettingsTransferJson 的分工：那个是**设置备份**的严格编解码器（重复键/越界数字一律拒绝，
 * 失败要带偏移量给用户看）；这里是**第三方模型响应**的宽容解析器——解析失败只返回 null，
 * 由调用方退化成「纯文本译文」或「响应无法解析」，不抛异常、不把原始文本带进错误信息。
 */
internal sealed interface TranslationJsonValue {
    data class Obj(val fields: Map<String, TranslationJsonValue>) : TranslationJsonValue
    data class Arr(val items: List<TranslationJsonValue>) : TranslationJsonValue
    data class Str(val value: String) : TranslationJsonValue
    data class Num(val value: Double) : TranslationJsonValue
    data class Bool(val value: Boolean) : TranslationJsonValue
    data object Null : TranslationJsonValue
}

internal object TranslationJson {

    /** 解析一个完整 JSON 文档；任何语法问题（含尾随内容）都返回 null。 */
    fun parse(text: String): TranslationJsonValue? = try {
        TranslationJsonParser(text).parseDocument()
    } catch (_: TranslationJsonSyntaxError) {
        null
    }

    /** JSON 字符串字面量（含两侧引号）。与 [parse] 的转义规则互为逆运算。 */
    fun quote(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append('"')
        for (character in value) {
            when (character) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (character < ' ') {
                    out.append("\\u")
                    val hex = character.code.toString(16)
                    repeat(4 - hex.length) { out.append('0') }
                    out.append(hex)
                } else {
                    out.append(character)
                }
            }
        }
        out.append('"')
        return out.toString()
    }

    fun objectFields(node: TranslationJsonValue?): Map<String, TranslationJsonValue>? =
        (node as? TranslationJsonValue.Obj)?.fields

    fun arrayItems(node: TranslationJsonValue?): List<TranslationJsonValue>? =
        (node as? TranslationJsonValue.Arr)?.items

    fun stringField(node: TranslationJsonValue?, name: String): String? =
        (objectFields(node)?.get(name) as? TranslationJsonValue.Str)?.value
}

private class TranslationJsonSyntaxError : Exception()

/**
 * 递归下降解析器。只认 JSON 规范的一个子集之外的写法一律报错：
 * 字符串必须双引号、键必须字符串、数字必须 ASCII、深度上限 [MAX_DEPTH]。
 */
private class TranslationJsonParser(private val text: String) {

    private var index = 0

    fun parseDocument(): TranslationJsonValue {
        skipWhitespace()
        val value = parseValue(0)
        skipWhitespace()
        if (index != text.length) fail()
        return value
    }

    private fun parseValue(depth: Int): TranslationJsonValue {
        if (depth > MAX_DEPTH) fail()
        if (index >= text.length) fail()
        return when (val character = text[index]) {
            '{' -> parseObject(depth)
            '[' -> parseArray(depth)
            '"' -> TranslationJsonValue.Str(parseString())
            't' -> {
                expectLiteral("true")
                TranslationJsonValue.Bool(true)
            }
            'f' -> {
                expectLiteral("false")
                TranslationJsonValue.Bool(false)
            }
            'n' -> {
                expectLiteral("null")
                TranslationJsonValue.Null
            }
            else -> if (character == '-' || character in '0'..'9') parseNumber() else fail()
        }
    }

    private fun parseObject(depth: Int): TranslationJsonValue {
        consume('{')
        skipWhitespace()
        val fields = LinkedHashMap<String, TranslationJsonValue>()
        if (peek() == '}') {
            index++
            return TranslationJsonValue.Obj(fields)
        }
        while (true) {
            skipWhitespace()
            if (peek() != '"') fail()
            val key = parseString()
            skipWhitespace()
            consume(':')
            skipWhitespace()
            fields[key] = parseValue(depth + 1)
            skipWhitespace()
            when (peek()) {
                ',' -> index++
                '}' -> {
                    index++
                    return TranslationJsonValue.Obj(fields)
                }
                else -> fail()
            }
        }
    }

    private fun parseArray(depth: Int): TranslationJsonValue {
        consume('[')
        skipWhitespace()
        val items = ArrayList<TranslationJsonValue>()
        if (peek() == ']') {
            index++
            return TranslationJsonValue.Arr(items)
        }
        while (true) {
            skipWhitespace()
            items += parseValue(depth + 1)
            skipWhitespace()
            when (peek()) {
                ',' -> index++
                ']' -> {
                    index++
                    return TranslationJsonValue.Arr(items)
                }
                else -> fail()
            }
        }
    }

    private fun parseString(): String {
        consume('"')
        val out = StringBuilder()
        while (true) {
            if (index >= text.length) fail()
            when (val character = text[index++]) {
                '"' -> return out.toString()
                '\\' -> {
                    if (index >= text.length) fail()
                    when (val escaped = text[index++]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (index + 4 > text.length) fail()
                            var code = 0
                            repeat(4) { code = code * 16 + hexValue(text[index++]) }
                            out.append(code.toChar())
                        }
                        else -> fail()
                    }
                }
                else -> if (character < ' ') fail() else out.append(character)
            }
        }
    }

    private fun parseNumber(): TranslationJsonValue {
        val start = index
        if (peek() == '-') index++
        if (index >= text.length) fail()
        if (text[index] == '0') {
            index++
        } else {
            if (text[index] !in '1'..'9') fail()
            while (index < text.length && text[index] in '0'..'9') index++
        }
        if (index < text.length && text[index] == '.') {
            index++
            if (index >= text.length || text[index] !in '0'..'9') fail()
            while (index < text.length && text[index] in '0'..'9') index++
        }
        if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
            index++
            if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
            if (index >= text.length || text[index] !in '0'..'9') fail()
            while (index < text.length && text[index] in '0'..'9') index++
        }
        val token = text.substring(start, index)
        val value = token.toDoubleOrNull() ?: fail()
        if (!value.isFinite()) fail()
        return TranslationJsonValue.Num(value)
    }

    private fun expectLiteral(literal: String) {
        if (!text.startsWith(literal, index)) fail()
        index += literal.length
    }

    private fun hexValue(character: Char): Int = when (character) {
        in '0'..'9' -> character - '0'
        in 'a'..'f' -> character - 'a' + 10
        in 'A'..'F' -> character - 'A' + 10
        else -> fail()
    }

    private fun skipWhitespace() {
        while (index < text.length) {
            when (text[index]) {
                ' ', '\t', '\n', '\r' -> index++
                else -> return
            }
        }
    }

    private fun peek(): Char = if (index < text.length) text[index] else '\u0000'

    private fun consume(expected: Char) {
        if (index >= text.length || text[index] != expected) fail()
        index++
    }

    private fun fail(): Nothing = throw TranslationJsonSyntaxError()

    private companion object {
        const val MAX_DEPTH = 32
    }
}

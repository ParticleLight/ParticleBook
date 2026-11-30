package app.particlebook.android.reader.comic

import java.util.Locale

/**
 * 漫画包内「哪些条目算一页」与「页与页怎么排」的判定。
 *
 * 做成纯函数是为了能在 JVM 单测里覆盖真实脏包：扫描工具会把 AppleDouble（`__MACOSX/._001.jpg`）、
 * 缩略图库（`Thumbs.db`）、说明文件塞进同一个 zip。若只按目录顺序取全部条目，0 字节占位图和
 * 说明文本会被当成页显示，翻到那里就是一片黑。
 *
 * 设计约束：
 * - **扩展名白名单**（jpg/jpeg/png/webp/gif/bmp）：打开阶段不能解压整本去嗅探文件头，
 *   扩展名是唯一零成本信号；真正的损坏由「读不出字节 / 解码失败」按页降级处理。
 * - **隐藏条目整条丢弃**：任一路径段以 `.` 开头就跳过——macOS 的 `._001.jpg` 是资源叉，
 *   不是图片；隐藏目录同理。
 * - **自然排序且大小写不敏感**：`page2 < page10`；`Page2` 与 `page2` 视为同一位置。
 *   调用方必须用稳定排序，重复条目名才能保留原始顺序（见 [compareNatural] 返回 0 的情形）。
 */
internal object ComicEntries {

    /** 页数上限：正常单行本 < 300 页，合订本也很少过千；超过视为异常包，只取前 5000 页。 */
    const val MAX_PAGES: Int = 5_000

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")

    /** macOS 打包元数据目录：整段目录名大小写不敏感。 */
    private val SKIPPED_SEGMENTS = setOf("__macosx")

    /** Windows 缩略图库：扩展名不是图片，列出来只为让意图可读。 */
    private val SKIPPED_NAMES = setOf("thumbs.db")

    /** 是否是漫画页：目录项、隐藏项、非图片扩展名一律 false。 */
    fun isPageEntry(rawName: String): Boolean {
        // RAR 允许反斜杠路径，统一成 '/' 再切段。
        val name = rawName.replace('\\', '/')
        if (name.endsWith("/")) return false
        val segments = name.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false
        for (segment in segments) {
            if (segment.startsWith(".")) return false
            if (SKIPPED_SEGMENTS.contains(segment.lowercase(Locale.ROOT))) return false
        }
        val base = segments.last()
        if (SKIPPED_NAMES.contains(base.lowercase(Locale.ROOT))) return false
        val dot = base.lastIndexOf('.')
        // dot == 0 是隐藏文件（已在上面拦掉），dot 在末尾是 "page." 这种无扩展名条目。
        if (dot <= 0 || dot == base.length - 1) return false
        return IMAGE_EXTENSIONS.contains(base.substring(dot + 1).lowercase(Locale.ROOT))
    }

    /** 自然排序比较器；配合稳定排序使用，返回值 0 的条目保持原始顺序。 */
    val NATURAL_ORDER: Comparator<String> = Comparator { left, right -> compareNatural(left, right) }

    /**
     * 自然序比较：连续数字按数值比（前导 0 不计入长度），其余字符按小写码点比。
     *
     * 数字段长度不同直接比长度，避免把 "000123456789" 转成 Int 溢出；
     * 数值相同（`page2` vs `page02`）就继续比较后面的字符，最后返回 0 交给稳定排序。
     */
    fun compareNatural(left: String, right: String): Int {
        var i = 0
        var j = 0
        while (i < left.length && j < right.length) {
            val a = left[i]
            val b = right[j]
            if (isAsciiDigit(a) && isAsciiDigit(b)) {
                val startA = skipLeadingZeros(left, i)
                val startB = skipLeadingZeros(right, j)
                val endA = digitsEnd(left, startA)
                val endB = digitsEnd(right, startB)
                val lengthA = endA - startA
                val lengthB = endB - startB
                if (lengthA != lengthB) return lengthA - lengthB
                for (offset in 0 until lengthA) {
                    val diff = left[startA + offset] - right[startB + offset]
                    if (diff != 0) return diff
                }
                i = endA
                j = endB
                continue
            }
            val lowerA = a.lowercaseChar()
            val lowerB = b.lowercaseChar()
            if (lowerA != lowerB) return lowerA - lowerB
            i++
            j++
        }
        return (left.length - i) - (right.length - j)
    }

    private fun skipLeadingZeros(value: String, from: Int): Int {
        var index = from
        while (index < value.length && value[index] == '0') index++
        return index
    }

    private fun digitsEnd(value: String, from: Int): Int {
        var index = from
        while (index < value.length && isAsciiDigit(value[index])) index++
        return index
    }

    /**
     * 只认 ASCII 0-9：Char.isDigit() 会把全角数字（U+FF10）和阿拉伯-印度数字也算进来，
     * 那些字符出现在文件名里应当按普通字符比较，否则 "第１卷" 会和 "第1卷" 撞成同一位置。
     */
    private fun isAsciiDigit(char: Char): Boolean = char in '0'..'9'
}

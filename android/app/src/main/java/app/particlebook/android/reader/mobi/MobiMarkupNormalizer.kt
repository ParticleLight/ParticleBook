package app.particlebook.android.reader.mobi

/**
 * MOBI6（KF7）markup 的标题修复。
 *
 * KF7 没有语义标签：calibre 这类工具把 `<h1>` 写成
 * `<p height="1em"><font size="7"><b>第一章</b></font></p>`，字号就是层级。
 * [app.particlebook.android.reader.html.HtmlTextExtractor] 只认 `<h1>..<h6>`，
 * 不修的话整本 MOBI6 一个标题都没有：目录、标题样式、按章节跳转全部失效。
 *
 * 字号阶梯是**实测**出来的，不是按公式猜的：把一份 h1..h6 齐全的 HTML 用
 * calibre ebook-convert --mobi-file-type old 转成 MOBI6 后看 markup，得到
 * h1 → size 7、h2 → size 5、h3 → size 4、h4 → 只剩 `<b>`（字号丢了）、h5/h6 → size 2。
 * 所以只认 7/5/4 这三档：size 6 calibre 不会产出，size 2 被 h5 与 h6 共用且比正文还小，
 * 把它们当标题只会把正文里的强调误判成章节。认不出来就退化成普通段落，不会出错。
 *
 * 只改「整段就是一个大字号 run」这一种形状，别的 `<font>` 原样留着——
 * 正文中间偶尔出现的 `<font size="7">` 后面还跟着别的文字，不该被当成标题。
 */
internal object MobiMarkupNormalizer {

    /**
     * 整段 = 一个大字号 font 包住一段纯文本。
     *
     * 文本上限 200 字符：标题不会更长，而正文里的整段强调也不该被提升成标题。
     */
    private val HEADING_PARAGRAPH = Regex(
        """<p\b[^>]*>\s*<font\b[^>]*\bsize\s*=\s*["']?([457])["']?[^>]*>\s*(?:<b>)?([^<]{1,200}?)(?:</b>)?\s*</font>\s*</p>""",
        RegexOption.IGNORE_CASE,
    )

    fun normalize(markup: String): String {
        if (markup.isEmpty()) return markup
        return HEADING_PARAGRAPH.replace(markup) { match ->
            val size = match.groupValues[1].toIntOrNull()
            val text = match.groupValues[2].trim()
            if (size == null || text.isEmpty()) {
                match.value
            } else {
                // 实测阶梯：7→h1、5→h2、4→h3，与阅读器 1.70x / 1.50x / 1.32x 的字号档位对应。
                val level = when (size) {
                    7 -> 1
                    5 -> 2
                    else -> 3
                }
                "<h" + level + ">" + text + "</h" + level + ">"
            }
        }
    }
}

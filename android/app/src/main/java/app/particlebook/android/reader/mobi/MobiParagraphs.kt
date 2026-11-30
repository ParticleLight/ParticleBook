package app.particlebook.android.reader.mobi

import app.particlebook.android.reader.html.HtmlImageResolver
import app.particlebook.android.reader.html.HtmlTextExtractor
import app.particlebook.android.reader.text.TextFileDecoder
import app.particlebook.android.reader.text.TextParagraph

/**
 * markup 分片 → 阅读器段落。
 *
 * 分片是 libmobi 按 skeleton / fragment 索引切出来的：KF8 通常一章一片，
 * 没有索引的 MOBI6 整本正文就是一片。两者都先按 UTF-8 解码、再走同一个 HTML 抽取器，
 * 所以章节 / 段落 / 图片段的语义只由 markup 本身决定，不依赖分片边界——
 * 这一点是拿 calibre 产出的 mobi6 / azw3 / hybrid 三种样本实跑确认的。
 *
 * [budgetChars] 是整本书的字符预算。MOBI 解包后的 markup 比源文件大一个数量级，
 * 到预算就停：宁可少几章，也不要把阅读器拖进 OOM。口径与 TextFileDecoder 一致（UTF-16 码元）。
 * 停的位置永远是段落边界——装不下的那一整段直接不要，绝不切半句；只有全书第一段例外，
 * 否则一个超长段落就会让整本书变成「正文为空」，那等于打不开。
 */
internal object MobiParagraphs {

    /** 与文本阅读器同一个上限口径，改这里等于改「一本书最多显示多少字」。 */
    const val DEFAULT_BUDGET_CHARS: Int = TextFileDecoder.MAX_TEXT_CHARS

    private const val FLAVOR_MOBI6 = "mobi6"

    fun project(
        parts: List<ByteArray>,
        flavor: String,
        imageResolver: HtmlImageResolver? = null,
        budgetChars: Int = DEFAULT_BUDGET_CHARS,
    ): List<TextParagraph> {
        if (parts.isEmpty() || budgetChars <= 0) return emptyList()
        val paragraphs = ArrayList<TextParagraph>()
        var usedChars = 0
        projection@ for (part in parts) {
            if (usedChars >= budgetChars) break
            if (part.isEmpty()) continue
            val markup = String(part, Charsets.UTF_8)
            // KF8 的 markup 是正经 XHTML，h1..h6 都在；只有 KF7 需要把字号还原成标题。
            val prepared = if (flavor == FLAVOR_MOBI6) MobiMarkupNormalizer.normalize(markup) else markup
            val extracted = HtmlTextExtractor.extract(
                html = prepared,
                baseDir = null,
                imageResolver = imageResolver,
            )
            for (paragraph in extracted) {
                // 段落是不可分的显示单位：装下这一整段就超预算时停在这里，绝不把一段截成半句。
                // 第一段例外——单个超长段落不该让整本书变成「正文为空」，那等于打不开。
                if (paragraphs.isNotEmpty() && usedChars + paragraph.text.length > budgetChars) {
                    break@projection
                }
                paragraphs.add(paragraph)
                usedChars += paragraph.text.length
            }
        }
        return paragraphs
    }
}

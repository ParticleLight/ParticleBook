package app.particlebook.android.reader.html

import app.particlebook.android.reader.text.TextImage

/**
 * 一次 `<img>` 的原始信息，交给 [HtmlImageResolver] 判断能不能变成一张图。
 *
 * [src] 保持 markup 里的原样，可能是 null：`<img>` 不带 src 也算一次解析请求，
 * 容器格式可以靠别的属性定位图片。[attributes] 是解析后的全部属性（键名小写）。
 */
internal class HtmlImage(
    val src: String?,
    val alt: String,
    val attributes: Map<String, String>,
)

/**
 * `<img>` → [TextImage] 的旁路。
 *
 * 为什么需要它：HTML / FB2 的图片 src 是路径，[HtmlTextExtractor] 自己就能解析；
 * 而 MOBI 家族把图片存在容器内部，libmobi 会把引用改写成 `resource00001.jpg` 这种容器内标识——
 * 既不是文件路径，也没有 scheme。让抽取器认识 MOBI，等于把格式知识漏进通用 HTML 解析器，
 * 所以这里只开一个最小接口：返回 null 表示「不是我负责的图」，
 * 抽取器随即回落到原来的路径逻辑，默认行为一个字都不变。
 */
internal fun interface HtmlImageResolver {
    fun resolve(image: HtmlImage): TextImage?
}

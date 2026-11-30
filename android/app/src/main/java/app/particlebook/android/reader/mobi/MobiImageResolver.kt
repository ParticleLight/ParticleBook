package app.particlebook.android.reader.mobi

import app.particlebook.android.reader.html.HtmlImage
import app.particlebook.android.reader.html.HtmlImageResolver
import app.particlebook.android.reader.text.TextImage

/** 按 uid 取容器内资源的字节；返回 null 表示拿不到（不存在 / 不是图片 / 超出上限）。 */
internal fun interface MobiResourceSource {
    fun bytes(uid: Int): ByteArray?
}

/**
 * 把 MOBI 的 `resourceNNNNN.ext` 引用解析成 [TextImage]。
 *
 * 这里必须做两件事：
 * - **缓存**：同一张图在正文里可能被引用多次（封面、章节插图），每次跨 JNI 拷一份太贵；
 *   「解不出来」也一起缓存，避免对同一张坏图反复申请 8MB。
 * - **总量预算**：MOBI 把整本书的插图塞在同一个文件里，几十张大图能把堆直接撑爆。
 *   单张上限由 TextImage.MAX_BYTES 把关，这里再加一道总量闸门——超了就当这本书没有更多图，
 *   宁可少几张插图，也不要在翻页时被系统杀掉。
 */
internal class MobiImageResolver(
    private val source: MobiResourceSource,
    private val totalBudget: Int = MAX_TOTAL_IMAGE_BYTES,
) : HtmlImageResolver {

    private val cache = HashMap<Int, TextImage?>()
    private var usedBytes = 0
    private var budgetExhausted = false

    /** 已装进内存的图片总字节数（诊断与单测用）。 */
    internal val loadedBytes: Int
        get() = usedBytes

    override fun resolve(image: HtmlImage): TextImage? {
        val src = image.src ?: return null
        val uid = MobiResourceLinks.uidOf(src) ?: return null
        val cached = cache[uid]
        if (cached != null || cache.containsKey(uid)) return cached
        if (budgetExhausted) return null
        val bytes = source.bytes(uid)
        if (bytes == null) {
            cache[uid] = null
            return null
        }
        if (usedBytes + bytes.size > totalBudget) {
            budgetExhausted = true
            cache[uid] = null
            return null
        }
        val resolved = TextImage.embedded(MobiResourceLinks.imageKey(uid), bytes, image.alt)
        cache[uid] = resolved
        if (resolved != null) usedBytes += bytes.size
        return resolved
    }

    companion object {
        /** 整本书的插图总预算：8MB × 4 张的量级，超过这个数说明这本书的图已经不适合全塞进内存。 */
        const val MAX_TOTAL_IMAGE_BYTES: Int = 32 * 1024 * 1024
    }
}

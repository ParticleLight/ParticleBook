package app.particlebook.android.reader.docx

import app.particlebook.android.reader.text.TextImage

/**
 * document.xml 里的图片引用 → [TextImage]。
 *
 * 三条约束来自阅读器侧：
 * - **key 必须稳定**：LazyColumn 反复重组，键一变就重新解码一张图；这里用包内条目名做键，
 *   同一张 media 被引用多少次都是同一个键；
 * - **字节只读一次**：同一 media 在正文里出现多次时共用同一份 ByteArray，不做复制；
 * - **总预算是硬的**：单张 8 MB 的上限由 [TextImage.embedded] 把守，但一本书里几十张 8 MB 的
 *   扫描页仍然能把进程送走，所以这里再压一条整本图片总量上限，超了只丢图，正文照读。
 */
internal class DocxMedia(
    private val archive: DocxArchive,
    private val relationships: DocxRelationships,
    budgetBytes: Long = MAX_TOTAL_IMAGE_BYTES,
) {

    /** 条目名 → 字节；null 表示读过但不可用（超限/损坏），同样缓存，避免每次引用都重试一遍解压。 */
    private val bytesByEntry = HashMap<String, ByteArray?>()

    private var remainingBytes: Long = budgetBytes

    fun image(relationshipId: String?, alt: String = ""): TextImage? {
        val entryName = relationships.target(relationshipId) ?: return null
        if (!isSupportedImage(entryName)) return null
        bytesByEntry[entryName]?.let { bytes -> return TextImage.embedded(keyOf(entryName), bytes, alt) }
        if (bytesByEntry.containsKey(entryName)) return null
        val bytes = load(entryName)
        bytesByEntry[entryName] = bytes
        return if (bytes == null) null else TextImage.embedded(keyOf(entryName), bytes, alt)
    }

    private fun load(entryName: String): ByteArray? {
        if (remainingBytes <= 0L) return null
        val limit = minOf(TextImage.MAX_BYTES.toLong(), remainingBytes).toInt()
        val bytes = archive.readPartBytes(entryName, limit) ?: return null
        if (bytes.isEmpty()) return null
        remainingBytes -= bytes.size
        return bytes
    }

    companion object {
        /** 整本图片的字节总预算：64 MB 足够一般插图，超过就说明是扫描件，按「图太多」处理。 */
        const val MAX_TOTAL_IMAGE_BYTES: Long = 64L * 1024 * 1024

        /** 渲染层的缓存键；包内条目名在同一个 docx 里唯一，重复引用天然同键。 */
        fun keyOf(entryName: String): String = "docx:" + entryName

        /**
         * 只收 Android 位图解码器能直接吃掉的格式。
         *
         * EMF/WMF/SVG 是 Office 的矢量载体（svgBlip 只在 Word 2016+ 出现），BitmapFactory 不认；
         * 收进来只会白占 8 MB 预算再显示成一张坏图，不如在解析层就跳过。
         */
        private val SUPPORTED_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif")

        private fun isSupportedImage(entryName: String): Boolean {
            val extension = entryName.substringAfterLast('/', "").substringAfterLast('.', "")
            return extension.lowercase() in SUPPORTED_EXTENSIONS
        }
    }
}

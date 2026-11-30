package app.particlebook.android.reader.mobi

/**
 * `resourceNNNNN.ext` 这种容器内引用的解析。
 *
 * libmobi 在 reconstruct 阶段把 KF7 的 recindex 与 KF8 的 kindle:embed 都改写成
 * `resource%05u.ext`，那个数字就是资源 uid（KF7 是 recindex 减一，KF8 是 base32 编号减一），
 * 可以直接喂给 [MobiNative.resourceBytes]。这里只认字符串、不碰文件系统，所以能纯 JVM 单测。
 *
 * 用正则而不是查表：libmobi 0.12 的写法是固定的，但 uid 超过 99999 时 `%05u` 会自然变成 6 位，
 * 按「resource + 十进制 + 扩展名」认形状比写死 5 位更稳。
 */
internal object MobiResourceLinks {

    private val PATTERN = Regex("""^resource(\d{1,9})\.([A-Za-z0-9]{1,5})$""", RegexOption.IGNORE_CASE)

    /** src → uid；不是容器内引用时返回 null，调用方按原来的路径逻辑处理。 */
    fun uidOf(src: String): Int? {
        val match = PATTERN.matchEntire(src.trim()) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    /**
     * uid → 渲染层缓存键。
     *
     * 只要同一本书内稳定就够（TextImage.key 的约定），补零只是为了让日志里的键看起来整齐。
     */
    fun imageKey(uid: Int): String = "mobi:uid:" + uid.toString().padStart(5, '0')
}

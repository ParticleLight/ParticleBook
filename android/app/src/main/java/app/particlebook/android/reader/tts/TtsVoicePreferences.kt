package app.particlebook.android.reader.tts

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 朗读音色的进程内选择（纯 JVM，可单测）。
 *
 * 为什么需要一份进程内状态，而不是每次都去读设置：
 * - 朗读是**每句一次**的热路径，不能每句都做一次 SharedPreferences 读 + schema normalize；
 * - 三个阅读器各自 new 一个 [AndroidTtsSpeaker]，而选择是全局的：把「选了哪个音色」
 *   放在进程级单一事实源里，换书、换阅读器、重建引擎都不会丢；
 * - 朗读条（ui/TtsBar）没有播放器/引擎句柄，选择通过这里单向到达引擎：
 *   UI 写 [select]，引擎在每次发声前读 [current]。
 *
 * 生命周期：
 * 1. 进程内第一次构造 [AndroidTtsSpeaker] 时用持久化值 [hydrate] 播种一次；
 * 2. 用户在朗读条里选择 → [select]（同时由 UI 层写回 `tts.voice`）；
 * 3. 播种只发生一次，且不会覆盖用户在本次进程内已经做出的选择——否则某个更晚构造的
 *    引擎会把用户刚选的音色按磁盘上的旧值顶回去。
 *
 * 线程：状态读写都加锁，监听回调在锁外执行（回调里再读 [current] 不会自锁）。
 * 变化通知的订阅方是 Compose 状态，因此 [select] / [hydrate] 应当在主线程调用；
 * 生产路径只有两处（朗读条点击、引擎构造），都满足。
 */
internal object TtsVoicePreferences {

    /** `tts.voice` 在 [app.particlebook.android.settings.SettingsSchema] 里的键名；空字符串 = 系统默认。 */
    const val SETTING_KEY: String = "tts.voice"

    private val lock = Any()

    /** 只包住"检查是否已播种 + 读盘"这一段，避免两个引擎同时构造时读两次盘。 */
    private val seedLock = Any()

    private var selectedKey: String? = null
    private var hydrated = false
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** 当前选择的音色 key；null = 系统默认（按语言自动选）。 */
    fun current(): String? = synchronized(lock) { selectedKey }

    /** 是否已经用持久化值播种过；诊断与测试用。 */
    val isHydrated: Boolean
        get() = synchronized(lock) { hydrated }

    /**
     * 用持久化值播种。只生效一次；用户本进程内已选过则不覆盖。
     *
     * 传空串 / 超长 key（schema 存不下的历史脏值）按「系统默认」处理，不让一个坏值
     * 把每一句都拖进回退分支。
     */
    fun hydrate(persistedKey: String?) {
        val incoming = normalize(persistedKey)
        val changed = synchronized(lock) { hydrateLocked(incoming) }
        if (changed) notifyListeners()
    }

    /**
     * 进程内只读一次盘的播种入口：已播种时**连 [loader] 都不会调用**。
     *
     * 为什么需要它：[AndroidTtsSpeaker] 每次进阅读器都会新建（换书、EPUB/PDF/TXT 之间切换），
     * 而构造发生在组合期的主线程上；若写成 `hydrate(load())`，参数会先求值，
     * 于是每次进书都在主线程读一遍 SharedPreferences——注释说"只读一次"，代码却在读 N 次。
     *
     * 返回是否真的执行了 loader（诊断与测试用）。
     *
     * loader 抛异常时**不播种**、返回 false：读盘失败 ≠ "没有设置"。若按默认值播种，
     * [isHydrated] 一旦置位，本次进程余下的时间里已保存的 key 会被永久当成不存在
     * （换书重建引擎也不会再读盘），用户会以为自己的选择丢了。留给下一次构造重试。
     */
    fun hydrateOnce(loader: () -> String?): Boolean {
        synchronized(seedLock) {
            if (isHydrated) return false
            val persisted = try {
                loader()
            } catch (ignored: Exception) {
                return false
            }
            hydrate(persisted)
            return true
        }
    }

    /**
     * 用户选择。返回是否真的发生了变化（同一项再点一次返回 false，UI 据此换提示文案）。
     *
     * 一旦用户选过，后续 [hydrate] 一律不生效：本次进程以用户的选择为准。
     */
    fun select(key: String?): Boolean {
        val incoming = normalize(key)
        val changed = synchronized(lock) {
            hydrated = true
            if (selectedKey == incoming) {
                false
            } else {
                selectedKey = incoming
                true
            }
        }
        if (changed) notifyListeners()
        return changed
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    /** 仅测试用：回到「未播种、未选择」的初始态。 */
    fun reset() {
        synchronized(lock) {
            selectedKey = null
            hydrated = false
        }
        listeners.clear()
    }

    private fun hydrateLocked(incoming: String?): Boolean {
        if (hydrated) return false
        hydrated = true
        if (selectedKey == incoming) return false
        selectedKey = incoming
        return true
    }

    /** 空白与超长（schema 128 字节）都归为「默认」；其余保持原样，不做大小写/格式改写。 */
    private fun normalize(key: String?): String? {
        val trimmed = key?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.toByteArray(Charsets.UTF_8).size > TtsVoiceCatalog.MAX_KEY_BYTES) return null
        return trimmed
    }

    /** 监听失败不能打断选择本身：一个坏监听不该让音色切不过去。 */
    private fun notifyListeners() {
        for (listener in listeners) runCatching { listener() }
    }
}

package app.particlebook.android.reader.tts

/**
 * 音色应用状态机（纯 JVM，可单测）。
 *
 * 把 [AndroidTtsSpeaker] 里"现在该不该 setVoice、失败后下一句怎么办、日志记几次"这条规则
 * 从引擎里拆出来：引擎只剩「把 Voice 推给 TextToSpeech」这一件不可单测的事，
 * 而这条规则本身（含失败回退、重试、去重）可以在 JVM 上逐条钉死。
 *
 * 不变式：
 * - [appliedVoiceKey] 只表示**引擎真的接受过**的选择，失败时按引擎的真实状态处理：
 *   已经回到默认就是 null；连默认都设不上（厂商实现差异）就保留旧值——引擎还在用它；
 * - 失败一律留下 [TtsVoiceFallback]，UI 据此说"已回退"，不需要持有引擎句柄；
 * - 重试不等于刷日志：同一个失效 key 的 warning 由 [TtsVoiceWarningGate] 只放行一次，
 *   日志文案也在这里生成（引擎只负责把非 null 的那一行交给 Log），因此"记几条、记什么"
 *   都能在 JVM 上断言；
 * - 语言切换（[onLanguageApplied]）会让引擎把音色重置成该语言默认，必须作废"已应用"标记，
 *   否则用户选的音色会被静默换掉。
 */
internal class TtsVoiceRuntime(
    /** 状态发布口；默认写进程级快照，测试可注入收集器逐条断言。 */
    private val publishStatus: (TtsVoiceStatus) -> Unit = TtsVoiceStatusStore::publish,
) {

    private val warnings = TtsVoiceWarningGate()

    /** 引擎实际已应用的音色 key；null = 系统默认。 */
    var appliedVoiceKey: String? = null
        private set

    /** 最近一次回退；成功应用或回到默认后清空。 */
    var fallback: TtsVoiceFallback? = null
        private set

    /** 下一次发声该怎么处理音色；判定规则见 [planVoiceChange]。 */
    fun plan(requestedKey: String?, options: List<TtsVoiceOption>): TtsVoicePlan =
        planVoiceChange(requestedKey, appliedVoiceKey, options)

    /** [TextToSpeech.setLanguage] 成功：引擎音色已被重置成该语言默认。 */
    fun onLanguageApplied() {
        appliedVoiceKey = null
        fallback = null
        publish()
    }

    /** 引擎接受了该音色。 */
    fun onVoiceApplied(key: String) {
        appliedVoiceKey = key
        fallback = null
        // 成功应用了别的音色：之后再失败是**新的**失效事件，日志闸门重新武装。
        // 不这么做的话，用户在失效音色 ↔ 正常音色之间来回切，第二次失效会静默。
        warnings.reset()
        publish()
    }

    /**
     * 交还系统默认（用户选「系统默认」，或回退成功）。
     *
     * [applied] 为 false 表示引擎没接受默认音色（defaultVoice 为空或被拒）：
     * 此时**保留** [appliedVoiceKey]——引擎实际还在用它，抹成 null 会让下一句误判成 Keep，
     * 用户就再也回不到默认。
     */
    fun onDefaultApplied(applied: Boolean = true) {
        if (applied) {
            appliedVoiceKey = null
            warnings.reset()
        }
        fallback = null
        publish()
    }

    /**
     * 音色不可用、已按 [revertedToDefault] 回退。返回本次该写的日志行；同一 key 只放行一次，
     * 抑制时返回 null（引擎据此不写日志）。
     *
     * "换到另一个失效音色再换回来"算新的一次选择，会再记一条；进程内最多留一个 key。
     */
    fun onFallback(key: String, reason: String, revertedToDefault: Boolean = true): String? {
        if (revertedToDefault) appliedVoiceKey = null
        fallback = TtsVoiceFallback(key, reason)
        publish()
        return if (warnings.shouldWarn(key)) FALLBACK_LOG_PREFIX + key + " (" + reason + ")" else null
    }

    fun reset() {
        appliedVoiceKey = null
        fallback = null
        warnings.reset()
        publish()
    }

    private fun publish() = publishStatus(TtsVoiceStatus(appliedVoiceKey, fallback))

    private companion object {
        /** 与设备脚本 docs/ui-verify-20261129-r8/device/tts.sh 的 logcat 断言对齐，改文案要同步。 */
        const val FALLBACK_LOG_PREFIX = "tts voice unavailable, falling back to system default: "
    }
}

package app.particlebook.android.reader.tts

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 一次音色回退：请求的是哪个 key、为什么没用上。
 *
 * reason 是给排障看的短句（"系统音色表里没有该音色" / "setVoice 未被引擎接受"），
 * 不面向用户；UI 只需要知道"当前这项在本机没生效，已经回退默认"。
 */
internal data class TtsVoiceFallback(val key: String, val reason: String)

/**
 * 引擎侧音色状态快照：**实际**在用哪个音色、最近一次回退。
 *
 * 与 [TtsVoicePreferences] 的区别是"意图"和"事实"：
 * - [TtsVoicePreferences.current] 是用户选了谁（弹层里打勾的依据）；
 * - [TtsVoiceStatus.appliedKey] 是引擎真的接受了谁（null = 系统默认）。
 *
 * [AndroidTtsSpeaker] 是逐书构造的，朗读条拿不到它的句柄，所以"选择没生效、已回退"
 * 这件事只能通过进程级快照到达 UI；引擎每次状态变化都会发布，UI 订阅读 [current]。
 */
internal data class TtsVoiceStatus(
    val appliedKey: String? = null,
    val fallback: TtsVoiceFallback? = null,
) {
    /** 当前这次选择是不是刚刚失败过（UI 用来补一句"已回退系统默认"）。 */
    val isFallback: Boolean
        get() = fallback != null

    companion object {
        val INITIAL = TtsVoiceStatus()
    }
}

/**
 * [TtsVoiceStatus] 的进程级快照与变更通知。
 *
 * 与 [TtsVoiceCatalog] 同一套约定：必须**在主线程**发布（订阅方是 Compose 状态），
 * 快照相等时不通知——朗读前每次判定都会走一遍状态机，不能每次都触发重组。
 */
internal object TtsVoiceStatusStore {

    @Volatile
    private var snapshot: TtsVoiceStatus = TtsVoiceStatus.INITIAL

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun current(): TtsVoiceStatus = snapshot

    fun publish(status: TtsVoiceStatus) {
        if (snapshot == status) return
        snapshot = status
        for (listener in listeners) runCatching { listener() }
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    /** 仅测试用：回到初始快照并清空监听，避免用例之间互相污染。 */
    fun reset() {
        snapshot = TtsVoiceStatus.INITIAL
        listeners.clear()
    }
}

package app.particlebook.android.reader.tts

/**
 * 弹层里一行音色的展示状态：把「用户选了谁」和「引擎实际在用什么」分开。
 *
 * 为什么单独抽出来：Compose 界面在 JVM 单测里跑不起来，而"这一行该不该打勾、要不要提示
 * 已回退"是纯数据映射，改错的代价又直接落在用户眼前（勾着一个不生效的音色）。
 * 把映射钉成纯函数后，回退 / 正常 / 默认三种形态都能在单测里断言，UI 只负责画。
 */
internal data class TtsVoiceRowState(
    /** 单选勾：只看**意图**（进程内选择），回退不改勾——用户的选择还在，只是这次没生效。 */
    val selected: Boolean,
    /** 这一行对应的音色刚失败过；null = 正常。 */
    val fallback: TtsVoiceFallback? = null,
    /** 给用户看的一句话，同时会被读屏念到；null = 不需要额外提示。 */
    val note: String? = null,
)

/** 回退提示文案：与 TtsVoiceSheet 的可见副标题、TalkBack 播报共用一份，改文案改这里。 */
internal const val TTS_VOICE_FALLBACK_NOTE: String = "本机不可用，已回退系统默认"

/**
 * 计算一行音色的展示状态。
 *
 * - [optionKey] 为 null 表示「系统默认」那一行；
 * - [currentKey] 是进程内的用户选择（[TtsVoicePreferences.current]）；
 * - [status] 是引擎侧事实（[TtsVoiceStatus]）。
 *
 * 规则：勾选只由「选择 == 本行」决定；提示只由「本行 key == 最近回退 key」决定。
 * 两者互不推导——回退不该让一行看起来像"已选中"，选中也不该掩盖回退。
 */
internal fun voiceOptionState(
    optionKey: String?,
    currentKey: String?,
    status: TtsVoiceStatus,
): TtsVoiceRowState {
    val option = normalizeKey(optionKey)
    val current = normalizeKey(currentKey)
    val fallback = status.fallback?.takeIf { option != null && it.key == option }
    return TtsVoiceRowState(
        selected = option == current,
        fallback = fallback,
        note = if (fallback != null) TTS_VOICE_FALLBACK_NOTE else null,
    )
}

/**
 * 当前选择对应的回退事实；null = 没有回退，或回退的是别的 key（用户已经换过选择）。
 *
 * 入口按钮的 contentDescription 与选择后的 Toast 都靠它：两者都不能在"引擎已拒绝"时
 * 继续宣称成功。
 */
internal fun voiceFallbackForSelection(currentKey: String?, status: TtsVoiceStatus): TtsVoiceFallback? {
    val current = normalizeKey(currentKey) ?: return null
    return status.fallback?.takeIf { it.key == current }
}

/** 空白 key 一律当"系统默认"，与 [TtsVoicePreferences] 的归一化口径一致。 */
private fun normalizeKey(key: String?): String? =
    key?.trim()?.takeIf { it.isNotEmpty() }

package app.particlebook.android.reader.tts

import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 朗读音色目录：把系统引擎报上来的音色整理成「用户能选的一行」。
 *
 * 分三层，边界都是为了能在纯 JVM 单测里断言，不拉起引擎：
 * - [TtsVoiceRecord] —— 平台层（android.speech.tts.Voice）拍平后的原始记录，只有数据；
 * - [TtsVoiceCatalog.build] —— 过滤 / 去重 / 排序，纯函数，不认 Android 类型也不认 UI；
 * - [TtsVoiceCatalog] 自身 —— 一份进程内快照 + 变更通知，朗读条读它画列表。
 *
 * 过滤口径（每条都对应一种「选了也没用」的音色）：
 * - [TtsVoiceRecord.available] = false：引擎自己说这个音色当前不可用（数据没下载完、被禁用）；
 * - [TtsVoiceRecord.missingData] = true：语言数据没装，选它只会静音或让引擎报错；
 * - key 为空，或超过 [MAX_KEY_BYTES]：`tts.voice` 是 schema 里 128 字节的字符串，
 *   存不进去的选项不该出现在列表里——点一下就是一次注定失败的保存；
 * - locale 为空或 `und`（未定语言）：同「缺语言数据」，没有可用的音库。
 *
 * 去重口径：**(locale, 显示名)**。同一语言下引擎常给出多个变体（本地 / 在线、音质不同），
 * 用户能感知的差别只有「哪个语言、叫什么名字」；保留本地优先、音质高优先、key 短优先的那一个
 * （**用户已选的那一个例外**，见 [build] 的 `pinnedKey`），
 * 保证同一份系统音色表每次都收敛到同一个结果（排序与去重都不能依赖引擎给的集合顺序）。
 *
 * 排序：首选语言在前 → 显示名 → 离线优先 → 音质高优先 → key。显示名用系统默认语言本地化，
 * 因此不同系统语言下的顺序会变；这是「按用户语言排」的代价，测试只断言与语言无关的性质。
 */

/**
 * 平台音色记录。由 [AndroidTtsSpeaker] 从 `android.speech.tts.Voice` 映射而来。
 *
 * 默认值偏向「可用」：单测构造一条记录时不必把六个字段都写满，缺省即一条正常可选的音色。
 */
internal data class TtsVoiceRecord(
    val key: String,
    val localeTag: String,
    /** 引擎音质档位，取 `Voice.quality`；300 是 Android 的 QUALITY_NORMAL。 */
    val quality: Int = 300,
    val requiresNetwork: Boolean = false,
    val available: Boolean = true,
    val missingData: Boolean = false,
)

/** 列表里的一行：只带展示需要的字段，不持有平台对象。 */
internal data class TtsVoiceOption(
    val key: String,
    val localeTag: String,
    /** 本地化全名，如「中文（中国）」；弹层主标题。 */
    val displayName: String,
    /** 语言短名，如「中文」；朗读条入口按钮上的字，长名字会把顶行挤成省略号。 */
    val languageLabel: String,
    val qualityLabel: String,
    val quality: Int,
    val requiresNetwork: Boolean,
) {
    /**
     * 弹层第二行：音质 + 是否要联网。
     *
     * 不给用户看原始 key（`com.google.android.tts:zho-CN-language`）：那是排障信息，
     * 不是选择依据；两者都是同一语言下的变体差异，正是去重后仍然需要说明的部分。
     */
    val detail: String
        get() = qualityLabel + " · " + (if (requiresNetwork) "需要联网" else "离线")
}

/** 一次 [TtsVoiceCatalog.build] 的结果；三个 dropped 计数用于诊断「为什么列表比系统音色少」。 */
internal data class TtsVoiceList(
    val options: List<TtsVoiceOption> = emptyList(),
    val droppedUnavailable: Int = 0,
    val droppedDuplicate: Int = 0,
    val droppedInvalid: Int = 0,
) {
    val isEmpty: Boolean get() = options.isEmpty()

    /** 按持久化的 key 找当前项；找不到返回 null（= 已保存的音色在当前系统里不存在）。 */
    fun find(key: String?): TtsVoiceOption? =
        if (key == null) null else options.firstOrNull { it.key == key }

    companion object {
        val EMPTY = TtsVoiceList()
    }
}

/** 一次发声前对该用哪个音色的判定；纯逻辑，[AndroidTtsSpeaker] 只负责执行。 */
internal sealed interface TtsVoicePlan {
    /** 选择没变，引擎保持现状：不要每句都重复 setVoice。 */
    data object Keep : TtsVoicePlan

    /** 用户选了「系统默认」：把引擎音色交还给系统（按语言自动选）。 */
    data object SystemDefault : TtsVoicePlan

    /** 选中的音色在当前系统列表里，可以把对应 Voice 对象推给引擎。 */
    data class Apply(val option: TtsVoiceOption) : TtsVoicePlan

    /** 选中的音色已不在系统列表（被卸载 / 换了引擎）：回退默认，并只记一次日志。 */
    data class Missing(val requestedKey: String) : TtsVoicePlan
}

/**
 * 判定下一次发声该怎么处理音色。
 *
 * 只看三样东西：持久化/进程内的选择、引擎**已经**应用的 key、当前系统音色列表。
 * 不读引擎、不写日志、不碰 UI——回退与日志去重留在 [AndroidTtsSpeaker]，
 * 这样「什么时候该 setVoice」这条规则可以被单测钉住。
 */
internal fun planVoiceChange(
    requestedKey: String?,
    appliedKey: String?,
    options: List<TtsVoiceOption>,
): TtsVoicePlan {
    val requested = requestedKey?.trim()?.takeIf { it.isNotEmpty() }
    if (requested == null) {
        return if (appliedKey == null) TtsVoicePlan.Keep else TtsVoicePlan.SystemDefault
    }
    val option = options.firstOrNull { it.key == requested }
    // 已经应用过不等于仍然有效：引擎切换/语音包卸载后列表里没有它，必须回退默认。
    if (option == null) return TtsVoicePlan.Missing(requested)
    return if (requested == appliedKey) TtsVoicePlan.Keep else TtsVoicePlan.Apply(option)
}

/**
 * 「同一个失效音色只记一次日志」。
 *
 * 音色失效不是一次性事件：每句开口前都会重新判定，缺了这道闸就会变成每句一条 warning，
 * 几分钟就把日志刷满。记最后一个而非一个集合：用户换到另一个音色再换回来，属于新的一次选择，
 * 值得再记一条；进程内最多留一个字符串，不会随朗读时长增长。
 */
internal class TtsVoiceWarningGate {
    private var lastKey: String? = null

    fun shouldWarn(key: String): Boolean {
        if (key == lastKey) return false
        lastKey = key
        return true
    }

    fun reset() {
        lastKey = null
    }
}

/** 音色目录的快照与变更通知。快照由引擎初始化后发布，朗读条只读。 */
internal object TtsVoiceCatalog {

    /** `tts.voice` 的 schema 上限（字节）；超出的 key 一律不进列表。 */
    const val MAX_KEY_BYTES: Int = 128

    @Volatile
    private var snapshot: TtsVoiceList = TtsVoiceList.EMPTY

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun current(): TtsVoiceList = snapshot

    /**
     * 发布新快照。必须**在主线程**调用：监听方是 Compose 状态，跨线程写会打乱组合。
     * 与旧快照相等时不通知——引擎可能在每次朗读前都发布一次同样的列表。
     */
    fun publish(list: TtsVoiceList) {
        if (snapshot == list) return
        snapshot = list
        for (listener in listeners) runCatching { listener() }
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    /** 仅测试用：清空快照与监听，避免用例之间互相污染。 */
    fun reset() {
        snapshot = TtsVoiceList.EMPTY
        listeners.clear()
    }

    /**
     * 过滤 / 去重 / 排序。纯函数：同样的输入永远得到同样的输出（与引擎集合顺序无关）。
     *
     * @param preferredLocaleTag 首选语言（通常是系统默认语言）；命中的音色排在最前。
     * @param displayLocale 显示名用哪种语言本地化；测试传固定值以免跟着机器语言漂移。
     * @param pinnedKey 用户当前已选的 key。去重**不许把它丢掉**：同一语言同一显示名的两个变体里，
     *   如果被合并掉的正好是用户选的那个，重启后列表里就找不到它，选择被当成"已失效"回退默认，
     *   用户会以为自己的选择没保存。
     */
    fun build(
        records: List<TtsVoiceRecord>,
        preferredLocaleTag: String? = null,
        displayLocale: Locale = Locale.getDefault(),
        pinnedKey: String? = null,
    ): TtsVoiceList {
        var unavailable = 0
        var duplicate = 0
        var invalid = 0
        val kept = LinkedHashMap<String, TtsVoiceOption>()

        for (record in records) {
            val key = record.key.trim()
            if (key.isEmpty() || key.toByteArray(Charsets.UTF_8).size > MAX_KEY_BYTES) {
                invalid += 1
                continue
            }
            if (!record.available || record.missingData) {
                unavailable += 1
                continue
            }
            val tag = record.localeTag.trim()
            if (tag.isEmpty() || tag.equals(UNDETERMINED_LANGUAGE, ignoreCase = true)) {
                invalid += 1
                continue
            }
            val locale = Locale.forLanguageTag(tag)
            val displayName = locale.getDisplayName(displayLocale).ifBlank { tag }
            val option = TtsVoiceOption(
                key = key,
                localeTag = locale.toLanguageTag(),
                displayName = displayName,
                languageLabel = locale.getDisplayLanguage(displayLocale).ifBlank { displayName },
                qualityLabel = qualityLabel(record.quality),
                quality = record.quality,
                requiresNetwork = record.requiresNetwork,
            )
            val dedupeKey = option.localeTag.lowercase(Locale.ROOT) + '|' + displayName.lowercase(Locale.ROOT)
            val existing = kept[dedupeKey]
            if (existing == null) {
                kept[dedupeKey] = option
            } else {
                duplicate += 1
                if (prefer(option, existing, pinnedKey)) kept[dedupeKey] = option
            }
        }

        val preferred = preferredLocaleTag
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { Locale.forLanguageTag(it).toLanguageTag() }
        val sorted = kept.values.sortedWith(
            compareBy<TtsVoiceOption> {
                if (preferred != null && it.localeTag.equals(preferred, ignoreCase = true)) 0 else 1
            }
                .thenBy { it.displayName }
                .thenBy { it.requiresNetwork }
                .thenByDescending { it.quality }
                .thenBy { it.key.length }
                .thenBy { it.key },
        )
        return TtsVoiceList(sorted, unavailable, duplicate, invalid)
    }

    /**
     * 同一 (locale, 显示名) 的变体里挑谁：用户已选的那一个优先，其余先看要不要联网，
     * 再看音质，最后用 key 定序。
     */
    private fun prefer(candidate: TtsVoiceOption, current: TtsVoiceOption, pinnedKey: String?): Boolean {
        if (pinnedKey != null) {
            if (candidate.key == pinnedKey) return true
            if (current.key == pinnedKey) return false
        }
        if (candidate.requiresNetwork != current.requiresNetwork) return !candidate.requiresNetwork
        if (candidate.quality != current.quality) return candidate.quality > current.quality
        if (candidate.key.length != current.key.length) return candidate.key.length < current.key.length
        return candidate.key < current.key
    }

    /** `Voice.QUALITY_*` 档位（100/200/300/400/500）翻成中文，未知值按「标准」描述。 */
    private fun qualityLabel(quality: Int): String = when {
        quality >= 500 -> "很高"
        quality >= 400 -> "较高"
        quality >= 300 -> "标准"
        quality >= 200 -> "较低"
        else -> "很低"
    }

    private const val UNDETERMINED_LANGUAGE = "und"
}

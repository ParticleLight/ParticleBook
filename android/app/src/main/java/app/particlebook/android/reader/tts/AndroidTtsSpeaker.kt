package app.particlebook.android.reader.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import app.particlebook.android.settings.SettingsStore
import app.particlebook.android.settings.SharedPreferencesSettingsStorage
import java.util.Locale

/**
 * 系统 TTS 引擎适配器。
 *
 * 职责边界：
 * - 只负责"把一句文本交给引擎"和"把完成回调转成 utteranceId"，不关心句子从哪来；
 * - 初始化失败不抛异常，[ready] 保持 false，由 UI 决定提示文案；
 * - 语速在引擎未就绪时先记下来，初始化成功后补设，避免首次朗读丢设置；
 * - 按句内容选朗读语言：中文句走系统默认语言，拉丁句走 en-US。书架里既有中文也有英文书，
 *   用固定 locale 会出现"英文书用中文音库念"或反之的错配；
 * - 音色（R8）：进程内选择存在 [TtsVoicePreferences]，本类在每次发声前对齐一次
 *   （见 [applyVoiceIfNeeded]），失效时回退默认、只记一条日志、**不中断朗读**。
 *   注意：选了具体音色后它优先于"按句语言自动切换"；想恢复自动切换就选「系统默认」；
 * - 引擎对某句报错时按"念完"处理继续下一句：系统语音偶发 ERROR 会让整页永远停在那一句，
 *   界面看起来像卡死；跳过并向调用方回报是更可用的降级。
 */
internal class AndroidTtsSpeaker(
    context: Context,
    private val locale: Locale = Locale.getDefault(),
    /** 焦点被别人拿走时要暂停朗读；默认空实现，便于单测与非音频场景复用。 */
    onFocusLost: () -> Unit = {},
) : TtsSpeaker {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioFocus = TtsAudioFocus(context, onFocusLost)

    private val callbacks = HashMap<String, (String) -> Unit>()
    private var pendingRate: Float? = null
    private var activeLocale: Locale? = null

    /** 系统音色表：key -> 平台 Voice 对象。只在主线程写，朗读前按 key 取。 */
    @Volatile
    private var voicesByKey: Map<String, Voice> = emptyMap()

    /**
     * 「已应用哪个音色 / 失效日志记没记过」的状态机；规则本身抽在 [TtsVoiceRuntime]，
     * 于是"setVoice 被拒后下一句还该不该重试、日志会不会每句一条"可以在 JVM 上单测钉住。
     */
    private val voiceRuntime = TtsVoiceRuntime()

    @Volatile
    private var engine: TextToSpeech? = null

    /** 引擎是否初始化成功；与"某个语言有没有音库"分开记，缺音库不该让整个朗读不可用。 */
    @Volatile
    private var engineReady: Boolean = false

    /** 连续 speak 直接失败（返回 ERROR）的次数，超过阈值认定引擎已不可用。 */
    @Volatile
    private var speakFailures: Int = 0

    @Volatile
    override var ready: Boolean = false
        private set

    init {
        // 用持久化的 tts.voice 播种进程内选择：朗读条、播放状态机、本引擎共用同一份选择，
        // 换书/换阅读器/重建引擎都不会把用户的音色丢掉。hydrateOnce 保证整个进程只读一次盘
        // （本类每次进阅读器都会新建，直接传参求值会每进一本书都读一遍 prefs）。
        // 读盘失败时 hydrateOnce 不播种：一次偶发失败不该让已保存的选择在整个进程里消失，
        // 留给下一次构造（换书/重进阅读器）重试。
        TtsVoicePreferences.hydrateOnce { readSavedVoice(appContext) }
        // 初始化回调投到主线程：①engine 的赋值一定已经发生（早先回调里 engine ?: return 会吞掉
        // 极早到达的回调，ready 永远 false 且没有提示）；②ready/语言等都是主线程写状态。
        val created = TextToSpeech(context.applicationContext) { status ->
            mainHandler.post { onEngineInit(status) }
        }
        engine = created
        applyAudioAttributes(created)
        created.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) = dispatch(utteranceId)

            @Deprecated("旧版本仍会回调")
            override fun onError(utteranceId: String?) = dispatch(utteranceId)

            override fun onError(utteranceId: String?, errorCode: Int) = dispatch(utteranceId)

            /** 被 QUEUE_FLUSH 打断的旧句子只会走到这里；不接这一条它的回调就会永久留在表里。 */
            override fun onStop(utteranceId: String?, interrupted: Boolean) = dispatch(utteranceId)
        })
    }

    override fun setRate(rate: Float) {
        val sanitized = rate.coerceIn(MIN_RATE, MAX_RATE)
        val target = engine
        if (ready && target != null) target.setSpeechRate(sanitized) else pendingRate = sanitized
    }

    /**
     * 把当前音色选择立刻应用一次。
     *
     * [key] 不单独生效：音色的单一事实源是 [TtsVoicePreferences]（朗读条写、引擎读），
     * 播放器传入的值与进程内选择不一致时以进程内选择为准，免得引擎被两个源来回推。
     * 参数保留在 [TtsSpeaker] 契约里，让"切成哪个音色"这件事可以被 fake 记录与断言。
     */
    override fun setVoice(key: String?) {
        val target = engine
        if (!ready || target == null) return
        applyVoiceIfNeeded(target)
    }

    override fun speak(text: String, utteranceId: String, onDone: (String) -> Unit) {
        // QUEUE_FLUSH：同一时刻只有当前这一句会回调，旧条目不可能再被触发，留着只会累积。
        synchronized(callbacks) {
            callbacks.clear()
            callbacks[utteranceId] = onDone
        }
        val target = engine
        if (!ready || target == null) {
            // 引擎不可用时不能静默 return：回调没注册过就永远不会有人推进状态机，
            // 界面会永久停在"正在念第 n 句"（复核 N1，症状与 B2 相同，只是入口换了）。
            // 先注册再按"这句没念成"回报一次，让上层继续/收尾；是否提示由调用方看 [ready] 决定。
            dispatch(utteranceId)
            return
        }
        // 先语言后音色：setLanguage 会把引擎音色重置成该语言的默认音色，
        // 反序的话用户选的音色会被紧接着的语言切换覆盖掉，而且没有任何症状。
        if (applyLanguage(target, TtsLanguages.localeFor(text, locale))) {
            voiceRuntime.onLanguageApplied()
        }
        applyVoiceIfNeeded(target)
        audioFocus.acquire()
        val result = target.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result == TextToSpeech.ERROR) {
            // speak() 直接失败时不会有任何回调：不清掉这一条，状态机会永远停在"正在念第 n 句"。
            // 先按"这一句念完了"回报一次跳过它；连续失败说明引擎已经坏了，再让上层看到不可用。
            speakFailures += 1
            if (speakFailures >= MAX_SPEAK_FAILURES) {
                engineReady = false
                ready = false
            }
            dispatch(utteranceId)
        } else {
            speakFailures = 0
        }
    }

    override fun stop() {
        synchronized(callbacks) { callbacks.clear() }
        engine?.stop()
        audioFocus.abandon()
    }

    override fun shutdown() {
        synchronized(callbacks) { callbacks.clear() }
        engine?.shutdown()
        engine = null
        ready = false
        voicesByKey = emptyMap()
        voiceRuntime.reset()
        audioFocus.abandon()
    }

    /**
     * 同一 utteranceId 的回调只投递一次：onDone 与 onError 可能先后到达。
     *
     * 投到主线程：监听器的回调在 binder 线程执行，直接往下走会无锁地改上层的 Compose 状态；
     * 收敛到主线程后「界面状态只在主线程变」这条不变式重新成立，暂停/切句的竞争窗口一并消失。
     */
    private fun dispatch(utteranceId: String?) {
        if (utteranceId == null) return
        mainHandler.post {
            val callback = synchronized(callbacks) { callbacks.remove(utteranceId) }
            callback?.invoke(utteranceId)
        }
    }

    private fun onEngineInit(status: Int) {
        val target = engine ?: return
        // 初始化失败**不在实例内重试**：TextToSpeech 初始化失败通常是引擎被禁用/卸载，重试同一实例
        // 没有意义。真正的重试入口是"重进阅读器"（每次构造新 speaker），期间 ready=false，
        // TtsPlayback.start 返回 false，界面提示引擎不可用——不必在这里加定时器。
        if (status != TextToSpeech.SUCCESS) return
        engineReady = true
        ready = true
        // 构造后立刻 setAudioAttributes 可能被未初始化的引擎忽略，初始化成功后再设一次，
        // 否则音量键作用在别的流上（复核 S9/C31：朗读时按音量键没反应）。
        applyAudioAttributes(target)
        // 音色表要等引擎就绪才有内容；先发布再应用选择，UI 与引擎看到的是同一份列表。
        publishVoices(target)
        applyLanguage(target, locale)
        pendingRate?.let { target.setSpeechRate(it) }
        pendingRate = null
        applyVoiceIfNeeded(target)
    }

    /**
     * 发声前对齐音色：只有"选择变了"或"语言切换把音色重置了"时才动引擎。
     *
     * - [TtsVoicePlan.Keep]：什么都不做，避免每句一次跨进程 setVoice；
     * - [TtsVoicePlan.SystemDefault] / [TtsVoicePlan.Apply]：推给引擎；
     * - [TtsVoicePlan.Missing] 或 setVoice 返回 false：回退默认音色、只记一条日志，
     *   **不中断朗读**——音色是装饰性失败，不该升级成"这句没念出来"。
     */
    private fun applyVoiceIfNeeded(target: TextToSpeech) {
        val plan = voiceRuntime.plan(
            requestedKey = TtsVoicePreferences.current(),
            options = TtsVoiceCatalog.current().options,
        )
        when (plan) {
            TtsVoicePlan.Keep -> Unit
            TtsVoicePlan.SystemDefault -> {
                // 只在引擎真的接受了默认音色时清掉 applied：拒绝时保留旧值，
                // 下一句仍会判定 SystemDefault 再试，而不是误判成 Keep 永远停在旧音色。
                voiceRuntime.onDefaultApplied(applyDefaultVoice(target))
            }
            is TtsVoicePlan.Apply -> {
                val voice = voicesByKey[plan.option.key]
                val applied = voice != null &&
                    runCatching { target.setVoice(voice) == TextToSpeech.SUCCESS }.getOrDefault(false)
                if (applied) {
                    voiceRuntime.onVoiceApplied(plan.option.key)
                } else {
                    fallbackToDefault(target, plan.option.key, "setVoice 未被引擎接受")
                }
            }
            is TtsVoicePlan.Missing -> fallbackToDefault(
                target,
                plan.requestedKey,
                "系统音色表里没有该音色",
            )
        }
    }

    /**
     * 交还给系统默认音色；返回引擎是否真的接受了。
     *
     * defaultVoice 为空（初始化未完成）或 setVoice 被拒时返回 false，调用方据此保留
     * "引擎还在用旧音色"的事实，避免把状态抹成默认、下一句误判成 Keep。
     */
    private fun applyDefaultVoice(target: TextToSpeech): Boolean {
        val fallback = runCatching { target.defaultVoice }.getOrNull() ?: return false
        return runCatching { target.setVoice(fallback) == TextToSpeech.SUCCESS }.getOrDefault(false)
    }

    /** 回退默认 + 同一音色只记一条日志；朗读继续用默认音色念下去。 */
    private fun fallbackToDefault(target: TextToSpeech, key: String, reason: String) {
        val reverted = applyDefaultVoice(target)
        // 文案与"只记一次"的判定都在状态机里，引擎只负责把非 null 的那一行交给 Log：
        // 日志条数因此能在 JVM 单测里断言，而不是靠读源码数 if。
        voiceRuntime.onFallback(key, reason, reverted)?.let { message -> Log.w(TAG, message) }
    }

    /**
     * 把系统音色表拍平成 [TtsVoiceRecord] 发布给 UI，同时留下 key -> Voice 的索引。
     *
     * 由引擎自己发布而不是让朗读条另起一个 TextToSpeech 枚举：朗读条没有引擎句柄，
     * 而同时存在两个引擎实例在部分实现上会互相抢占（初始化变慢甚至失败）。
     */
    private fun publishVoices(target: TextToSpeech) {
        val voices = runCatching { target.voices }.getOrNull() ?: return
        val index = LinkedHashMap<String, Voice>(voices.size)
        val records = ArrayList<TtsVoiceRecord>(voices.size)
        for (voice in voices) {
            index[voice.name] = voice
            records += TtsVoiceRecord(
                key = voice.name,
                localeTag = voice.locale.toLanguageTag(),
                quality = voice.quality,
                requiresNetwork = voice.isNetworkConnectionRequired,
                available = true,
                missingData = voice.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED),
            )
        }
        voicesByKey = index
        TtsVoiceCatalog.publish(
            TtsVoiceCatalog.build(
                records,
                preferredLocaleTag = locale.toLanguageTag(),
                // 用户已选的音色不许被去重丢掉：同一语言同一显示名的变体里如果合并掉的正是它，
                // 重启后列表里就找不到这个 key，选择会被当成"已失效"而回退默认。
                pinnedKey = TtsVoicePreferences.current(),
            ),
        )
    }

    /**
     * 读一次持久化的 `tts.voice`；键名与前缀都归设置层，这里不复制存储布局。
     *
     * 读失败**向上抛**，由 [TtsVoicePreferences.hydrateOnce] 决定"这次不播种"：
     * 在这里吞成 null 会把"读不出来"伪装成"没设置"，已保存的选择随即丢失。
     */
    private fun readSavedVoice(context: Context): String? =
        SettingsStore(SharedPreferencesSettingsStorage.from(context))
            .getString(TtsVoicePreferences.SETTING_KEY)

    /**
     * 切到 [wanted] 音库；不可用时退回默认语言。返回**是否真的下发过** setLanguage。
     *
     * 返回值给 speak 用：setLanguage 会把音色重置成该语言的默认音色，调用方据此清掉
     * "已应用音色"标记，让 [applyVoiceIfNeeded] 在下一句把用户选择重新推给引擎。
     *
     * 语言可用性不参与 [ready]：真正决定"能不能念"的是引擎本身，缺一个音库只影响这一句的音色。
     * 早先把两者合成一个标志，默认语言缺数据时整条朗读链就永久不可用，连按句切到 en-US 的机会都没有。
     */
    private fun applyLanguage(target: TextToSpeech, wanted: Locale): Boolean {
        if (activeLocale == wanted) return false
        if (isUsable(target.setLanguage(wanted))) {
            activeLocale = wanted
            return true
        }
        val fallback = Locale.getDefault()
        if (wanted != fallback && isUsable(target.setLanguage(fallback))) {
            activeLocale = fallback
            return true
        }
        return false
    }

    /** 朗读走媒体流 + 语音内容类型：音量键、耳机/蓝牙路由、暂停恢复都由系统按这个属性处理。 */
    private fun applyAudioAttributes(target: TextToSpeech) {
        target.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
    }

    private fun isUsable(result: Int): Boolean =
        result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED

    private companion object {
        const val TAG = "TtsVoice"
        const val MIN_RATE = 0.5f
        const val MAX_RATE = 2.0f
        const val MAX_SPEAK_FAILURES = 3
    }
}

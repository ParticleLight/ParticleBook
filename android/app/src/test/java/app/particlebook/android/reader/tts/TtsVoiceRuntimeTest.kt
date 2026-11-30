package app.particlebook.android.reader.tts

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [TtsVoiceRuntime]：朗读前"该不该 setVoice"的失败路径。
 *
 * 这里钉的是 [AndroidTtsSpeaker] 里最容易悄悄坏掉的三件事：
 * 1. 引擎拒绝/音色消失后，下一句必须**重试**（标记作废），而不是被当成"已应用"而 Keep；
 * 2. 重试不能变成每句一条 warning：日志行由状态机给，引擎只写非 null 的那一条；
 * 3. 语言切换会重置引擎音色，必须重新推用户的选择；
 * 4. 选择失败时**不改用户偏好**，只把"已回退"作为事实暴露出去。
 */
class TtsVoiceRuntimeTest {

    @Before
    fun setUp() {
        TtsVoicePreferences.reset()
        TtsVoiceStatusStore.reset()
    }

    @After
    fun tearDown() {
        TtsVoicePreferences.reset()
        TtsVoiceStatusStore.reset()
    }

    private fun option(key: String, localeTag: String = "ja-JP"): TtsVoiceOption =
        TtsVoiceOption(
            key = key,
            localeTag = localeTag,
            displayName = "Japanese",
            languageLabel = "日本語",
            qualityLabel = "标准",
            quality = 300,
            requiresNetwork = false,
        )

    @Test
    fun acceptedVoiceIsNotReappliedUntilLanguageChanges() {
        val runtime = TtsVoiceRuntime()
        val options = listOf(option("sys:ja-jp"))

        runtime.onVoiceApplied("sys:ja-jp")
        // 同一句同一选择：不要每句一次跨进程 setVoice。
        assertEquals(TtsVoicePlan.Keep, runtime.plan("sys:ja-jp", options))

        // setLanguage 会把引擎音色重置成该语言默认：标记必须作废，下一句重新推。
        runtime.onLanguageApplied()
        assertNull(runtime.appliedVoiceKey)
        assertEquals(TtsVoicePlan.Apply(options.single()), runtime.plan("sys:ja-jp", options))
    }

    @Test
    fun rejectedVoiceIsRetriedOnNextSentence() {
        val runtime = TtsVoiceRuntime()
        val options = listOf(option("sys:ja-jp"))

        assertEquals(TtsVoicePlan.Apply(options.single()), runtime.plan("sys:ja-jp", options))
        // 引擎拒绝（setVoice 未返回 SUCCESS，或 voicesByKey 里已经没有这个 Voice）。
        assertNotNull(runtime.onFallback("sys:ja-jp", "setVoice 未被引擎接受"))
        assertNull(runtime.appliedVoiceKey)

        // 关键：不能因为"试过一次"就进入 Keep——否则音色恢复后也永远不会再被推。
        assertEquals(TtsVoicePlan.Apply(options.single()), runtime.plan("sys:ja-jp", options))
        // 但日志只有第一条。
        assertNull(runtime.onFallback("sys:ja-jp", "setVoice 未被引擎接受"))
        assertEquals(TtsVoicePlan.Apply(options.single()), runtime.plan("sys:ja-jp", options))
    }

    @Test
    fun missingVoiceIsRetriedAndWarnsOnce() {
        val runtime = TtsVoiceRuntime()
        val empty = emptyList<TtsVoiceOption>()

        assertEquals(TtsVoicePlan.Missing("sys:uninstalled"), runtime.plan("sys:uninstalled", empty))
        assertNotNull(runtime.onFallback("sys:uninstalled", "系统音色表里没有该音色"))
        assertEquals(TtsVoicePlan.Missing("sys:uninstalled"), runtime.plan("sys:uninstalled", empty))
        assertNull(runtime.onFallback("sys:uninstalled", "系统音色表里没有该音色"))
    }

    @Test
    fun appliedVoiceThatDisappearsFallsBackInsteadOfKeeping() {
        val runtime = TtsVoiceRuntime()
        runtime.onVoiceApplied("sys:uninstalled")
        // 应用过 ≠ 仍然有效：换了引擎/卸载了语音包，列表里没有它就必须回退。
        assertEquals(
            TtsVoicePlan.Missing("sys:uninstalled"),
            runtime.plan("sys:uninstalled", emptyList()),
        )
    }

    @Test
    fun clearingSelectionReturnsToDefaultOnlyOnce() {
        val runtime = TtsVoiceRuntime()
        val options = listOf(option("sys:ja-jp"))
        runtime.onVoiceApplied("sys:ja-jp")

        assertEquals(TtsVoicePlan.SystemDefault, runtime.plan(null, options))
        runtime.onDefaultApplied()
        // 默认已经应用过：后续句子保持现状，不要每句 setVoice(defaultVoice)。
        assertEquals(TtsVoicePlan.Keep, runtime.plan(null, options))
    }

    @Test
    fun rejectedDefaultKeepsAppliedVoiceSoNextSentenceRetries() {
        val runtime = TtsVoiceRuntime()
        val options = listOf(option("sys:ja-jp"))
        runtime.onVoiceApplied("sys:ja-jp")

        // 厂商实现拒绝 defaultVoice：引擎还在念 ja-jp，抹成 null 会让下一句误判 Keep。
        runtime.onDefaultApplied(applied = false)
        assertEquals("sys:ja-jp", runtime.appliedVoiceKey)
        assertEquals(TtsVoicePlan.SystemDefault, runtime.plan(null, options))
    }

    @Test
    fun switchingBackToAPreviouslyFailedVoiceWarnsAgain() {
        val runtime = TtsVoiceRuntime()
        val empty = emptyList<TtsVoiceOption>()
        assertNotNull(runtime.onFallback("sys:a", "系统音色表里没有该音色"))
        assertNull(runtime.onFallback("sys:a", "系统音色表里没有该音色"))
        // 换到另一个失效音色属于新的一次选择。
        assertNotNull(runtime.onFallback("sys:b", "系统音色表里没有该音色"))
        assertNotNull(runtime.onFallback("sys:a", "系统音色表里没有该音色"))
        assertEquals(TtsVoicePlan.Missing("sys:a"), runtime.plan("sys:a", empty))
    }

    @Test
    fun resetForgetsAppliedVoiceAndWarningHistory() {
        val runtime = TtsVoiceRuntime()
        runtime.onVoiceApplied("sys:a")
        assertNotNull(runtime.onFallback("sys:a", "setVoice 未被引擎接受"))
        runtime.reset()
        assertNull(runtime.appliedVoiceKey)
        assertNull(runtime.fallback)
        // 引擎被 shutdown 后重建：新引擎第一次失效仍应留下一条日志。
        assertNotNull(runtime.onFallback("sys:a", "setVoice 未被引擎接受"))
    }

    /** 日志文案在这里拼，引擎只写非 null 的行——条数与内容都能在 JVM 上钉死。 */
    @Test
    fun fallbackLineCarriesKeyReasonAndIsSuppressedAfterTheFirst() {
        val runtime = TtsVoiceRuntime()
        val first = runtime.onFallback("sys:x", "系统音色表里没有该音色")
        assertEquals(
            "tts voice unavailable, falling back to system default: sys:x (系统音色表里没有该音色)",
            first,
        )
        assertNull(runtime.onFallback("sys:x", "系统音色表里没有该音色"))
    }

    /** 失败只影响"事实"，不动"意图"：弹层里的勾仍在用户选的那一项。 */
    @Test
    fun fallbackDoesNotClearTheUserSelection() {
        TtsVoicePreferences.select("sys:gone")
        val runtime = TtsVoiceRuntime()

        runtime.onFallback("sys:gone", "系统音色表里没有该音色")

        assertEquals("sys:gone", TtsVoicePreferences.current())
        assertEquals(TtsVoicePlan.Missing("sys:gone"), runtime.plan("sys:gone", emptyList()))
        assertEquals(TtsVoiceFallback("sys:gone", "系统音色表里没有该音色"), runtime.fallback)
    }

    /** 默认音色也设不上时，引擎实际还在用旧音色：状态必须照实保留，下一句才会重试回默认。 */
    @Test
    fun fallbackKeepsOldAppliedKeyWhenDefaultWasNotApplied() {
        val runtime = TtsVoiceRuntime()
        val options = listOf(option("sys:a"))
        runtime.onVoiceApplied("sys:a")

        runtime.onFallback("sys:b", "setVoice 未被引擎接受", revertedToDefault = false)

        assertEquals("sys:a", runtime.appliedVoiceKey)
        // 引擎还在 a：用户重新选 a 时保持现状，而不是再推一次。
        assertEquals(TtsVoicePlan.Keep, runtime.plan("sys:a", options))
        // 换到 b：状态里没有"已应用 b"，下一句仍会重试推它。
        assertEquals(
            TtsVoicePlan.Apply(option("sys:b")),
            runtime.plan("sys:b", listOf(option("sys:a"), option("sys:b"))),
        )
    }

    @Test
    fun applyingAVoiceClearsTheFallbackBadge() {
        val runtime = TtsVoiceRuntime()
        runtime.onFallback("sys:b", "系统音色表里没有该音色")
        assertNotNull(runtime.fallback)

        runtime.onVoiceApplied("sys:b")
        assertNull(runtime.fallback)
        assertEquals(TtsVoiceStatus(appliedKey = "sys:b"), TtsVoiceStatusStore.current())
    }

    /** 成功应用别的音色后，再回到失效音色要重新留下一条日志（用户能看见新的失败）。 */
    @Test
    fun successfulSwitchReArmsTheWarningGate() {
        val runtime = TtsVoiceRuntime()

        assertNotNull(runtime.onFallback("sys:bad", "系统音色表里没有该音色"))
        runtime.onVoiceApplied("sys:good")
        assertNotNull(runtime.onFallback("sys:bad", "系统音色表里没有该音色"))
    }

    /** 状态发布口可注入：UI 靠它显示"已回退"，不持有引擎句柄。 */
    @Test
    fun statusRecorderSeesAppliedAndFallbackTransitions() {
        val seen = ArrayList<TtsVoiceStatus>()
        val runtime = TtsVoiceRuntime { seen += it }

        runtime.onVoiceApplied("sys:a")
        runtime.onFallback("sys:b", "系统音色表里没有该音色", revertedToDefault = false)

        assertEquals(
            listOf(
                TtsVoiceStatus(appliedKey = "sys:a"),
                TtsVoiceStatus(
                    appliedKey = "sys:a",
                    fallback = TtsVoiceFallback("sys:b", "系统音色表里没有该音色"),
                ),
            ),
            seen,
        )
        assertTrue(seen.last().isFallback)
    }
}

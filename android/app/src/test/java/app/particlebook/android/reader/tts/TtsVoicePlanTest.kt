package app.particlebook.android.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「下一次发声该怎么处理音色」的判定，以及「同一个失效音色只记一次日志」的闸门。
 *
 * 这两块是 [AndroidTtsSpeaker] 里唯一值得单测的部分：把它们抽成纯函数/纯状态后，
 * 「每句都重复 setVoice」「每句刷一条 warning」这类回归可以在不拉引擎的前提下钉住。
 */
class TtsVoicePlanTest {

    private fun option(key: String, localeTag: String = "en-US"): TtsVoiceOption =
        TtsVoiceOption(
            key = key,
            localeTag = localeTag,
            displayName = "English (United States)",
            languageLabel = "English",
            qualityLabel = "标准",
            quality = 300,
            requiresNetwork = false,
        )

    @Test
    fun nothingSelectedAndNothingAppliedIsKeep() {
        // 用户从未选过、引擎也从未被推过音色：保持引擎自己的默认，不要多调一次 setVoice。
        assertEquals(TtsVoicePlan.Keep, planVoiceChange(null, null, emptyList()))
    }

    @Test
    fun sameSelectionIsKeep() {
        val options = listOf(option("sys:en-us"))
        assertEquals(TtsVoicePlan.Keep, planVoiceChange("sys:en-us", "sys:en-us", options))
    }

    @Test
    fun whitespaceAroundKeyIsIgnored() {
        assertEquals(
            TtsVoicePlan.Keep,
            planVoiceChange("  sys:en-us  ", "sys:en-us", listOf(option("sys:en-us"))),
        )
        assertEquals(TtsVoicePlan.Keep, planVoiceChange("   ", null, emptyList()))
        assertEquals(TtsVoicePlan.Keep, planVoiceChange("", null, emptyList()))
    }

    @Test
    fun clearingSelectionAsksForSystemDefault() {
        assertEquals(TtsVoicePlan.SystemDefault, planVoiceChange(null, "sys:en-us", listOf(option("sys:en-us"))))
    }

    @Test
    fun presentKeyIsApplied() {
        val target = option("sys:ja-jp", "ja-JP")
        val plan = planVoiceChange("sys:ja-jp", null, listOf(option("sys:en-us"), target))
        assertEquals(TtsVoicePlan.Apply(target), plan)
    }

    @Test
    fun missingKeyAsksForFallback() {
        val plan = planVoiceChange("sys:uninstalled", null, listOf(option("sys:en-us")))
        assertEquals(TtsVoicePlan.Missing("sys:uninstalled"), plan)
    }

    @Test
    fun missingKeyAfterAppliedKeyAlsoFallsBack() {
        // 朗读中途换了引擎/卸载了语音包：之前应用过，现在列表里没了 → 仍要回退。
        val plan = planVoiceChange("sys:uninstalled", "sys:uninstalled", emptyList())
        assertEquals(TtsVoicePlan.Missing("sys:uninstalled"), plan)
    }

    @Test
    fun warningGateWarnsOncePerKey() {
        val gate = TtsVoiceWarningGate()
        assertTrue(gate.shouldWarn("sys:a"))
        assertFalse(gate.shouldWarn("sys:a"))
        assertFalse(gate.shouldWarn("sys:a"))
        assertTrue(gate.shouldWarn("sys:b"))
        // 换回 a 是新的一次选择，值得再记一条；但其后仍然只记一次。
        assertTrue(gate.shouldWarn("sys:a"))
        assertFalse(gate.shouldWarn("sys:a"))
    }

    @Test
    fun warningGateResetAllowsWarningAgain() {
        val gate = TtsVoiceWarningGate()
        assertTrue(gate.shouldWarn("sys:a"))
        gate.reset()
        assertTrue(gate.shouldWarn("sys:a"))
    }
}

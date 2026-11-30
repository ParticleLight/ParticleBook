package app.particlebook.android.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [voiceOptionState] / [voiceFallbackForSelection]：弹层一行该不该打勾、要不要提示"已回退"。
 *
 * 这两件事在界面上直接对用户说谎的代价最高：勾着不生效的音色 = "我选的到底有没有用"，
 * 或者把回退当成选中 = "系统替我换了我没选的东西"。所以规则钉成纯函数：
 * 1. 勾只看意图（选择 == 本行），回退不改勾；
 * 2. 提示只看本行 key 是否等于最近回退 key，别人的回退不串行；
 * 3. 「系统默认」行的 key 是 null，「选择为空/空白」也归到这一行；
 * 4. 入口播报与 Toast 用 [voiceFallbackForSelection]，只认"当前选择"的回退。
 */
class TtsVoiceRowStateTest {

    private fun statusOf(fallbackKey: String?, appliedKey: String? = null): TtsVoiceStatus =
        TtsVoiceStatus(
            appliedKey = appliedKey,
            fallback = fallbackKey?.let { TtsVoiceFallback(it, "setVoice 未被引擎接受") },
        )

    @Test
    fun selectedOptionWithoutFallbackIsCheckedAndHasNoNote() {
        val state = voiceOptionState("sys:zh", "sys:zh", TtsVoiceStatus.INITIAL)

        assertTrue(state.selected)
        assertNull(state.fallback)
        assertNull(state.note)
    }

    @Test
    fun fallbackForKeyKeepsTheCheckAndAddsTheNote() {
        val state = voiceOptionState("sys:zh", "sys:zh", statusOf("sys:zh"))

        assertTrue("回退不改写用户的选择", state.selected)
        assertEquals("sys:zh", state.fallback?.key)
        assertEquals(TTS_VOICE_FALLBACK_NOTE, state.note)
    }

    @Test
    fun fallbackForAnotherKeyDoesNotLeakIntoOtherRows() {
        val other = voiceOptionState("sys:en", "sys:zh", statusOf("sys:zh"))

        assertFalse(other.selected)
        assertNull(other.fallback)
        assertNull(other.note)
    }

    @Test
    fun defaultRowIsCheckedOnlyWhenNoKeyIsChosen() {
        val none = voiceOptionState(null, null, TtsVoiceStatus.INITIAL)
        val chosen = voiceOptionState(null, "sys:zh", TtsVoiceStatus.INITIAL)

        assertTrue(none.selected)
        assertNull(none.note)
        assertFalse(chosen.selected)
    }

    @Test
    fun blankSelectionIsTreatedAsTheDefaultRow() {
        // schema 里"系统默认"就是空串；空白 key 不能变成一个谁都勾不上的幽灵值。
        val blank = voiceOptionState(null, "  ", TtsVoiceStatus.INITIAL)
        val blankOption = voiceOptionState(" ", null, TtsVoiceStatus.INITIAL)

        assertTrue(blank.selected)
        assertTrue(blankOption.selected)
        assertNull(blankOption.note)
    }

    @Test
    fun defaultRowNeverShowsAFallbackNote() {
        // 回退的目标就是"系统默认"：它本身不该被标成"不可用"。
        val state = voiceOptionState(null, null, statusOf("sys:zh"))

        assertTrue(state.selected)
        assertNull(state.fallback)
        assertNull(state.note)
    }

    @Test
    fun unselectedRowIsNotMarkedByItsOwnFallback() {
        // 用户已经换到别的音色：旧 key 的失败仍可从状态里读到，但不该在别处显示成选中。
        val state = voiceOptionState("sys:zh", "sys:en", statusOf("sys:zh"))

        assertFalse(state.selected)
        assertEquals(TTS_VOICE_FALLBACK_NOTE, state.note)
    }

    @Test
    fun fallbackForSelectionOnlyMatchesTheChosenKey() {
        assertNull(voiceFallbackForSelection(null, statusOf("sys:zh")))
        assertNull(voiceFallbackForSelection("sys:en", statusOf("sys:zh")))
        assertEquals("sys:zh", voiceFallbackForSelection("sys:zh", statusOf("sys:zh"))?.key)
    }

    @Test
    fun fallbackForSelectionNormalizesBlankAndTrims() {
        assertNull(voiceFallbackForSelection("   ", statusOf("sys:zh")))
        assertNotNull(voiceFallbackForSelection(" sys:zh ", statusOf("sys:zh")))
        assertNull(voiceFallbackForSelection("sys:zh", TtsVoiceStatus.INITIAL))
    }

    @Test
    fun appliedKeyAloneDoesNotCheckAnything() {
        // appliedKey 是事实，勾选读的是意图；两者相等时不额外影响（防止有人拿 applied 当选中源）。
        val state = voiceOptionState("sys:zh", "sys:en", TtsVoiceStatus(appliedKey = "sys:zh"))

        assertFalse(state.selected)
        assertNull(state.note)
    }

    @Test
    fun noteTextIsTheSingleSourceOfCopy() {
        // 文案只此一份：弹层行内提示、入口播报的口径都从这里对齐。
        assertEquals("本机不可用，已回退系统默认", TTS_VOICE_FALLBACK_NOTE)
    }
}

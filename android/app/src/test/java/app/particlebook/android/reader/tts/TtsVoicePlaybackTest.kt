package app.particlebook.android.reader.tts

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 「每句开口前把进程内选择推给 speaker」的接线。
 *
 * 只断言 [TtsPlayback] 调了 [TtsSpeaker.setVoice] 以及推了什么值，不碰 Android：
 * 真机上 setVoice 的成败与回退由 [AndroidTtsSpeaker] 负责（需要引擎，JVM 单测盖不到），
 * 判定逻辑则已经在 TtsVoicePlanTest 里钉住。
 */
class TtsVoicePlaybackTest {

    private class RecordingSpeaker : TtsSpeaker {
        override val ready: Boolean get() = true
        val spoken = ArrayList<String>()
        val voices = ArrayList<String?>()
        var lastId: String = ""
        var lastDone: ((String) -> Unit)? = null

        override fun setRate(rate: Float) = Unit

        override fun setVoice(key: String?) {
            voices += key
        }

        override fun speak(text: String, utteranceId: String, onDone: (String) -> Unit) {
            spoken += text
            lastId = utteranceId
            lastDone = onDone
        }

        override fun stop() = Unit

        override fun shutdown() = Unit
    }

    /**
     * 不实现 setVoice 的 speaker：证明接口的方法是默认实现，
     * 仓里既有的 FakeSpeaker（TtsPlaybackTest / TtsContinuityTest）不用改也能编译。
     */
    private class VoiceAgnosticSpeaker : TtsSpeaker {
        override val ready: Boolean get() = true
        override fun setRate(rate: Float) = Unit
        override fun speak(text: String, utteranceId: String, onDone: (String) -> Unit) = Unit
        override fun stop() = Unit
        override fun shutdown() = Unit
    }

    @Before
    fun setUp() {
        TtsVoicePreferences.reset()
    }

    @After
    fun tearDown() {
        TtsVoicePreferences.reset()
    }

    private fun sentences(vararg texts: String): List<TtsSentence> =
        texts.map { text -> TtsSentence(0, text.length, text) }

    private fun RecordingSpeaker.completeCurrent() {
        val done = lastDone ?: error("没有待完成的句子")
        done(lastId)
    }

    @Test
    fun defaultSelectionPushesNull() {
        val speaker = RecordingSpeaker()
        val playback = TtsPlayback(speaker)
        playback.start(sentences("甲。"))
        assertEquals(listOf<String?>(null), speaker.voices)
    }

    @Test
    fun everySentencePushesTheCurrentSelection() {
        TtsVoicePreferences.select("sys:en-us")
        val speaker = RecordingSpeaker()
        val playback = TtsPlayback(speaker)
        playback.start(sentences("甲。", "乙。"))
        assertEquals(listOf<String?>("sys:en-us"), speaker.voices)

        speaker.completeCurrent()
        assertEquals(listOf<String?>("sys:en-us", "sys:en-us"), speaker.voices)
        assertEquals(listOf("甲。", "乙。"), speaker.spoken)
    }

    @Test
    fun switchingMidReadAppliesFromNextSentence() {
        val speaker = RecordingSpeaker()
        val playback = TtsPlayback(speaker)
        playback.start(sentences("甲。", "乙。"))
        assertEquals(listOf<String?>(null), speaker.voices)

        // 用户在朗读条里换音色：不重开朗读，下一句就换声。
        TtsVoicePreferences.select("sys:ja-jp")
        speaker.completeCurrent()
        assertEquals(listOf(null, "sys:ja-jp"), speaker.voices)
    }

    @Test
    fun resumeReAppliesVoice() {
        // 暂停/恢复会重念当前句（系统 TTS 不支持续播），恢复前同样要再推一次。
        val speaker = RecordingSpeaker()
        val playback = TtsPlayback(speaker)
        playback.start(sentences("甲。", "乙。"))
        TtsVoicePreferences.select("sys:en-us")
        playback.pause()
        playback.resume()
        assertEquals(listOf(null, "sys:en-us"), speaker.voices)
    }

    @Test
    fun stopThenRestartPushesAgain() {
        TtsVoicePreferences.select("sys:en-us")
        val speaker = RecordingSpeaker()
        val playback = TtsPlayback(speaker)
        playback.start(sentences("甲。"))
        playback.stop()
        playback.start(sentences("乙。"))
        assertEquals(listOf<String?>("sys:en-us", "sys:en-us"), speaker.voices)
    }

    @Test
    fun speakerWithoutVoiceOverrideStillPlays() {
        val playback = TtsPlayback(VoiceAgnosticSpeaker())
        assertTrue(playback.start(sentences("甲。")))
        assertEquals(TtsPlaybackState.Playing(0, 1), playback.state)
    }
}

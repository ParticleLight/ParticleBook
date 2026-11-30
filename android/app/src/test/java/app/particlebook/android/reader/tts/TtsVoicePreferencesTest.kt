package app.particlebook.android.reader.tts

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 进程内音色选择：播种只一次、用户选择优先、变化通知只在值真的变了时发。
 *
 * 这里不碰 SettingsStore / SharedPreferences：持久化的读写属于 UI 层与引擎构造路径，
 * 进程内偏好的职责只有「本次进程里选的是谁」，所以全部用纯 JVM 断言。
 */
class TtsVoicePreferencesTest {

    @Before
    fun setUp() {
        TtsVoicePreferences.reset()
    }

    @After
    fun tearDown() {
        TtsVoicePreferences.reset()
    }

    @Test
    fun startsUnselectedAndUnhydrated() {
        assertNull(TtsVoicePreferences.current())
        assertFalse(TtsVoicePreferences.isHydrated)
        assertEquals("tts.voice", TtsVoicePreferences.SETTING_KEY)
    }

    @Test
    fun hydrateSeedsSelectionOnce() {
        var fired = 0
        TtsVoicePreferences.addListener { fired += 1 }

        TtsVoicePreferences.hydrate("sys:en-us")
        assertEquals("sys:en-us", TtsVoicePreferences.current())
        assertTrue(TtsVoicePreferences.isHydrated)
        assertEquals(1, fired)

        // 第二次播种（另一个阅读器构造了第二个引擎）不能把值改掉。
        TtsVoicePreferences.hydrate("sys:ja-jp")
        assertEquals("sys:en-us", TtsVoicePreferences.current())
        assertEquals(1, fired)
    }

    @Test
    fun hydrateWithBlankOrOversizeValueMeansDefault() {
        TtsVoicePreferences.hydrate("   ")
        assertNull(TtsVoicePreferences.current())
        assertTrue(TtsVoicePreferences.isHydrated)

        TtsVoicePreferences.reset()
        TtsVoicePreferences.hydrate("k".repeat(TtsVoiceCatalog.MAX_KEY_BYTES + 1))
        assertNull(TtsVoicePreferences.current())
    }

    @Test
    fun userSelectionSurvivesLaterHydrate() {
        TtsVoicePreferences.select("sys:ja-jp")
        TtsVoicePreferences.hydrate("sys:en-us")
        assertEquals("sys:ja-jp", TtsVoicePreferences.current())
    }

    @Test
    fun selectReportsWhetherValueChanged() {
        assertTrue(TtsVoicePreferences.select("sys:en-us"))
        assertFalse(TtsVoicePreferences.select("sys:en-us"))
        assertTrue(TtsVoicePreferences.select("sys:ja-jp"))
        assertTrue(TtsVoicePreferences.select(null))
        assertFalse(TtsVoicePreferences.select(null))
        assertNull(TtsVoicePreferences.current())
    }

    @Test
    fun selectTrimsAndRejectsOversizeKeys() {
        assertTrue(TtsVoicePreferences.select("  sys:en-us  "))
        assertEquals("sys:en-us", TtsVoicePreferences.current())

        // 超长 key（schema 存不下）按默认处理，且与当前值相同则不算变化。
        assertTrue(TtsVoicePreferences.select("k".repeat(TtsVoiceCatalog.MAX_KEY_BYTES + 1)))
        assertNull(TtsVoicePreferences.current())
        assertFalse(TtsVoicePreferences.select(""))
    }

    @Test
    fun selectMarksHydratedSoEngineInitCannotReseed() {
        assertFalse(TtsVoicePreferences.isHydrated)
        TtsVoicePreferences.select("sys:en-us")
        assertTrue(TtsVoicePreferences.isHydrated)
    }

    @Test
    fun listenersHearOnlyRealChanges() {
        val seen = ArrayList<String?>()
        val listener: () -> Unit = { seen += TtsVoicePreferences.current() }
        TtsVoicePreferences.addListener(listener)

        TtsVoicePreferences.select("sys:en-us")
        TtsVoicePreferences.select("sys:en-us")
        TtsVoicePreferences.select(null)
        assertEquals(listOf<String?>("sys:en-us", null), seen)

        TtsVoicePreferences.removeListener(listener)
        TtsVoicePreferences.select("sys:ja-jp")
        assertEquals(2, seen.size)
    }

    @Test
    fun hydrateOnceReadsPersistedValueOnlyOnFirstCall() {
        var loads = 0
        val load: () -> String? = { loads += 1; "sys:en-us" }

        assertTrue(TtsVoicePreferences.hydrateOnce(load))
        assertEquals("sys:en-us", TtsVoicePreferences.current())
        assertEquals(1, loads)

        // 第二个阅读器/引擎构造：已经播种过，必须连 loader 都不调用（不进主线程读盘）。
        assertFalse(TtsVoicePreferences.hydrateOnce(load))
        assertEquals(1, loads)
        assertEquals("sys:en-us", TtsVoicePreferences.current())
    }

    @Test
    fun hydrateOnceNeverOverridesUserSelection() {
        TtsVoicePreferences.select("sys:ja-jp")
        var loads = 0

        assertFalse(TtsVoicePreferences.hydrateOnce { loads += 1; "sys:en-us" })
        assertEquals(0, loads)
        assertEquals("sys:ja-jp", TtsVoicePreferences.current())
    }

    @Test
    fun hydrateOnceDoesNotSeedWhenLoaderFails() {
        // 读盘失败 ≠ "没设置"：按默认播种会把已保存的 key 在本次进程里永久抹掉
        // （hydrated 一旦置位，换书重建引擎也不会再读盘）。
        assertFalse(TtsVoicePreferences.hydrateOnce { error("prefs 读失败") })
        assertFalse(TtsVoicePreferences.isHydrated)
        assertNull(TtsVoicePreferences.current())
    }

    @Test
    fun hydrateOnceRetriesAfterTransientReadFailure() {
        var attempts = 0
        val flaky: () -> String? = {
            attempts += 1
            if (attempts == 1) error("第一次读盘失败") else "sys:ja-jp"
        }

        assertFalse(TtsVoicePreferences.hydrateOnce(flaky))
        // 下一个阅读器构造的引擎重试一次，已保存的选择照常播种。
        assertTrue(TtsVoicePreferences.hydrateOnce(flaky))
        assertEquals("sys:ja-jp", TtsVoicePreferences.current())
        assertEquals(2, attempts)
    }

    @Test
    fun throwingListenerDoesNotBlockSelection() {
        var fired = 0
        TtsVoicePreferences.addListener { error("坏监听") }
        TtsVoicePreferences.addListener { fired += 1 }
        assertTrue(TtsVoicePreferences.select("sys:en-us"))
        assertEquals("sys:en-us", TtsVoicePreferences.current())
        assertEquals(1, fired)
    }
}

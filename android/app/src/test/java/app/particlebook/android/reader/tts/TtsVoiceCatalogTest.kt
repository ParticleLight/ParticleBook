package app.particlebook.android.reader.tts

import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 音色目录的过滤 / 去重 / 排序（纯 JVM，不拉起引擎）。
 *
 * 断言口径：
 * - 显示名一律显式传 `displayLocale = Locale.US`，否则结果会跟着跑测机器的系统语言漂移；
 * - 排序只钉「首选语言在前」和「同一语言内按显示名」，不断言跨语言的绝对顺序（那取决于 JDK 的 CLDR 数据）；
 * - 每个 dropped 计数单独钉一条，出问题时能直接看出是哪种音色被丢掉。
 */
class TtsVoiceCatalogTest {

    private val us: Locale = Locale.US

    @Before
    fun setUp() {
        TtsVoiceCatalog.reset()
    }

    @After
    fun tearDown() {
        TtsVoiceCatalog.reset()
    }

    private fun build(vararg records: TtsVoiceRecord, preferred: String? = null): TtsVoiceList =
        TtsVoiceCatalog.build(records.toList(), preferredLocaleTag = preferred, displayLocale = us)

    // ---- 过滤 ----

    @Test
    fun unavailableAndMissingDataAreDropped() {
        val list = build(
            TtsVoiceRecord("sys:en-off", "en-US", available = false),
            TtsVoiceRecord("sys:ja-nodata", "ja-JP", missingData = true),
            TtsVoiceRecord("sys:en-ok", "en-US"),
        )
        assertEquals(1, list.options.size)
        assertEquals("sys:en-ok", list.options.single().key)
        assertEquals(2, list.droppedUnavailable)
        assertEquals(0, list.droppedDuplicate)
        assertEquals(0, list.droppedInvalid)
    }

    @Test
    fun blankOversizeAndUndeterminedLocaleAreInvalid() {
        val list = build(
            TtsVoiceRecord("   ", "en-US"),
            TtsVoiceRecord("k".repeat(TtsVoiceCatalog.MAX_KEY_BYTES + 1), "en-US"),
            TtsVoiceRecord("sys:und", "und"),
            TtsVoiceRecord("sys:empty-locale", ""),
            TtsVoiceRecord("sys:fr", "fr-FR"),
        )
        assertEquals(1, list.options.size)
        assertEquals("sys:fr", list.options.single().key)
        assertEquals(4, list.droppedInvalid)
        assertEquals(0, list.droppedUnavailable)
    }

    @Test
    fun keyAtTheSchemaLimitIsKept() {
        // 128 字节正好是 schema 上限，必须留下（边界不能写成 >=）。
        val key = "k".repeat(TtsVoiceCatalog.MAX_KEY_BYTES)
        val list = build(TtsVoiceRecord(key, "en-US"))
        assertEquals(key, list.options.single().key)
        assertEquals(0, list.droppedInvalid)
    }

    @Test
    fun emptyInputYieldsEmptyList() {
        val list = build()
        assertTrue(list.isEmpty)
        assertEquals(TtsVoiceList.EMPTY, list)
        assertNull(list.find("whatever"))
        assertNull(list.find(null))
    }

    // ---- 去重 ----

    @Test
    fun sameLocaleAndDisplayNameCollapsesToOfflineVariant() {
        // 同一语言同一显示名：在线变体音质更高，但用户选了会依赖网络——离线优先。
        val list = build(
            TtsVoiceRecord("net:en-us", "en-US", quality = 500, requiresNetwork = true),
            TtsVoiceRecord("local:en-us", "en-US", quality = 200, requiresNetwork = false),
        )
        assertEquals(1, list.options.size)
        assertEquals("local:en-us", list.options.single().key)
        assertEquals(1, list.droppedDuplicate)
    }

    @Test
    fun sameNetworkModePrefersHigherQuality() {
        val list = build(
            TtsVoiceRecord("a:en-us", "en-US", quality = 300),
            TtsVoiceRecord("b:en-us", "en-US", quality = 500),
        )
        assertEquals("b:en-us", list.options.single().key)
        assertEquals(500, list.options.single().quality)
        assertEquals("很高", list.options.single().qualityLabel)
    }

    @Test
    fun shorterKeyWinsAndEqualLengthFallsBackToLexicographic() {
        val list = build(
            TtsVoiceRecord("a-very-long-key:en-us", "en-US"),
            TtsVoiceRecord("s:en-us", "en-US"),
            TtsVoiceRecord("m:en-us", "en-US"),
        )
        // 三个候选同语言同显示名；先按 key 长度，等长时按字典序，结果与输入顺序无关。
        assertEquals("m:en-us", list.options.single().key)
        assertEquals(2, list.droppedDuplicate)
    }

    @Test
    fun differentLocalesAreNotDeduplicated() {
        val list = build(
            TtsVoiceRecord("sys:en-us", "en-US"),
            TtsVoiceRecord("sys:en-gb", "en-GB"),
        )
        assertEquals(2, list.options.size)
        assertEquals(0, list.droppedDuplicate)
    }

    @Test
    fun pinnedSelectionSurvivesDedupe() {
        // 用户选的是在线变体；去重默认会挑离线的那个。钉住以后必须留下已选的那一个，
        // 否则下次启动列表里没有这个 key，选择看起来"失效"了。
        val records = listOf(
            TtsVoiceRecord("local:en-us", "en-US", quality = 500, requiresNetwork = false),
            TtsVoiceRecord("net:en-us", "en-US", quality = 200, requiresNetwork = true),
        )
        val withoutPin = TtsVoiceCatalog.build(records, displayLocale = us)
        assertEquals("local:en-us", withoutPin.options.single().key)

        val pinned = TtsVoiceCatalog.build(records, displayLocale = us, pinnedKey = "net:en-us")
        assertEquals("net:en-us", pinned.options.single().key)
        assertEquals(1, pinned.droppedDuplicate)
    }

    @Test
    fun pinningAnAbsentKeyChangesNothing() {
        val records = listOf(
            TtsVoiceRecord("local:en-us", "en-US"),
            TtsVoiceRecord("net:en-us", "en-US", requiresNetwork = true),
        )
        val list = TtsVoiceCatalog.build(records, displayLocale = us, pinnedKey = "sys:uninstalled")
        assertEquals("local:en-us", list.options.single().key)
    }

    @Test
    fun dedupeResultDoesNotDependOnInputOrder() {
        // 引擎给的 Set 顺序不保证稳定：同一个音色表必须收敛到同一行、同一个 key。
        val records = listOf(
            TtsVoiceRecord("b:en-us", "en-US", quality = 400),
            TtsVoiceRecord("a:en-us", "en-US", quality = 400, requiresNetwork = true),
            TtsVoiceRecord("c:en-us", "en-US", quality = 200),
        )
        val forward = TtsVoiceCatalog.build(records, displayLocale = us).options
        val backward = TtsVoiceCatalog.build(records.reversed(), displayLocale = us).options
        assertEquals(forward, backward)
        assertEquals("b:en-us", forward.single().key)
    }

    // ---- 排序 ----

    @Test
    fun preferredLocaleComesFirstThenDisplayName() {
        val list = build(
            TtsVoiceRecord("sys:en-us", "en-US"),
            TtsVoiceRecord("sys:fr-fr", "fr-FR"),
            TtsVoiceRecord("sys:de-de", "de-DE"),
            preferred = "fr-FR",
        )
        assertEquals(listOf("fr-FR", "en-US", "de-DE"), list.options.map { it.localeTag })
    }

    @Test
    fun withoutPreferredLocaleOrderIsByDisplayName() {
        val list = build(
            TtsVoiceRecord("sys:de-de", "de-DE"),
            TtsVoiceRecord("sys:en-us", "en-US"),
            TtsVoiceRecord("sys:fr-fr", "fr-FR"),
        )
        assertEquals(listOf("en-US", "fr-FR", "de-DE"), list.options.map { it.localeTag })
    }

    // ---- 展示字段 ----

    @Test
    fun optionCarriesDisplayAndLanguageLabels() {
        val list = build(TtsVoiceRecord("sys:zh-cn", "zh-CN"))
        val option = list.options.single()
        assertEquals("Chinese (China)", option.displayName)
        assertEquals("Chinese", option.languageLabel)
        assertEquals("zh-CN", option.localeTag)
    }

    @Test
    fun detailCombinesQualityAndNetworkRequirement() {
        val offline = build(TtsVoiceRecord("sys:en-us", "en-US", quality = 300)).options.single()
        assertEquals("标准 · 离线", offline.detail)
        val online = build(TtsVoiceRecord("sys:en-us", "en-US", quality = 400, requiresNetwork = true))
            .options.single()
        assertEquals("较高 · 需要联网", online.detail)
    }

    @Test
    fun unknownQualityFallsBackToLowLabel() {
        val option = build(TtsVoiceRecord("sys:en-us", "en-US", quality = 50)).options.single()
        assertEquals("很低", option.qualityLabel)
    }

    @Test
    fun findMatchesByExactKeyOnly() {
        val list = build(TtsVoiceRecord("sys:en-us", "en-US"))
        assertNotNull(list.find("sys:en-us"))
        assertNull(list.find("sys:en-us "))
        assertNull(list.find("sys:ja-jp"))
    }

    // ---- 进程内快照 ----

    @Test
    fun publishNotifiesOnlyWhenSnapshotChanges() {
        var fired = 0
        val listener: () -> Unit = { fired += 1 }
        TtsVoiceCatalog.addListener(listener)
        val list = TtsVoiceCatalog.build(listOf(TtsVoiceRecord("sys:en-us", "en-US")), displayLocale = us)

        TtsVoiceCatalog.publish(list)
        assertEquals(1, fired)
        assertEquals(list, TtsVoiceCatalog.current())

        // 引擎可能在每次朗读前都发布同一份列表：相同快照不该触发重组。
        TtsVoiceCatalog.publish(list)
        assertEquals(1, fired)

        TtsVoiceCatalog.publish(TtsVoiceList.EMPTY)
        assertEquals(2, fired)
        assertTrue(TtsVoiceCatalog.current().isEmpty)

        TtsVoiceCatalog.removeListener(listener)
        TtsVoiceCatalog.publish(list)
        assertEquals(2, fired)
    }

    @Test
    fun throwingListenerDoesNotBlockOthers() {
        var fired = 0
        TtsVoiceCatalog.addListener { error("坏监听") }
        TtsVoiceCatalog.addListener { fired += 1 }
        TtsVoiceCatalog.publish(TtsVoiceCatalog.build(listOf(TtsVoiceRecord("sys:en-us", "en-US")), displayLocale = us))
        assertEquals(1, fired)
    }
}

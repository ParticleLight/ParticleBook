package app.particlebook.android.reader.tts

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 朗读音色的**源码契约**：Compose 界面在 JVM 单测里跑不起来（仓里没有 Robolectric / Compose UI 测试基建），
 * 所以这一层只钉"改坏了会被用户看见"的几件事，而不是渲染结果：
 *
 * - 音色入口只在顶行，**播放行不许再加按钮**（那一行已经有 4 个 48dp 按钮 + 语速，挤第六个会压掉进度）；
 * - 入口命中区 48dp、有随状态变化的 contentDescription；
 * - 弹层是 M3 ModalBottomSheet + 单选组，空列表有说明、默认项永远在；
 * - 选择写 schema 的键常量，不硬编码 "tts.voice"；提示语只说"正在切换"，不替引擎承诺成功；
 * - 状态机在每句 speak 前推音色，引擎侧有回退分支与一次性日志闸门。
 *
 * 读不到源码时 assumeTrue 跳过（与 DownloadFolderListTest 同一套路径解析），
 * 避免换 IDE 工作目录就红一片。
 */
class TtsBarVoiceContractTest {

    private fun sourceFile(relative: String): String {
        val candidates = ArrayList<File>()
        candidates += File(relative)
        candidates += File("app/" + relative)
        var dir: File? = File(System.getProperty("user.dir") ?: "").absoluteFile
        repeat(6) {
            val current = dir
            if (current != null) {
                candidates += File(current, "android/app/" + relative)
                candidates += File(current, "app/" + relative)
                candidates += File(current, relative)
                dir = current.parentFile
            }
        }
        val found = candidates.firstOrNull { it.isFile }
        assumeTrue(
            "找不到 " + relative + "（工作目录=" + System.getProperty("user.dir") + "），跳过源码契约检查",
            found != null,
        )
        return found!!.readText()
    }

    /**
     * 取从 [marker] 起、到下一个成员声明之前的一段；用于区分同一个文件里的两个组件。
     *
     * 成员带缩进（Compose 私有组件在顶层、引擎方法在 class 里），所以匹配 `\n +spaces +private fun`，
     * 只认行首无缩进的版本会把整份文件当成一段，"这一块里没有 X" 的断言就会假绿。
     */
    private fun section(source: String, marker: String): String {
        val start = source.indexOf(marker)
        assertTrue("源码里找不到 " + marker, start >= 0)
        val rest = source.substring(start + marker.length)
        val next = Regex("\n[ \t]*private fun ").find(rest)
        return if (next == null) rest else rest.substring(0, next.range.first)
    }

    @Test
    fun voiceEntrySitsInTopRowWithTouchTargetAndDescription() {
        val source = sourceFile("src/main/java/app/particlebook/android/ui/TtsBar.kt")
        val topRow = section(source, "private fun TtsBarTopRow(")
        assertTrue("音色入口必须在顶行（onVoice 回调接在这里）", topRow.contains("onVoice: () -> Unit"))
        assertTrue("入口命中区必须是 48dp 的 minTouchTarget", topRow.contains("Spacing.minTouchTarget"))
        assertTrue("入口要播报当前音色", topRow.contains("contentDescription = voiceDescription"))
        // 三态播报文案由 TtsBar 算好再传下来（入口函数本身不认识音色目录）。
        assertTrue("入口要播报当前音色", source.contains("朗读音色，当前"))
        assertTrue("已选音色失效时要有单独的播报", source.contains("已选音色在当前系统不可用"))
        assertTrue("引擎拒绝过时入口要改口径", source.contains("已回退系统默认，点按重新选择"))
        assertTrue("朗读条订阅引擎侧状态（没有引擎句柄）", source.contains("TtsVoiceStatusStore.addListener("))
        assertTrue("离开朗读条要退订，别把旧状态带回来", source.contains("TtsVoiceStatusStore.removeListener("))

        val playbackRow = section(source, "private fun TtsPlaybackRow(")
        assertFalse(
            "播放行不许再加音色按钮：那一行已有 4 个 48dp 图标 + 语速，挤进去会把进度压成省略号",
            playbackRow.contains("onVoice") || playbackRow.contains("RecordVoiceOver"),
        )
    }

    @Test
    fun sheetIsSingleChoiceWithDefaultRowAndEmptyState() {
        val source = sourceFile("src/main/java/app/particlebook/android/ui/TtsBar.kt")
        val sheet = section(source, "private fun TtsVoiceSheet(")
        assertTrue("音色弹层用 M3 ModalBottomSheet", source.contains("ModalBottomSheet("))
        assertTrue("多选项必须是单选组", sheet.contains("selectableGroup()"))
        assertTrue("选项行按单选语义暴露给人读", source.contains("role = Role.RadioButton"))
        assertTrue("默认项永远在列表里", sheet.contains("label = DEFAULT_VOICE_LABEL"))
        assertTrue("空列表要明确告诉用户去装语音数据", sheet.contains("系统没有返回可用的朗读音色"))
        assertTrue("横幅说明切换从下一句生效", sheet.contains("从下一句开始生效"))
        assertTrue("已保存音色失效时要提示会回退", sheet.contains("回退到系统默认"))
        assertTrue("本机不支持时的回退要写进说明，不能只靠 Toast", sheet.contains("本机不支持的音色会自动回退系统默认"))
        assertTrue("每行的勾/提示由纯函数算，界面不自己判", sheet.contains("voiceOptionState("))
        assertTrue("回退提示贴到对应那一行", sheet.contains("note = rowState.note"))
        assertTrue("默认行走同一套映射", sheet.contains("note = defaultState.note"))
    }

    @Test
    fun selectionWritesSchemaKeyAndExplainsWhenItApplies() {
        val source = sourceFile("src/main/java/app/particlebook/android/ui/TtsBar.kt")
        assertTrue("选择要写回 schema 的键常量", source.contains("TtsVoicePreferences.SETTING_KEY"))
        assertFalse(
            "键名只许从 TtsVoicePreferences 拿，不许在 UI 里硬编码",
            source.contains("\"tts.voice\""),
        )
        assertTrue("选完只说「正在切换」：引擎是否接受要到下一句才知道", source.contains("，正在切换"))
        assertFalse("不能在界面提前宣布切换成功", source.contains("已切换到"))
        assertTrue("已判明的失败要说明会回退", source.contains("该音色本机不可用，将回退系统默认"))
        assertTrue("同一项再点一次要有不同的提示", source.contains("当前已是"))
        assertTrue("保存失败不该打断本次切换", source.contains("runCatching"))
    }

    @Test
    fun playbackPushesVoiceBeforeEveryUtterance() {
        val playback = sourceFile("src/main/java/app/particlebook/android/reader/tts/TtsPlayback.kt")
        val body = section(playback, "private fun speakCurrent()")
        val push = body.indexOf("speaker.setVoice(")
        val speak = body.indexOf("speaker.speak(")
        assertTrue("speakCurrent 里要先推音色再开口", push >= 0)
        assertTrue("speakCurrent 里要真的开口", speak >= 0)
        assertTrue("推音色必须在 speak 之前", push < speak)
        assertTrue("推的是进程内当前选择", body.contains("TtsVoicePreferences.current()"))
    }

    @Test
    fun voiceRuntimeOwnsRetryAndWarningGate() {
        val runtime = sourceFile("src/main/java/app/particlebook/android/reader/tts/TtsVoiceRuntime.kt")
        assertTrue("失效日志去重在状态机里", runtime.contains("warnings.shouldWarn("))
        assertTrue(
            "回退要带 key/reason，并返回该写就写、该抑制就抑制的日志行",
            runtime.contains("fun onFallback(key: String, reason: String"),
        )
        assertTrue("语言切换要作废标记", runtime.contains("fun onLanguageApplied()"))
        assertTrue("日志文案在状态机里，引擎不再自己拼", runtime.contains("FALLBACK_LOG_PREFIX"))
        assertTrue("默认音色被拒时要保留旧 applied", runtime.contains("onDefaultApplied(applied: Boolean"))
        assertTrue("回退作为事实暴露给 UI", runtime.contains("TtsVoiceStatus("))
    }

    @Test
    fun rowStateMappingStaysPureAndSingleSourced() {
        val rows = sourceFile("src/main/java/app/particlebook/android/reader/tts/TtsVoiceRowState.kt")
        assertTrue("勾只由「选择 == 本行」决定", rows.contains("selected = option == current"))
        assertTrue(
            "提示只由「本行 key == 最近回退 key」决定",
            rows.contains("status.fallback?.takeIf { option != null && it.key == option }"),
        )
        assertTrue("回退文案只有一份", rows.contains("internal const val TTS_VOICE_FALLBACK_NOTE"))
        assertTrue("入口/Toast 用同一个判定", rows.contains("internal fun voiceFallbackForSelection("))
    }

    @Test
    fun fallbackStateReachesUiWithoutEngineHandle() {
        val status = sourceFile("src/main/java/app/particlebook/android/reader/tts/TtsVoiceStatus.kt")
        assertTrue("快照要区分意图与实际", status.contains("val appliedKey: String?"))
        assertTrue("快照要带最近一次回退", status.contains("val fallback: TtsVoiceFallback?"))
        assertTrue("朗读条靠监听订阅状态，不持有引擎句柄", status.contains("fun addListener("))
        assertTrue("回退要能直接判断", status.contains("val isFallback: Boolean"))
    }

    @Test
    fun speakerFallsBackOnceWithoutStoppingPlayback() {
        val speaker = sourceFile("src/main/java/app/particlebook/android/reader/tts/AndroidTtsSpeaker.kt")
        assertTrue("speak 前要对齐音色", speaker.contains("applyVoiceIfNeeded(target)"))
        assertTrue("失效音色走 Missing 分支", speaker.contains("TtsVoicePlan.Missing"))
        assertTrue("回退默认音色", speaker.contains("applyDefaultVoice(target)"))
        assertTrue("日志文案与去重交给状态机", speaker.contains("voiceRuntime.onFallback(key, reason, reverted)"))
        assertFalse(
            "引擎不再自己拼日志文案：记几条只由状态机决定",
            speaker.contains("\"tts voice unavailable"),
        )
        val readSaved = section(speaker, "private fun readSavedVoice(")
        assertFalse(
            "读盘失败必须交给 hydrateOnce 判定，不能在引擎里吞成「没设置」",
            readSaved.contains("getOrNull()"),
        )
        assertTrue("音色表来自引擎自己，不另起实例", speaker.contains("publishVoices(target)"))
        assertTrue("持久化选择用 schema 键播种", speaker.contains("TtsVoicePreferences.SETTING_KEY"))
        assertTrue("播种只读一次盘（换书会反复构造引擎）", speaker.contains("TtsVoicePreferences.hydrateOnce"))
        // 回退不能升级成"这句没念出来"：fallback 分支里不许出现 dispatch/return。
        val fallback = section(speaker, "private fun fallbackToDefault(")
        assertFalse("回退路径不许中断朗读", fallback.contains("dispatch("))
    }
}

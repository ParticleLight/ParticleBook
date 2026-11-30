package app.particlebook.android.ui

import app.particlebook.android.settings.BASE_URL_QUERY_HINT
import app.particlebook.android.settings.FakeSettingsStorage
import app.particlebook.android.settings.SettingsStore
import app.particlebook.android.settings.TranslationApiKey
import app.particlebook.android.settings.TranslationConfig
import app.particlebook.android.settings.TranslationContentMode
import app.particlebook.android.settings.TranslationError
import app.particlebook.android.settings.TranslationErrorCode
import app.particlebook.android.settings.TranslationHttpResponse
import app.particlebook.android.settings.TranslationKeyState
import app.particlebook.android.settings.TranslationMessages
import app.particlebook.android.settings.TranslationRequest
import app.particlebook.android.settings.TranslationResult
import app.particlebook.android.settings.TranslationService
import app.particlebook.android.settings.TranslationSettingsKeys
import app.particlebook.android.settings.TranslationTransport
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 设置页「翻译」分区的契约（JVM，无 Compose 测试基建）。
 *
 * 覆盖三件事：
 * 1. **配置就绪度**：缺什么要点名缺什么（开关 / 格式 / 地址 / 模型 / Key），齐了说清怎么用；
 * 2. **字段读写**：草稿校验（空串=清空、非 http(s) 拒绝、超长拒绝）、写设置的成功与失败文案、
 *    以及"保存后下一次翻译立刻读到新值"（设置页与选区翻译共用 SettingsStore）；
 * 3. **连接自测**：成功/失败文案与提示，且任何文案都不含 Key 与正文。另有源码级结构守卫：
 *    设置页只留一个真实入口、Key 行不再调 TranslationMock、分区不读 Key 明文。
 */
class TranslationSettingsSectionTest {

    // ------------------------------------------------------------ 夹具

    private val testKey = "sk-settings-DO-NOT-USE-4a7b"

    private fun config(
        enabled: Boolean = true,
        baseUrl: String = "https://api.example.com/v1",
        model: String = "gpt-test",
        apiFormat: String = "chat_completion",
        targetLanguage: String = "zh",
        timeoutSeconds: Int = 60,
    ): TranslationConfig = TranslationConfig(
        enabled = enabled,
        baseUrl = baseUrl,
        model = model,
        apiFormat = apiFormat,
        targetLanguage = targetLanguage,
        timeoutSeconds = timeoutSeconds,
    )

    private fun store(): SettingsStore = SettingsStore(FakeSettingsStorage())

    private class RecordingTransport : TranslationTransport {
        val requests = ArrayList<TranslationRequest>()

        override suspend fun post(request: TranslationRequest, apiKey: String): TranslationHttpResponse {
            requests += request
            return TranslationHttpResponse(
                status = 200,
                body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"你好\"}}]}",
            )
        }
    }

    // ------------------------------------------------------------ 就绪度

    @Test
    fun gapsNameEveryMissingPieceInSetupOrder() {
        val gaps = translationSetupGaps(
            config(enabled = false, baseUrl = "", model = ""),
            TranslationKeyState.NOT_CONFIGURED,
        )

        assertEquals(
            listOf(
                TranslationGap.DISABLED,
                TranslationGap.MISSING_BASE_URL,
                TranslationGap.MISSING_MODEL,
                TranslationGap.MISSING_KEY,
            ),
            gaps,
        )
        val summary = translationSetupSummary(gaps)
        assertTrue("要明说还差什么", summary.contains("还差"))
        for (label in listOf("启用开关", "接口地址", "模型", "API Key")) {
            assertTrue("缺 " + label + " 要点名，实际=" + summary, summary.contains(label))
        }
    }

    @Test
    fun gapsReportReadyWhenEverythingIsConfigured() {
        val gaps = translationSetupGaps(config(), TranslationKeyState.CONFIGURED)

        assertTrue("配置齐全不该再报缺口：" + gaps, gaps.isEmpty())
        val summary = translationSetupSummary(gaps)
        assertTrue(summary.contains("已就绪"))
        assertTrue("要说清译文去哪看", summary.contains("翻译"))
    }

    @Test
    fun gapsFlagUnsupportedFormatAndMalformedUrl() {
        val gaps = translationSetupGaps(
            config(baseUrl = "api.example.com", apiFormat = "anthropic"),
            TranslationKeyState.CONFIGURED,
        )

        assertTrue(gaps.contains(TranslationGap.UNSUPPORTED_FORMAT))
        assertTrue("缺 scheme 的地址不是合法 URL", gaps.contains(TranslationGap.INVALID_BASE_URL))
        assertFalse(gaps.contains(TranslationGap.MISSING_BASE_URL))
        assertTrue(translationSetupSummary(gaps).contains("chat_completion"))
    }

    @Test
    fun gapsSeparateUnreadableKeyFromMissingKey() {
        val unreadable = translationSetupGaps(config(), TranslationKeyState.CORRUPTED)
        assertEquals(listOf(TranslationGap.UNREADABLE_KEY), unreadable)
        assertTrue(
            "损坏的 Key 要提示重设，而不是含糊的未配置",
            translationSetupSummary(unreadable).contains("重设"),
        )

        val missing = translationSetupGaps(config(), TranslationKeyState.NOT_CONFIGURED)
        assertEquals(listOf(TranslationGap.MISSING_KEY), missing)
    }

    // ------------------------------------------------------------ 草稿与写入

    @Test
    fun baseUrlDraftTrimsAcceptsAndRejects() {
        assertEquals(
            TranslationDraft.Accepted("https://api.example.com/v1"),
            translationBaseUrlDraft("  https://api.example.com/v1  "),
        )
        assertEquals(
            "完整端点也接受",
            TranslationDraft.Accepted("https://api.example.com/v1/chat/completions"),
            translationBaseUrlDraft("https://api.example.com/v1/chat/completions"),
        )
        assertEquals("空串 = 清空，是合法输入", TranslationDraft.Accepted(""), translationBaseUrlDraft("   "))

        val badScheme = translationBaseUrlDraft("ftp://api.example.com")
        assertTrue(badScheme is TranslationDraft.Rejected)
        assertTrue((badScheme as TranslationDraft.Rejected).message.contains("http(s)"))

        val tooLong = translationBaseUrlDraft("https://api.example.com/" + "a".repeat(2100))
        assertTrue(tooLong is TranslationDraft.Rejected)
    }

    @Test
    fun modelDraftAllowsBlankAndRejectsOverlong() {
        assertEquals(TranslationDraft.Accepted(""), translationModelDraft("  "))
        assertEquals(TranslationDraft.Accepted("gpt-4o-mini"), translationModelDraft(" gpt-4o-mini "))

        val tooLong = translationModelDraft("m".repeat(201))
        assertTrue(tooLong is TranslationDraft.Rejected)
        assertTrue((tooLong as TranslationDraft.Rejected).message.contains("200"))
    }

    @Test
    fun writeSettingPersistsWhatTheServiceWillRead() {
        val store = store()

        assertNull(writeTranslationSetting(store, TranslationSettingsKeys.BASE_URL, translationBaseUrlDraft("https://gw.example.com/v1")))
        assertNull(writeTranslationSetting(store, TranslationSettingsKeys.MODEL, translationModelDraft("gpt-4o-mini")))
        assertNull(writeTranslationValue(store, TranslationSettingsKeys.ENABLED, true))

        val config = TranslationConfig.from(store.load())
        assertEquals("https://gw.example.com/v1", config.baseUrl)
        assertEquals("gpt-4o-mini", config.model)
        assertTrue(config.enabled)
    }

    @Test
    fun rejectedDraftIsNotWritten() {
        val store = store()

        val problem = writeTranslationSetting(
            store,
            TranslationSettingsKeys.BASE_URL,
            translationBaseUrlDraft("not a url"),
        )

        assertNotNull(problem)
        assertEquals("拒绝的草稿不该落盘", "", TranslationConfig.from(store.load()).baseUrl)
    }

    @Test
    fun writeFailureUsesChineseTextWithoutExceptionDetails() {
        val store = store()

        val problem = writeTranslationValue(store, "translation.unknownKey", "x")

        assertEquals(TRANSLATION_SAVE_FAILED, problem)
        assertFalse("不能把异常文本（可能含存储细节）透给用户", problem!!.contains("Exception"))
    }

    // ------------------------------------------------------------ 连接自测

    @Test
    fun connectionFeedbackPraisesOnlyRealSuccess() {
        val ok = translationConnectionFeedback(
            TranslationResult.Success("你好", TranslationContentMode.JSON_SEGMENTS),
        )
        assertTrue(ok.ok)
        assertTrue(ok.text.contains("连接正常"))
        assertTrue("要能看到真的译出来了", ok.text.contains("你好"))
        assertNull(ok.hint)

        val auth = translationConnectionFeedback(
            TranslationResult.Failure(TranslationError(TranslationErrorCode.AUTH, "HTTP 401")),
        )
        assertFalse(auth.ok)
        assertEquals(TranslationMessages.message(TranslationErrorCode.AUTH, "HTTP 401"), auth.text)
        assertEquals(TranslationMessages.CREDENTIAL_HINT, auth.hint)
    }

    @Test
    fun missingConfigurationIsReportedAsTheMissingPieceNotAsSuccess() {
        for (code in listOf(
            TranslationErrorCode.MISSING_KEY,
            TranslationErrorCode.MISSING_BASE_URL,
            TranslationErrorCode.MISSING_MODEL,
            TranslationErrorCode.NOT_ENABLED,
        )) {
            val feedback = translationConnectionFeedback(
                TranslationResult.Failure(TranslationError(code)),
            )
            assertFalse(code.name + " 不能显示成成功", feedback.ok)
            assertEquals(TranslationMessages.message(code, null), feedback.text)
            assertNotNull(code.name + " 要告诉用户去哪改", feedback.hint)
            assertTrue(feedback.hint!!.contains("设置"))
        }
    }

    @Test
    fun feedbackNeverCarriesKeyOrLongTranslation() {
        val feedback = translationConnectionFeedback(
            TranslationResult.Success("字".repeat(120), TranslationContentMode.PLAIN_TEXT),
        )
        assertFalse(feedback.text.contains(testKey))
        val preview = feedback.text.substringAfter("：")
        assertTrue("预览要有上限，实际长度=" + preview.length, preview.length <= 41)
        assertTrue(preview.endsWith("…"))

        val failure = translationConnectionFeedback(
            TranslationResult.Failure(TranslationError(TranslationErrorCode.KEY_UNREADABLE, "decrypt failed")),
        )
        assertFalse(failure.text.contains(testKey))
        assertFalse(failure.hint.orEmpty().contains(testKey))
    }

    // ------------------------------------------------------------ 保存即生效

    @Test
    fun savedSettingsReachTheServiceOnTheNextTranslation() = runBlocking {
        val storage = FakeSettingsStorage()
        val store = SettingsStore(storage)
        val transport = RecordingTransport()
        val service = TranslationService(
            configSource = { TranslationConfig.from(store.load()) },
            apiKeySource = { TranslationApiKey.present(testKey) },
            transport = transport,
        )

        assertNull(writeTranslationValue(store, TranslationSettingsKeys.ENABLED, true))
        assertNull(
            writeTranslationSetting(
                store,
                TranslationSettingsKeys.BASE_URL,
                translationBaseUrlDraft("https://gw.example.com/v1"),
            ),
        )
        assertNull(
            writeTranslationSetting(
                store,
                TranslationSettingsKeys.MODEL,
                translationModelDraft("gpt-4o-mini"),
            ),
        )

        val first = service.translate("Hello")
        assertTrue(first is TranslationResult.Success)
        assertEquals(1, transport.requests.size)
        assertEquals("https://gw.example.com/v1/chat/completions", transport.requests[0].url)
        assertTrue(transport.requests[0].body.contains("\"model\":\"gpt-4o-mini\""))

        // 改完模型立刻生效：不重建 Service、不重启进程。
        assertNull(
            writeTranslationSetting(
                store,
                TranslationSettingsKeys.MODEL,
                translationModelDraft("gpt-4o"),
            ),
        )
        service.translate("Hello")
        assertEquals(2, transport.requests.size)
        assertTrue(transport.requests[1].body.contains("\"model\":\"gpt-4o\""))
    }

    @Test
    fun unsavedSettingsStayOutOfTheRequest() = runBlocking {
        val storage = FakeSettingsStorage()
        val store = SettingsStore(storage)
        val transport = RecordingTransport()
        val service = TranslationService(
            configSource = { TranslationConfig.from(store.load()) },
            apiKeySource = { TranslationApiKey.present(testKey) },
            transport = transport,
        )

        val result = service.translate("Hello")

        assertEquals(
            "默认配置是未启用，不该发请求",
            TranslationErrorCode.NOT_ENABLED,
            (result as TranslationResult.Failure).error.code,
        )
        assertTrue(transport.requests.isEmpty())
    }

    // ------------------------------------------------------------ 存储故障不崩页面（P1）

    @Test
    fun saveFailureIsReportedInChineseInsteadOfCrashing() {
        // 真实链路：SharedPreferences.commit() 返回 false → SharedPreferencesSettingsStorage 抛
        // IllegalStateException，SettingsStore 不捕获。设置页在点击回调里写设置，漏掉就是整页崩。
        val storage = FakeSettingsStorage()
        storage.putFailure = IllegalStateException("commit() returned false")
        val store = SettingsStore(storage)

        val error = writeTranslationValue(store, TranslationSettingsKeys.BASE_URL, "https://api.example.com/v1")

        assertEquals(TRANSLATION_SAVE_FAILED, error)
        assertFalse("异常文本（可能含存储细节）不能拼进用户提示", error!!.contains("commit"))
        assertFalse(storage.contains(TranslationSettingsKeys.BASE_URL))
    }

    @Test
    fun saveFailureThroughDraftAlsoReportsTheSameChineseLine() {
        val storage = FakeSettingsStorage()
        storage.putFailure = IllegalStateException("disk full")
        val store = SettingsStore(storage)

        val error = writeTranslationSetting(
            store,
            TranslationSettingsKeys.MODEL,
            translationModelDraft("gpt-4o-mini"),
        )

        assertEquals(TRANSLATION_SAVE_FAILED, error)
    }

    @Test
    fun coroutineCancellationIsRethrownNotDisguisedAsSaveFailure() {
        val storage = FakeSettingsStorage()
        storage.putFailure = CancellationException("screen closed")
        val store = SettingsStore(storage)

        val thrown = runCatching {
            writeTranslationValue(store, TranslationSettingsKeys.ENABLED, true)
        }.exceptionOrNull()

        assertTrue("取消必须向上传播，不能被当成保存失败", thrown is CancellationException)
    }

    @Test
    fun unreadableSettingsFallBackToDefaultsWithoutCrashingComposition() {
        val storage = FakeSettingsStorage()
        storage.readFailure = IllegalStateException("settings blob is corrupt")
        val store = SettingsStore(storage)

        val snapshot = readTranslationConfig(store)

        assertTrue("要标记存储读取失败，好在分区里说明", snapshot.storageFailed)
        val config = snapshot.config
        assertFalse("读不出来就按 schema 默认值显示", config.enabled)
        assertEquals("", config.baseUrl)
        assertEquals("", config.model)
        assertEquals("zh", config.targetLanguage)
        assertEquals("chat_completion", config.apiFormat)
        assertTrue("默认超时要在 schema 范围内", config.timeoutSeconds in 5..300)
    }

    @Test
    fun healthyStorageProducesNoFailureFlag() {
        val store = store()

        val snapshot = readTranslationConfig(store)

        assertFalse(snapshot.storageFailed)
        assertEquals("zh", snapshot.config.targetLanguage)
    }

    @Test
    fun sectionRendersStorageFailureAndReadsThroughTheGuard() {
        val source = code(mainSource("ui/TranslationSettingsSection.kt"))

        assertTrue("组合期读配置必须走防崩包装", source.contains("readTranslationConfig(store)"))
        assertTrue(
            "remember 之后要立刻换用包装结果",
            source.contains("remember(store) { mutableStateOf(readTranslationConfig(store)) }"),
        )
        assertEquals(
            "直接 store.load() 只允许出现在防崩包装里",
            1,
            occurrences(source, "TranslationConfig.from(store.load())"),
        )
        assertTrue(source.contains("snapshot.storageFailed"))
        assertTrue("失败要有一句人话", source.contains("TRANSLATION_STORAGE_FAILED"))
    }

    // ------------------------------------------------------------ 字节口径与查询串

    @Test
    fun modelDraftCountsUtf8BytesNotCharacters() {
        // 66 个汉字 = 198 字节 ≤ 200 → 通过；67 个 = 201 字节 → 拒绝。
        // 按字符数判断的话两者都只有 66/67，永远不会被拒——这正是审查指出的口径不一致。
        val fits = "模".repeat(66)
        val overflows = "模".repeat(67)

        assertTrue(translationModelDraft(fits) is TranslationDraft.Accepted)
        val rejected = translationModelDraft(overflows)
        assertTrue(rejected is TranslationDraft.Rejected)
        val message = (rejected as TranslationDraft.Rejected).message
        assertTrue("要说明上限：" + message, message.contains("200"))
        assertTrue("要说清是字节：" + message, message.contains("字节"))
    }

    @Test
    fun baseUrlDraftCountsUtf8BytesAndRejectsBeforeTheUrlCheck() {
        // 700 个汉字 = 2100 字节 > 2048：按字符数（700）会漏过长度检查，落到 URL 校验上，
        // 用户看到的就不是"太长"而是"不是 http(s) URL"。
        val overLong = "汉".repeat(700)
        val rejected = translationBaseUrlDraft(overLong)
        assertTrue(rejected is TranslationDraft.Rejected)
        val message = (rejected as TranslationDraft.Rejected).message
        assertTrue("先按字节拒：" + message, message.contains("2048"))
        assertTrue(message.contains("字节"))
        assertFalse("不该走到 URL 校验那一步", message.contains("http(s) URL"))

        // 2046 字节（682 汉字）能过长度检查，随后由 URL 规则拒绝——证明边界是 2048 字节。
        val justUnder = translationBaseUrlDraft("汉".repeat(682))
        assertTrue(justUnder is TranslationDraft.Rejected)
        assertTrue((justUnder as TranslationDraft.Rejected).message.contains("http(s) URL"))
    }

    @Test
    fun baseUrlWithQueryOrFragmentIsRejectedWithAnActionableHint() {
        for (raw in listOf(
            "https://gw.example.com/v1?token=x",
            "https://gw.example.com/v1#top",
        )) {
            val draft = translationBaseUrlDraft(raw)
            assertTrue("带查询串/锚点必须拒绝：" + raw, draft is TranslationDraft.Rejected)
            assertEquals(BASE_URL_QUERY_HINT, (draft as TranslationDraft.Rejected).message)
        }

        // 干净地址照旧通过。
        assertEquals(
            TranslationDraft.Accepted("https://gw.example.com/v1"),
            translationBaseUrlDraft("  https://gw.example.com/v1  "),
        )
    }

    @Test
    fun cleartextHttpBaseUrlSurfacesAWarning() {
        val warning = translationTransportWarning("http://gw.example.com/v1")
        assertNotNull("http:// 必须提示 Key 明文传输", warning)
        assertTrue(warning!!.contains("http://"))
        assertTrue(warning.contains("Key"))
        assertNull(translationTransportWarning("https://gw.example.com/v1"))
        assertNull("未配置时不要制造噪音", translationTransportWarning(""))
    }

    // ------------------------------------------------------------ 结构守卫

    @Test
    fun settingsScreenWiresExactlyOneRealTranslationSection() {
        val screen = code(mainSource("ui/SettingsScreen.kt"))

        assertEquals(1, occurrences(screen, "TranslationSettingsSection("))
        assertTrue("分区要复用页面已建好的 store / keyController", screen.contains("store = settingsStore"))
        assertTrue("测试连接必须与选区翻译同一条链路", screen.contains("service = translationService"))
        assertTrue(screen.contains("rememberTranslationService()"))
        assertFalse("旧的 Mock 分区入口不该再出现", screen.contains("TranslationKeySection("))
    }

    @Test
    fun sectionWritesOnlySchemaKeysAndNeverReadsTheKey() {
        val source = code(mainSource("ui/TranslationSettingsSection.kt"))

        for (key in listOf(
            "TranslationSettingsKeys.ENABLED",
            "TranslationSettingsKeys.BASE_URL",
            "TranslationSettingsKeys.MODEL",
            "TranslationSettingsKeys.TARGET_LANGUAGE",
            "TranslationSettingsKeys.TIMEOUT_SECONDS",
            "TranslationSettingsKeys.API_FORMAT",
        )) {
            assertTrue("分区要能改 " + key, source.contains(key))
        }
        assertTrue("测试连接走真实服务", source.contains("service.translate(TRANSLATION_TEST_SAMPLE)"))
        // 按钮文案属于 Key 行（见下一个用例），分区这边的责任是把真实动作注入进去。
        assertTrue("测试动作由分区注入", source.contains("onTestConnection = {"))
        for (symbol in listOf("TranslationMock", "controller.read(", "AndroidSecretStore(")) {
            assertFalse("分区不该自己读 Key 明文 / 走 Mock：" + symbol, source.contains(symbol))
        }
    }

    @Test
    fun keyRowKeepsMaskedInputAndDropsTheMockTestButton() {
        val source = code(mainSource("settings/TranslationKeySection.kt"))

        assertTrue(source.contains("fun TranslationKeyRow("))
        assertTrue("Key 输入必须遮起来", source.contains("PasswordVisualTransformation()"))
        assertTrue("测试动作由调用方注入真实实现", source.contains("onTestConnection: () -> Unit"))
        assertTrue("按钮文案在本行", source.contains("\"测试连接\""))
        assertFalse("不能再调 TranslationMock", source.contains("TranslationMock"))
        assertFalse("不能再调离线的 controller.test()", source.contains("controller.test("))
    }

    // ------------------------------------------------------------ 源码定位

    private fun code(source: String): String =
        source.lineSequence()
            .filterNot { line ->
                val trimmed = line.trimStart()
                trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")
            }
            .joinToString("\n")

    private fun occurrences(source: String, marker: String): Int = source.split(marker).size - 1

    /** 与 TranslationSheetTest 同一套定位方式；找不到源码就是硬失败（跳过等于没测）。 */
    private fun mainSource(relativeToMain: String): String {
        val relative = "src/main/java/app/particlebook/android/" + relativeToMain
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
        if (found == null) {
            fail(
                "找不到 " + relative + "（工作目录=" + System.getProperty("user.dir") +
                    "）；结构守卫必须在 app 模块根目录下运行",
            )
        }
        return found!!.readText()
    }
}

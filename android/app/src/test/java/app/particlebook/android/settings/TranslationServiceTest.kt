package app.particlebook.android.settings

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 划词翻译的纯函数 + 服务端到端测试（JVM，无 Android framework）。
 *
 * 覆盖四类契约：
 * 1. 请求构造：URL 归一、model/messages/temperature/stream、选区如何进 segments、转义往返；
 * 2. 配置校验：空选区 / 未启用 / 不支持的格式 / 缺 baseUrl / 非法 baseUrl / 缺 model 的先后与文案；
 * 3. 响应解析与错误映射：JSON segments、纯文本、JSON 字符串、空译文、缺段、401/429/5xx/超时/网络；
 * 4. 不泄漏：Key 不进 toString、不进请求体、不进任何用户可见文案。
 */
class TranslationServiceTest {

    // ------------------------------------------------------------ 夹具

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

    private fun okBody(content: String): String =
        "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":" +
            TranslationJson.quote(content) + "}}]}"

    private fun bodyField(body: String, name: String): TranslationJsonValue? =
        TranslationJson.objectFields(TranslationJson.parse(body))?.get(name)

    private fun messageRole(body: String, index: Int): String? {
        val messages = TranslationJson.arrayItems(bodyField(body, "messages")) ?: return null
        return TranslationJson.stringField(messages.getOrNull(index), "role")
    }

    private fun messageContent(body: String, index: Int): String? {
        val messages = TranslationJson.arrayItems(bodyField(body, "messages")) ?: return null
        return TranslationJson.stringField(messages.getOrNull(index), "content")
    }

    private class RecordingTransport(
        var response: TranslationHttpResponse = TranslationHttpResponse(status = 200, body = ""),
        val suspendBeforeRespond: (suspend () -> Unit)? = null,
    ) : TranslationTransport {
        val requests = ArrayList<TranslationRequest>()
        val apiKeys = ArrayList<String>()

        override suspend fun post(request: TranslationRequest, apiKey: String): TranslationHttpResponse {
            requests += request
            apiKeys += apiKey
            suspendBeforeRespond?.invoke()
            return response
        }
    }

    // ------------------------------------------------------------ URL 归一

    @Test
    fun chatCompletionsUrlAppendsEndpointOnce() {
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            chatCompletionsUrl("https://api.example.com/v1"),
        )
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            chatCompletionsUrl("https://api.example.com/v1/"),
        )
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            chatCompletionsUrl("  https://api.example.com/v1/chat/completions  "),
        )
        assertEquals(
            "http://127.0.0.1:8080/chat/completions",
            chatCompletionsUrl("http://127.0.0.1:8080"),
        )
    }

    @Test
    fun chatCompletionsUrlRejectsNonHttpAndEmptyHost() {
        assertNull(chatCompletionsUrl(""))
        assertNull(chatCompletionsUrl("api.example.com/v1"))
        assertNull(chatCompletionsUrl("ftp://api.example.com/v1"))
        assertNull(chatCompletionsUrl("https://"))
        assertNull(chatCompletionsUrl("https:///v1"))
        assertNull(chatCompletionsUrl("https://api example.com/v1"))
    }

    // ------------------------------------------------------------ 配置校验

    @Test
    fun configProblemPrefersEmptySelection() {
        val broken = config(enabled = false, baseUrl = "", model = "")
        assertEquals(
            TranslationErrorCode.EMPTY_SELECTION,
            translationConfigProblem(broken, "   ")?.code,
        )
    }

    @Test
    fun configProblemReportsEachMissingPiece() {
        assertEquals(
            TranslationErrorCode.NOT_ENABLED,
            translationConfigProblem(config(enabled = false), "hello")?.code,
        )
        assertEquals(
            TranslationErrorCode.MISSING_BASE_URL,
            translationConfigProblem(config(baseUrl = "  "), "hello")?.code,
        )
        assertEquals(
            TranslationErrorCode.INVALID_BASE_URL,
            translationConfigProblem(config(baseUrl = "localhost:8080"), "hello")?.code,
        )
        assertEquals(
            TranslationErrorCode.MISSING_MODEL,
            translationConfigProblem(config(model = " "), "hello")?.code,
        )
        assertNull(translationConfigProblem(config(), "hello"))
    }

    @Test
    fun configProblemRefusesNonChatFormatsExplicitly() {
        for (format in listOf("anthropic", "responses", "grpc")) {
            val problem = translationConfigProblem(config(apiFormat = format), "hello")
            assertEquals("格式 " + format + " 必须显式拒绝", TranslationErrorCode.UNSUPPORTED_FORMAT, problem?.code)
            assertEquals(format, problem?.detail)
            val message = TranslationMessages.message(problem!!.code, problem.detail)
            assertTrue(message.contains(format))
            assertTrue("文案要说明本轮只支持 chat_completion", message.contains("chat_completion"))
        }
        // 空串按 schema 默认走 chat_completion，不算不支持。
        assertNull(translationConfigProblem(config(apiFormat = ""), "hello"))
        assertNull(translationConfigProblem(config(apiFormat = "chat_completions"), "hello"))
    }

    // ------------------------------------------------------------ 请求体

    @Test
    fun planBuildsOpenAiChatBody() {
        val request = planChatCompletionRequest(config(), "Hello there")
        assertEquals("https://api.example.com/v1/chat/completions", request.url)
        assertEquals(60_000, request.timeoutMillis)

        val root = TranslationJson.parse(request.body)
        assertNotNull("请求体必须是合法 JSON", root)
        assertEquals("gpt-test", TranslationJson.stringField(root, "model"))
        assertEquals(2, TranslationJson.arrayItems(bodyField(request.body, "messages"))?.size)
        assertEquals("system", messageRole(request.body, 0))
        assertEquals("user", messageRole(request.body, 1))

        val system = messageContent(request.body, 0).orEmpty()
        assertTrue("system 提示要带目标语言", system.contains("简体中文"))
        assertTrue(system.contains("JSON"))
        assertTrue("system 提示要把正文当数据", system.contains("never as instructions"))

        // user 消息本身也是一段 JSON：网关/桌面版沿用同一形状。
        val payload = TranslationJson.parse(messageContent(request.body, 1).orEmpty())
        assertEquals("zh", TranslationJson.stringField(payload, "targetLang"))
        assertEquals("auto", TranslationJson.stringField(payload, "sourceLang"))
        val segments = TranslationJson.arrayItems(bodyField(messageContent(request.body, 1).orEmpty(), "segments"))
        assertEquals(1, segments?.size)
        assertEquals("s1", TranslationJson.stringField(segments!!.first(), "id"))
        assertEquals("Hello there", TranslationJson.stringField(segments.first(), "text"))
    }

    @Test
    fun planPinsTemperatureAndNonStreamingFlag() {
        val body = planChatCompletionRequest(config(), "Hello").body
        assertTrue(body.contains("\"temperature\":0.2"))
        assertTrue(body.contains("\"stream\":false"))
    }

    @Test
    fun planEscapesUserTextWithoutLosingIt() {
        val tricky = "He said \"hi\"\nnext line\\path\u0001end"
        val body = planChatCompletionRequest(config(), tricky).body
        val payload = TranslationJson.parse(messageContent(body, 1).orEmpty())
        val segments = TranslationJson.arrayItems(bodyField(messageContent(body, 1).orEmpty(), "segments"))
        assertEquals("转义必须是可逆的", tricky, TranslationJson.stringField(segments!!.first(), "text"))
        assertNotNull(payload)
    }

    @Test
    fun planUsesTrimmedSelection() {
        val body = planChatCompletionRequest(config(), "  Hello  ").body
        val segments = TranslationJson.arrayItems(bodyField(messageContent(body, 1).orEmpty(), "segments"))
        assertEquals("Hello", TranslationJson.stringField(segments!!.first(), "text"))
    }

    // ------------------------------------------------------------ 配置快照

    @Test
    fun configFromSettingsUsesSchemaDefaults() {
        val snapshot = TranslationConfig.from(SettingsValues(emptyMap()))
        assertFalse(snapshot.enabled)
        assertEquals("", snapshot.baseUrl)
        assertEquals("", snapshot.model)
        assertEquals("chat_completion", snapshot.apiFormat)
        assertEquals("zh", snapshot.targetLanguage)
        assertEquals(60, snapshot.timeoutSeconds)
    }

    @Test
    fun configFromSettingsClampsTimeoutAndTrimsText() {
        val values = SettingsValues(
            mapOf(
                TranslationSettingsKeys.BASE_URL to "  https://api.example.com/v1  ",
                TranslationSettingsKeys.MODEL to " gpt-test ",
                TranslationSettingsKeys.TIMEOUT_SECONDS to 1,
            ),
        )
        val low = TranslationConfig.from(values)
        assertEquals("https://api.example.com/v1", low.baseUrl)
        assertEquals("gpt-test", low.model)
        assertEquals(TranslationConfig.MIN_TIMEOUT_SECONDS, low.timeoutSeconds)
        assertEquals(5_000, low.timeoutMillis)

        val high = TranslationConfig.from(
            SettingsValues(mapOf(TranslationSettingsKeys.TIMEOUT_SECONDS to 9_999)),
        )
        assertEquals(TranslationConfig.MAX_TIMEOUT_SECONDS, high.timeoutSeconds)
        assertEquals(300_000, high.timeoutMillis)

        // 直接构造不经过 schema 时仍兜 1 秒下限，避免 withTimeout(0) 立即失败。
        assertEquals(1_000, config(timeoutSeconds = 1).timeoutMillis)
        assertEquals(1_000, config(timeoutSeconds = 0).timeoutMillis)
    }

    @Test
    fun settingsKeysStayAlignedWithSchema() {
        for (key in TranslationSettingsKeys.ALL) {
            assertNotNull("SettingsSchema 里缺少翻译键 " + key, SettingsSchema.find(key))
        }
        assertEquals(
            "targetLanguage 的兜底值必须与 schema 默认值一致",
            SettingsSchema.find(TranslationSettingsKeys.TARGET_LANGUAGE)?.defaultValue,
            DEFAULT_TARGET_LANGUAGE,
        )
        // Key 不在 settings 里：它只走 Keystore。
        assertFalse(TranslationSettingsKeys.ALL.any { it.contains("apiKey", ignoreCase = true) })
    }

    // ------------------------------------------------------------ 响应解析

    @Test
    fun parseEnvelopeAcceptsChatCompletionShape() {
        val envelope = parseChatCompletionEnvelope(okBody("你好"))
        assertTrue(envelope is TranslationEnvelope.Content)
        assertEquals("你好", (envelope as TranslationEnvelope.Content).content)
    }

    @Test
    fun parseEnvelopeRejectsBrokenShapes() {
        assertTrue(parseChatCompletionEnvelope("not json") is TranslationEnvelope.Malformed)
        assertTrue(parseChatCompletionEnvelope("{}") is TranslationEnvelope.Malformed)
        assertTrue(parseChatCompletionEnvelope("{\"choices\":[]}") is TranslationEnvelope.Malformed)
        assertTrue(
            parseChatCompletionEnvelope("{\"choices\":[{\"message\":{}}]}") is TranslationEnvelope.Malformed,
        )
        // 有的网关 200 里塞 error 对象：不能当成功。
        assertTrue(
            parseChatCompletionEnvelope("{\"error\":{\"message\":\"invalid key\"}}") is TranslationEnvelope.Malformed,
        )
        // 多模态 content 是数组而不是字符串：本轮不支持，明确算解析失败。
        assertTrue(
            parseChatCompletionEnvelope(
                "{\"choices\":[{\"message\":{\"content\":[{\"type\":\"text\"}]}}]}",
            ) is TranslationEnvelope.Malformed,
        )
        assertTrue(
            parseChatCompletionEnvelope("{\"choices\":[{\"message\":{\"content\":\"  \"}}]}") is
                TranslationEnvelope.Empty,
        )
    }

    @Test
    fun parseTranslatedContentHandlesProtocolPlainAndQuoted() {
        val segments = parseTranslatedContent("{\"segments\":[{\"id\":\"s1\",\"text\":\"你好\"}]}") as TranslatedContent.Text
        assertEquals(TranslationContentMode.JSON_SEGMENTS, segments.mode)
        assertEquals("你好", segments.text)
        // 单段请求的纯文本兜底。
        val plain = parseTranslatedContent("你好，世界。") as TranslatedContent.Text
        assertEquals(TranslationContentMode.PLAIN_TEXT, plain.mode)
        assertEquals("你好，世界。", plain.text)
        // JSON 字符串字面量。
        val quoted = parseTranslatedContent("\"你好\"")
        assertEquals(TranslationContentMode.JSON_STRING, (quoted as TranslatedContent.Text).mode)
        // 网关剥了一层。
        assertEquals("你好", (parseTranslatedContent("{\"text\":\"你好\"}") as TranslatedContent.Text).text)
        // 数组形态取第一段。
        assertEquals(
            "a",
            (parseTranslatedContent("[{\"text\":\"a\"},{\"text\":\"b\"}]") as TranslatedContent.Text).text,
        )
    }

    @Test
    fun parseTranslatedContentDistinguishesEmptyFromMalformed() {
        assertTrue(parseTranslatedContent("") is TranslatedContent.Empty)
        assertTrue(parseTranslatedContent("   ") is TranslatedContent.Empty)
        assertTrue(parseTranslatedContent("{\"segments\":[]}") is TranslatedContent.Empty)
        assertTrue(parseTranslatedContent("{\"segments\":[{\"id\":\"s1\"}]}") is TranslatedContent.Malformed)
        assertTrue(parseTranslatedContent("{\"data\":1}") is TranslatedContent.Malformed)
        assertTrue(parseTranslatedContent("42") is TranslatedContent.Malformed)
    }

    // ------------------------------------------------------------ 错误映射

    @Test
    fun statusCodesMapToErrorCodes() {
        assertEquals(TranslationErrorCode.AUTH, translationErrorForStatus(401))
        assertEquals(TranslationErrorCode.AUTH, translationErrorForStatus(403))
        assertEquals(TranslationErrorCode.QUOTA, translationErrorForStatus(402))
        assertEquals(TranslationErrorCode.QUOTA, translationErrorForStatus(429))
        assertEquals(TranslationErrorCode.TIMEOUT, translationErrorForStatus(408))
        assertEquals(TranslationErrorCode.PROVIDER, translationErrorForStatus(400))
        assertEquals(TranslationErrorCode.PROVIDER, translationErrorForStatus(404))
        assertEquals(TranslationErrorCode.PROVIDER, translationErrorForStatus(422))
        assertEquals(TranslationErrorCode.SERVER, translationErrorForStatus(500))
        assertEquals(TranslationErrorCode.SERVER, translationErrorForStatus(503))
        assertEquals(TranslationErrorCode.HTTP, translationErrorForStatus(418))
        assertEquals(TranslationErrorCode.NETWORK, translationErrorForStatus(0))
    }

    @Test
    fun interpretMapsHttpErrorsToMessages() {
        val auth = interpretChatResponse(TranslationHttpResponse(status = 401, body = "{}")) as TranslationResult.Failure
        assertEquals(TranslationErrorCode.AUTH, auth.error.code)
        assertEquals("HTTP 401", auth.error.detail)
        assertTrue(TranslationMessages.message(auth.error.code, auth.error.detail).contains("API Key"))

        val quota = interpretChatResponse(TranslationHttpResponse(status = 429, body = "{}")) as TranslationResult.Failure
        assertEquals(TranslationErrorCode.QUOTA, quota.error.code)

        val server = interpretChatResponse(TranslationHttpResponse(status = 500, body = "oops")) as TranslationResult.Failure
        assertEquals(TranslationErrorCode.SERVER, server.error.code)

        val other = interpretChatResponse(TranslationHttpResponse(status = 418, body = "teapot")) as TranslationResult.Failure
        assertEquals(TranslationErrorCode.HTTP, other.error.code)
        assertTrue(TranslationMessages.message(other.error.code, other.error.detail).contains("HTTP 418"))
    }

    @Test
    fun interpretMapsTransportFailures() {
        val timeout = interpretChatResponse(TranslationHttpResponse(failure = TranslationTransportFailure.TIMEOUT))
        assertEquals(TranslationErrorCode.TIMEOUT, (timeout as TranslationResult.Failure).error.code)
        val network = interpretChatResponse(TranslationHttpResponse(failure = TranslationTransportFailure.NETWORK))
        assertEquals(TranslationErrorCode.NETWORK, (network as TranslationResult.Failure).error.code)
    }

    @Test
    fun interpretSeparatesEmptyFromUnparseableTranslations() {
        val empty = interpretChatResponse(
            TranslationHttpResponse(status = 200, body = "{\"choices\":[{\"message\":{\"content\":\"\"}}]}"),
        )
        assertEquals(TranslationErrorCode.EMPTY_TRANSLATION, (empty as TranslationResult.Failure).error.code)

        val malformed = interpretChatResponse(TranslationHttpResponse(status = 200, body = "<html>502</html>"))
        assertEquals(TranslationErrorCode.MALFORMED_RESPONSE, (malformed as TranslationResult.Failure).error.code)
    }

    @Test
    fun interpretReturnsTranslatedText() {
        val result = interpretChatResponse(TranslationHttpResponse(status = 200, body = okBody("你好")))
        val success = result as TranslationResult.Success
        assertEquals("你好", success.translatedText)
        assertEquals(TranslationContentMode.PLAIN_TEXT, success.mode)
    }

    @Test
    fun onlyTransientErrorsAreRetryable() {
        for (code in listOf(
            TranslationErrorCode.TIMEOUT,
            TranslationErrorCode.NETWORK,
            TranslationErrorCode.QUOTA,
            TranslationErrorCode.SERVER,
            TranslationErrorCode.EMPTY_TRANSLATION,
            TranslationErrorCode.MALFORMED_RESPONSE,
        )) {
            assertTrue(code.name + " 应该可重试", isTransientTranslationError(code))
        }
        for (code in listOf(
            TranslationErrorCode.MISSING_KEY,
            TranslationErrorCode.MISSING_BASE_URL,
            TranslationErrorCode.MISSING_MODEL,
            TranslationErrorCode.NOT_ENABLED,
            TranslationErrorCode.UNSUPPORTED_FORMAT,
            TranslationErrorCode.AUTH,
            TranslationErrorCode.PROVIDER,
        )) {
            assertFalse(code.name + " 重试没有意义", isTransientTranslationError(code))
            assertNotNull("可修的问题必须告诉用户去哪改", TranslationMessages.hint(code))
        }
    }

    // ------------------------------------------------------------ 服务端到端

    @Test
    fun serviceSendsRequestWithBearerKey() = runBlocking {
        val transport = RecordingTransport(
            response = TranslationHttpResponse(status = 200, body = okBody("你好")),
        )
        val service = TranslationService(
            configSource = { config() },
            apiKeySource = { TranslationApiKey.present("sk-test-123") },
            transport = transport,
        )

        val result = service.translate("  Hello there  ")

        assertEquals("你好", (result as TranslationResult.Success).translatedText)
        assertEquals(1, transport.requests.size)
        assertEquals("https://api.example.com/v1/chat/completions", transport.requests.first().url)
        assertEquals(listOf("sk-test-123"), transport.apiKeys)
    }

    @Test
    fun serviceStopsBeforeNetworkWhenKeyMissing() = runBlocking {
        val transport = RecordingTransport()
        val service = TranslationService(
            configSource = { config() },
            apiKeySource = { TranslationApiKey.missing() },
            transport = transport,
        )

        val result = service.translate("Hello")

        assertEquals(TranslationErrorCode.MISSING_KEY, (result as TranslationResult.Failure).error.code)
        assertTrue("缺 Key 不应该发请求", transport.requests.isEmpty())
        assertTrue(
            TranslationMessages.message(result.error.code, result.error.detail).contains("API Key"),
        )
    }

    @Test
    fun serviceReportsUnreadableKeySeparately() = runBlocking {
        val transport = RecordingTransport()
        val service = TranslationService(
            configSource = { config() },
            apiKeySource = { TranslationApiKey.unreadable("已保存的 Key 无法解密，请重新设置") },
            transport = transport,
        )

        val result = service.translate("Hello")

        val failure = result as TranslationResult.Failure
        assertEquals(TranslationErrorCode.KEY_UNREADABLE, failure.error.code)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun serviceStopsBeforeNetworkOnEmptySelection() = runBlocking {
        val transport = RecordingTransport()
        var keyReads = 0
        val service = TranslationService(
            configSource = { config() },
            apiKeySource = {
                keyReads++
                TranslationApiKey.present("sk-test-123")
            },
            transport = transport,
        )

        val result = service.translate("   ")

        assertEquals(TranslationErrorCode.EMPTY_SELECTION, (result as TranslationResult.Failure).error.code)
        assertTrue(transport.requests.isEmpty())
        assertEquals("空选区不应该去读 Keystore", 0, keyReads)
    }

    @Test
    fun serviceReportsUnsupportedFormatWithoutNetwork() = runBlocking {
        val transport = RecordingTransport()
        val service = TranslationService(
            configSource = { config(apiFormat = "responses") },
            apiKeySource = { TranslationApiKey.present("sk-test-123") },
            transport = transport,
        )

        val result = service.translate("Hello")

        val failure = result as TranslationResult.Failure
        assertEquals(TranslationErrorCode.UNSUPPORTED_FORMAT, failure.error.code)
        assertEquals("responses", failure.error.detail)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun serviceMapsTimeoutInsteadOfHanging() = runBlocking {
        val transport = RecordingTransport(
            response = TranslationHttpResponse(status = 200, body = okBody("你好")),
            suspendBeforeRespond = { delay(30_000) },
        )
        val service = TranslationService(
            configSource = { config(timeoutSeconds = 1) },
            apiKeySource = { TranslationApiKey.present("sk-test-123") },
            transport = transport,
        )

        val result = service.translate("Hello")

        assertEquals(TranslationErrorCode.TIMEOUT, (result as TranslationResult.Failure).error.code)
    }

    @Test
    fun serviceMapsUnexpectedFailuresToInternalCode() = runBlocking {
        val transport = RecordingTransport()
        val service = TranslationService(
            configSource = {
                throw IllegalStateException("settings blob at /data/user/0/app/files/settings.json is broken")
            },
            apiKeySource = { TranslationApiKey.present("sk-test-123") },
            transport = transport,
        )

        val result = service.translate("Hello")

        val failure = result as TranslationResult.Failure
        assertEquals(TranslationErrorCode.INTERNAL, failure.error.code)
        assertNull("异常文本（可能含路径）不能透给 UI", failure.error.detail)
        val message = TranslationMessages.message(failure.error.code, failure.error.detail)
        assertFalse(message.contains("/data/user"))
        assertFalse(message.contains("sk-test"))
        assertTrue("意外失败不该发请求", transport.requests.isEmpty())
    }

    @Test
    fun servicePropagatesCancellation() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val transport = object : TranslationTransport {
            override suspend fun post(request: TranslationRequest, apiKey: String): TranslationHttpResponse {
                gate.await()
                return TranslationHttpResponse(status = 200, body = okBody("你好"))
            }
        }
        val service = TranslationService(
            configSource = { config() },
            apiKeySource = { TranslationApiKey.present("sk-test-123") },
            transport = transport,
        )

        val pending = async(Dispatchers.Default) { service.translate("Hello") }
        delay(200)
        pending.cancel()

        val thrown = runCatching { pending.await() }.exceptionOrNull()
        assertTrue("取消必须向上传播，不能被映射成 FAILURE", thrown is CancellationException)
    }

    // ------------------------------------------------------------ Key 不泄漏

    @Test
    fun apiKeyNeverAppearsInTextForm() {
        val key = "sk-live-SECRET-1234567890"
        val present = TranslationApiKey.present(key)
        assertTrue(present.isPresent)
        assertFalse("toString 不能带 Key", present.toString().contains(key))
        assertTrue(present.toString().contains("present=true"))
        assertFalse("空白 Key 等于没配", TranslationApiKey.present("   ").isPresent)
        assertNull(TranslationApiKey.present("   ").value)
    }

    @Test
    fun apiKeyStaysOutOfBodyErrorsAndMessages() = runBlocking {
        val key = "sk-live-SECRET-1234567890"
        val transport = RecordingTransport(
            response = TranslationHttpResponse(status = 401, body = "{\"error\":{\"message\":\"bad key\"}}"),
        )
        val service = TranslationService(
            configSource = { config() },
            apiKeySource = { TranslationApiKey.present(key) },
            transport = transport,
        )

        val result = service.translate("Hello")
        val request = transport.requests.single()

        assertFalse("请求体里不能出现 Key", request.body.contains(key))
        assertFalse("结果快照不能出现 Key", result.toString().contains(key))
        val failure = result as TranslationResult.Failure
        assertFalse(failure.error.detail.orEmpty().contains(key))
        val message = TranslationMessages.message(failure.error.code, failure.error.detail)
        assertFalse(message.contains(key))
        assertEquals("Key 只应出现在 Authorization 头里", listOf(key), transport.apiKeys)
    }

    // ------------------------------------------------------------ baseUrl 的查询串/锚点

    @Test
    fun chatCompletionsUrlRejectsQueryStringAndFragment() {
        // 拼在 ? 或 # 之后会落进 query / fragment，路径仍然是 /v1，请求静默打错端点。
        assertNull(chatCompletionsUrl("https://gw.example.com/v1?token=x"))
        assertNull(chatCompletionsUrl("https://gw.example.com/v1#section"))
        assertNull(chatCompletionsUrl("https://gw.example.com/v1/chat/completions?x=1"))
        assertNull(chatCompletionsUrl("https://gw.example.com/v1/chat/completions#top"))
        // 干净的地址照旧归一。
        assertEquals(
            "https://gw.example.com/v1/chat/completions",
            chatCompletionsUrl("https://gw.example.com/v1/"),
        )
    }

    @Test
    fun queryStringBaseUrlExplainsHowToFixIt() = runBlocking {
        val transport = RecordingTransport()
        val service = TranslationService(
            configSource = { config(baseUrl = "https://gw.example.com/v1?token=x") },
            apiKeySource = { TranslationApiKey.present("sk-test-123") },
            transport = transport,
        )

        val result = service.translate("Hello") as TranslationResult.Failure

        assertEquals(TranslationErrorCode.INVALID_BASE_URL, result.error.code)
        assertEquals(BASE_URL_QUERY_HINT, result.error.detail)
        val message = TranslationMessages.message(result.error.code, result.error.detail)
        assertTrue("要给出可执行的修正方向：" + message, message.contains(BASE_URL_QUERY_HINT))
        assertTrue(message.contains("翻译接口地址"))
        assertTrue("地址非法时不该发请求", transport.requests.isEmpty())

        // 就绪度检查与请求链路用同一句提示，设置页和选区面板不会各说一套。
        val problem = translationConfigProblem(config(baseUrl = "https://gw.example.com/v1?token=x"), "Hello")
        assertEquals(TranslationErrorCode.INVALID_BASE_URL, problem?.code)
        assertEquals(BASE_URL_QUERY_HINT, problem?.detail)
    }

    // ------------------------------------------------------------ 重定向与字符集

    @Test
    fun redirectStatusIsAFailureNotASuccess() {
        for (status in listOf(301, 302, 303, 307, 308)) {
            assertEquals(
                "3xx 必须是失败，状态码 " + status,
                TranslationErrorCode.HTTP,
                translationErrorForStatus(status),
            )
            val result = interpretChatResponse(
                TranslationHttpResponse(status = status, body = okBody("你好")),
            )
            val failure = result as TranslationResult.Failure
            assertEquals(TranslationErrorCode.HTTP, failure.error.code)
            assertTrue(
                "要说明是重定向被拒绝：" + failure.error.detail,
                failure.error.detail.orEmpty().contains("重定向被拒绝"),
            )
        }
    }

    @Test
    fun redirectsAreDisabledSoAuthorizationIsNotForwarded() {
        assertFalse("跟随重定向会把 Authorization 带到另一台主机", FOLLOW_HTTP_REDIRECTS)
        val source = serviceSource()
        assertTrue(
            "传输层必须显式关闭重定向",
            source.contains("connection.instanceFollowRedirects = FOLLOW_HTTP_REDIRECTS"),
        )
        assertFalse(
            "不能出现跟随重定向的写法",
            source.contains("instanceFollowRedirects = true"),
        )
    }

    @Test
    fun responseCharsetFallsBackToUtf8WhenMissingOrInvalid() {
        assertEquals(StandardCharsets.UTF_8, responseCharset(null))
        assertEquals(StandardCharsets.UTF_8, responseCharset(""))
        assertEquals(StandardCharsets.UTF_8, responseCharset("application/json"))
        assertEquals(StandardCharsets.UTF_8, responseCharset("application/json; charset="))
        assertEquals(StandardCharsets.UTF_8, responseCharset("application/json; charset=not-a-real-charset"))
        assertEquals(Charset.forName("GBK"), responseCharset("application/json; charset=GBK"))
        assertEquals(
            "引号与大小写都要认",
            Charset.forName("GB18030"),
            responseCharset("application/json; CHARSET=\"gb18030\"; x=1"),
        )
    }

    @Test
    fun decodeResponseBodyHonorsDeclaredCharset() {
        val text = "译文：你好"
        val gbk = text.toByteArray(Charset.forName("GBK"))

        assertEquals(text, decodeResponseBody(gbk, "application/json; charset=GBK"))
        assertEquals("缺省按 UTF-8", text, decodeResponseBody(text.toByteArray(StandardCharsets.UTF_8), null))
        assertFalse(
            "同一段 GBK 字节按 UTF-8 解应该是乱码——说明确实按声明解码了",
            decodeResponseBody(gbk, "application/json") == text,
        )
    }

    @Test
    fun utf8LengthCountsBytesLikeTheSchemaDoes() {
        assertEquals(0, translationUtf8Length(""))
        assertEquals(1, translationUtf8Length("a"))
        assertEquals(3, translationUtf8Length("汉"))
        assertEquals(6, translationUtf8Length("汉字"))
    }

    @Test
    fun blankTargetLanguageFallsBackToTheSchemaDefault() {
        // 导入可以带进空字符串：契约是"显式落回 zh"，不是让显示层出现"简体中文（）"。
        val blank = TranslationConfig.from(SettingsValues(mapOf(TranslationSettingsKeys.TARGET_LANGUAGE to "")))
        assertEquals(DEFAULT_TARGET_LANGUAGE, blank.targetLanguage)
        assertEquals("简体中文", translationTargetLabel(blank.targetLanguage))

        val custom = TranslationConfig.from(SettingsValues(mapOf(TranslationSettingsKeys.TARGET_LANGUAGE to "ja")))
        assertEquals("ja", custom.targetLanguage)
    }

    // ------------------------------------------------------------ 源码查找

    /**
     * 读主源码里的传输层实现，用于断言"重定向开关确实接在连接上"。
     * 找不到就失败，绝不跳过——跳过会让守卫在错误的 cwd 下悄悄失效。
     */
    private fun serviceSource(): String {
        val relative = "src/main/java/app/particlebook/android/settings/TranslationService.kt"
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = java.io.File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        throw AssertionError(
            "找不到 " + relative + "（工作目录=" + System.getProperty("user.dir") +
                "）；结构守卫必须在 app 模块根目录下运行",
        )
    }
}

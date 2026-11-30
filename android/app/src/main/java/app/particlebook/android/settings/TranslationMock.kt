package app.particlebook.android.settings

/**
 * **旧接口**：P1 阶段的离线 mock，永不联网，只要 Key 非空就一定"成功"。
 *
 * 真实链路已经落地（[TranslationService] + ui.TranslationSettingsSection + 选区工具条），
 * 设置页与选区面板都改走真实服务；本对象只剩 [TranslationKeyController.test] 这一个调用方，
 * 而那个方法也已标为 @Deprecated 并降为 internal。改 internal 的目的就是让它无法再从
 * 外部（其它模块、将来的 UI）被误当正式翻译能力用；既有契约测试仍可在同模块内覆盖它。
 */
@Deprecated(
  message = "旧接口：离线 mock，永远成功，禁止接 UI。真实翻译走 TranslationService。",
  level = DeprecationLevel.WARNING,
)
internal object TranslationMock {

    /** 设置页测试按钮使用的固定样例；不把用户输入写进日志或设置。 */
    const val DEFAULT_SAMPLE_TEXT = "Hello, ParticleBook."

    const val SUCCESS_MESSAGE = "Mock 翻译成功（未联网）"
    const val NOT_CONFIGURED_MESSAGE = "未配置 API Key，请先设置"

    /**
     * 输入 API Key 与文本，返回 mock 结果。
     *
     * 规则（A023-3/4）：
     * - key 为空 / 全空白 → 未配置，不执行翻译；
     * - key 非空、文本为空 → 提示输入文本；
     * - key 非空、文本非空 → 返回固定 mock 结果，不发生任何网络请求。
     */
    fun translate(apiKey: String?, text: String): TranslationMockResult {
        if (apiKey.isNullOrBlank()) {
            return TranslationMockResult(
                ok = false,
                message = NOT_CONFIGURED_MESSAGE,
                translatedText = null,
            )
        }
        val source = text.trim()
        if (source.isEmpty()) {
            return TranslationMockResult(
                ok = false,
                message = "请输入要翻译的文本",
                translatedText = null,
            )
        }
        return TranslationMockResult(
            ok = true,
            message = SUCCESS_MESSAGE,
            translatedText = "[Mock 翻译] " + source,
        )
    }
}

/** [TranslationMock] 的返回值；只含 mock 文本，不含 Key。随 [TranslationMock] 一起标为旧接口。 */
@Deprecated(
  message = "旧接口：仅用于 TranslationKeyController.test 的历史契约测试",
  level = DeprecationLevel.WARNING,
)
internal data class TranslationMockResult(
    val ok: Boolean,
    val message: String,
    val translatedText: String? = null,
)

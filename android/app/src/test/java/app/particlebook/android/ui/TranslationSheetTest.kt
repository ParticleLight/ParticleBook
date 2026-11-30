package app.particlebook.android.ui

import app.particlebook.android.settings.TranslationContentMode
import app.particlebook.android.settings.TranslationError
import app.particlebook.android.settings.TranslationErrorCode
import app.particlebook.android.settings.TranslationMessages
import app.particlebook.android.settings.TranslationResult
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 划词翻译的展示层契约（本工程没有 compose-ui-test，界面部分只能做源码级结构守卫）。
 *
 * 两层断言：
 * 1. 纯函数 [translationUiState] 的分支：成功 → Ready；配置类 → 文案 + 去哪改 + 不可重试；
 *    临时类 → 可重试；任何文案都不回显原文/Key。
 * 2. 结构：三个选区工具条都只通过 [TranslationActionButton] 翻译（且 EPUB/Text 在宿主未接线时
 *    不渲染入口）；面板只复用 TranslationKeyController / TranslationService，不碰任何落库符号。
 */
class TranslationSheetTest {

    // ------------------------------------------------------------ 纯函数

    @Test
    fun uiStateMapsSuccessToReady() {
        val state = translationUiState(
            "Hello",
            TranslationResult.Success("你好", TranslationContentMode.JSON_SEGMENTS),
        )
        assertTrue(state is TranslationUiState.Ready)
        val ready = state as TranslationUiState.Ready
        assertEquals("Hello", ready.source)
        assertEquals("你好", ready.translated)
    }

    @Test
    fun uiStateTurnsConfigurationProblemsIntoSetupHints() {
        for (code in listOf(
            TranslationErrorCode.NOT_ENABLED,
            TranslationErrorCode.MISSING_KEY,
            TranslationErrorCode.KEY_UNREADABLE,
            TranslationErrorCode.MISSING_BASE_URL,
            TranslationErrorCode.INVALID_BASE_URL,
            TranslationErrorCode.MISSING_MODEL,
            TranslationErrorCode.UNSUPPORTED_FORMAT,
        )) {
            val detail = if (code == TranslationErrorCode.UNSUPPORTED_FORMAT) "anthropic" else null
            val state = translationUiState(
                "Hello",
                TranslationResult.Failure(TranslationError(code, detail)),
            ) as TranslationUiState.Failed

            assertEquals(TranslationMessages.message(code, detail), state.message)
            val hint = state.hint
            assertNotNull(code.name + " 必须告诉用户去设置页补什么", hint)
            assertTrue("提示要指向设置页", hint!!.contains("设置"))
            assertFalse(code.name + " 重试只会空转", state.retryable)
        }
    }

    @Test
    fun uiStateOffersRetryForTransientProblemsOnly() {
        val timeout = translationUiState(
            "Hello",
            TranslationResult.Failure(TranslationError(TranslationErrorCode.TIMEOUT)),
        ) as TranslationUiState.Failed
        assertTrue(timeout.retryable)
        assertEquals("翻译超时，请重试", timeout.message)
        assertNull("临时性问题不该给设置指引", timeout.hint)

        val auth = translationUiState(
            "Hello",
            TranslationResult.Failure(TranslationError(TranslationErrorCode.AUTH, "HTTP 401")),
        ) as TranslationUiState.Failed
        assertFalse("改完 Key 才可能好，重试没意义", auth.retryable)
        assertNotNull(auth.hint)
    }

    @Test
    fun uiStateNeverEchoesSourceTextIntoMessages() {
        val source = "SECRET-BOOK-TEXT-0123456789"
        val failed = translationUiState(
            source,
            TranslationResult.Failure(TranslationError(TranslationErrorCode.AUTH, "HTTP 401")),
        ) as TranslationUiState.Failed

        assertFalse(failed.message.contains(source))
        assertFalse(failed.hint.orEmpty().contains(source))
        assertEquals("原文只放在 source 字段供面板展示", source, failed.source)
    }

    // ------------------------------------------------------------ 结构守卫

    @Test
    fun pdfToolbarTranslatesFromPdfSelectionWhenNeitherKeyNorStoreNeeded() {
        val source = code(mainSource("ui/PdfSelectionOverlay.kt"))

        assertTrue("PdfSelectionState 要有 canTranslate", source.contains("val canTranslate: Boolean"))
        assertTrue(source.contains("selectionText = { state.selection?.text }"))
        assertTrue(source.contains("enabled = state.canTranslate"))
        // canTranslate 只依赖选区文本：Key 缺失交由面板报告，不该出现一个永远灰着的按钮。
        val canTranslateBlock = source.substringAfter("val canTranslate: Boolean").substringBefore("fun begin(")
        assertFalse(canTranslateBlock.contains("annotationStore"))
        assertFalse(canTranslateBlock.contains("clipboard"))
    }

    @Test
    fun epubToolbarHidesTranslationUntilHostWiresSelectionText() {
        val source = code(mainSource("ui/EpubAnnotations.kt"))

        assertTrue(source.contains("translationText: (() -> String?)? = null"))
        assertTrue("未接线就不渲染入口", source.contains("translationText?.let"))
        assertEquals(1, occurrences(source, "TranslationActionButton("))
        assertTrue("翻译入口以选区是否有文本为准", source.contains("enabled = selectedLength > 0"))
        assertTrue(
            "翻译入口要排在色点之前：底栏横向滚动，放最右会被裁到视口外",
            source.indexOf("translationText?.let") < source.indexOf("EpubAnnotationPalette.colors"),
        )
    }

    @Test
    fun textToolbarHidesTranslationUntilHostWiresParagraphText() {
        val source = code(mainSource("ui/TextAnnotationToolbar.kt"))

        assertTrue(source.contains("translationText: (() -> String?)? = null"))
        assertTrue("未接线就不渲染入口", source.contains("translationText?.let"))
        assertEquals(1, occurrences(source, "TranslationActionButton("))
        assertTrue(source.contains("enabled = paragraphLength > 0"))
        assertTrue(
            "翻译入口要排在色点之前：工具条横向滚动，放最右会被裁到视口外",
            source.indexOf("translationText?.let") < source.indexOf("EpubAnnotationPalette.colors"),
        )
    }

    @Test
    fun actionButtonIgnoresEmptySelection() {
        val source = code(mainSource("ui/TranslationSheet.kt"))
        assertTrue(
            "空选区不该弹出空白翻译面板",
            source.contains("if (text.isNotEmpty()) pendingSource = text"),
        )
        assertTrue(source.contains("val text = selectionText()?.trim().orEmpty()"))
    }

    @Test
    fun sheetReusesKeyControllerAndNeverPersists() {
        val source = code(mainSource("ui/TranslationSheet.kt"))

        assertTrue(source.contains("TranslationKeyController("))
        assertTrue(source.contains("SettingsSecretBridge("))
        assertTrue(source.contains("AndroidSecretStore("))
        assertTrue(source.contains("TranslationService("))
        assertTrue(source.contains("ModalBottomSheet("))
        for (symbol in listOf("AnnotationStore", "LibraryIndexStore", "LibraryStore", "TranslationMock")) {
            assertFalse("翻译面板不该碰 " + symbol, source.contains(symbol))
        }
        for (label in listOf("\"原文\"", "\"译文\"", "\"复制\"", "\"重试\"", "\"已复制\"")) {
            assertTrue("面板契约需要 " + label + " 这个动作", source.contains(label))
        }
    }

    @Test
    fun serviceKeepsKeyOutOfLogsAndHasNoMockPath() {
        val source = code(mainSource("settings/TranslationService.kt"))

        assertFalse("Key 只进 Authorization 头，不进日志", source.contains("android.util.Log"))
        assertFalse(source.contains("println("))
        assertFalse("真实链路里不该出现 Mock", source.contains("TranslationMock"))
        assertTrue(source.contains("\"Authorization\""))
        assertTrue(source.contains("chat/completions"))
        // 不支持的格式必须显式拒绝，而不是悄悄当成 chat 用。
        assertTrue(source.contains("UNSUPPORTED_FORMAT"))
    }

    // ------------------------------------------------------------ 源码定位

    /** 源码锚点先剥注释：KDoc 里写了同样的符号名，直接 contains 会命中注释。 */
    private fun code(source: String): String =
        source.lineSequence()
            .filterNot { line ->
                val trimmed = line.trimStart()
                trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")
            }
            .joinToString("\n")

    private fun occurrences(source: String, marker: String): Int = source.split(marker).size - 1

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
        // 结构守卫必须真的读到源码：早先用 assumeTrue 跳过，结果"守卫全绿"其实是"一条都没跑"。
        // 找不到源码说明是测试基建问题（工作目录不对 / 文件被移走），应当硬失败。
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

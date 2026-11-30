package app.particlebook.android.ui

import app.particlebook.android.ui.data.BookFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * task-4：文本阅读器的打开失败文案与体积门槛（纯 JVM）。
 *
 * 用户能读到的只有错误屏那两行，所以这里钉的是**分类**：文件过大 / 暂不支持 / 解析失败 / 读取失败
 * 必须落到不同前缀 —— 解析器自己的 message（"MOBI_PARSE: ..."）是给开发者看的，不能直接上屏。
 */
class TextOpenFailureTest {

    private val megabyte = 1024L * 1024L

    @Test
    fun titleAlwaysNamesTheBook() {
        listOf(
            TextFileTooLargeException(30 * megabyte, 24 * megabyte),
            TextFormatNotSupportedException(BookFormat.Cbz),
            TextParseException(BookFormat.Mobi, IllegalStateException("boom")),
            RuntimeException("boom"),
        ).forEach { error ->
            assertEquals("无法打开《三体》", describeOpenFailure("三体", BookFormat.Text, error).title)
        }
    }

    @Test
    fun tooLargeSaysSoWithBothNumbers() {
        val failure = describeOpenFailure(
            "合集",
            BookFormat.Text,
            TextFileTooLargeException(30 * megabyte, 24 * megabyte),
        )

        assertTrue(failure.detail, failure.detail.startsWith("文件过大："))
        assertTrue(failure.detail, failure.detail.contains("30.0 MB"))
        assertTrue(failure.detail, failure.detail.contains("24.0 MB"))
    }

    @Test
    fun unsupportedFormatIsADifferentStoryThanACorruptFile() {
        val failure = describeOpenFailure("漫画", BookFormat.Cbz, TextFormatNotSupportedException(BookFormat.Cbz))

        assertTrue(failure.detail, failure.detail.startsWith("暂不支持："))
        // 说清楚是哪个格式、以及现在到底支持什么（清单从枚举派生，不会过期）。
        assertTrue(failure.detail, failure.detail.contains("CBZ"))
        assertTrue(failure.detail, failure.detail.contains("EPUB"))
        assertTrue(failure.detail, failure.detail.contains("MOBI"))
        assertTrue(failure.detail, !failure.detail.contains("解析失败"))
    }

    @Test
    fun parseFailureUsesTheDeepestReason() {
        val error = TextParseException(
            BookFormat.Mobi,
            IllegalStateException("容器打开失败", IllegalArgumentException("record table truncated")),
        )
        val failure = describeOpenFailure("旧书", BookFormat.Mobi, error)

        assertTrue(failure.detail, failure.detail.startsWith("解析失败："))
        // 最内层原因才是「为什么坏」，外层只是转述。
        assertTrue(failure.detail, failure.detail.contains("record table truncated"))
        assertTrue(failure.detail, failure.detail.contains("MOBI"))
    }

    @Test
    fun parseFailureWithoutAnyMessageFallsBackToTheExceptionName() {
        val failure = describeOpenFailure("空", BookFormat.Docx, TextParseException(BookFormat.Docx, IllegalStateException()))

        assertTrue(failure.detail, failure.detail.startsWith("解析失败："))
        assertTrue(failure.detail, failure.detail.contains("IllegalStateException"))
    }

    @Test
    fun unexpectedErrorsBecomeReadFailures() {
        val failure = describeOpenFailure("锁住的书", BookFormat.Docx, RuntimeException("permission denied"))

        assertTrue(failure.detail, failure.detail.startsWith("读取失败："))
        assertTrue(failure.detail, failure.detail.contains("permission denied"))
    }

    @Test
    fun containerFormatsGetTheLooserSizeLimit() {
        // 文本类必须整块解码，卡 24 MB；容器由解析器自己读，放到 256 MB。
        assertEquals(24L * megabyte, textDocumentByteLimit(BookFormat.Text))
        assertEquals(24L * megabyte, textDocumentByteLimit(BookFormat.Markdown))
        assertEquals(24L * megabyte, textDocumentByteLimit(BookFormat.Fb2))
        assertEquals(24L * megabyte, textDocumentByteLimit(BookFormat.Html))
        assertEquals(256L * megabyte, textDocumentByteLimit(BookFormat.Mobi))
        assertEquals(256L * megabyte, textDocumentByteLimit(BookFormat.Azw3))
        assertEquals(256L * megabyte, textDocumentByteLimit(BookFormat.Docx))
        // 其它格式有各自的阅读器，走不到文本链路；门槛保持文本值，避免误放行大文件。
        assertEquals(24L * megabyte, textDocumentByteLimit(BookFormat.Pdf))
        assertEquals(24L * megabyte, textDocumentByteLimit(BookFormat.Cbz))
        assertEquals(24L * megabyte, textDocumentByteLimit(BookFormat.Unsupported))
    }
}

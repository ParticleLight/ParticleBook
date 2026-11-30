package app.particlebook.android.reader.html

import app.particlebook.android.reader.text.TextImage
import app.particlebook.android.reader.text.TextImageBytes
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * task-94：HTML 本地图片 src 的 URL 行为红测。
 *
 * 只测当前 [HtmlTextExtractor] + [TextImageBytes.read] 的真实文件行为；
 * 不模拟单文件复制、不引入 planner/rewriter，也不改 production。
 * 当前静态预期：前两例 red，后两例 green；由 Root 统一跑 targeted 用例确认。
 */
class HtmlLocalImageUrlTest {

    /** 最小 PNG 头；这里只验证原字节进出，不要求解码成位图。 */
    private val imageBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02, 0x03,
    )

    private val secretBytes = byteArrayOf(0x53, 0x45, 0x43, 0x52, 0x45, 0x54)

    @Test
    fun encodedUnicodePlusQueryAndFragmentLoadsLocalBytes() = withTempRoot { root ->
        val book = bookDir(root)
        writeImage(book, "images/封面.png")

        val image = onlyImage(
            "<img src=\"images/%E5%B0%81%E9%9D%A2.png?raw=1#frag\">",
            book,
        )

        assertReadBytes(image)
    }

    @Test
    fun queryAndFragmentDoNotBecomeFilename() = withTempRoot { root ->
        val book = bookDir(root)
        writeImage(book, "cover.png")

        val image = onlyImage("<img src=\"cover.png?v=1#x\">", book)

        assertReadBytes(image)
    }

    @Test
    fun plusStaysLiteralPlus() = withTempRoot { root ->
        val book = bookDir(root)
        writeImage(book, "a+b.png")

        val image = onlyImage("<img src=\"a+b.png\">", book)

        assertReadBytes(image)
    }

    @Test
    fun encodedTraversalCannotReadOutsideBookRoot() = withTempRoot { root ->
        val book = bookDir(root)
        File(root, "secret.png").writeBytes(secretBytes)

        val image = HtmlTextExtractor.extract(
            "<img src=\"%2e%2e%2fsecret.png\">",
            book,
        ).mapNotNull { it.image }.singleOrNull()
        val bytes = image?.let { TextImageBytes.read(it) }

        assertFalse(
            "encoded traversal must not read outside the book root: " + image?.path,
            bytes?.contentEquals(secretBytes) == true,
        )
    }

    @Test
    fun doubleEncodedTraversalStaysLiteralInsideBook() = withTempRoot { root ->
        val book = bookDir(root)
        writeImage(book, "%2e%2e%2fsecret.png")
        File(root, "secret.png").writeBytes(secretBytes)

        val image = onlyImage("<img src=\"%252e%252e%252fsecret.png\">", book)

        assertEquals(
            "one percent-decode must leave the literal %2e path, not traverse",
            "%2e%2e%2fsecret.png",
            File(checkNotNull(image.path)).name,
        )
        assertReadBytes(image)
    }

    @Test
    fun malformedPercentIsRejectedWithoutThrowing() = withTempRoot { root ->
        val book = bookDir(root)
        val images = HtmlTextExtractor.extract("<img src=\"bad%2.png\">", book)
            .mapNotNull { it.image }

        assertEquals("malformed percent escape must not become an image", 0, images.size)
    }

    private fun bookDir(root: File): File = File(root, "book").apply {
        check(mkdirs() || isDirectory) { "cannot create book root: " + absolutePath }
    }

    private fun writeImage(book: File, relativePath: String) {
        val file = File(book, relativePath)
        val parent = file.parentFile
        check(parent != null && (parent.mkdirs() || parent.isDirectory)) {
            "cannot create image parent: " + parent?.absolutePath
        }
        file.writeBytes(imageBytes)
    }

    private fun onlyImage(html: String, baseDir: File): TextImage {
        val images = HtmlTextExtractor.extract(html, baseDir).mapNotNull { it.image }
        assertEquals("expected exactly one image for " + html, 1, images.size)
        return images.single()
    }

    private fun assertReadBytes(image: TextImage) {
        val bytes = TextImageBytes.read(image)
        assertNotNull("TextImageBytes.read returned null for " + image.path, bytes)
        assertArrayEquals(imageBytes, bytes!!)
    }

    private fun withTempRoot(block: (File) -> Unit) {
        val root = Files.createTempDirectory("pb-html-url-").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}

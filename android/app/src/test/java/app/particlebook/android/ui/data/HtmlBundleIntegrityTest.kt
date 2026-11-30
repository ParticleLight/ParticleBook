package app.particlebook.android.ui.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

/**
 * task-95/96：bundle 内容校验三态（COMPLETE / CORRUPT / UNKNOWN）回归。
 *
 * 释放/隔离旧副本只看 CORRUPT；UNKNOWN 必须一律保留，否则读不出来就等于丢书。
 * 清单可读但内容确定不符（缺图、多文件、同长改字节、入口缺失）→ CORRUPT；
 * 清单本身读不到/不合法/读目录失败 → UNKNOWN。
 */
class HtmlBundleIntegrityTest {

    @Test
    fun intactBundleIsComplete() = bundleTest { bundle ->
        assertEquals(HtmlBundleIntegrity.COMPLETE, HtmlBundleManifest.classifyContents(bundle.root))
        assertTrue(HtmlBundleManifest.matchesContents(bundle.root))
        assertTrue(bundle.entryFile.isFile)
        assertTrue(File(bundle.root, "images/cover.png").isFile)
    }

    @Test
    fun missingImageIsCorrupt() = bundleTest { bundle ->
        val image = File(bundle.root, "images/cover.png")
        assertTrue(image.isFile)
        assertTrue(image.delete())

        assertEquals(HtmlBundleIntegrity.CORRUPT, HtmlBundleManifest.classifyContents(bundle.root))
        assertFalse(HtmlBundleManifest.matchesContents(bundle.root))
    }

    @Test
    fun modifiedImageBytesAreCorrupt() = bundleTest { bundle ->
        val image = File(bundle.root, "images/cover.png")
        val size = image.length()
        assertTrue(size > 0L)
        // 保持长度不变、只改内容：只有逐文件 SHA 才抓得住这种损坏。
        val tampered = ByteArray(size.toInt()) { 0x7F.toByte() }
        image.writeBytes(tampered)
        assertEquals(size, image.length())

        assertEquals(HtmlBundleIntegrity.CORRUPT, HtmlBundleManifest.classifyContents(bundle.root))
    }

    @Test
    fun missingEntryIsCorrupt() = bundleTest { bundle ->
        assertTrue(bundle.entryFile.delete())

        assertEquals(HtmlBundleIntegrity.CORRUPT, HtmlBundleManifest.classifyContents(bundle.root))
        assertFalse(HtmlBundleManifest.matchesContents(bundle.root))
    }

    @Test
    fun extraFileIsCorrupt() = bundleTest { bundle ->
        File(bundle.root, "extra.html").writeText("<html><body>extra</body></html>")

        assertEquals(HtmlBundleIntegrity.CORRUPT, HtmlBundleManifest.classifyContents(bundle.root))
    }

    @Test
    fun nestedImageDeletedIsCorrupt() = bundleTest { bundle ->
        // 删掉整层子目录（不是单个文件）同样必须是确定性失败。
        val images = File(bundle.root, "images")
        assertTrue(images.deleteRecursively())

        assertEquals(HtmlBundleIntegrity.CORRUPT, HtmlBundleManifest.classifyContents(bundle.root))
    }

    @Test
    fun damagedManifestIsUnknown() = bundleTest { bundle ->
        File(bundle.root, HtmlBundleManifest.FILE_NAME).writeText("garbage=1")

        assertEquals(HtmlBundleIntegrity.UNKNOWN, HtmlBundleManifest.classifyContents(bundle.root))
        assertFalse(HtmlBundleManifest.matchesContents(bundle.root))
    }

    @Test
    fun truncatedManifestIsUnknown() = bundleTest { bundle ->
        // 只有 version，缺 entry/sourceTag/fingerprintTag：清单缺损属于「读不出来」，不能据此删数据。
        File(bundle.root, HtmlBundleManifest.FILE_NAME).writeText("version=1")

        assertEquals(HtmlBundleIntegrity.UNKNOWN, HtmlBundleManifest.classifyContents(bundle.root))
    }

    @Test
    fun badSourceTagIsUnknown() = bundleTest { bundle ->
        val marker = File(bundle.root, HtmlBundleManifest.FILE_NAME)
        val text = marker.readText().replace(Regex("(?m)^sourceTag=.*$"), "sourceTag=not-a-saf-tag")
        marker.writeText(text)

        assertEquals("清单本身仍可读，但 sourceTag 不合法属于不可判定", HtmlBundleIntegrity.UNKNOWN, HtmlBundleManifest.classifyContents(bundle.root))
    }

    @Test
    fun missingManifestIsUnknown() = bundleTest { bundle ->
        assertTrue(File(bundle.root, HtmlBundleManifest.FILE_NAME).delete())

        assertEquals(HtmlBundleIntegrity.UNKNOWN, HtmlBundleManifest.classifyContents(bundle.root))
        assertFalse(HtmlBundleManifest.matchesContents(bundle.root))
    }

    @Test
    fun missingRootIsUnknown() = bundleTest { bundle ->
        val missing = File(bundle.root.parentFile, "html-bundle-missing")
        assertEquals(HtmlBundleIntegrity.UNKNOWN, HtmlBundleManifest.classifyContents(missing))
        assertFalse(HtmlBundleManifest.matchesContents(missing))
    }

    @Test
    fun plainFileRootIsUnknown() = bundleTest { bundle ->
        val file = File(bundle.root.parentFile, "not-a-directory.html")
        file.writeText("<html></html>")

        assertEquals(HtmlBundleIntegrity.UNKNOWN, HtmlBundleManifest.classifyContents(file))
    }

    // ---------------------------------------------------------------- helpers

    private fun bundleTest(block: suspend (HtmlTreeBundle) -> Unit) {
        val library = Files.createTempDirectory("pb-html-integrity-test-").toFile()
        try {
            runBlocking {
                block(copyBundle(library))
            }
        } finally {
            library.deleteRecursively()
        }
    }

    /** 用真实 copyHtmlTree 造一个含 index.html + images/cover.png 的官网格式 bundle。 */
    private suspend fun copyBundle(library: File): HtmlTreeBundle {
        val html = "<html><body><img src=\"images/cover.png\"></body></html>"
        val htmlBytes = html.toByteArray(Charsets.UTF_8)
        val pngBytes = ByteArray(32) { (it + 1).toByte() }
        val entry = HtmlTreeEntry(
            documentId = "entry",
            name = "index.html",
            isDirectory = false,
            sizeBytes = htmlBytes.size.toLong(),
        )
        val images = HtmlTreeEntry(documentId = "images", name = "images", isDirectory = true)
        val cover = HtmlTreeEntry(
            documentId = "cover",
            name = "cover.png",
            isDirectory = false,
            sizeBytes = pngBytes.size.toLong(),
        )
        val source = object : HtmlTreeSource {
            override val rootId: String = "root"

            override fun children(documentId: String): List<HtmlTreeEntry> = when (documentId) {
                "root" -> listOf(entry, images)
                "images" -> listOf(cover)
                else -> emptyList()
            }

            override fun open(documentId: String): InputStream = ByteArrayInputStream(
                when (documentId) {
                    "entry" -> htmlBytes
                    "cover" -> pngBytes
                    else -> throw IOException("missing fake content")
                },
            )
        }
        return copyHtmlTree(
            source = source,
            entry = entry,
            libraryDir = library,
            sourceTag = htmlTreeSourceTag("content://test/tree", "entry"),
        )
    }
}

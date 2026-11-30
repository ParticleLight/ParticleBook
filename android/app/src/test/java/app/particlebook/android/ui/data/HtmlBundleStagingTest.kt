package app.particlebook.android.ui.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * task-96/F4：staging 的进程所有权与冷启清扫回归。
 *
 * 核心不变量：本进程 token 的 staging 在任何时刻都不被清扫；外来 token 与老格式必被清；
 * 名字解析不出、非目录、符号链接、正式发布包一律保留。并发 sweep 只删一次。
 *
 * 真符号链接（建链接 + 链接目标不被连带删除）无法在无特权的 JVM 上构造，改由 Android identity
 * 用例覆盖；本文件只断言与之等价的删除语义：[deleteHtmlBundleTree] 用 NOFOLLOW 语义删除，
 * 靠 `Files.walkFileTree` 的默认行为而不是靠跳过断言。
 * 另外顺带覆盖复制上限的中文文案（只改文案不改限额，避免动尚未交接的测试文件）。
 */
class HtmlBundleStagingTest {

    @Test
    fun stagingNameCarriesProcessTokenAndBundleId() {
        val library = tempLibrary()
        try {
            val bundleId = UUID.randomUUID().toString()
            val staging = HtmlBundleStaging.newStagingDirectory(library, bundleId)
            assertTrue(staging.name.startsWith(HtmlBundleStaging.PREFIX))
            assertTrue(staging.name.endsWith(HtmlBundleStaging.SUFFIX))
            assertEquals(HtmlBundleStaging.processToken, HtmlBundleStaging.ownerTokenOf(staging.name))
            assertEquals(bundleId, HtmlBundleStaging.bundleIdOf(staging.name))
            assertTrue(HtmlBundleStaging.isStagingName(staging.name))
            assertEquals(
                "html-bundle-" + bundleId,
                HtmlBundleStaging.publishedDirectoryName(bundleId),
            )
            // 正式包名与老格式都不是本方案的 staging 名。
            assertFalse(HtmlBundleStaging.isStagingName(HtmlBundleStaging.publishedDirectoryName(bundleId)))
            assertFalse(HtmlBundleStaging.isStagingName(legacyName(HtmlBundleStaging.SUFFIX)))
            assertFalse(HtmlBundleStaging.isStagingName(HtmlBundleStaging.PREFIX + HtmlBundleStaging.SUFFIX))
        } finally {
            library.deleteRecursively()
        }
    }

    @Test
    fun sweepRemovesForeignTokenAndLegacyButKeepsCurrentAndPublished() {
        val library = tempLibrary()
        try {
            val current = stagingDir(library, HtmlBundleStaging.processToken)
            val foreign = stagingDir(library, UUID.randomUUID().toString())
            val legacy = legacyStagingDir(library)
            val published = publishedDir(library)
            publishedDir(library)

            val deleted = HtmlBundleStaging.sweepStaleHtmlStaging(library)

            assertEquals(listOf(foreign.name, legacy.name).sorted(), deleted.map { it.name })
            assertFalse("外来进程的 staging 必须清掉", foreign.exists())
            assertFalse("老格式 staging 必须清掉", legacy.exists())
            assertTrue("本进程 staging 绝不能清", current.exists())
            assertTrue("本进程 staging 内容要保留", File(current, "index.html").isFile)
            assertTrue("正式包不能清", published.exists())
            assertTrue("正式包内容不能动", File(published, "index.html").isFile)
        } finally {
            library.deleteRecursively()
        }
    }

    @Test
    fun sweepKeepsUnparseableNamesAndPlainFiles() {
        val library = tempLibrary()
        try {
            val notAUuid = directory(library, HtmlBundleStaging.PREFIX + "notauuid" + HtmlBundleStaging.SUFFIX)
            val emptyBody = directory(library, HtmlBundleStaging.PREFIX + HtmlBundleStaging.SUFFIX)
            val uuidWithoutId = directory(
                library,
                HtmlBundleStaging.PREFIX + UUID.randomUUID().toString() + "-notauuid" + HtmlBundleStaging.SUFFIX,
            )
            val idWithoutUuid = directory(
                library,
                HtmlBundleStaging.PREFIX + "notauuid-" + UUID.randomUUID().toString() + HtmlBundleStaging.SUFFIX,
            )
            // 名字完全合法但它是普通文件：非目录一律保留（不做递归删除）。
            val plainFile = File(
                library,
                HtmlBundleStaging.PREFIX + UUID.randomUUID().toString() + "-" +
                    UUID.randomUUID().toString() + HtmlBundleStaging.SUFFIX,
            ).apply { writeText("not a staging directory") }

            val deleted = HtmlBundleStaging.sweepStaleHtmlStaging(library)

            assertTrue("解析不出的名字/普通文件不能删：" + deleted.map { it.name }, deleted.isEmpty())
            listOf(notAUuid, emptyBody, uuidWithoutId, idWithoutUuid).forEach {
                assertTrue(it.name + " 必须保留", it.isDirectory)
            }
            assertTrue(plainFile.isFile)
        } finally {
            library.deleteRecursively()
        }
    }

    @Test
    fun deleteHtmlBundleTreeRemovesNestedContentAndIsIdempotent() {
        val library = tempLibrary()
        try {
            val tree = directory(library, HtmlBundleStaging.publishedDirectoryName(UUID.randomUUID().toString()))
            val nested = directory(tree, "images")
            // java.io.File 没有三参构造：先建目录再拼文件名，保持三层嵌套语义。
            val raw = directory(nested, "raw")
            File(tree, "index.html").writeText("<html><body>tree</body></html>")
            File(nested, "cover.png").writeText("png")
            File(raw, "note.txt").writeText("note")

            assertTrue("整棵树必须删掉", deleteHtmlBundleTree(tree))
            assertFalse(tree.exists())
            assertTrue("兄弟目录不能被牵连", library.isDirectory)
            assertTrue("重复删除仍算成功（清扫幂等）", deleteHtmlBundleTree(tree))
            assertTrue("本就不存在也算已清理", deleteHtmlBundleTree(File(library, "missing")))
            val plain = File(library, "plain.txt").apply { writeText("x") }
            assertTrue(deleteHtmlBundleTree(plain))
            assertFalse(plain.exists())
        } finally {
            library.deleteRecursively()
        }
    }

    /**
     * 解析必须严格：中间隔符只能是 '-'，两段统一归一化成小写；当前 token 比较忽略大小写。
     * 语义一旦放宽，「别的名字」就可能被当成 staging 删掉，所以这条是删除安全的下界。
     */
    @Test
    fun stagingNameRequiresDashAndNormalizesCase() {
        val token = HtmlBundleStaging.processToken
        val id = UUID.randomUUID().toString()
        val proper = HtmlBundleStaging.PREFIX + token + "-" + id + HtmlBundleStaging.SUFFIX
        assertTrue(HtmlBundleStaging.isStagingName(proper))

        val wrongSeparator = HtmlBundleStaging.PREFIX + token + "_" + id + HtmlBundleStaging.SUFFIX
        assertFalse("分隔符必须是 '-'", HtmlBundleStaging.isStagingName(wrongSeparator))
        assertNull(HtmlBundleStaging.bundleIdOf(wrongSeparator))
        assertNull(HtmlBundleStaging.ownerTokenOf(wrongSeparator))

        val upper = HtmlBundleStaging.PREFIX + token.uppercase(Locale.US) + "-" +
            id.uppercase(Locale.US) + HtmlBundleStaging.SUFFIX
        assertEquals(token, HtmlBundleStaging.ownerTokenOf(upper))
        assertEquals(id, HtmlBundleStaging.bundleIdOf(upper))

        val library = tempLibrary()
        try {
            val current = directory(library, upper)
            val deleted = HtmlBundleStaging.sweepStaleHtmlStaging(library)
            assertTrue("本进程 token 的大写形式也必须保留：" + deleted.map { it.name }, deleted.isEmpty())
            assertTrue(current.isDirectory)
        } finally {
            library.deleteRecursively()
        }
    }

    @Test
    fun sweepIsIdempotentAndToleratesMissingLibrary() {
        val library = tempLibrary()
        try {
            val foreign = stagingDir(library, UUID.randomUUID().toString())
            assertEquals(listOf(foreign.name), HtmlBundleStaging.sweepStaleHtmlStaging(library).map { it.name })
            assertTrue("第二次必须无事可做", HtmlBundleStaging.sweepStaleHtmlStaging(library).isEmpty())
            assertTrue(
                "目录不存在时不能抛异常",
                HtmlBundleStaging.sweepStaleHtmlStaging(File(library, "missing")).isEmpty(),
            )
        } finally {
            library.deleteRecursively()
        }
    }

    @Test
    fun concurrentSweepsAreIdempotentAndNeverMissStaging() {
        val library = tempLibrary()
        try {
            val dirs = (0 until 8).map { stagingDir(library, UUID.randomUUID().toString()) }
            val start = CountDownLatch(1)
            val removed: MutableList<String> = Collections.synchronizedList(ArrayList<String>())
            val threads = (0 until 2).map {
                Thread {
                    start.await()
                    HtmlBundleStaging.sweepStaleHtmlStaging(library).forEach { dir -> removed.add(dir.name) }
                }
            }
            threads.forEach { it.start() }
            start.countDown()
            threads.forEach { it.join(10_000) }

            assertTrue("并发 sweep 不能漏删", dirs.none { it.exists() })
            // deleteHtmlBundleTree 对「已不存在」也返回 true，所以两个 sweep 可能都报告同一路径：
            // 返回值只用于日志，这里只断言覆盖完整、没有多删到别的名字。
            assertEquals(dirs.map { it.name }.toSet(), removed.toSet())
            assertTrue("重复报告是允许的，但不会漏项", removed.size >= dirs.size)
        } finally {
            library.deleteRecursively()
        }
    }

    /**
     * F4 的核心回归：真实 copy 正在写 staging（源 open 被闸门挡住）时执行扫地，
     * 本进程 token 的 staging 必须存活，外来 staging 必须被清，copy 之后正常发布。
     */
    @Test
    fun copySurvivesSweepWhileSourceIsBlocked() {
        val library = tempLibrary()
        val html = "<html><body>gate</body></html>"
        val htmlBytes = html.toByteArray(Charsets.UTF_8)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = object : HtmlTreeSource {
            override val rootId: String = "root"
            override fun children(documentId: String): List<HtmlTreeEntry> =
                if (documentId == rootId) {
                    listOf(
                        HtmlTreeEntry(
                            documentId = "entry",
                            name = "index.html",
                            isDirectory = false,
                            sizeBytes = htmlBytes.size.toLong(),
                        ),
                    )
                } else {
                    emptyList()
                }

            override fun open(documentId: String): InputStream {
                entered.countDown()
                if (!release.await(10, TimeUnit.SECONDS)) throw IOException("test gate timeout")
                return ByteArrayInputStream(htmlBytes)
            }
        }
        var bundle: HtmlTreeBundle? = null
        var failure: Throwable? = null
        val worker = Thread {
            try {
                bundle = runBlocking {
                    copyHtmlTree(
                        source = source,
                        entry = source.children("root").first(),
                        libraryDir = library,
                        sourceTag = htmlTreeSourceTag("content://test/tree", "entry"),
                    )
                }
            } catch (error: Throwable) {
                failure = error
            }
        }
        try {
            val foreign = stagingDir(library, UUID.randomUUID().toString())
            worker.start()
            assertTrue("copy 没走到 source.open", entered.await(10, TimeUnit.SECONDS))

            // 注意：外来 staging 也满足 isStagingName，必须按 owner token 过滤才能数本进程的。
            val live = library.listFiles().orEmpty().filter {
                HtmlBundleStaging.ownerTokenOf(it.name) == HtmlBundleStaging.processToken
            }
            assertEquals("闸门期间应恰好有一个本进程 staging", 1, live.size)
            assertEquals(HtmlBundleStaging.processToken, HtmlBundleStaging.ownerTokenOf(live.first().name))

            val deleted = HtmlBundleStaging.sweepStaleHtmlStaging(library)

            assertEquals(listOf(foreign.name), deleted.map { it.name })
            assertFalse("外来 staging 必须清掉", foreign.exists())
            assertTrue("在途 copy 的 staging 不能被清", live.first().exists())
        } finally {
            release.countDown()
            worker.join(10_000)
        }
        failure?.let { throw AssertionError("copy 失败", it) }
        val published = bundle ?: throw AssertionError("copy 没有返回 bundle")
        assertTrue(published.entryFile.isFile)
        assertEquals(html, published.entryFile.readText())
        assertNoStaging(library)
        library.deleteRecursively()
    }

    @Test
    fun copyLimitFailuresUseReadableMessagesWithActualLimits() = runBlocking {
        val library = tempLibrary()
        try {
            val html = "<html><body>limit</body></html>"
            val bytes = html.toByteArray(Charsets.UTF_8)
            val entry = fileEntry("entry", "index.html", bytes.size.toLong())
            val second = fileEntry("second", "second.html", bytes.size.toLong())
            val third = fileEntry("third", "third.html", bytes.size.toLong())
            val threeFiles = MapSource(
                nodes = mapOf("root" to listOf(entry, second, third)),
                contents = mapOf("entry" to bytes, "second" to bytes, "third" to bytes),
            )
            val entriesMessage = expectIOExceptionMessage {
                copyHtmlTree(
                    source = threeFiles,
                    entry = entry,
                    libraryDir = library,
                    sourceTag = htmlTreeSourceTag("content://test/tree", "entry"),
                    limits = HtmlImportLimits(maxEntries = 2),
                )
            }
            assertEquals(htmlImportEntryLimitMessage(2), entriesMessage)
            assertTrue(entriesMessage.contains("2 项"))
            assertFalse("文案不能暴露内部变量名", entriesMessage.contains("max"))

            val sub = HtmlTreeEntry("sub", "sub", isDirectory = true)
            val inner = fileEntry("inner", "inner.html", bytes.size.toLong())
            val deep = MapSource(
                nodes = mapOf("root" to listOf(entry, sub), "sub" to listOf(inner)),
                contents = mapOf("entry" to bytes, "inner" to bytes),
            )
            val depthMessage = expectIOExceptionMessage {
                copyHtmlTree(
                    source = deep,
                    entry = entry,
                    libraryDir = library,
                    sourceTag = htmlTreeSourceTag("content://test/tree", "entry"),
                    limits = HtmlImportLimits(maxDepth = 1),
                )
            }
            assertEquals(htmlImportDepthLimitMessage(1), depthMessage)
            assertTrue(depthMessage.contains("1 层"))
            assertFalse(depthMessage.contains("max"))

            val bytesMessage = expectIOExceptionMessage {
                copyHtmlTree(
                    source = MapSource(
                        nodes = mapOf("root" to listOf(entry)),
                        contents = mapOf("entry" to bytes),
                    ),
                    entry = entry,
                    libraryDir = library,
                    sourceTag = htmlTreeSourceTag("content://test/tree", "entry"),
                    limits = HtmlImportLimits(maxTotalBytes = 15L),
                )
            }
            assertEquals(htmlImportByteLimitMessage(15L), bytesMessage)
            assertTrue(bytesMessage.contains("15 字节"))
            assertFalse("自定义额度不能显示成默认 64MiB", bytesMessage.contains("64"))
            assertNoStaging(library)
        } finally {
            library.deleteRecursively()
        }
    }

    /**
     * 发布配额只许收紧：放宽会造出 classifyContents 必然判 CORRUPT 的包，
     * 那些包又会被释放/隔离路径当成坏文件，等于丢书。
     */
    @Test
    fun copyRejectsLimitsWiderThanLibraryPolicy() {
        val library = tempLibrary()
        try {
            val html = "<html><body>policy</body></html>"
            val bytes = html.toByteArray(Charsets.UTF_8)
            val entry = fileEntry("entry", "index.html", bytes.size.toLong())
            val source = MapSource(
                nodes = mapOf("root" to listOf(entry)),
                contents = mapOf("entry" to bytes),
            )
            val policy = HtmlImportLimits()
            val wider = listOf(
                HtmlImportLimits(maxEntries = policy.maxEntries + 1),
                HtmlImportLimits(maxDepth = policy.maxDepth + 1),
                HtmlImportLimits(maxTotalBytes = policy.maxTotalBytes + 1L),
            )
            for (limits in wider) {
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking {
                        copyHtmlTree(
                            source = source,
                            entry = entry,
                            libraryDir = library,
                            sourceTag = htmlTreeSourceTag("content://test/tree", "entry"),
                            limits = limits,
                        )
                    }
                }
            }
            assertNoStaging(library)
        } finally {
            library.deleteRecursively()
        }
    }

    @Test
    fun formatByteLimitShowsConfiguredQuota() {
        assertEquals("64 MiB", formatByteLimit(64L * 1024L * 1024L))
        assertEquals("100 MiB", formatByteLimit(100L * 1024L * 1024L))
        assertEquals("1536 KiB", formatByteLimit(1536L * 1024L))
        assertEquals("15 字节", formatByteLimit(15L))
        assertEquals("0 字节", formatByteLimit(0L))
    }

    // ---------------------------------------------------------------- helpers

    private fun tempLibrary(): File = Files.createTempDirectory("pb-html-staging-test-").toFile()

    private fun legacyName(suffix: String): String = HtmlBundleStaging.PREFIX + UUID.randomUUID().toString() + suffix

    private fun directory(library: File, name: String): File {
        val dir = File(library, name)
        assertTrue("cannot create " + name, dir.mkdirs())
        return dir
    }

    private fun stagingDir(library: File, token: String): File {
        val dir = File(
            library,
            HtmlBundleStaging.PREFIX + token + "-" + UUID.randomUUID().toString() + HtmlBundleStaging.SUFFIX,
        )
        assertTrue("cannot create " + dir.name, dir.mkdirs())
        File(dir, "index.html").writeText("<html><body>staging</body></html>")
        return dir
    }

    private fun legacyStagingDir(library: File): File {
        val dir = File(library, legacyName(HtmlBundleStaging.SUFFIX))
        assertTrue(dir.mkdirs())
        File(dir, "index.html").writeText("<html><body>legacy</body></html>")
        return dir
    }

    private fun publishedDir(library: File): File {
        val dir = File(library, HtmlBundleStaging.publishedDirectoryName(UUID.randomUUID().toString()))
        assertTrue(dir.mkdirs())
        File(dir, "index.html").writeText("<html><body>published</body></html>")
        return dir
    }

    private fun assertNoStaging(library: File) {
        val staging = library.listFiles().orEmpty().filter {
            it.name.startsWith(HtmlBundleStaging.PREFIX) && it.name.endsWith(HtmlBundleStaging.SUFFIX)
        }
        assertTrue("staging directories remain: " + staging.map { it.name }, staging.isEmpty())
    }

    private fun fileEntry(id: String, name: String, sizeBytes: Long): HtmlTreeEntry =
        HtmlTreeEntry(documentId = id, name = name, isDirectory = false, sizeBytes = sizeBytes)

    private suspend fun expectIOExceptionMessage(block: suspend () -> Unit): String {
        try {
            block()
        } catch (error: IOException) {
            return error.message.orEmpty()
        }
        throw AssertionError("expected IOException")
    }

    private class MapSource(
        private val nodes: Map<String, List<HtmlTreeEntry>>,
        private val contents: Map<String, ByteArray>,
    ) : HtmlTreeSource {
        override val rootId: String = "root"

        override fun children(documentId: String): List<HtmlTreeEntry> = nodes[documentId] ?: emptyList()

        override fun open(documentId: String): InputStream =
            ByteArrayInputStream(contents[documentId] ?: throw IOException("missing fake content"))
    }
}

package app.particlebook.android.ui.data

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.Arrays
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Real default-budget, chunk-cancellation ownership and independent digest regressions. */
class HtmlTreeBundleBoundaryTest {

    @Test(timeout = 60_000L)
    fun defaultMaxEntriesAcceptsExactly1024IncludingDirectories(): Unit = libraryTest { library ->
        val source = BoundarySource("root", entriesIncludingDirectory(1024))
        val bundle = copy(source, entry(), library)

        assertEquals(2, bundle.fileCount)
        assertEquals(ENTRY_BYTES.size.toLong(), bundle.totalBytes)
        assertTrue("assets/child.css should be copied", File(bundle.root, "assets/child.css").isFile)
        assertTrue("empty filler directory should be copied", File(bundle.root, "empty0").isDirectory)
        assertTrue(HtmlBundleManifest.matchesContents(bundle.root))
        assertNoStaging(library)
    }

    @Test(timeout = 60_000L)
    fun defaultMaxEntriesRejects1025IncludingDirectories(): Unit = libraryTest { library ->
        val source = BoundarySource("root", entriesIncludingDirectory(1025))

        expectIOException() { copy(source, entry(), library) }
        assertNoStaging(library)
        assertNoPublished(library)
    }

    @Test(timeout = 30_000L)
    fun rootChildrenOverDefaultLimitRejectedBeforeStaging(): Unit = libraryTest { library ->
        val root = ArrayList<HtmlTreeEntry>(1025)
        root += entry()
        repeat(1024) { index -> root += dir("d$index", "d$index") }
        val source = BoundarySource("root", mapOf<String, List<HtmlTreeEntry>>("root" to root))

        expectIOException() { copy(source, entry(), library) }
        assertNoStaging(library)
        assertNoPublished(library)
    }

    @Test(timeout = 30_000L)
    fun defaultMaxDepthAcceptsFileAtDepthEight(): Unit = libraryTest { library ->
        val (nodes, deepPath) = nestedNodes(7)
        val bundle = copy(BoundarySource("root", nodes), entry(), library)

        assertTrue("depth-8 file should be copied: " + deepPath, File(bundle.root, deepPath).isFile)
        assertEquals(2, bundle.fileCount)
        assertTrue(HtmlBundleManifest.matchesContents(bundle.root))
        assertNoStaging(library)
    }

    @Test(timeout = 30_000L)
    fun defaultMaxDepthRejectsFileAtDepthNine(): Unit = libraryTest { library ->
        val (nodes, _) = nestedNodes(8)

        expectIOException() { copy(BoundarySource("root", nodes), entry(), library) }
        assertNoStaging(library)
        assertNoPublished(library)
    }

    @Test(timeout = 180_000L)
    fun defaultMaxTotalBytesAcceptsExactly64MiBWithUnknownProviderSize(): Unit = libraryTest { library ->
        val blobBytes = LIMIT_64_MIB - ENTRY_BYTES.size.toLong()
        val blobStream = GeneratedInputStream(blobBytes)
        val source = largeSource(blobStream)
        val blob = source.children("assets").single()

        assertTrue("provider size hint must be 0 (unknown)", blob.sizeBytes == 0L)
        val bundle = copy(source, entry(), library)

        assertEquals(LIMIT_64_MIB, bundle.totalBytes)
        assertEquals(2, bundle.fileCount)
        assertEquals(blobBytes, File(bundle.root, "assets/blob.bin").length())
        assertEquals(blobBytes, blobStream.bytesRead)
        assertTrue(HtmlBundleManifest.matchesContents(bundle.root))
        assertNoStaging(library)
    }

    @Test(timeout = 180_000L)
    fun defaultMaxTotalBytesRejects64MiBPlusOneWithUnknownProviderSize(): Unit = libraryTest { library ->
        val blobBytes = LIMIT_64_MIB - ENTRY_BYTES.size.toLong() + 1L
        val blobStream = GeneratedInputStream(blobBytes)
        val source = largeSource(blobStream)

        assertTrue("provider size hint must be 0 (unknown)", source.children("assets").single().sizeBytes == 0L)
        expectIOException() { copy(source, entry(), library) }
        assertNoStaging(library)
        assertNoPublished(library)
    }

    @Test(timeout = 60_000L)
    fun cancellationDuringChunkReadCleansOnlyOwnStage(): Unit = libraryTest { library ->
        val entry = entry()
        val blocking = BlockingInputStream(256L * 1024L)
        val source = BoundarySource(
            rootId = "root",
            nodes = mapOf<String, List<HtmlTreeEntry>>(
                "root" to listOf(entry, HtmlTreeEntry("big", "big.bin", false, 0L)),
            ),
            openers = mapOf<String, () -> InputStream>(
                "entry" to { ByteArrayInputStream(ENTRY_BYTES) },
                "big" to { blocking },
            ),
        )

        val deferred = async(Dispatchers.Default) { copy(source, entry, library) }
        try {
            assertTrue(
                "copy did not block inside the chunked read",
                blocking.enteredBlockingRead.await(10, TimeUnit.SECONDS),
            )

            val ownStages = stagingDirs(library)
            assertEquals("expected exactly one own staging directory", 1L, ownStages.size.toLong())
            val ownStage = ownStages.single()

            val existingFinal = File(library, "html-bundle-existing").apply {
                assertTrue("cannot create pre-existing final", mkdirs())
                File(this, "keep.txt").writeText("keep")
            }
            val fakeOther = File(library, ".html-bundle-other.tmp").apply {
                assertTrue("cannot create fake-other stage", mkdirs())
                File(this, "keep.txt").writeText("keep")
            }

            deferred.cancel()
            blocking.release.countDown()
            withTimeout(15_000L) { deferred.join() }

            val error = try {
                deferred.await()
                null
            } catch (throwable: Throwable) {
                throwable
            }
            assertTrue("expected CancellationException, got " + error, error is CancellationException)

            assertFalse("own staging directory must be removed", ownStage.exists())
            assertEquals("keep", File(existingFinal, "keep.txt").readText())
            assertEquals("keep", File(fakeOther, "keep.txt").readText())
            assertTrue("input stream must be closed after cancellation", blocking.closed)

            assertEquals(
                "only the pre-existing final may remain",
                setOf(existingFinal.name),
                publishedDirs(library).map { it.name }.toSet(),
            )
            assertEquals(
                "only the fake-other staging directory may remain",
                setOf(fakeOther.name),
                stagingDirs(library).map { it.name }.toSet(),
            )
        } finally {
            blocking.release.countDown()
            deferred.cancel()
        }
    }

    @Test(timeout = 30_000L)
    fun knownAnswerFingerprintDoesNotDoubleHash(): Unit = libraryTest { library ->
        val css = HtmlTreeEntry("css", "style.css", false, CSS_BYTES.size.toLong())
        val source = BoundarySource(
            rootId = "root",
            nodes = mapOf<String, List<HtmlTreeEntry>>("root" to listOf(entry(), css)),
            openers = mapOf<String, () -> InputStream>(
                "entry" to { ByteArrayInputStream(ENTRY_BYTES) },
                "css" to { ByteArrayInputStream(CSS_BYTES) },
            ),
        )

        val bundle = copy(source, entry(), library)

        // Independently computed from length-prefixed paths, 64-bit lengths and single SHA-256 file digests.
        assertEquals(
            "fp:31-f502a5a3b7ab2fa79117b8e72b2ed8a1dd32ca9334d154cf6d3068a449ab7521",
            bundle.metadata.fingerprintTag,
        )
        assertEquals(31L, bundle.totalBytes)
        assertEquals(2, bundle.fileCount)
        assertTrue(HtmlBundleManifest.matchesContents(bundle.root))
        assertNoStaging(library)
    }

    @Test(timeout = 30_000L)
    fun cancelWhileProviderQueryBlocksStopsBeforeAnyStaging(): Unit = libraryTest { library ->
        val entry = entry()
        val source = BlockingChildrenSource(listOf(entry), ENTRY_BYTES)
        val controller = HtmlTreeCancellationController()
        val deferred = async(Dispatchers.Default) { copy(source, entry, library, controller) }
        try {
            assertTrue("query never blocked", source.enteredQuery.await(10, TimeUnit.SECONDS))
            assertFalse("signal must stay live while the query is healthy", controller.isCancelled)
            assertNoStaging(library)

            controller.cancel()
            source.releaseQuery.countDown()
            withTimeout(15_000L) { deferred.join() }

            val error = try {
                deferred.await()
                null
            } catch (throwable: Throwable) {
                throwable
            }
            assertTrue("expected CancellationException, got " + error, error is CancellationException)
            assertNoStaging(library)
            assertNoPublished(library)
        } finally {
            source.releaseQuery.countDown()
            deferred.cancel()
        }
    }

    @Test(timeout = 30_000L)
    fun coroutineCancellationCancelsInjectedSignalAndClosesStream(): Unit = libraryTest { library ->
        val entry = entry()
        val source = GatedOpenSource(listOf(entry), ENTRY_BYTES)
        val controller = HtmlTreeCancellationController()
        val deferred = async(Dispatchers.Default) { copy(source, entry, library, controller) }
        try {
            assertTrue("open never blocked", source.enteredOpen.await(10, TimeUnit.SECONDS))
            assertFalse("signal must stay live while the open is healthy", controller.isCancelled)

            deferred.cancel()
            assertTrue(
                "job cancellation must forward to the injected signal",
                awaitCancelled(controller, 5_000L),
            )

            source.releaseOpen.countDown()
            withTimeout(15_000L) { deferred.join() }

            val error = try {
                deferred.await()
                null
            } catch (throwable: Throwable) {
                throwable
            }
            assertTrue("expected CancellationException, got " + error, error is CancellationException)
            assertTrue("stream opened after cancel must be closed", source.streamClosed)
            assertNoStaging(library)
            assertNoPublished(library)
        } finally {
            source.releaseOpen.countDown()
            deferred.cancel()
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun libraryTest(block: suspend CoroutineScope.(File) -> Unit) {
        val library = Files.createTempDirectory("pb-html-boundary-").toFile()
        try {
            runBlocking { block(library) }
        } finally {
            library.deleteRecursively()
        }
    }

    private suspend fun copy(
        source: HtmlTreeSource,
        entry: HtmlTreeEntry,
        library: File,
        cancellation: HtmlTreeCancellationSignal = HtmlTreeCancellationSignal.NONE,
    ): HtmlTreeBundle = copyHtmlTree(
        source = source,
        entry = entry,
        libraryDir = library,
        sourceTag = htmlTreeSourceTag("content://test/tree", entry.documentId),
        cancellation = cancellation,
    )

    private fun entry(): HtmlTreeEntry = HtmlTreeEntry(
        documentId = "entry",
        name = "index.html",
        isDirectory = false,
        sizeBytes = ENTRY_BYTES.size.toLong(),
    )

    private fun dir(id: String, name: String): HtmlTreeEntry = HtmlTreeEntry(
        documentId = id,
        name = name,
        isDirectory = true,
    )

    /**
     * 总项数包含 entry、assets 目录、[totalEntries - 3] 个空目录，以及 assets 下的一个文件。
     * 1024 时 root 直接子项为 1023；1025 时 root 直接子项为 1024，由 walker 在 assets
     * 的子项处触发第 1025 项。若目录不计数，1025 会错误地通过。
     */
    private fun entriesIncludingDirectory(totalEntries: Int): Map<String, List<HtmlTreeEntry>> {
        require(totalEntries >= 3) { "totalEntries must be at least 3" }
        val root = ArrayList<HtmlTreeEntry>(totalEntries)
        root += entry()
        root += dir("assets", "assets")
        repeat(totalEntries - 3) { index ->
            root += dir("empty$index", "empty$index")
        }
        val nodes = LinkedHashMap<String, List<HtmlTreeEntry>>()
        nodes["root"] = root
        nodes["assets"] = listOf(HtmlTreeEntry("child", "child.css", false, 0L))
        return nodes
    }

    /** dirCount 个目录链；文件位于最后一个目录下，因此文件深度 = dirCount + 1。 */
    private fun nestedNodes(dirCount: Int): Pair<Map<String, List<HtmlTreeEntry>>, String> {
        require(dirCount >= 1) { "dirCount must be positive" }
        val nodes = LinkedHashMap<String, List<HtmlTreeEntry>>()
        nodes["root"] = listOf(entry(), dir("d1", "d1"))
        for (index in 1..dirCount) {
            val children = ArrayList<HtmlTreeEntry>(1)
            if (index < dirCount) {
                val nextName = "d" + (index + 1)
                children += dir(nextName, nextName)
            } else {
                children += HtmlTreeEntry("deep", "deep.css", false, 0L)
            }
            nodes["d$index"] = children
        }
        val path = (1..dirCount).joinToString("/") { "d$it" } + "/deep.css"
        return nodes to path
    }

    private fun largeSource(blobStream: InputStream): BoundarySource {
        val nodes = LinkedHashMap<String, List<HtmlTreeEntry>>()
        nodes["root"] = listOf(entry(), dir("assets", "assets"))
        nodes["assets"] = listOf(HtmlTreeEntry("blob", "blob.bin", false, 0L))
        return BoundarySource(
            rootId = "root",
            nodes = nodes,
            openers = mapOf<String, () -> InputStream>(
                "entry" to { ByteArrayInputStream(ENTRY_BYTES) },
                "blob" to { blobStream },
            ),
        )
    }

    private suspend fun expectIOException(block: suspend () -> Unit) {
        try {
            block()
            fail("expected IOException")
        } catch (expected: IOException) {
            // The observable boundary is failure and complete rollback, independent of UI wording.
        }
    }

    private fun stagingDirs(library: File): List<File> =
        library.listFiles().orEmpty().filter {
            it.isDirectory && it.name.startsWith(".html-bundle-") && it.name.endsWith(".tmp")
        }

    private fun publishedDirs(library: File): List<File> =
        library.listFiles().orEmpty().filter {
            it.isDirectory && it.name.startsWith("html-bundle-") && !it.name.endsWith(".tmp")
        }

    private fun assertNoStaging(library: File) {
        val stages = stagingDirs(library)
        assertTrue("staging directories remain: " + stages.map { it.name }, stages.isEmpty())
    }

    private fun assertNoPublished(library: File) {
        val published = publishedDirs(library)
        assertTrue("published bundles remain: " + published.map { it.name }, published.isEmpty())
    }

    private fun awaitCancelled(signal: HtmlTreeCancellationSignal, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (signal.isCancelled) return true
            Thread.sleep(5L)
        }
        return signal.isCancelled
    }

    /** children(root) 在 query 闸门上阻塞；用来证明「query 阶段可被动取消」。 */
    private class BlockingChildrenSource(
        private val rootChildren: List<HtmlTreeEntry>,
        private val entryBytes: ByteArray,
    ) : HtmlTreeSource {
        override val rootId: String = "root"
        val enteredQuery = CountDownLatch(1)
        val releaseQuery = CountDownLatch(1)

        override fun children(documentId: String): List<HtmlTreeEntry> {
            if (documentId == rootId) {
                enteredQuery.countDown()
                if (!releaseQuery.await(30, TimeUnit.SECONDS)) {
                    throw IOException("test release latch timed out")
                }
            }
            return if (documentId == rootId) rootChildren else emptyList()
        }

        override fun open(documentId: String): InputStream = ByteArrayInputStream(entryBytes)
    }

    /** open 在闸门上阻塞，返回的流记录是否被关闭；用来证明 open 后的补偿检查。 */
    private class GatedOpenSource(
        private val rootChildren: List<HtmlTreeEntry>,
        private val entryBytes: ByteArray,
    ) : HtmlTreeSource {
        override val rootId: String = "root"
        val enteredOpen = CountDownLatch(1)
        val releaseOpen = CountDownLatch(1)

        @Volatile
        var streamClosed: Boolean = false
            private set

        override fun children(documentId: String): List<HtmlTreeEntry> =
            if (documentId == rootId) rootChildren else emptyList()

        override fun open(documentId: String): InputStream {
            enteredOpen.countDown()
            if (!releaseOpen.await(30, TimeUnit.SECONDS)) {
                throw IOException("test release latch timed out")
            }
            val delegate = ByteArrayInputStream(entryBytes)
            return object : InputStream() {
                override fun read(): Int = delegate.read()

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    delegate.read(buffer, offset, length)

                override fun close() {
                    streamClosed = true
                    delegate.close()
                }
            }
        }
    }

    private class BoundarySource(
        override val rootId: String,
        private val nodes: Map<String, List<HtmlTreeEntry>>,
        private val openers: Map<String, () -> InputStream> = emptyMap(),
    ) : HtmlTreeSource {
        override fun children(documentId: String): List<HtmlTreeEntry> =
            nodes[documentId].orEmpty()

        override fun open(documentId: String): InputStream =
            openers[documentId]?.invoke() ?: ByteArrayInputStream(
                if (documentId == "entry") ENTRY_BYTES else ByteArray(0),
            )
    }

    /** 生成指定总字节数，只复用调用方传入的 64KiB 读缓冲，不分配大数组。 */
    private class GeneratedInputStream(private val total: Long) : InputStream() {
        private var remaining = total

        val bytesRead: Long
            get() = total - remaining

        override fun read(): Int {
            if (remaining <= 0L) return -1
            remaining -= 1L
            return 0x5A
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining <= 0L) return -1
            val count = minOf(length.toLong(), remaining).toInt()
            Arrays.fill(buffer, offset, offset + count, 0x5A.toByte())
            remaining -= count.toLong()
            return count
        }
    }

    /**
     * 第一次 read 返回 1024B，第二次 read 在 latch 上阻塞；测试据此确认取消发生在
     * 分块 read 期间，而不是 open/rename 边界。release 有 30s 超时，测试 finally 也会释放。
     */
    private class BlockingInputStream(private val total: Long) : InputStream() {
        private var remaining = total
        private var reads = 0
        private var blocking = false

        val enteredBlockingRead = CountDownLatch(1)
        val release = CountDownLatch(1)

        @Volatile
        var closed: Boolean = false
            private set

        override fun read(): Int {
            if (remaining <= 0L) return -1
            remaining -= 1L
            return 0x5A
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining <= 0L) return -1
            if (reads == 0) {
                reads = 1
                val count = minOf(length.toLong(), minOf(1024L, remaining)).toInt()
                Arrays.fill(buffer, offset, offset + count, 0x5A.toByte())
                remaining -= count.toLong()
                return count
            }
            if (!blocking) {
                blocking = true
                enteredBlockingRead.countDown()
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw IOException("test release latch timed out")
                }
            }
            if (remaining <= 0L) return -1
            val count = minOf(length.toLong(), remaining).toInt()
            Arrays.fill(buffer, offset, offset + count, 0x5A.toByte())
            remaining -= count.toLong()
            return count
        }

        override fun close() {
            closed = true
        }
    }
}

private val ENTRY_BYTES = "<html>PB</html>".toByteArray(Charsets.UTF_8)
private val CSS_BYTES = "body{color:#123}".toByteArray(Charsets.UTF_8)
private const val LIMIT_64_MIB = 64L * 1024L * 1024L

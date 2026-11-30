package app.particlebook.android.ui.data

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HtmlTreeBundleTest {

    @Test
    fun copiesWholeTreeAndWritesValidMarker() = libraryTest { library ->
        val html = "<html><body>PB</body></html>"
        val css = "body{color:#123}"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry, fileEntry("css", "style.css", css), dirEntry("images", "images"))),
            contents = mapOf(
                "entry" to html.toByteArray(Charsets.UTF_8),
                "css" to css.toByteArray(Charsets.UTF_8),
            ),
        )
        val bundle = copy(source, entry, library)

        assertTrue(bundle.root.isDirectory)
        assertTrue(bundle.entryFile.isFile)
        assertEquals(html, bundle.entryFile.readText())
        assertEquals("index.html", bundle.metadata.entryName)
        assertEquals(htmlTreeSourceTag("content://test/tree", "entry"), bundle.metadata.sourceTag)
        assertTrue(bundle.metadata.fingerprintTag.matches(Regex("^fp:[0-9]+-[0-9a-f]{64}$")))
        assertEquals(html.toByteArray(Charsets.UTF_8).size.toLong() + css.toByteArray(Charsets.UTF_8).size.toLong(), bundle.totalBytes)
        assertEquals(2, bundle.fileCount)
        assertTrue(File(bundle.root, "images").isDirectory)
        assertEquals("", File(bundle.root, "images").listFiles()?.joinToString { it.name }.orEmpty())
        assertTrue(HtmlBundleManifest.matchesContents(bundle.root))
        assertNotNull(HtmlBundleManifest.read(bundle.root))
        assertNoStaging(library)
    }

    @Test
    fun preservesSameNameImagesInDifferentDirectoriesAndOriginalBytes() = libraryTest { library ->
        val htmlBytes = "<html><body>bytes</body></html>".toByteArray(Charsets.UTF_8)
        val imageA = byteArrayOf(0.toByte(), 1.toByte(), 2.toByte(), 127.toByte(), 128.toByte())
        val imageB = byteArrayOf(255.toByte(), 0.toByte(), 9.toByte(), 8.toByte())
        val entry = HtmlTreeEntry(
            documentId = "entry",
            name = "index.html",
            isDirectory = false,
            sizeBytes = htmlBytes.size.toLong(),
        )
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf(
                "root" to listOf(entry, dirEntry("a", "a"), dirEntry("b", "b")),
                "a" to listOf(byteEntry("a1", "pic.png", imageA)),
                "b" to listOf(byteEntry("b1", "pic.png", imageB)),
            ),
            contents = mapOf(
                "entry" to htmlBytes,
                "a1" to imageA,
                "b1" to imageB,
            ),
        )
        val bundle = copy(source, entry, library)
        assertTrue(File(bundle.root, "a/pic.png").readBytes().contentEquals(imageA))
        assertTrue(File(bundle.root, "b/pic.png").readBytes().contentEquals(imageB))
        assertTrue(bundle.entryFile.readBytes().contentEquals(htmlBytes))
        assertEquals(3, bundle.fileCount)
        assertEquals((htmlBytes.size + imageA.size + imageB.size).toLong(), bundle.totalBytes)
        assertTrue(HtmlBundleManifest.matchesContents(bundle.root))
    }

    @Test
    fun rejectsExternalEntryBeforeCreatingStage() = libraryTest { library ->
        val html = "<html><body>external</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(fileEntry("other", "other.html", html))),
            contents = mapOf("other" to html.toByteArray(Charsets.UTF_8)),
        )
        expectIOException { copy(source, entry, library) }
        assertNoStaging(library)
    }

    @Test
    fun sourceOpenErrorCleansStaging() = libraryTest { library ->
        val html = "<html><body>error</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry)),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
            openError = IOException("source read failed"),
        )
        expectIOException { copy(source, entry, library) }
        assertNoStaging(library)
    }

    @Test
    fun sameTreeDifferentEntryNotSameFingerprint() = libraryTest { library ->
        val html = "<html><body>same</body></html>"
        val css = "body{color:#abc}"
        val a = fileEntry("a", "a.html", html)
        val b = fileEntry("b", "b.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(a, b, fileEntry("css", "style.css", css))),
            contents = mapOf(
                "a" to html.toByteArray(Charsets.UTF_8),
                "b" to html.toByteArray(Charsets.UTF_8),
                "css" to css.toByteArray(Charsets.UTF_8),
            ),
        )
        val bundleA = copy(source, a, library)
        val bundleB = copy(source, b, library)

        assertNotEquals(bundleA.root, bundleB.root)
        assertNotEquals(bundleA.metadata.fingerprintTag, bundleB.metadata.fingerprintTag)
        assertTrue(HtmlBundleManifest.matchesContents(bundleA.root))
        assertTrue(HtmlBundleManifest.matchesContents(bundleB.root))
        assertNoStaging(library)
    }

    @Test
    fun sameEntryRepeatedCopyHasStableFingerprint() = libraryTest { library ->
        val html = "<html><body>stable</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry)),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
        )
        val first = copy(source, entry, library)
        val second = copy(source, entry, library)
        assertEquals(first.metadata.fingerprintTag, second.metadata.fingerprintTag)
        assertTrue(HtmlBundleManifest.matchesContents(first.root))
        assertTrue(HtmlBundleManifest.matchesContents(second.root))
    }

    @Test
    fun rejectsDuplicateCaseInsensitivePath() = libraryTest { library ->
        val html = "<html><body>x</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf(
                "root" to listOf(
                    entry,
                    fileEntry("a", "A.png", "1"),
                    fileEntry("b", "a.png", "2"),
                ),
            ),
            contents = mapOf(
                "entry" to html.toByteArray(Charsets.UTF_8),
                "a" to "1".toByteArray(),
                "b" to "2".toByteArray(),
            ),
        )
        expectIOException { copy(source, entry, library) }
        assertNoStaging(library)
    }

    @Test
    fun rejectsDocumentIdCycle() = libraryTest { library ->
        val html = "<html><body>cycle</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf(
                "root" to listOf(entry, dirEntry("d", "sub")),
                "d" to listOf(dirEntry("d", "loop")),
            ),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
        )
        expectIOException { copy(source, entry, library) }
        assertNoStaging(library)
    }

    @Test
    fun rejectsBadEntryNameBeforeCreatingStage() = libraryTest { library ->
        val entry = fileEntry("entry", "../evil.html", "<html/>")
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry)),
            contents = mapOf("entry" to "<html/>".toByteArray()),
        )
        expectIOException { copy(source, entry, library) }
        assertNoStaging(library)
    }

    @Test
    fun rejectsSourceMarkerName() = libraryTest { library ->
        val html = "<html><body>marker</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf(
                "root" to listOf(
                    entry,
                    fileEntry("marker", HtmlBundleManifest.FILE_NAME, "bad"),
                ),
            ),
            contents = mapOf(
                "entry" to html.toByteArray(Charsets.UTF_8),
                "marker" to "bad".toByteArray(),
            ),
        )
        expectIOException { copy(source, entry, library) }
        assertNoStaging(library)
    }

    @Test
    fun maxEntriesCountsDirectoriesAsWellAsFiles() = libraryTest { library ->
        val html = "<html><body>limits</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf(
                "root" to listOf(entry, dirEntry("assets", "assets")),
                "assets" to listOf(fileEntry("x", "x.css", "x")),
            ),
            contents = mapOf(
                "entry" to html.toByteArray(Charsets.UTF_8),
                "x" to "x".toByteArray(),
            ),
        )
        expectIOException { copy(source, entry, library, HtmlImportLimits(maxEntries = 2)) }
        assertNoStaging(library)
    }

    @Test
    fun maxDepthRejectsNestedFile() = libraryTest { library ->
        val html = "<html><body>depth</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf(
                "root" to listOf(entry, dirEntry("assets", "assets")),
                "assets" to listOf(dirEntry("deep", "deep")),
            ),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
        )
        expectIOException { copy(source, entry, library, HtmlImportLimits(maxDepth = 1)) }
        assertNoStaging(library)
    }

    @Test
    fun maxTotalBytesUsesActualReadBytes() = libraryTest { library ->
        val html = "0123456789"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf(
                "root" to listOf(entry, fileEntry("image", "image.png", "x".repeat(20))),
            ),
            contents = mapOf(
                "entry" to html.toByteArray(Charsets.UTF_8),
                "image" to "x".repeat(20).toByteArray(Charsets.UTF_8),
            ),
        )
        expectIOException { copy(source, entry, library, HtmlImportLimits(maxTotalBytes = 15)) }
        assertNoStaging(library)
    }

    @Test
    fun publishCollisionKeepsExistingFinalAndRemovesOnlyStaging() = libraryTest { library ->
        val html = "<html><body>collision</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        var sentinelFinal: File? = null
        var callbackCount = 0
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry)),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
            onOpen = {
                if (callbackCount == 0) {
                    callbackCount = 1
                    val staging = library.listFiles()
                        ?.firstOrNull { HtmlBundleStaging.isStagingName(it.name) }
                    if (staging != null) {
                        val bundleId = HtmlBundleStaging.bundleIdOf(staging.name)
                        val finalDir = File(
                            library,
                            HtmlBundleStaging.publishedDirectoryName(bundleId!!),
                        )
                        if (finalDir.mkdirs()) {
                            File(finalDir, "sentinel.txt").writeText("keep")
                            sentinelFinal = finalDir
                        }
                    }
                }
            },
        )
        expectIOException { copy(source, entry, library) }
        val finalDir = sentinelFinal
        assertNotNull(finalDir)
        assertEquals("keep", File(finalDir!!, "sentinel.txt").readText())
        assertNoStaging(library)
    }

    @Test
    fun cancellationDuringCopyCleansStaging() = libraryTest { library ->
        val html = "<html><body>cancel</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry)),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
            openError = CancellationException("test cancellation"),
        )
        expectCancellation { copy(source, entry, library) }
        assertNoStaging(library)
    }

    @Test
    fun manifestReadDoesNotRequireEntryButMatchesDoes() = libraryTest { library ->
        val html = "<html><body>read</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry)),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
        )
        val bundle = copy(source, entry, library)
        assertNotNull(HtmlBundleManifest.read(bundle.root))
        assertTrue(HtmlBundleManifest.matchesContents(bundle.root))
        assertTrue(bundle.entryFile.delete())
        assertNotNull(HtmlBundleManifest.read(bundle.root))
        assertFalse(HtmlBundleManifest.matchesContents(bundle.root))
    }

    @Test
    fun matchesContentsDetectsMissingImage() = libraryTest { library ->
        val html = "<html><body><img src=\"images/a.png\"></body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf(
                "root" to listOf(entry, dirEntry("images", "images")),
                "images" to listOf(fileEntry("a", "a.png", "image")),
            ),
            contents = mapOf(
                "entry" to html.toByteArray(Charsets.UTF_8),
                "a" to "image".toByteArray(Charsets.UTF_8),
            ),
        )
        val bundle = copy(source, entry, library)
        assertTrue(HtmlBundleManifest.matchesContents(bundle.root))
        assertTrue(File(bundle.root, "images/a.png").delete())
        assertFalse(HtmlBundleManifest.matchesContents(bundle.root))
        assertNotNull(HtmlBundleManifest.read(bundle.root))
    }

    @Test
    fun matchesContentsDetectsExtraFile() = libraryTest { library ->
        val html = "<html><body>extra</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry)),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
        )
        val bundle = copy(source, entry, library)
        assertTrue(HtmlBundleManifest.matchesContents(bundle.root))
        File(bundle.root, "extra.txt").writeText("extra")
        assertFalse(HtmlBundleManifest.matchesContents(bundle.root))
    }

    @Test
    fun oversizedManifestIsRejectedBoundedly() = libraryTest { library ->
        val html = "<html><body>large marker</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry)),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
        )
        val bundle = copy(source, entry, library)
        File(bundle.root, HtmlBundleManifest.FILE_NAME).writeText("x".repeat(4097))
        assertNull(HtmlBundleManifest.read(bundle.root))
        assertFalse(HtmlBundleManifest.matchesContents(bundle.root))
    }

    @Test
    fun sourceTagIsStableAndEntrySpecific() {
        val a = htmlTreeSourceTag("content://test/tree", "a")
        val b = htmlTreeSourceTag("content://test/tree", "b")
        assertEquals(a, htmlTreeSourceTag("content://test/tree", "a"))
        assertNotEquals(a, b)
        assertTrue(a.matches(Regex("^saf-uri:[0-9a-f]{64}$")))
    }

    @Test
    fun cancelledSignalBeforeCopyNeverTouchesTheProvider() = libraryTest { library ->
        val html = "<html><body>cancel first</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        var childrenCalls = 0
        val controller = HtmlTreeCancellationController()
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry)),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
            onChildren = { childrenCalls += 1 },
        )
        controller.cancel()

        expectCancellation { copy(source, entry, library, cancellation = controller) }

        assertEquals("cancelled signal must not reach the provider", 0L, childrenCalls.toLong())
        assertNoStaging(library)
        assertNoPublished(library)
    }

    @Test
    fun cancelRightAfterStreamIsOpenedClosesItWithoutCopying() = libraryTest { library ->
        val html = "<html><body>cancel after open</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val controller = HtmlTreeCancellationController()
        val stream = TrackingInputStream(html.toByteArray(Charsets.UTF_8))
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry)),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
            onOpen = { controller.cancel() },
            openStream = { _, _ -> stream },
        )

        expectCancellation { copy(source, entry, library, cancellation = controller) }

        assertTrue("stream must be closed when cancellation lands after open", stream.closed)
        assertEquals("no byte may be copied after cancel", 0L, stream.bytesRead.toLong())
        assertNoStaging(library)
        assertNoPublished(library)
    }

    @Test
    fun cancelDuringReadStopsCopyAndRemovesStaging() = libraryTest { library ->
        val html = "<html><body>" + "x".repeat(70 * 1024) + "</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val controller = HtmlTreeCancellationController()
        val stream = CancellingInputStream(
            bytes = html.toByteArray(Charsets.UTF_8),
            controller = controller,
            cancelAfterReads = 1,
        )
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry)),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
            openStream = { _, _ -> stream },
        )

        expectCancellation { copy(source, entry, library, cancellation = controller) }

        assertTrue("copy must stop in the middle of the file", stream.bytesRead < html.length)
        assertTrue("stream must be closed after cancellation", stream.closed)
        assertNoStaging(library)
        assertNoPublished(library)
    }

    @Test
    fun normalCompletionKeepsSignalAndUnregistersListener() = libraryTest { library ->
        val html = "<html><body>no cancel</body></html>"
        val entry = fileEntry("entry", "index.html", html)
        val signal = RecordingSignal()
        val source = FakeSource(
            rootId = "root",
            nodes = mapOf("root" to listOf(entry)),
            contents = mapOf("entry" to html.toByteArray(Charsets.UTF_8)),
        )

        val bundle = copy(source, entry, library, cancellation = signal)

        assertTrue(HtmlBundleManifest.matchesContents(bundle.root))
        assertFalse("normal completion must not cancel the caller's signal", signal.isCancelled)
        assertEquals(
            "cancel listeners must be unregistered",
            0L,
            signal.registeredListeners.toLong(),
        )
        assertNoStaging(library)
        signal.cancelAll()
        assertTrue("published bundle must survive a late cancel", bundle.entryFile.isFile)
    }

    private fun libraryTest(block: suspend (File) -> Unit) {
        val library = Files.createTempDirectory("pb-html-tree-test-").toFile()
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
        limits: HtmlImportLimits = HtmlImportLimits(),
        cancellation: HtmlTreeCancellationSignal = HtmlTreeCancellationSignal.NONE,
    ): HtmlTreeBundle = copyHtmlTree(
        source = source,
        entry = entry,
        libraryDir = library,
        sourceTag = htmlTreeSourceTag("content://test/tree", entry.documentId),
        limits = limits,
        cancellation = cancellation,
    )

    private suspend fun expectIOException(block: suspend () -> Unit) {
        try {
            block()
            fail("expected IOException")
        } catch (error: IOException) {
            // expected
        }
    }

    private suspend fun expectCancellation(block: suspend () -> Unit) {
        try {
            block()
            fail("expected CancellationException")
        } catch (error: CancellationException) {
            // expected
        }
    }

    private fun assertNoStaging(library: File) {
        val staging = library.listFiles()
            ?.filter { it.name.startsWith(".html-bundle-") && it.name.endsWith(".tmp") }
            .orEmpty()
        assertTrue("staging directories remain: " + staging.map { it.name }, staging.isEmpty())
    }

    private fun assertNoPublished(library: File) {
        val published = library.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("html-bundle-") }
            .orEmpty()
        assertTrue("published bundles remain: " + published.map { it.name }, published.isEmpty())
    }

    private fun fileEntry(id: String, name: String, content: String): HtmlTreeEntry =
        HtmlTreeEntry(
            documentId = id,
            name = name,
            isDirectory = false,
            sizeBytes = content.toByteArray(Charsets.UTF_8).size.toLong(),
        )

    private fun byteEntry(id: String, name: String, content: ByteArray): HtmlTreeEntry =
        HtmlTreeEntry(
            documentId = id,
            name = name,
            isDirectory = false,
            sizeBytes = content.size.toLong(),
        )

    private fun dirEntry(id: String, name: String): HtmlTreeEntry =
        HtmlTreeEntry(documentId = id, name = name, isDirectory = true)

    private class FakeSource(
        override val rootId: String,
        private val nodes: Map<String, List<HtmlTreeEntry>>,
        private val contents: Map<String, ByteArray>,
        private val onChildren: ((String) -> Unit)? = null,
        private val onOpen: ((String) -> Unit)? = null,
        private val openError: Throwable? = null,
        private val openStream: ((String, ByteArray) -> InputStream)? = null,
    ) : HtmlTreeSource {
        override fun children(documentId: String): List<HtmlTreeEntry> {
            onChildren?.invoke(documentId)
            return nodes[documentId] ?: emptyList()
        }

        override fun open(documentId: String): InputStream {
            onOpen?.invoke(documentId)
            openError?.let { throw it }
            val bytes = contents[documentId] ?: throw IOException("missing fake content")
            return openStream?.invoke(documentId, bytes) ?: ByteArrayInputStream(bytes)
        }
    }

    /** 记录是否被关闭、读了多少字节，用来证明「流建立后立刻关闭、不复制任何字节」。 */
    private class TrackingInputStream(bytes: ByteArray) : InputStream() {
        private val delegate = ByteArrayInputStream(bytes)

        var closed: Boolean = false
            private set

        var bytesRead: Int = 0
            private set

        override fun read(): Int {
            val value = delegate.read()
            if (value >= 0) bytesRead += 1
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = delegate.read(buffer, offset, length)
            if (count > 0) bytesRead += count
            return count
        }

        override fun close() {
            closed = true
            delegate.close()
        }
    }

    /** 读到第 [cancelAfterReads] 次时主动取消信号，模拟「读取中途用户取消」。 */
    private class CancellingInputStream(
        bytes: ByteArray,
        private val controller: HtmlTreeCancellationController,
        private val cancelAfterReads: Int,
    ) : InputStream() {
        private val delegate = ByteArrayInputStream(bytes)
        private var reads = 0

        var closed: Boolean = false
            private set

        var bytesRead: Int = 0
            private set

        override fun read(): Int {
            val value = delegate.read()
            if (value >= 0) bytesRead += 1
            afterRead()
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = delegate.read(buffer, offset, length)
            if (count > 0) bytesRead += count
            afterRead()
            return count
        }

        override fun close() {
            closed = true
            delegate.close()
        }

        private fun afterRead() {
            reads += 1
            if (reads == cancelAfterReads) controller.cancel()
        }
    }

    /** 只记录监听器数量与取消状态，用来证明正常完成既不会取消信号也不会泄漏监听器。 */
    private class RecordingSignal : HtmlTreeCancellationSignal {
        private val listeners = LinkedHashSet<() -> Unit>()

        override var isCancelled: Boolean = false
            private set

        val registeredListeners: Int
            get() = synchronized(listeners) { listeners.size }

        override fun throwIfCancelled() {
            if (isCancelled) throw HtmlTreeImportCancelledException()
        }

        override fun onCancel(listener: () -> Unit): () -> Unit {
            if (isCancelled) {
                listener()
                return {}
            }
            synchronized(listeners) { listeners += listener }
            return { synchronized(listeners) { listeners -= listener } }
        }

        fun cancelAll() {
            isCancelled = true
            val snapshot = synchronized(listeners) {
                val copy = listeners.toList()
                listeners.clear()
                copy
            }
            snapshot.forEach { listener -> listener() }
        }
    }
}

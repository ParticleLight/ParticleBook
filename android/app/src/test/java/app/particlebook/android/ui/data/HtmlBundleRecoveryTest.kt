package app.particlebook.android.ui.data

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** End-to-end JVM contracts from verified bundle candidates through the committed JSON index. */
class HtmlBundleRecoveryTest {
    private lateinit var root: File
    private lateinit var library: File
    private lateinit var index: LibraryIndexStore

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pb-html-recovery-").toFile()
        library = File(root, "_pb_files").apply { mkdirs() }
        index = LibraryIndexStore(root, TestIndexCodec())
    }

    @After
    fun tearDown() { root.deleteRecursively() }

    @Test
    fun fragmentEntryRecoveredAfterIndexLoss(): Unit = runBlocking {
        val bundle = bundle("<h2>Fragment without page skeleton</h2>")
        assertFalse(looksLikeHtml(bundle.entryFile))
        val candidates = htmlBundleRecoveryCandidates(library)
        assertEquals(1, candidates.size)
        val books = index.loadWithRecovery(
            merge = { it },
            recover = { _, _ -> candidates },
        )
        assertEquals(1, books.size)
        assertEquals(BookFormat.Html, books.single().format)
        assertEquals(bundle.entryFile.canonicalPath, File(books.single().filePath).canonicalPath)
        assertTrue(bundle.metadata.sourceTag in books.single().tags)
        assertTrue(bundle.metadata.fingerprintTag in books.single().tags)
        val reloaded = LibraryIndexStore(root, TestIndexCodec()).load { it }
        assertEquals(books, reloaded)
    }

    @Test
    fun zeroByteEntryBundleNotRecovered(): Unit = runBlocking {
        val bundle = bundle("")
        assertTrue(HtmlBundleManifest.matchesContents(bundle.root))
        assertTrue(htmlBundleRecoveryCandidates(library).isEmpty())
    }

    @Test
    fun knownAndDamagedBundlesDoNotBecomeRecoveryCandidates(): Unit = runBlocking {
        val known = bundle("<h2>Known</h2>")
        val broken = bundle("<table><tr><td>Broken</td></tr></table>")
        assertTrue(File(broken.root, "asset.bin").delete())
        assertTrue(htmlBundleRecoveryCandidates(library, setOf(pathKey(known.entryFile.path))).isEmpty())
        assertTrue(htmlBundleRecoveryCandidates(library, deletedNames = setOf("index.html")).isEmpty())
    }

    @Test
    fun ordinaryUnverifiedHtmlFragmentStillUsesStrictSniffing(): Unit = runBlocking {
        val file = File(library, "fragment.html").apply { writeText("<h2>Unverified flat file</h2>") }
        index.load { it }
        assertTrue(index.recoverCandidates(listOf(LibraryFileCandidate(file))).adopted.isEmpty())
    }

    @Test
    fun brokenBundleRepointDeletesOldTreeAndPreservesBookIdentity(): Unit = runBlocking {
        val oldBundle = bundle("<h2>Old</h2>")
        val oldBook = register(oldBundle)
        assertTrue(File(oldBundle.root, "asset.bin").delete())
        val newBundle = bundle("<h2>Replacement</h2>")
        val updated = register(newBundle)
        assertEquals(oldBook.id, updated.id)
        assertEquals(oldBook.identityKey, updated.identityKey)
        assertEquals(newBundle.entryFile.path, updated.filePath)
        assertEquals(1, index.books.size)
        assertFalse("confirmed damaged old resource tree must be released", oldBundle.root.exists())
        assertTrue(HtmlBundleManifest.matchesContents(newBundle.root))
        assertTrue(newBundle.metadata.fingerprintTag in updated.tags)
        assertFalse(oldBundle.metadata.fingerprintTag in updated.tags)
    }

    @Test
    fun repointUsesLatestCommittedAliasBeforeDeletingOldTree(): Unit = runBlocking {
        val oldBundle = bundle("<h2>Old with late alias</h2>")
        register(oldBundle)
        assertTrue(File(oldBundle.root, "asset.bin").delete())
        val newBundle = bundle("<h2>Replacement with late alias</h2>")
        var aliasCommitted = false
        index.onCommitted = { books ->
            if (!aliasCommitted && books.any { it.filePath == newBundle.entryFile.path }) {
                aliasCommitted = true
                // The callback runs after repoint committed and before cleanup reacquires the mutex.
                runBlocking {
                    index.registerFile(oldBundle.entryFile, "late alias", null, emptyList()).getOrThrow()
                }
            }
        }
        register(newBundle)
        assertTrue(aliasCommitted)
        assertEquals(2, index.books.size)
        assertTrue(index.books.any { it.filePath == oldBundle.entryFile.path })
        assertTrue("late committed reference must retain the old tree", oldBundle.root.isDirectory)
        assertTrue(HtmlBundleManifest.matchesContents(newBundle.root))
    }

    @Test
    fun unknownOldManifestIsPreservedDuringRepoint(): Unit = runBlocking {
        val oldBundle = bundle("<h2>Unknown old manifest</h2>")
        register(oldBundle)
        File(oldBundle.root, HtmlBundleManifest.FILE_NAME).writeText("unreadable-format")
        val replacement = bundle("<h2>New complete bundle</h2>")
        register(replacement)
        assertEquals(1, index.books.size)
        assertTrue("unknown is not proof that old data can be deleted", oldBundle.entryFile.isFile)
        assertTrue(File(oldBundle.root, "asset.bin").isFile)
    }

    @Test
    fun incompleteReplacementDoesNotReleaseDamagedOldTree(): Unit = runBlocking {
        val oldBundle = bundle("<h2>Old damaged tree</h2>")
        register(oldBundle)
        assertTrue(File(oldBundle.root, "asset.bin").delete())
        val replacement = bundle("<h2>Also damaged replacement</h2>")
        assertTrue(File(replacement.root, "asset.bin").delete())
        register(replacement)
        assertTrue(oldBundle.entryFile.isFile)
        assertTrue(replacement.entryFile.isFile)
    }

    @Test
    fun usableTagLookupSkipsBrokenCandidatesWithoutReturningFallback(): Unit = runBlocking {
        val oldBundle = bundle("<h2>Usable</h2>")
        val book = register(oldBundle)
        assertEquals(book.id, index.findUsableByTag(oldBundle.metadata.sourceTag)?.id)
        assertTrue(File(oldBundle.root, "asset.bin").delete())
        assertNull(index.findUsableByTag(oldBundle.metadata.sourceTag))
        assertNotNull("ordinary lookup still exposes the repoint candidate", index.findByTag(oldBundle.metadata.sourceTag))
    }

    @Test
    fun completeOldBundleRejectedByValidatorIsQuarantinedWithoutRecovery(): Unit = runBlocking {
        val oldBundle = bundle("<h2>Complete old bytes</h2>")
        val oldBook = register(oldBundle)
        val replacement = bundle("<h2>New bytes</h2>")
        index.registerFile(
            replacement.entryFile, "replacement", null,
            listOf(replacement.metadata.sourceTag, replacement.metadata.fingerprintTag),
            existingFileValidator = { false },
        ).getOrThrow()
        assertFalse(oldBundle.root.exists())
        val quarantine = library.listFiles().orEmpty().single { it.name.startsWith(".deleted-html-bundle-") }
        assertEquals("<h2>Complete old bytes</h2>", File(quarantine, "index.html").readText())
        assertTrue(File(quarantine, "asset.bin").isFile)
        assertTrue(htmlBundleRecoveryCandidates(library, setOf(pathKey(replacement.entryFile.path))).isEmpty())
        assertEquals(oldBook.id, index.books.single().id)
    }

    @Test
    fun replacementRemovedAfterCommitKeepsOldTree(): Unit = runBlocking {
        val oldBundle = bundle("<h2>Old bytes before deletion</h2>")
        register(oldBundle)
        assertTrue(File(oldBundle.root, "asset.bin").delete())
        val replacement = bundle("<h2>Vanishing replacement</h2>")
        var removed = false
        index.onCommitted = { books ->
            if (!removed && books.any { it.filePath == replacement.entryFile.path }) {
                removed = true
                assertTrue(replacement.entryFile.delete())
            }
        }
        register(replacement)
        assertTrue(removed)
        assertTrue("missing replacement must not trigger deletion of the old tree", oldBundle.entryFile.isFile)
    }

    private suspend fun register(bundle: HtmlTreeBundle): Book = index.registerFile(
        file = bundle.entryFile,
        title = "HTML bundle",
        author = null,
        tags = listOf(bundle.metadata.sourceTag, bundle.metadata.fingerprintTag),
    ).getOrThrow()

    private suspend fun bundle(html: String): HtmlTreeBundle {
        val entry = HtmlTreeEntry("entry", "index.html", false)
        val source = object : HtmlTreeSource {
            override val rootId = "root"
            override fun children(documentId: String) = if (documentId == rootId) {
                listOf(entry, HtmlTreeEntry("asset", "asset.bin", false))
            } else emptyList()
            override fun open(documentId: String) = ByteArrayInputStream(
                (if (documentId == "entry") html else "resource-data").toByteArray(),
            )
        }
        return copyHtmlTree(source, entry, library, htmlTreeSourceTag("content://recovery/tree", entry.documentId))
    }
}

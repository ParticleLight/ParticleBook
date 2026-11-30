package app.particlebook.android.ui.data

import java.io.File
import java.io.InputStream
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

/**
 * task-96：纯 JVM 的 HTML 目录包所有权/释放判定。
 *
 * 目录包不手写 marker（hash 公式由 95 的 copyHtmlTree 生成），用 FakeTreeSource 走真实复制路径，
 * 这样 completeEntries/matchesContents 测的是生产实现而不是测试自造的假 manifest。
 */
class ManagedHtmlBundleTest {

    private lateinit var root: File
    private lateinit var library: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pb-managed-html-").toFile()
        library = File(root, "_pb_files").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun completeEntryUsesManifestEntryAndCompleteEntriesRequiresWholeTree() = runBlocking<Unit> {
        val bundle = copy(files = mapOf("index.html" to "<html><body>ok</body></html>"))
        val managed = ManagedHtmlBundle(library)

        val entry = managed.completeEntry(bundle.root)
        assertNotNull("清单入口必须被识别", entry)
        assertEquals(bundle.entryFile.absolutePath, entry!!.absolutePath)
        assertTrue("复制出的完整包必须通过整树内容校验", managed.matchesContents(bundle.root))
        assertEquals("完整包应可恢复", 1, managed.completeEntries().size)
        bundle.root.deleteRecursively()
    }

    @Test
    fun deletingOneAssetBreaksCompleteEntriesAndMatchesContents() = runBlocking {
        val bundle = copy(
            files = mapOf(
                "index.html" to "<html><body><img src=\"images/a.png\"></body></html>",
                "images/a.png" to "png-bytes",
            ),
        )
        val managed = ManagedHtmlBundle(library)
        assertTrue(managed.matchesContents(bundle.root))

        assertTrue(File(bundle.root, "images/a.png").delete())
        assertFalse("删过资源的包不能再算完整", managed.matchesContents(bundle.root))
        assertTrue("残缺包不应作为 orphan 恢复", managed.completeEntries().isEmpty())
        assertFalse(
            "URI 快路径不能把删过资源的包假报为可用",
            isUsableImportedEntry(bundle.entryFile),
        )
        assertNotNull("入口仍然存在时 completeEntry 仍可定位（release 需要）", managed.completeEntry(bundle.root))
    }

    @Test
    fun recoveryFiltersKnownEntriesBeforeHashingAndStillValidatesUnknownBundles() = runBlocking<Unit> {
        val known = copy(files = mapOf(
            "index.html" to "<html>known</html>",
            "images/a.png" to "known-image",
        ))
        val valid = copy(files = mapOf(
            "index.html" to "<html>orphan</html>",
            "images/a.png" to "orphan-image",
        ))
        val corrupt = copy(files = mapOf(
            "index.html" to "<html>broken orphan</html>",
            "images/a.png" to "broken-image",
        ))
        assertTrue(File(known.root, "images/a.png").delete())
        assertTrue(File(corrupt.root, "images/a.png").delete())
        val considered = mutableSetOf<String>()
        val recovered = ManagedHtmlBundle(library).completeEntries { entry ->
            considered += entry.canonicalPath
            entry.canonicalPath != known.entryFile.canonicalPath
        }

        // Even a damaged known bundle reaches the cheap eligibility filter. If hashing
        // ran first it would disappear before this filter, reintroducing cold-start IO.
        assertEquals(
            setOf(known.entryFile.canonicalPath, valid.entryFile.canonicalPath, corrupt.entryFile.canonicalPath),
            considered,
        )
        assertEquals(listOf(valid.entryFile.canonicalPath), recovered.map { it.entryFile.canonicalPath })
        assertTrue(known.entryFile.isFile)
        assertTrue(corrupt.entryFile.isFile)
    }

    @Test
    fun releaseDeletesWholeTreeOnlyWhenNoRemainingReference() = runBlocking {
        val bundle = copy(files = mapOf("index.html" to "<html>release</html>"))
        val removed = bookAt(bundle.entryFile, 1L)
        val managed = ManagedHtmlBundle(library)

        val alone = managed.release(listOf(removed), emptyList())
        assertTrue("无 remaining 引用时整棵树应删除", alone.deleteTrees.any { it.absolutePath == bundle.root.absolutePath })

        val kept = managed.release(listOf(removed), listOf(bookAt(bundle.entryFile, 2L)))
        assertTrue("同 path alias 仍存在时不能删树", kept.deleteTrees.isEmpty())
        assertTrue(kept.keepReferenced.any { it.absolutePath == bundle.root.absolutePath })

        val nested = managed.release(
            listOf(removed),
            listOf(bookAt(File(bundle.root, "images/keep.png"), 2L)),
        )
        assertTrue("包内任一资源仍被引用时也不能删树", nested.deleteTrees.isEmpty())
        assertTrue(nested.keepReferenced.any { it.absolutePath == bundle.root.absolutePath })
    }

    @Test
    fun validManifestWithMissingEntryCanStillReleaseTree() = runBlocking {
        val bundle = copy(files = mapOf("index.html" to "<html>missing</html>"))
        val removed = bookAt(bundle.entryFile, 1L)
        assertTrue(bundle.entryFile.delete())
        val managed = ManagedHtmlBundle(library)

        assertNull("入口缺失时 completeEntry 为 null", managed.completeEntry(bundle.root))
        val plan = managed.release(listOf(removed), emptyList())
        assertTrue("清单有效但入口丢失，无引用时仍应释放整棵树", plan.deleteTrees.any {
            it.absolutePath == bundle.root.absolutePath
        })
        assertTrue("不能把有效 marker 的包永久 keepIncomplete", plan.keepIncomplete.isEmpty())
    }

    @Test
    fun unknownOrBrokenManifestIsKeptNotDeleted() {
        val unknown = File(library, "html-bundle-unknown").apply { mkdirs() }
        File(unknown, "index.html").writeText("<html>unknown</html>")
        val removed = bookAt(File(unknown, "index.html"), 1L)

        val plan = ManagedHtmlBundle(library).release(listOf(removed), emptyList())
        assertTrue("清单缺失的目录必须保留", plan.keepIncomplete.any { it.absolutePath == unknown.absolutePath })
        assertTrue(plan.deleteTrees.isEmpty())
    }

    @Test
    fun flatFileIsDeletedByPathButSharedPathIsKept() {
        val shared = File(library, "shared.html").apply { writeText("<html>shared</html>") }
        val removed = bookAt(shared, 1L)
        val managed = ManagedHtmlBundle(library)

        val alone = managed.release(listOf(removed), emptyList())
        assertEquals(listOf(shared.absolutePath), alone.deleteFiles.map { it.absolutePath })

        val kept = managed.release(listOf(removed), listOf(bookAt(shared, 2L)))
        assertTrue(kept.deleteFiles.isEmpty())
        assertTrue(kept.keepReferenced.any { it.absolutePath == shared.absolutePath })
    }

    @Test
    fun resolveLocalPreservesBundleDeclaredPathAndOnlyFallsBackForMissingFlat() {
        val bundleDir = File(library, "html-bundle-fixture").apply { mkdirs() }
        val bundleEntry = File(bundleDir, "index.html").apply { writeText("<html>bundle</html>") }
        val flatShadow = File(library, "index.html").apply { writeText("<html>flat</html>") }
        val flatFixture = File(library, "fixture.html").apply { writeText("<html>flat-fixture</html>") }

        val missingBundleEntry = bookAt(File(bundleDir, "removed.html"), 1L)
        val resolved = resolveLocal(missingBundleEntry, library)
        assertEquals("bundle 内缺失路径不能被 flat 同名入口顶替", missingBundleEntry.filePath, resolved.filePath)
        assertFalse("resolveLocal 不应改指 flat shadow", resolved.filePath == flatShadow.absolutePath)

        val external = bookAt(File(root, "fixture.html"), 2L)
        val fallback = resolveLocal(external, library)
        assertEquals("普通 fixture 缺失时仍保留旧 flat 同 basename 兼容", flatFixture.absolutePath, fallback.filePath)
        assertTrue(bundleEntry.isFile)
    }

    @Test
    fun externalBundleParentIsNotTreatedAsManagedEntry() = runBlocking {
        val bundle = copy(
            files = mapOf(
                "index.html" to "<html><body>external</body></html>",
                "images/a.png" to "external-image",
            ),
        )
        val externalParent = File(root, "Downloads").apply { mkdirs() }
        val externalBundle = File(externalParent, bundle.root.name)
        val externalEntry = File(externalBundle, bundle.entryFile.name)
        val externalImage = File(externalBundle, "images/a.png")

        assertTrue(bundle.root.copyRecursively(externalBundle, overwrite = true))
        assertTrue("外部副本入口必须存在", externalEntry.isFile)
        val beforeEntry = externalEntry.readBytes()
        val beforeImage = externalImage.readBytes()

        assertTrue("受管 _pb_files 下的完整入口仍应可用", isUsableImportedEntry(bundle.entryFile))
        assertFalse(
            "外部同名父目录不是受管包，不能走完整树快路径",
            isUsableImportedEntry(externalEntry),
        )
        assertTrue("外部副本入口不能被改写", beforeEntry.contentEquals(externalEntry.readBytes()))
        assertTrue("外部副本图片不能被改写", beforeImage.contentEquals(externalImage.readBytes()))
        assertTrue("外部副本不能被删除", externalEntry.isFile && externalImage.isFile)
    }

    private suspend fun copy(files: Map<String, String>): HtmlTreeBundle {
        val source = FakeTreeSource(files)
        val entry = source.children(source.rootId).first { it.name == "index.html" }
        return copyHtmlTree(
            source = source,
            entry = entry,
            libraryDir = library,
            sourceTag = htmlTreeSourceTag("content://test-tree", entry.documentId),
        )
    }

    private fun bookAt(file: File, id: Long): Book = Book(
        id = id,
        title = file.nameWithoutExtension,
        author = null,
        format = BookFormat.Html,
        filePath = file.absolutePath,
        fileSize = if (file.isFile) file.length() else 0L,
        tags = emptyList(),
    )

    private class FakeTreeSource(files: Map<String, String>) : HtmlTreeSource {
        override val rootId: String = "root"
        private val bytes = files.mapValues { (_, value) -> value.toByteArray(Charsets.UTF_8) }
        private val entries: Map<String, HtmlTreeEntry>
        private val childrenByParent: Map<String, List<String>>

        init {
            val built = LinkedHashMap<String, HtmlTreeEntry>()
            val children = LinkedHashMap<String, MutableList<String>>()
            files.forEach { (path, _) ->
                val segments = path.split('/')
                segments.dropLast(1).forEachIndexed { index, _ ->
                    val directoryPath = segments.take(index + 1).joinToString("/")
                    built.putIfAbsent(
                        directoryPath,
                        HtmlTreeEntry(
                            documentId = directoryPath,
                            name = segments[index],
                            isDirectory = true,
                        ),
                    )
                    val parent = if (index == 0) rootId else segments.take(index).joinToString("/")
                    children.getOrPut(parent) { ArrayList() }.let { names ->
                        if (directoryPath !in names) names += directoryPath
                    }
                }
                built[path] = HtmlTreeEntry(
                    documentId = path,
                    name = segments.last(),
                    isDirectory = false,
                    sizeBytes = bytes.getValue(path).size.toLong(),
                )
                val parent = if (segments.size == 1) rootId else segments.dropLast(1).joinToString("/")
                children.getOrPut(parent) { ArrayList() }.let { names ->
                    if (path !in names) names += path
                }
            }
            entries = built
            childrenByParent = children
        }

        override fun children(documentId: String): List<HtmlTreeEntry> =
            childrenByParent[documentId].orEmpty().map { entries.getValue(it) }.sortedBy { it.name }

        override fun open(documentId: String): InputStream =
            bytes.getValue(documentId).inputStream()
    }
}

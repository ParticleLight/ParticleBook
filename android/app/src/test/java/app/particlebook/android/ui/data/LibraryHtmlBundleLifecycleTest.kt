package app.particlebook.android.ui.data

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * task-96：LibraryIndexStore 的 release 快照语义与 registerFile 的源码承重顺序。
 *
 * 真正的文件删除由 LibraryStore 做；这里只锁定：releaseRemovedFiles 在 index mutex 内把
 * latest committed remaining 交给回调，以及 register/repair 的不可漂移条件。
 */
class LibraryHtmlBundleLifecycleTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pb-html-bundle-lifecycle-").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun releaseRemovedFilesSeesLatestCommittedRemaining() = runBlocking {
        val dir = File(root, "index").apply { mkdirs() }
        val store = LibraryIndexStore(dir, TestIndexCodec())
        store.load { it }
        val removedFile = bookFile(dir, "removed.html")
        val keptFile = bookFile(dir, "kept.html")
        val removed = store.registerFile(removedFile, "removed", null, emptyList()).getOrThrow()
        val kept = store.registerFile(keptFile, "kept", null, emptyList()).getOrThrow()

        val removal = store.removeWithSnapshot(setOf(removed.id))
        assertEquals(listOf(removed.id), removal.removed.map { it.id })
        var callbackRemoved: List<Long>? = null
        var callbackRemaining: List<Long>? = null
        store.releaseRemovedFiles(removal.removed) { gone, remaining ->
            callbackRemoved = gone.map { it.id }
            callbackRemaining = remaining.map { it.id }
        }

        assertEquals(listOf(removed.id), callbackRemoved)
        assertEquals("release 必须拿到最新 committed 的 remaining", listOf(kept.id), callbackRemaining)
        assertTrue("只有回调负责删文件，索引 API 不自行删", keptFile.isFile)
        assertTrue("已移除文件在回调前也仍然存在", removedFile.isFile)
    }

    @Test
    fun repointKeepsIncomingTreeFingerprintAndDoesNotComputeSingleFileFp() = runBlocking {
        val dir = File(root, "repoint").apply { mkdirs() }
        val store = LibraryIndexStore(dir, TestIndexCodec())
        store.load { it }
        val oldFile = bookFile(dir, "old.html")
        val identity = safUriTag("content://repoint")
        val treeFp = "fp:1234-" + "a".repeat(64)
        val old = store.registerFile(oldFile, "old", null, listOf(identity, treeFp)).getOrThrow()
        assertTrue(oldFile.delete())

        val newFile = bookFile(dir, "new.html")
        val repointed = store.registerFile(newFile, "new", null, listOf(identity, treeFp)).getOrThrow()

        assertTrue("incoming 的完整树 fp 必须保留", treeFp in repointed.tags)
        assertEquals(
            "不能把入口 HTML 的单文件 fp 混进目录包身份",
            1,
            repointed.tags.count { it.startsWith(CONTENT_FINGERPRINT_TAG_PREFIX) },
        )
    }

    @Test
    fun registerRechecksFileInsideIndexLockAndReleaseRunsAfterBus() {
        val source = sourceFile("src/main/java/app/particlebook/android/ui/data/LibraryStore.kt")
        val register = functionBody(source, "suspend fun registerFile(")
        val ensure = register.indexOf("ensureLoadedLocked()")
        val recheck = register.indexOf("if (!file.isFile) throw")
        assertTrue("registerFile 必须在锁内重查文件", ensure >= 0 && recheck > ensure)

        val internal = functionBody(source, "private suspend fun removeBooksInternal(")
        val bus = internal.indexOf("LibraryRemovalBus.notifyRemoved(removed)")
        val release = internal.indexOf("releaseManagedFiles(removed)")
        val tombstone = internal.indexOf("rememberDeletedFileTombstones(removed)")
        assertTrue("bus 必须早于文件释放", bus >= 0 && bus < release)
        assertTrue("文件释放必须在原有 tombstone 位置之前/同位，不能提前到 bus 前", release < tombstone)

        val releaseBody = functionBody(source, "private suspend fun releaseManagedFiles(")
        assertTrue("release 必须走 index mutex 快照", releaseBody.contains("indexStore.releaseRemovedFiles(removed)"))
        assertTrue(
            "release 回调不得重新进入索引/SQL",
            !releaseBody.contains("indexStore.registerFile") && !releaseBody.contains("SQLite"),
        )
    }

    private fun bookFile(dir: File, name: String): File =
        File(dir, name).apply { writeText("<html><body>" + name + "</body></html>") }

    private fun sourceFile(relative: String): String {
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
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 " + relative + " 的源码契约检查目标", found != null)
        return found!!.readText()
    }

    private fun functionBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("找不到函数 " + signature, start >= 0)
        val tail = source.substring(start + signature.length)
        val nextPrivate = tail.indexOf("\n    private fun ")
        val nextPrivateSuspend = tail.indexOf("\n    private suspend fun ")
        val nextSuspend = tail.indexOf("\n    suspend fun ")
        val next = listOf(nextPrivate, nextPrivateSuspend, nextSuspend).filter { it >= 0 }.minOrNull() ?: tail.length
        return tail.substring(0, next)
    }
}
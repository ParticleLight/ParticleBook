package app.particlebook.android.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 阅读器打开请求与书架状态之间的仲裁（[reconcileOpenBook]）。
 *
 * 这里覆盖的是一个真机 bug：ACTION_VIEW 首次打开一本新书时，openReader 在 store 提交成功之后、
 * store.books 更新之前执行，那一帧书架里还没有这本书 —— 旧实现直接 closeReader，阅读器闪一下回到书架，
 * 同一文件第二次打开（alreadyInLibrary）才正常。
 */
class ReaderOpenReconcileTest {

    @Test
    fun newlyImportedBookIsNotClosedBeforeTheShelfCatchesUp() {
        // 刚 open、书架还没追上：必须等，不能关。
        assertEquals(
            OpenBookReconcile.AwaitLibrary,
            reconcileOpenBook(openBookId = 7L, inLibrary = false, loading = false, pendingOpen = true),
        )
        // 下一帧书架追上了：保持打开。
        assertEquals(
            OpenBookReconcile.Keep,
            reconcileOpenBook(openBookId = 7L, inLibrary = true, loading = false, pendingOpen = true),
        )
    }

    @Test
    fun secondViewOfAnAlreadyImportedFileKeepsTheReader() {
        assertEquals(
            OpenBookReconcile.Keep,
            reconcileOpenBook(openBookId = 7L, inLibrary = true, loading = false, pendingOpen = false),
        )
    }

    @Test
    fun deletedBookClosesTheReaderImmediately() {
        // 读到一半书被删（或列表刷新后条目消失）：pending 已清，立刻关，不享受宽限期。
        assertEquals(
            OpenBookReconcile.Close,
            reconcileOpenBook(openBookId = 7L, inLibrary = false, loading = false, pendingOpen = false),
        )
    }

    @Test
    fun pendingOpenStillClosesAfterTheGracePeriod() {
        // 宽限期过了书还没出现（导入结果被并发移除等）：关掉，不能永远停在「正在恢复阅读位置」。
        assertEquals(
            OpenBookReconcile.Close,
            reconcileOpenBook(openBookId = 7L, inLibrary = false, loading = false, pendingOpen = true, settled = true),
        )
    }

    @Test
    fun shelfStillLoadingNeverActs() {
        // 首载没结束：既不能关，也不该当成「已追上」。
        listOf(true, false).forEach { pending ->
            assertEquals(
                OpenBookReconcile.Idle,
                reconcileOpenBook(openBookId = 7L, inLibrary = false, loading = true, pendingOpen = pending),
            )
        }
    }

    @Test
    fun noOpenRequestIsIdle() {
        listOf(true, false).forEach { pending ->
            assertEquals(
                OpenBookReconcile.Idle,
                reconcileOpenBook(openBookId = -1L, inLibrary = false, loading = false, pendingOpen = pending),
            )
        }
    }

    @Test
    fun appRootKeepsThePendingOpenUntilTheShelfCatchesUp() {
        val source = appRoot()

        assertTrue("openReader 必须记下 pending id", source.contains("pendingOpenBookId = book.id"))
        assertTrue("closeReader 必须清掉 pending", source.contains("pendingOpenBookId = -1L"))
        assertTrue("仲裁必须走纯函数", source.contains("reconcileOpenBook("))
        assertTrue("等书架追上要有一个有界宽限期", source.contains("delay(OpenBookSettleMillis)"))
        // 旧实现：同一帧按「不在书架」直接关，正是 ACTION_VIEW 首次打开失败的根因。
        assertFalse(
            "不能再保留「openBook == null 就立刻 closeReader」的写法",
            source.contains("openBookId >= 0L && openBook == null) closeReader()"),
        )
    }

    private fun appRoot(): String {
        val relative = "src/main/java/app/particlebook/android/ui/AppRoot.kt"
        val candidates = ArrayList<File>()
        candidates += File(relative)
        var dir: File? = File(System.getProperty("user.dir") ?: "").absoluteFile
        repeat(6) {
            val current = dir
            if (current != null) {
                candidates += File(current, "android/app/" + relative)
                candidates += File(current, relative)
                dir = current.parentFile
            }
        }
        val found = candidates.firstOrNull { it.isFile }
        assumeTrue("找不到 AppRoot.kt，跳过接线守卫", found != null)
        return found!!.readText()
    }
}
package app.particlebook.android.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 异常收敛契约：到用户面前必须是中文、非空、带原因码的消息，不能是异常类名或 null。
 */
class LibraryBackupErrorsTest {

    @Test
    fun asBackupFailureKeepsCodeAndMessageForTypedErrors() {
        val original = LibraryBackupException(LibraryBackupFailure.HASH_MISMATCH, "哈希与备份清单不一致")

        val mapped = original.asBackupFailure(LibraryBackupFailure.EXPORT_FAILED, "导出失败")

        assertSame(original, mapped)
    }

    @Test
    fun asBackupFailureWrapsForeignErrorsWithFallbackCodeAndPrefix() {
        val cause = IOException("disk full")

        val mapped = cause.asBackupFailure(LibraryBackupFailure.IO_FAILED, "写入失败")

        assertEquals(LibraryBackupFailure.IO_FAILED, mapped.failure)
        assertEquals("写入失败：disk full", mapped.message)
        assertSame(cause, mapped.cause)
    }

    @Test
    fun failureMessageNeverReturnsBlank() {
        assertEquals("IOException", failureMessage(IOException()))
        assertEquals("RuntimeException", failureMessage(RuntimeException("   ")))
        assertEquals("磁盘已满", failureMessage(IOException("磁盘已满")))
    }

    @Test
    fun exceptionMessageIsTheUserFacingText() {
        val error = LibraryBackupException(
            LibraryBackupFailure.NOT_ENOUGH_SPACE,
            "存储空间不足以校验这个备份",
        )

        assertTrue(error.message.isNotBlank())
        assertTrue(error.message.contains("存储空间"))
    }
}

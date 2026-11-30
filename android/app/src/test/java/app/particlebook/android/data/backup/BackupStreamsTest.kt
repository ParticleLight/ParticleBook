package app.particlebook.android.data.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * 导出收尾的两条硬约束：覆盖已有 SAF 文档必须截断；拷贝失败必须变成中文原因码。
 *
 * 真机上的 provider 行为测不到，所以把"打开模式"提成 [BackupStreams.SAF_WRITE_MODE] 常量钉住，
 * 再用文件流验证拷贝器本身不追加、不少写。
 */
class BackupStreamsTest {

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun safWriteModeUsesTruncate() {
        // 改成 "w" 会让覆盖同名长文件时残留尾部字节，导出的 zip 打不开。
        assertEquals("wt", BackupStreams.SAF_WRITE_MODE)
    }

    @Test
    fun copyWritesEveryByte() {
        val source = temporary.newFile("archive.zip")
        val bytes = ByteArray(200_000) { index -> (index % 251).toByte() }
        source.writeBytes(bytes)
        val sink = ByteArrayOutputStream()

        val written = BackupStreams.copy(source, sink)

        assertEquals(bytes.size.toLong(), written)
        assertArrayEquals(bytes, sink.toByteArray())
    }

    @Test
    fun copyingOverLongerExistingFileTruncatesTail() {
        val source = temporary.newFile("archive.zip")
        val bytes = ByteArray(4096) { index -> (index % 97).toByte() }
        source.writeBytes(bytes)
        val target = temporary.newFile("existing.zip")
        target.writeBytes(ByteArray(9000) { 0x5A })

        // FileOutputStream 默认非追加：这正是 SAF "wt" 要的语义。若有人改成 append，
        // 目标会变成 4096 + 9000 字节，这条断言先炸。
        FileOutputStream(target).use { sink -> BackupStreams.copy(source, sink) }

        assertEquals(bytes.size.toLong(), target.length())
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test
    fun writeFailureBecomesIoFailureWithChineseMessage() {
        val source = temporary.newFile("archive.zip")
        source.writeBytes(ByteArray(1024))
        val failing = object : OutputStream() {
            override fun write(byte: Int) {
                throw IOException("disk full")
            }
        }

        try {
            BackupStreams.copy(source, failing)
            fail("拷贝到会失败的流必须抛出 LibraryBackupException")
        } catch (error: LibraryBackupException) {
            assertEquals(LibraryBackupFailure.IO_FAILED, error.failure)
            assertTrue(error.message, error.message.contains("写入备份文件失败"))
            assertTrue(error.message, error.message.contains("disk full"))
        }
    }
}

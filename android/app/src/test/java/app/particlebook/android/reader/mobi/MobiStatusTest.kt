package app.particlebook.android.reader.mobi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MobiStatusTest {

    // ------------------------------------------------------- ① 失败码 → 文案

    @Test
    fun everyKnownCodeHasItsOwnMessage() {
        val codes = listOf(
            MobiStatus.OK,
            MobiStatus.ERROR,
            MobiStatus.DATA_CORRUPT,
            MobiStatus.FILE_NOT_FOUND,
            MobiStatus.FILE_ENCRYPTED,
            MobiStatus.FILE_UNSUPPORTED,
            MobiStatus.MALLOC_FAILED,
            MobiStatus.INVALID_HANDLE,
            MobiStatus.FILE_UNREADABLE,
            MobiStatus.LIMIT_EXCEEDED,
            MobiStatus.INDEX_OUT_OF_RANGE,
            MobiStatus.NOT_AN_IMAGE,
        )

        val messages = codes.map { MobiStatus.describe(it) }

        // 文案重复意味着复制粘贴漏改：用户看到的「原因」必须能区分不同的失败。
        assertEquals(codes.size, messages.toSet().size)
        assertTrue(messages.none { it.contains("未知错误") })
    }

    @Test
    fun encryptedAndCorruptAreToldApart() {
        assertEquals("文件受 DRM 保护", MobiStatus.describe(MobiStatus.FILE_ENCRYPTED))
        assertEquals("文件结构损坏", MobiStatus.describe(MobiStatus.DATA_CORRUPT))
    }

    @Test
    fun unknownCodeKeepsTheNumber() {
        // 线上出现没见过的码时，日志里必须能直接搜到它。
        assertTrue(MobiStatus.describe(999).contains("999"))
    }

    // ------------------------------------------------------- ② 容器类型

    @Test
    fun flavorNamesMatchTheContract() {
        assertEquals("mobi6", MobiStatus.flavorName(0))
        assertEquals("kf8", MobiStatus.flavorName(1))
        assertEquals("hybrid", MobiStatus.flavorName(2))
    }

    @Test
    fun invalidFlavorFallsBackToUnknown() {
        assertEquals("unknown", MobiStatus.flavorName(-1))
        assertEquals("unknown", MobiStatus.flavorName(7))
    }
}

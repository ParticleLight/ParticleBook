package app.particlebook.android.reader.mobi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MobiResourceLinksTest {

    // ------------------------------------------- ① libmobi 改写出来的引用

    @Test
    fun kf7StyleReferenceGivesUid() {
        // libmobi 的 KF7 分支把 recindex 减一后写成 resource%05u.ext，数字就是资源 uid。
        assertEquals(0, MobiResourceLinks.uidOf("resource00000.jpg"))
        assertEquals(1, MobiResourceLinks.uidOf("resource00001.jpg"))
        assertEquals(12, MobiResourceLinks.uidOf("resource00012.png"))
    }

    @Test
    fun longerUidIsAccepted() {
        // %05u 对六位数不做补零，形状识别不能写死五位。
        assertEquals(123456, MobiResourceLinks.uidOf("resource123456.jpeg"))
    }

    @Test
    fun surroundingWhitespaceIsIgnored() {
        assertEquals(3, MobiResourceLinks.uidOf("  resource00003.jpg\n"))
    }

    // --------------------------------------------------- ② 不是容器内引用

    @Test
    fun plainPathsAreNotContainerReferences() {
        assertNull(MobiResourceLinks.uidOf("pic/01.jpg"))
        assertNull(MobiResourceLinks.uidOf("/sdcard/book/cover.png"))
        assertNull(MobiResourceLinks.uidOf("data:image/png;base64,AAAA"))
        assertNull(MobiResourceLinks.uidOf("http://example.com/a.jpg"))
    }

    @Test
    fun malformedTokensAreRejected() {
        assertNull(MobiResourceLinks.uidOf("resource00001"))
        assertNull(MobiResourceLinks.uidOf("resourcex0001.jpg"))
        assertNull(MobiResourceLinks.uidOf("resource00001."))
        assertNull(MobiResourceLinks.uidOf(""))
    }

    // ------------------------------------------------------------ ③ 缓存键

    @Test
    fun imageKeyIsStableAndPadded() {
        assertEquals("mobi:uid:00001", MobiResourceLinks.imageKey(1))
        assertEquals("mobi:uid:00000", MobiResourceLinks.imageKey(0))
        assertEquals("mobi:uid:123456", MobiResourceLinks.imageKey(123456))
    }
}

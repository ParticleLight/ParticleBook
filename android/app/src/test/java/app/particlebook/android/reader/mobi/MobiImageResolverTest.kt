package app.particlebook.android.reader.mobi

import app.particlebook.android.reader.html.HtmlImage
import app.particlebook.android.reader.text.TextImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MobiImageResolverTest {

    /** 假资源源：记录每次取字节的 uid，用来验证缓存与预算真的挡住了跨 JNI 拷贝。 */
    private class FakeSource(private val images: Map<Int, ByteArray>) : MobiResourceSource {
        var calls = 0
            private set

        override fun bytes(uid: Int): ByteArray? {
            calls++
            return images[uid]
        }
    }

    private fun image(src: String?, alt: String = "") = HtmlImage(src, alt, emptyMap())

    // ------------------------------------------------------ ① 正常解析

    @Test
    fun containerReferenceBecomesEmbeddedImage() {
        val resolver = MobiImageResolver(FakeSource(mapOf(1 to byteArrayOf(1, 2, 3))))

        val resolved = resolver.resolve(image("resource00001.jpg", alt = "插图一"))

        assertNotNull(resolved)
        assertEquals("mobi:uid:00001", resolved!!.key)
        assertEquals("插图一", resolved.alt)
        assertTrue(resolved.isEmbedded)
        assertEquals(3, resolver.loadedBytes)
    }

    @Test
    fun sameUidIsFetchedOnlyOnce() {
        val source = FakeSource(mapOf(2 to byteArrayOf(9, 9)))
        val resolver = MobiImageResolver(source)

        val first = resolver.resolve(image("resource00002.png"))
        val second = resolver.resolve(image("resource00002.png"))

        assertSame(first, second)
        assertEquals(1, source.calls)
    }

    @Test
    fun missingResourceIsCachedAsMissing() {
        val source = FakeSource(emptyMap())
        val resolver = MobiImageResolver(source)

        assertNull(resolver.resolve(image("resource00007.jpg")))
        assertNull(resolver.resolve(image("resource00007.jpg")))
        assertEquals(1, source.calls)
    }

    // ------------------------------------------------- ② 不该问原生层

    @Test
    fun nonContainerSourcesAreNotAsked() {
        val source = FakeSource(mapOf(1 to byteArrayOf(1)))
        val resolver = MobiImageResolver(source)

        assertNull(resolver.resolve(image("pic/01.jpg")))
        assertNull(resolver.resolve(image("data:image/png;base64,AAAA")))
        assertNull(resolver.resolve(image(null)))

        assertEquals(0, source.calls)
    }

    // ------------------------------------------------------- ③ 两道闸门

    @Test
    fun totalBudgetStopsFurtherImages() {
        val source = FakeSource(
            mapOf(1 to ByteArray(10), 2 to ByteArray(10), 3 to ByteArray(10)),
        )
        val resolver = MobiImageResolver(source, totalBudget = 15)

        assertNotNull(resolver.resolve(image("resource00001.jpg")))
        // 第二张必须先取到字节才知道装不下：尺寸只有原生层知道，Kotlin 侧预估不了。
        assertNull(resolver.resolve(image("resource00002.jpg")))
        // 但越界一次之后闸门就焊死，后面的图连 JNI 都不再跨，不会每张白拷一遍。
        assertNull(resolver.resolve(image("resource00003.jpg")))

        assertEquals(10, resolver.loadedBytes)
        assertEquals(2, source.calls)
    }

    @Test
    fun oversizedSingleImageIsDropped() {
        val resolver = MobiImageResolver(
            FakeSource(mapOf(3 to ByteArray(TextImage.MAX_BYTES + 1))),
        )

        assertNull(resolver.resolve(image("resource00003.jpg")))
        assertEquals(0, resolver.loadedBytes)
    }
}

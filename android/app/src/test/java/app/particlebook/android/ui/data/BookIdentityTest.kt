package app.particlebook.android.ui.data

import app.particlebook.android.data.StableKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BookIdentityTest {

    private fun book(
        id: Long = 42L,
        filePath: String = "/books/pb30-identity.txt",
        tags: List<String> = emptyList(),
        rating: Int? = null,
        stableKey: String? = StableKey.stableKeyFor(id, tags),
    ): Book = Book(
        id = id,
        title = "PB30 Identity",
        author = null,
        format = BookFormat.Text,
        filePath = filePath,
        fileSize = 236L,
        addedAt = "2026-11-27T00:00:00Z",
        tags = tags,
        rating = rating,
        stableKey = stableKey,
    )

    @Test
    fun copyPreservesPinnedIdentityAcrossTagsPathIdAndRating() {
        val original = book(tags = listOf("saf-uri:abc"), rating = 2)
        assertEquals("创建时默认派生", StableKey.stableKeyFor(42L, listOf("saf-uri:abc")), original.stableKey)

        val enriched = original.copy(
            tags = original.tags + listOf("fp:236-" + StableKey.sha256Hex("pb30-content")),
            filePath = "/books/moved.txt",
            id = 99L,
            rating = 5,
        )
        assertEquals("copy 的 tags/path/id/rating 都不能改身份", original.stableKey, enriched.stableKey)
        assertEquals(original.identityKey, enriched.identityKey)
        assertEquals("saf-uri:abc", enriched.identityKey)
    }

    @Test
    fun nullIdentityFailsFastAndPinsOnlyWhenRequested() {
        val unpinned = book(stableKey = null)
        assertNull(unpinned.stableKey)
        val error = assertThrows(IllegalStateException::class.java) { unpinned.identityKey }
        assertTrue(error.message.orEmpty().contains("身份尚未 pin"))

        val pinned = unpinned.withPinnedIdentity()
        assertEquals(StableKey.stableKeyFor(42L, emptyList()), pinned.stableKey)
        assertNotNull(pinned.identityKey)
        assertSame("已 pin 的对象原样返回", pinned, pinned.withPinnedIdentity())
        assertEquals("pin 后再富化 tags 不重算", pinned.stableKey, pinned.copy(tags = listOf("saf-uri:abc")).stableKey)
    }

    @Test
    fun explicitOpaqueIdentityWinsOverCurrentTags() {
        val explicit = book(
            tags = listOf("saf-uri:abc"),
            stableKey = "vendor:opaque",
        )
        assertEquals("vendor:opaque", explicit.identityKey)
        assertEquals("vendor:opaque", explicit.copy(tags = listOf("saf-uri:other")).identityKey)
        assertEquals("vendor:opaque", StableKey.readPersistedIdentity("vendor:opaque"))
    }

    @Test
    fun readPersistedIdentityAcceptsOnlyUsableStrings() {
        assertEquals("外围空白被 trim", "vendor:opaque", StableKey.readPersistedIdentity("  vendor:opaque  "))
        assertEquals("opaque 前缀不重算", "vendor:opaque", StableKey.readPersistedIdentity("\tvendor:opaque\n"))
        assertEquals("saf-uri:abc", StableKey.readPersistedIdentity("saf-uri:abc"))
        assertNull(StableKey.readPersistedIdentity(""))
        assertNull(StableKey.readPersistedIdentity("   "))
        assertNull(StableKey.readPersistedIdentity(" null "))
        assertNull(StableKey.readPersistedIdentity("NULL"))
        assertNull(StableKey.readPersistedIdentity(null))
        assertNull(StableKey.readPersistedIdentity(42))
        assertNull(StableKey.readPersistedIdentity(true))
    }

    @Test
    fun publicConstructionAndCopyRejectEmptySentinelIdentity() {
        assertThrows(IllegalArgumentException::class.java) { book(stableKey = "") }
        assertThrows(IllegalArgumentException::class.java) { book(stableKey = "null") }
        assertThrows(IllegalArgumentException::class.java) { book(stableKey = "   ") }
        assertThrows(IllegalArgumentException::class.java) { book(stableKey = " NULL ") }
        assertThrows(IllegalArgumentException::class.java) { book(stableKey = "  vendor:opaque  ") }
        assertThrows(IllegalArgumentException::class.java) { book().copy(stableKey = "") }
        assertEquals("opaque 仍然合法", "vendor:opaque", book(stableKey = "vendor:opaque").identityKey)
    }

    @Test
    fun equalsIncludesPinnedIdentity() {
        val original = book()
        val same = original.copy()
        assertEquals(original, same)
        assertEquals(original.hashCode(), same.hashCode())

        val differentKey = original.copy(stableKey = "vendor:other")
        assertNotEquals("身份不同不能相等", original, differentKey)
        assertNotEquals(original, original.copy(stableKey = null))
    }
}

package app.particlebook.android.reader.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchIndexCheckpointTest {

    private val sample = SearchIndexCheckpoint(
        algorithm = 1,
        textHash = "a".repeat(64),
        indexedAt = 1_767_000_000_000L,
        unitCount = 3,
        documentCount = 2,
        sourceSize = 9_999L,
        sourceMtime = 1_700_000_000_000L,
    )

    @Test
    fun roundTripsEveryField() {
        assertEquals(sample, SearchIndexCheckpoint.decode(sample.encode()))
    }

    @Test
    fun keepsTheLegacyEpubWireFormat() {
        // 旧 EpubIndexCheckpoint 写进用户设备的值必须还能读：字段顺序与 spine= 都没有改名。
        val legacy = "v1;algorithm=1;hash=" + "a".repeat(64) +
            ";indexed_at=1767000000000;spine=3;docs=2;size=9999;mtime=1700000000000"
        assertEquals(sample, SearchIndexCheckpoint.decode(legacy))
        assertTrue(sample.encode().startsWith("v1;algorithm=1;hash="))
        assertTrue(sample.encode().contains(";spine=3;docs=2;size=9999;mtime="))
    }

    @Test
    fun rejectsForeignOrCorruptValues() {
        assertNull(SearchIndexCheckpoint.decode(null))
        assertNull(SearchIndexCheckpoint.decode(""))
        assertNull(SearchIndexCheckpoint.decode("v2;algorithm=1;hash=" + "a".repeat(64)))
        assertNull(SearchIndexCheckpoint.decode("algorithm=1;hash=" + "a".repeat(64)))
        assertNull(SearchIndexCheckpoint.decode(sample.encode().replace("hash=" + "a".repeat(64), "hash=abc")))
        assertNull(SearchIndexCheckpoint.decode(sample.encode().replace(";algorithm=1", "")))
        assertNull(SearchIndexCheckpoint.decode(sample.encode().replace("docs=2", "docs=x")))
        assertNull(SearchIndexCheckpoint.decode(sample.encode() + ";junk"))
        assertNull(SearchIndexCheckpoint.decode(sample.encode().replace("size=9999", "size=-1")))
    }

    @Test
    fun unavailableStateRoundTrips() {
        val encrypted = sample.copy(unavailable = SearchIndexUnavailableReason.ENCRYPTED)
        val decoded = SearchIndexCheckpoint.decode(encrypted.encode())
        assertEquals(SearchIndexUnavailableReason.ENCRYPTED, decoded?.unavailable)
        assertTrue(encrypted.encode().endsWith(";unavailable=encrypted"))
        // 未知状态按「已索引」处理：新增枚举值不该让整本书每轮重扫。
        assertNull(SearchIndexCheckpoint.decode(sample.encode() + ";unavailable=future")?.unavailable)
        assertEquals(SearchIndexUnavailableReason.NO_TEXT, SearchIndexUnavailableReason.fromWire("no_text"))
        assertNull(SearchIndexUnavailableReason.fromWire("bogus"))
    }

    @Test
    fun matchesSourceOnlyWhenSizeAndMtimeAgree() {
        assertTrue(sample.matchesSource(9_999L, 1_700_000_000_000L))
        assertFalse(sample.matchesSource(9_998L, 1_700_000_000_000L))
        assertFalse(sample.matchesSource(9_999L, 1_700_000_000_001L))
        assertFalse(sample.matchesSource(9_999L, 0L))
        assertFalse(sample.copy(sourceMtime = 0L).matchesSource(9_999L, 0L))
    }

    @Test
    fun checkpointKeyIsScopedByDocTypeAndBook() {
        assertEquals("index:epub:42", SearchIndexCheckpoint.key("epub", 42L))
        assertEquals("index:pdf:42", SearchIndexCheckpoint.key("pdf", 42L))
    }
}

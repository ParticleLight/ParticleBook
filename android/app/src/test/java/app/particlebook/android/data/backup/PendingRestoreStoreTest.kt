package app.particlebook.android.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** pending 标记与 last-restore 报告的读写：它们是"重启后还能不能接上"的唯一依据。 */
class PendingRestoreStoreTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private fun layout(): LibraryBackupLayout = LibraryBackupLayout(temporary.newFolder("files"))

    @Test
    fun markerRoundTripForBothDirections() {
        val layout = layout()
        RestoreDirection.entries.forEach { direction ->
            PendingRestoreStore.write(
                layout,
                PendingRestoreMarker(
                    direction = direction,
                    createdAt = BackupTestData.CREATED_AT,
                    stagedAt = BackupTestData.CREATED_AT + 5,
                    bookCount = 7,
                    fileCount = 9,
                ),
            )
            val read = PendingRestoreStore.read(layout)
            assertEquals(direction, read?.direction)
            assertEquals(BackupTestData.CREATED_AT, read?.createdAt)
            assertEquals(BackupTestData.CREATED_AT + 5, read?.stagedAt)
            assertEquals(7, read?.bookCount)
            assertEquals(9, read?.fileCount)
        }
    }

    @Test
    fun readReturnsNullWhenNoMarker() {
        assertNull(PendingRestoreStore.read(layout()))
    }

    @Test
    fun readRejectsCorruptMarker() {
        val layout = layout()
        layout.prepareWorkRoot()
        layout.pendingMarker.writeText("{\"direction\":\"apply\"")

        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) { PendingRestoreStore.read(layout) }
    }

    @Test
    fun readRejectsUnknownDirection() {
        val layout = layout()
        layout.prepareWorkRoot()
        layout.pendingMarker.writeText(
            "{\"formatVersion\":1,\"direction\":\"sideways\",\"createdAt\":1," +
                "\"stagedAt\":2,\"bookCount\":0,\"fileCount\":0}",
        )

        assertBackupFailure(LibraryBackupFailure.MANIFEST_INVALID) { PendingRestoreStore.read(layout) }
    }

    @Test
    fun writeLeavesNoTemporaryFile() {
        val layout = layout()
        PendingRestoreStore.write(
            layout,
            PendingRestoreMarker(RestoreDirection.APPLY, 1L, 2L, 0, 0),
        )

        assertTrue(layout.pendingMarker.isFile)
        assertFalse(File(layout.workRoot, layout.pendingMarker.name + ".tmp").exists())
    }

    @Test
    fun clearIsIdempotent() {
        val layout = layout()
        PendingRestoreStore.write(
            layout,
            PendingRestoreMarker(RestoreDirection.APPLY, 1L, 2L, 0, 0),
        )
        PendingRestoreStore.clear(layout)
        PendingRestoreStore.clear(layout)

        assertFalse(layout.pendingMarker.exists())
    }

    @Test
    fun outcomeRoundTrip() {
        val layout = layout()
        PendingRestoreStore.writeOutcome(
            layout,
            LibraryRestoreOutcome(applied = true, at = 10L, createdAt = 5L, detail = null),
        )
        val applied = PendingRestoreStore.readOutcome(layout)
        assertEquals(true, applied?.applied)
        assertEquals(10L, applied?.at)
        assertEquals(5L, applied?.createdAt)
        assertNull(applied?.detail)

        PendingRestoreStore.writeOutcome(
            layout,
            LibraryRestoreOutcome(applied = false, at = 20L, createdAt = 6L, detail = "已回滚"),
        )
        val rolledBack = PendingRestoreStore.readOutcome(layout)
        assertEquals(false, rolledBack?.applied)
        assertEquals("已回滚", rolledBack?.detail)
    }

    @Test
    fun readOutcomeToleratesBrokenFile() {
        val layout = layout()
        layout.prepareWorkRoot()
        layout.lastOutcome.writeText("not json")

        assertNull(PendingRestoreStore.readOutcome(layout))
    }
}

package app.sweepphoto.data.deletion

import app.sweepphoto.data.db.FormatSafety
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * S15 restore semantics (user correction 2026-10-26): checked = delete targets, so restore must act
 * on the unchecked restorable photos instead of the checked ones. Guards against the inversion that
 * restored the ×-marked photos.
 */
class PendingRestorePolicyTest {

    @Test
    fun uncheckedRestorablePhotosAreRestoreTargets() {
        val items = listOf(
            item(1, restorable = true),
            item(2, restorable = true),
        )

        val targets = PendingRestorePolicy.targets(items, selectedKeys = setOf("a:2"))

        assertEquals(listOf("a:1"), targets.map { it.mediaKey })
    }

    @Test
    fun checkedPhotosAreNeverRestored() {
        val items = listOf(item(1), item(2), item(3))

        val targets = PendingRestorePolicy.targets(items, selectedKeys = setOf("a:1", "a:2", "a:3"))

        assertEquals(emptyList<PendingDeletionItem>(), targets)
    }

    @Test
    fun nonRestorablePhotosAreSkippedEvenWhenUnchecked() {
        val items = listOf(
            item(1, restorable = false),
            item(2, restorable = true),
        )

        val targets = PendingRestorePolicy.targets(items, selectedKeys = emptySet())

        assertEquals(listOf("a:2"), targets.map { it.mediaKey })
    }

    @Test
    fun stalePhotosThatStayRestorableCanBeRestored() {
        // Stale staged rows are deletable=false but restorable=true (ADR-0010 M1): they must stay
        // in the restore set when unchecked.
        val stale = item(1, deletable = false, restorable = true)
        val items = listOf(stale)

        val targets = PendingRestorePolicy.targets(items, selectedKeys = emptySet())

        assertEquals(listOf("a:1"), targets.map { it.mediaKey })
    }

    private fun item(
        mediaId: Long,
        deletable: Boolean = true,
        restorable: Boolean = true
    ) = PendingDeletionItem(
        volumeName = "a",
        mediaId = mediaId,
        uri = "content://media/external/images/media/$mediaId",
        dateKey = "2026-10-26",
        sizeBytes = 1024L,
        sourceRevision = "rev-$mediaId",
        formatSafety = FormatSafety.STATIC_VERIFIED,
        deletable = deletable,
        restorable = restorable
    )
}

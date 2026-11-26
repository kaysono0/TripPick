package app.sweepphoto.data.workspace

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.DeletionBatchEntity
import app.sweepphoto.data.db.DeletionBatchState
import app.sweepphoto.data.db.DeletionItemEntity
import app.sweepphoto.data.db.DeletionItemState
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.SweepPhotoDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Home cleanup line: only system-verified deletions inside the rolling 7-day window count, and the
 * window runs on each item's verification time, not on the batch's prepare time.
 */
@RunWith(AndroidJUnit4::class)
class RecentDeletionStatsTest {

    private lateinit var db: SweepPhotoDatabase
    private lateinit var repository: WorkspaceRepository

    private val scope = AnalysisScope("2026-10-22", "2026-10-22")
    private val now = 2_000_000_000_000L

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, SweepPhotoDatabase::class.java).build()
        repository = WorkspaceRepository(db, clock = { now })
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun emptyLogShowsNoCleanupRecord() = runBlocking {
        val summary = repository.loadSummary(scope)

        assertEquals(0, summary.recentDeletedCount)
        assertEquals(0L, summary.recentDeletedBytes)
    }

    @Test
    fun onlyVerifiedDeletionsInsideTheWindowCount() = runBlocking {
        // Verified deletions: one inside the window (MISSING media row is the post-delete state),
        // one older than the window.
        seedMedia(1L, 1_000L, Availability.MISSING)
        seedMedia(2L, 2_000L, Availability.MISSING)
        // Non-deletion outcomes must never claim released space.
        seedMedia(3L, 4_000L, Availability.AVAILABLE)
        seedMedia(4L, 5_000L, Availability.AVAILABLE)
        seedMedia(5L, 6_000L, Availability.AVAILABLE)

        seedBatch(
            batchId = "b-fresh",
            items = listOf(1L to (DeletionItemState.DELETED to now - HOUR))
        )
        seedBatch(
            batchId = "b-old",
            items = listOf(2L to (DeletionItemState.DELETED to now - 8L * DAY))
        )
        seedBatch(
            batchId = "b-non-deleted",
            items = listOf(
                3L to (DeletionItemState.REMAINED to now),
                4L to (DeletionItemState.UNVERIFIED to now),
                5L to (DeletionItemState.CANCELLED to now)
            )
        )

        val summary = repository.loadSummary(scope)

        assertEquals(1, summary.recentDeletedCount)
        assertEquals(1_000L, summary.recentDeletedBytes)
    }

    @Test
    fun windowBoundaryIsExactlySevenDays() = runBlocking {
        seedMedia(1L, 700L, Availability.MISSING)
        seedMedia(2L, 900L, Availability.MISSING)
        seedBatch(
            batchId = "b-inside",
            items = listOf(1L to (DeletionItemState.DELETED to now - 7L * DAY + MINUTE))
        )
        seedBatch(
            batchId = "b-outside",
            items = listOf(2L to (DeletionItemState.DELETED to now - 7L * DAY - MINUTE))
        )

        val summary = repository.loadSummary(scope)

        assertEquals(1, summary.recentDeletedCount)
        assertEquals(700L, summary.recentDeletedBytes)
    }

    private suspend fun seedMedia(mediaId: Long, sizeBytes: Long, availability: Availability) {
        db.mediaItemDao().upsertAll(
            listOf(
                MediaItemEntity(
                    volumeName = VOLUME,
                    mediaId = mediaId,
                    uri = "content://media/$VOLUME/images/media/$mediaId",
                    providerVersion = "prov",
                    generationModified = "gen-$mediaId",
                    sizeBytes = sizeBytes,
                    mimeType = "image/jpeg",
                    width = 100,
                    height = 100,
                    takenAtMs = 1_700_000_000_000 + mediaId,
                    dateKey = "2026-10-22",
                    dateSource = DateSource.TAKEN,
                    utcOffsetSeconds = null,
                    bucketId = null,
                    bucketName = null,
                    formatSafety = FormatSafety.STATIC_VERIFIED,
                    availability = availability,
                    indexedAtMs = 1L
                )
            )
        )
    }

    private suspend fun seedBatch(
        batchId: String,
        items: List<Pair<Long, Pair<DeletionItemState, Long>>>
    ) {
        db.deletionDao().upsertBatch(
            DeletionBatchEntity(
                batchId = batchId,
                state = DeletionBatchState.COMPLETED,
                createdAtMs = now - 9L * DAY,
                updatedAtMs = now,
                permissionEpoch = 5,
                totalCount = items.size,
                deletedCount = items.count { it.second.first == DeletionItemState.DELETED },
                remainedCount = 0,
                unverifiedCount = 0,
                cancelled = false
            )
        )
        db.deletionDao().upsertItems(
            items.map { (mediaId, outcome) ->
                DeletionItemEntity(
                    batchId = batchId,
                    volumeName = VOLUME,
                    mediaId = mediaId,
                    uri = "content://media/$VOLUME/images/media/$mediaId",
                    sourceRevision = "size;gen-$mediaId",
                    state = outcome.first,
                    resultAtMs = outcome.second,
                    error = null
                )
            }
        )
    }

    private companion object {
        const val VOLUME = "external_primary"
        const val MINUTE = 60_000L
        const val HOUR = 60L * MINUTE
        const val DAY = 24L * HOUR
    }
}

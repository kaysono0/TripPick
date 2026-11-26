package app.sweepphoto.data.workspace

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity
import app.sweepphoto.data.db.SimilarGroupEntity
import app.sweepphoto.data.db.SimilarGroupMemberEntity
import app.sweepphoto.data.db.SweepPhotoDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * D6 Major-1/M2 closure: a verified-deleted (availability MISSING) photo must disappear from the
 * home summary counts/bytes/covers and must not keep a ghost group alive after group loading.
 */
@RunWith(AndroidJUnit4::class)
class WorkspaceHomeSummaryTest {

    private lateinit var db: SweepPhotoDatabase
    private lateinit var repository: WorkspaceRepository

    private val scope = AnalysisScope("2026-10-22", "2026-10-22")

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, SweepPhotoDatabase::class.java).build()
        repository = WorkspaceRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun deletedPhotoIsExcludedFromHomeCountsBytesCoversAndGroupCount() = runBlocking {
        seedGroup("g:a", listOf(1L, 2L), recommendedMediaId = 1L)
        seedGroup("g:b", listOf(3L, 4L), recommendedMediaId = 3L)
        seedItem(1L)
        seedItem(2L)
        seedItem(3L)
        seedItem(4L, availability = Availability.MISSING) // verified D6 deletion

        val summary = repository.loadSummary(scope)

        // Group B shrank to one available member: it is not a similar group, so its lone
        // photo must not contribute to home counts/bytes either.
        assertEquals(2, summary.photoCount)
        assertEquals(2 * 1024L, summary.totalBytes)
        assertEquals(1, summary.groupCount)
        assertFalse(summary.coverUris.contains(uri(4L)))
        assertTrue(summary.coverUris.size <= 3)
    }

    @Test
    fun groupsAreIntactWhenNoPhotoIsMissing() = runBlocking {
        seedGroup("g:a", listOf(1L, 2L), recommendedMediaId = 1L)
        seedGroup("g:b", listOf(3L, 4L), recommendedMediaId = 3L)
        seedItem(1L)
        seedItem(2L)
        seedItem(3L)
        seedItem(4L)

        val summary = repository.loadSummary(scope)

        assertEquals(4, summary.photoCount)
        assertEquals(4 * 1024L, summary.totalBytes)
        assertEquals(2, summary.groupCount)
    }

    @Test
    fun groupWhoseEveryMemberIsMissingIsNotCounted() = runBlocking {
        seedGroup("g:ghost", listOf(1L, 2L), recommendedMediaId = 1L)
        seedItem(1L, availability = Availability.MISSING)
        seedItem(2L, availability = Availability.MISSING)

        val summary = repository.loadSummary(scope)

        assertEquals(0, summary.photoCount)
        assertEquals(0L, summary.totalBytes)
        assertEquals(0, summary.groupCount)
        assertTrue(summary.coverUris.isEmpty())
    }

    @Test
    fun stagedPendingMemberIsExcludedFromHomeFactsAndCountedAsPending() = runBlocking {
        seedGroup("g:a", listOf(1L, 2L), recommendedMediaId = 1L)
        seedItem(1L)
        seedItem(2L)
        seedDecision(2L, PhotoDecision.PENDING, revision = 1)

        val summary = repository.loadSummary(scope)

        // One visible member left => no similar group and no home photo stats.
        assertEquals(0, summary.photoCount)
        assertEquals(0L, summary.totalBytes)
        assertEquals(0, summary.groupCount)
        assertFalse(summary.coverUris.contains(uri(2L)))
        assertEquals(1, summary.pendingCount) // staged count stays visible at the entry
        assertEquals(1024L, summary.pendingBytes)
    }

    @Test
    fun groupWhoseMembersAreAllStagedDisappearsButPendingCountRemains() = runBlocking {
        seedGroup("g:a", listOf(1L, 2L), recommendedMediaId = 1L)
        seedItem(1L)
        seedItem(2L)
        seedDecision(1L, PhotoDecision.PENDING, revision = 1)
        seedDecision(2L, PhotoDecision.PENDING, revision = 2)

        val summary = repository.loadSummary(scope)

        assertEquals(0, summary.photoCount)
        assertEquals(0L, summary.totalBytes)
        assertEquals(0, summary.groupCount)
        assertTrue(summary.coverUris.isEmpty())
        assertEquals(2, summary.pendingCount)
        assertEquals(2048L, summary.pendingBytes)
    }

    @Test
    fun restoringAStagedMemberBringsItBackToHomeFacts() = runBlocking {
        seedGroup("g:a", listOf(1L, 2L), recommendedMediaId = 1L)
        seedItem(1L)
        seedItem(2L)
        seedDecision(2L, PhotoDecision.PENDING, revision = 1)

        // PENDING -> KEEP (restore) re-includes the photo on the next summary load.
        seedDecision(2L, PhotoDecision.KEEP, revision = 2)
        val summary = repository.loadSummary(scope)

        assertEquals(2, summary.photoCount)
        assertEquals(2048L, summary.totalBytes)
        assertEquals(1, summary.groupCount)
        assertEquals(0, summary.pendingCount)
    }

    @Test
    fun rawIndexedPhotosProvideHomeCoverFallbackBeforeAnalysis() = runBlocking {
        seedItem(1L)
        seedItem(2L)
        seedItem(3L)

        val summary = repository.loadSummary(scope)

        assertEquals(0, summary.groupCount)
        assertEquals(0, summary.photoCount)
        assertEquals(0L, summary.totalBytes)
        assertTrue(summary.coverUris.contains(uri(1L)))
        assertTrue(summary.coverUris.size <= 3)
    }

    @Test
    fun singlePhotoGroupIsExcludedFromSimilarSummaryAndCovers() = runBlocking {
        seedGroup("g:single", listOf(1L), recommendedMediaId = 1L)
        seedGroup("g:pair", listOf(2L, 3L), recommendedMediaId = 2L)
        seedItem(1L)
        seedItem(2L)
        seedItem(3L)

        val summary = repository.loadSummary(scope)

        assertEquals(1, summary.groupCount)
        assertEquals(2, summary.photoCount)
        assertEquals(2 * 1024L, summary.totalBytes)
        assertFalse(summary.coverUris.contains(uri(1L)))
    }

    // ---------------------------------------------------------------- helpers

    private suspend fun seedGroup(groupId: String, mediaIds: List<Long>, recommendedMediaId: Long) {
        // Upsert (not replaceAll) so two groups can be seeded independently for one test.
        db.similarGroupDao().upsertGroups(
            listOf(
                SimilarGroupEntity(
                    groupId = groupId,
                    scopeKey = WorkspaceKeys.scopeKey(scope),
                    day = "2026-10-22",
                    revision = 1,
                    algorithmVersion = 1,
                    recommendedVolumeName = VOLUME,
                    recommendedMediaId = recommendedMediaId,
                    confidence = 6.0f,
                    createdAtMs = 1L
                )
            )
        )
        db.similarGroupDao().upsertMembers(
            mediaIds.mapIndexed { position, mediaId ->
                SimilarGroupMemberEntity(
                    groupId = groupId,
                    volumeName = VOLUME,
                    mediaId = mediaId,
                    position = position
                )
            }
        )
    }

    private suspend fun seedDecision(mediaId: Long, decision: PhotoDecision, revision: Int) {
        db.photoDecisionDao().upsert(
            PhotoDecisionEntity(
                volumeName = VOLUME,
                mediaId = mediaId,
                sourceRevision = "gen-$mediaId",
                decision = decision,
                decidedAtMs = 1L,
                decisionRevision = revision,
                originGroupId = null
            )
        )
    }

    private suspend fun seedItem(mediaId: Long, availability: Availability = Availability.AVAILABLE) {
        db.mediaItemDao().upsertAll(
            listOf(
                MediaItemEntity(
                    volumeName = VOLUME,
                    mediaId = mediaId,
                    uri = uri(mediaId),
                    providerVersion = "prov",
                    generationModified = "gen-$mediaId",
                    sizeBytes = 1024,
                    mimeType = "image/jpeg",
                    width = 100,
                    height = 100,
                    takenAtMs = 1_700_000_000_000 + mediaId,
                    dateKey = "2026-10-22",
                    dateSource = DateSource.TAKEN,
                    utcOffsetSeconds = null,
                    bucketId = null,
                    bucketName = null,
                    formatSafety = app.sweepphoto.data.db.FormatSafety.STATIC_VERIFIED,
                    availability = availability,
                    indexedAtMs = 1L
                )
            )
        )
    }

    private fun uri(mediaId: Long) = "content://media/$VOLUME/images/media/$mediaId"

    private companion object {
        const val VOLUME = "external_primary"
    }
}

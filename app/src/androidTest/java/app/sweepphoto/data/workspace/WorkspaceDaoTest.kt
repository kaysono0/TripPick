package app.sweepphoto.data.workspace

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.data.db.AnalysisJobEntity
import app.sweepphoto.data.db.AnalysisJobState
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity
import app.sweepphoto.data.db.PhotoFeatureEntity
import app.sweepphoto.data.db.SimilarGroupEntity
import app.sweepphoto.data.db.SimilarGroupMemberEntity
import app.sweepphoto.data.db.SweepPhotoDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * D5 acceptance support: the new D5 DAOs must round-trip the analysis cache and keep the grouping
 * cache replacement atomic, without a Room schema bump (still v1).
 */
@RunWith(AndroidJUnit4::class)
class WorkspaceDaoTest {

    private lateinit var db: SweepPhotoDatabase

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, SweepPhotoDatabase::class.java).build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun photoFeatureIdentityIncludesSourceRevisionAndAlgorithmVersion() = runBlocking {
        val dao = db.photoFeatureDao()
        dao.upsert(feature(mediaId = 1L, sourceRevision = "gen-1"))

        assertNotNull(dao.find("external_primary", 1L, "gen-1", AnalysisVersions.ANALYSIS_VERSION))
        assertNull(dao.find("external_primary", 1L, "gen-2", AnalysisVersions.ANALYSIS_VERSION))
        assertNull(dao.find("external_primary", 1L, "gen-1", AnalysisVersions.ANALYSIS_VERSION + 1))
        assertEquals(1, dao.allForAlgorithm(AnalysisVersions.ANALYSIS_VERSION).size)
    }

    @Test
    fun replaceGroupsClearsOnlySameScopeAtomically() = runBlocking {
        val dao = db.similarGroupDao()
        val oldGroup = SimpleGroup("g:old", "scope:old")
        dao.replaceAll("scope:old", listOf(group(oldGroup)), listOf(member(oldGroup.groupId, 1L, 0)))

        val newGroup = SimpleGroup("g:new", "scope:new")
        dao.replaceAll(
            "scope:new",
            listOf(group(newGroup)),
            listOf(member(newGroup.groupId, 2L, 0), member(newGroup.groupId, 3L, 1))
        )

        // Replacing one scope must not destroy another scope's cache.
        assertEquals(listOf("g:new"), dao.groupsForScope("scope:new").map { it.groupId })
        assertEquals(listOf("g:old"), dao.groupsForScope("scope:old").map { it.groupId })
        assertEquals(listOf(2L, 3L), dao.membersForGroupIds(listOf("g:new")).map { it.mediaId })
        assertEquals(listOf(1L), dao.membersForGroupIds(listOf("g:old")).map { it.mediaId })

        // Replacing the same scope swaps its groups/members atomically.
        val replacement = SimpleGroup("g:old2", "scope:old")
        dao.replaceAll("scope:old", listOf(group(replacement)), listOf(member(replacement.groupId, 4L, 0)))
        assertEquals(listOf("g:old2"), dao.groupsForScope("scope:old").map { it.groupId })
        assertEquals(0, dao.membersForGroupIds(listOf("g:old")).size)
        assertEquals(listOf("g:new"), dao.groupsForScope("scope:new").map { it.groupId })
    }

    @Test
    fun analysisJobProgressIsPersistedAndInterruptedJobsBecomePaused() = runBlocking {
        val dao = db.analysisJobDao()
        val running = AnalysisJobEntity(
            jobId = "job:1",
            scopeKey = "scope",
            startDateKey = "2026-10-01",
            endDateKey = "2026-10-31",
            permissionEpoch = 2,
            algorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
            state = AnalysisJobState.RUNNING,
            currentDay = null,
            processedCount = 0,
            totalCount = 18,
            createdAtMs = 1L,
            updatedAtMs = 1L,
            retryAfterMs = null
        )
        dao.upsert(running)
        dao.updateProgress("job:1", AnalysisJobState.RUNNING, null, 7, 18, 5_000L, null)

        assertEquals(7, dao.find("job:1")!!.processedCount)
        assertEquals(18, dao.find("job:1")!!.totalCount)

        dao.markInterrupted(
            running = AnalysisJobState.RUNNING,
            paused = AnalysisJobState.PAUSED,
            beforeMs = 10_000L,
            updatedAtMs = 20_000L
        )

        assertEquals(AnalysisJobState.PAUSED, dao.find("job:1")!!.state)
        dao.upsert(running.copy(jobId = "job:2", updatedAtMs = 30_000L))
        dao.markInterrupted(AnalysisJobState.RUNNING, AnalysisJobState.PAUSED, 10_000L, 40_000L)
        assertEquals(AnalysisJobState.RUNNING, dao.find("job:2")!!.state)
    }

    @Test
    fun decisionsRoundTripAndRestoreTheirRevision() = runBlocking {
        val dao = db.photoDecisionDao()
        dao.upsertAll(
            listOf(
                decision(1L, PhotoDecision.KEEP, revision = 3),
                decision(2L, PhotoDecision.PENDING, revision = 2)
            )
        )

        assertEquals(PhotoDecision.KEEP, dao.find("external_primary", 1L)!!.decision)
        assertEquals(3, dao.find("external_primary", 1L)!!.decisionRevision)
        assertEquals(1, dao.byDecision(PhotoDecision.PENDING).size)
        assertEquals(1, dao.forMediaIds(listOf(1L)).size)

        dao.delete("external_primary", 1L)
        assertNull(dao.find("external_primary", 1L))
        assertEquals(1, dao.byDecision(PhotoDecision.PENDING).size)
    }

    @Test
    fun mediaItemsInInclusiveDateRangeAreOrderedNewestFirst() = runBlocking {
        val dao = db.mediaItemDao()
        dao.upsertAll(
            listOf(
                workspaceItem(1L, "2026-10-01"),
                workspaceItem(2L, "2026-10-05"),
                workspaceItem(3L, "2026-10-05"),
                workspaceItem(4L, "2026-10-06"),
                workspaceItem(5L, "2026-10-06").copy(availability = Availability.MISSING)
            )
        )

        val inRange = dao.photosInRange("2026-10-05", "2026-10-06", Availability.AVAILABLE)

        assertEquals(listOf(4L, 3L, 2L), inRange.map { it.mediaId })
        assertEquals(1, dao.photosByMediaIds(listOf(1L, 99L)).size)
    }

    private data class SimpleGroup(val groupId: String, val scopeKey: String, val day: String = "2026-10-22")

    private fun group(group: SimpleGroup) = SimilarGroupEntity(
        groupId = group.groupId,
        scopeKey = group.scopeKey,
        day = group.day,
        revision = 1,
        algorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
        recommendedVolumeName = null,
        recommendedMediaId = null,
        confidence = null,
        createdAtMs = 1L
    )

    private fun member(groupId: String, mediaId: Long, position: Int) = SimilarGroupMemberEntity(
        groupId = groupId,
        volumeName = "external_primary",
        mediaId = mediaId,
        position = position
    )

    private fun feature(mediaId: Long, sourceRevision: String) = PhotoFeatureEntity(
        volumeName = "external_primary",
        mediaId = mediaId,
        sourceRevision = sourceRevision,
        algorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
        embeddingVersion = AnalysisVersions.EMBEDDING_MODEL,
        embedding = FeatureCodec.encode(floatArrayOf(1f, 0f, 0f)),
        aestheticVersion = AnalysisVersions.NIMA_MODEL,
        nimaDistribution = FeatureCodec.encode(FloatArray(10) { 0.1f }),
        nimaMean = 6.0f,
        aestheticStatus = WorkspaceRepository.STATUS_VALID,
        qualitySignals = null,
        validity = null,
        status = WorkspaceRepository.STATUS_VALID,
        error = null,
        analyzedAtMs = 1L
    )

    private fun decision(mediaId: Long, decision: PhotoDecision, revision: Int) = PhotoDecisionEntity(
        volumeName = "external_primary",
        mediaId = mediaId,
        sourceRevision = "gen-$mediaId",
        decision = decision,
        decidedAtMs = 1L,
        decisionRevision = revision,
        originGroupId = "g:1"
    )

    private fun workspaceItem(mediaId: Long, dateKey: String) = MediaItemEntity(
        volumeName = "external_primary",
        mediaId = mediaId,
        uri = "content://media/external_primary/images/media/$mediaId",
        providerVersion = "1",
        generationModified = "gen-$mediaId",
        sizeBytes = 1024,
        mimeType = "image/jpeg",
        width = 100,
        height = 100,
        takenAtMs = 1_700_000_000_000 + mediaId,
        dateKey = dateKey,
        dateSource = DateSource.TAKEN,
        utcOffsetSeconds = null,
        bucketId = null,
        bucketName = null,
        formatSafety = FormatSafety.STATIC_VERIFIED,
        availability = Availability.AVAILABLE,
        indexedAtMs = 1L
    )
}

package app.sweepphoto.data.workspace

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sweepphoto.analysis.AnalysisDiagnostics
import app.sweepphoto.analysis.AnalysisResult
import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.analysis.DefectCheckGroup
import app.sweepphoto.analysis.DefectCheckResult
import app.sweepphoto.analysis.DefectCheckRunner
import app.sweepphoto.analysis.DefectCodec
import app.sweepphoto.analysis.DefectRules
import app.sweepphoto.analysis.EyeEvidence
import app.sweepphoto.analysis.EyeState
import app.sweepphoto.analysis.PhotoFeature
import app.sweepphoto.analysis.PhotoRef
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoFeatureEntity
import app.sweepphoto.data.db.SweepPhotoDatabase
import app.sweepphoto.media.MediaPermissionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ADR-0019 S3b acceptance support: the real Room-backed controller plus a fake Phase B checker
 * (no native models/MediaStore), covering the silent eye workflow end to end:
 *
 * - mixed group recommends the non-closed photo even when a closed photo has higher NIMA;
 * - all-closed group falls back to highest NIMA;
 * - unknown eye state is not excluded;
 * - a throwing checker degrades to NIMA-only and never fails the analysis;
 * - `similar_groups.defectRuleVersion`/`qualitySummary` and the per-photo
 *   `photo_features.qualitySignals` JSON are persisted from the check result;
 * - auto-pick still selects the reliable-closed photo for deletion (eye exclusion only affects the
 *   recommendation, ADR-0019 §2);
 * - the check runs once, after grouping/progressive preview and before Ready.
 */
@RunWith(AndroidJUnit4::class)
class WorkspaceDefectIntegrationTest {

    private lateinit var db: SweepPhotoDatabase
    private lateinit var controllerScope: CoroutineScope
    private lateinit var controller: DefaultWorkspaceController
    private var analysisRunnerCalls = 0
    private var analyzedPhotoCount = 0

    private val scope = AnalysisScope("2026-10-22", "2026-10-22")

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, SweepPhotoDatabase::class.java).build()
        controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        controllerScope.cancel()
        db.close()
    }

    @Test
    fun eyeCheckDrivesRecommendationAndPersistsDefectColumns() = runBlocking {
        seedPhotos()
        val checker = FakeDefectChecker(
            eyes = mapOf(
                mediaKey(1L) to eye(EyeState.CLOSED),
                mediaKey(2L) to eye(EyeState.OPEN),
                mediaKey(3L) to eye(EyeState.CLOSED),
                mediaKey(4L) to eye(EyeState.CLOSED),
                mediaKey(5L) to eye(EyeState.CLOSED),
                mediaKey(6L) to eye(EyeState.UNKNOWN)
            )
        )
        startController(checker)
        val ready = awaitReady()

        val byGroup = ready.groups.associateBy { it.groupId }
        assertEquals(3, byGroup.size)
        // Closed 9.0 vs open 7.0: the open photo is recommended.
        assertEquals(2L, byGroup.getValue(groupId(1, 2)).recommendedMediaId)
        assertEquals(7.0f, byGroup.getValue(groupId(1, 2)).confidence)
        // Whole group closed: NIMA-only fallback recommends the highest mean.
        assertEquals(3L, byGroup.getValue(groupId(3, 4)).recommendedMediaId)
        // Closed 9.0 vs unknown 7.0: unknown is never excluded, so it wins over the closed photo.
        assertEquals(6L, byGroup.getValue(groupId(5, 6)).recommendedMediaId)

        // Phase B ran once, on the multi-photo groups only, while the run was still grouping.
        assertEquals(1, checker.checkCount)
        assertEquals(3, checker.seenGroups.size)
        assertTrue(checker.seenGroups.all { group -> group.photos.size == 2 })
        assertTrue(checker.analysisAtCheck is AnalysisState.Grouping)
        val firstRef = checker.seenGroups.flatMap { it.photos }.first { it.mediaId == 1L }
        assertEquals("gen-1", firstRef.sourceRevision)
        assertEquals("content://media/${VOLUME}/images/media/1", firstRef.uri)

        // Group rows: rule version + runner summary are persisted verbatim for checked groups.
        val rows = db.similarGroupDao().groupsForScope(WorkspaceKeys.scopeKey(scope))
            .associateBy { it.groupId }
        assertEquals(3, rows.size)
        val expectedSummaries = checker.lastResult!!.groupSummaryByGroupId
        for (row in rows.values) {
            assertEquals(DefectRules.RULE_VERSION, row.defectRuleVersion)
            assertEquals(expectedSummaries.getValue(row.groupId), row.qualitySummary)
        }

        // Per-photo evidence is stored as internal JSON on the exact analysis-cache row.
        val features = db.photoFeatureDao().allForAlgorithm(AnalysisVersions.ANALYSIS_VERSION)
            .associateBy { it.mediaId }
        assertEquals((1L..6L).toSet(), features.keys)
        val statesByMediaId = features.mapValues { (_, row) ->
            DefectCodec.decodeEyeFromSignals(row.qualitySignals)?.state
        }
        assertEquals(EyeState.CLOSED, statesByMediaId.getValue(1L))
        assertEquals(EyeState.OPEN, statesByMediaId.getValue(2L))
        assertEquals(EyeState.CLOSED, statesByMediaId.getValue(3L))
        assertEquals(EyeState.CLOSED, statesByMediaId.getValue(4L))
        assertEquals(EyeState.CLOSED, statesByMediaId.getValue(5L))
        assertEquals(EyeState.UNKNOWN, statesByMediaId.getValue(6L))
        assertEquals(
            DefectRules.RULE_VERSION,
            DefectCodec.decodeEyeFromSignals(features.getValue(1L).qualitySignals)?.ruleVersion
        )
    }

    @Test
    fun checkerFailureFallsBackToNimaOnlyWithoutFailingAnalysis() = runBlocking {
        seedPhotos()
        startController(FakeDefectChecker(fail = true))

        val ready = awaitReady()

        // The analysis still completes: no UI error, no failure state.
        assertTrue(ready.analysis is AnalysisState.Ready)
        val byGroup = ready.groups.associateBy { it.groupId }
        assertEquals(3, byGroup.size)
        assertEquals(1L, byGroup.getValue(groupId(1, 2)).recommendedMediaId)
        assertEquals(3L, byGroup.getValue(groupId(3, 4)).recommendedMediaId)
        assertEquals(5L, byGroup.getValue(groupId(5, 6)).recommendedMediaId)

        val rows = db.similarGroupDao().groupsForScope(WorkspaceKeys.scopeKey(scope))
        assertEquals(3, rows.size)
        val features: List<PhotoFeatureEntity> =
            db.photoFeatureDao().allForAlgorithm(AnalysisVersions.ANALYSIS_VERSION)
        assertEquals(6, features.size)
        for (row in rows) {
            assertEquals(0, row.defectRuleVersion)
            assertNull(row.qualitySummary)
        }
        for (feature in features) {
            assertNull(feature.qualitySignals)
        }
    }

    @Test
    fun autoPickStillMarksReliableClosedPhotosForDeletion() = runBlocking {
        seedPhotos()
        startController(
            FakeDefectChecker(
                eyes = mapOf(
                    mediaKey(1L) to eye(EyeState.CLOSED),
                    mediaKey(2L) to eye(EyeState.OPEN),
                    mediaKey(3L) to eye(EyeState.CLOSED),
                    mediaKey(4L) to eye(EyeState.CLOSED),
                    mediaKey(5L) to eye(EyeState.CLOSED),
                    mediaKey(6L) to eye(EyeState.UNKNOWN)
                )
            )
        )
        awaitReady()

        val pick = controller.autoPick(1)
        assertEquals(listOf(groupId(1, 2)), pick.appliedGroupIds)
        assertEquals(setOf(2L), controller.state.value.draft.getValue(groupId(1, 2)))
        val save = controller.save()
        assertNull(save.error)

        val decisions = db.photoDecisionDao().forMediaIds((1L..6L).toList())
            .associateBy { it.mediaId }
        // The open recommendation is kept; the reliable-closed photo becomes pending deletion.
        assertEquals(PhotoDecision.KEEP, decisions.getValue(2L).decision)
        assertEquals(PhotoDecision.PENDING, decisions.getValue(1L).decision)
    }

    @Test
    fun defectCheckRunsOnceAfterProgressivePreviewAndBeforeReady() = runBlocking {
        seedEightPhotos()
        val checker = FakeDefectChecker(eyes = emptyMap())
        startController(checker, delayPerPhotoMs = 15)
        val ready = awaitReady()

        assertEquals(1, checker.checkCount)
        assertTrue(checker.analysisAtCheck is AnalysisState.Grouping)
        // The final checked rows are what Ready shows; the display-only preview was replaced.
        assertTrue(ready.previewGroups.isEmpty())
        val rows = db.similarGroupDao().groupsForScope(WorkspaceKeys.scopeKey(scope))
        assertEquals(4, rows.size)
        for (row in rows) {
            assertEquals(DefectRules.RULE_VERSION, row.defectRuleVersion)
        }
        // All eye states unknown -> recommendation is exactly the NIMA-only maximum.
        val byGroup = ready.groups.associateBy { it.groupId }
        assertEquals(1L, byGroup.getValue(groupId(1, 2)).recommendedMediaId)
        assertEquals(3L, byGroup.getValue(groupId(3, 4)).recommendedMediaId)
        assertEquals(5L, byGroup.getValue(groupId(5, 6)).recommendedMediaId)
        assertEquals(7L, byGroup.getValue(groupId(7, 8)).recommendedMediaId)
    }

    @Test
    fun cacheEnabledReusesScopeGroupsAndPerGroupDefectChecks() = runBlocking {
        seedPhotos()
        val checker = FakeDefectChecker(
            eyes = mapOf(
                mediaKey(1L) to eye(EyeState.CLOSED),
                mediaKey(2L) to eye(EyeState.OPEN),
                mediaKey(3L) to eye(EyeState.CLOSED),
                mediaKey(4L) to eye(EyeState.CLOSED),
                mediaKey(5L) to eye(EyeState.CLOSED),
                mediaKey(6L) to eye(EyeState.UNKNOWN)
            )
        )
        startController(checker, persistAnalysisCache = true)
        val ready1 = awaitReady()
        assertEquals(1, analysisRunnerCalls)
        assertEquals(6, analyzedPhotoCount)
        assertEquals(1, checker.checkCount)

        // Fresh controller over the same Room DB hits Tier 1 exact-scope cache: 0 Phase A, 0 Phase B.
        val restarted = createController(checker, persistAnalysisCache = true).also {
            checker.onCheck = { it.state.value.analysis }
        }
        restarted.start(scope)
        val ready2 = withTimeout(10_000) {
            restarted.state.first { it.analysis is AnalysisState.Ready && it.groups.isNotEmpty() }
        }
        assertEquals(1, analysisRunnerCalls)
        assertEquals(6, analyzedPhotoCount)
        assertEquals(1, checker.checkCount)
        assertEquals(
            ready1.groups.associate { it.groupId to it.recommendedMediaId },
            ready2.groups.associate { it.groupId to it.recommendedMediaId }
        )

        // Modifying only photo 1 invalidates Phase A for photo 1 and Phase B only for group (1, 2).
        val edited = db.mediaItemDao().photosByMediaIds(listOf(1L)).single().copy(generationModified = "gen-1-v2")
        db.mediaItemDao().upsertAll(listOf(edited))
        val afterEdit = createController(checker, persistAnalysisCache = true).also {
            checker.onCheck = { it.state.value.analysis }
        }
        afterEdit.start(scope)
        val ready3 = withTimeout(10_000) {
            afterEdit.state.first { it.analysis is AnalysisState.Ready && it.groups.isNotEmpty() }
        }
        assertEquals(2, analysisRunnerCalls)
        assertEquals(7, analyzedPhotoCount)
        assertEquals(2, checker.checkCount)
        assertEquals(listOf(groupId(1, 2)), checker.seenGroups.map { it.groupId })
        val byGroup3 = ready3.groups.associateBy { it.groupId }
        assertEquals(2L, byGroup3.getValue(groupId(1, 2)).recommendedMediaId)
        assertEquals(3L, byGroup3.getValue(groupId(3, 4)).recommendedMediaId)
        assertEquals(6L, byGroup3.getValue(groupId(5, 6)).recommendedMediaId)
    }

    @Test
    fun cacheDisabledSkipsRoomCacheReadsAndWritesWhileKeepingDecisions() = runBlocking {
        seedPhotos()
        // Pre-seed stale Room features/groups that would mislead an enabled cache.
        val staleScopeKey = WorkspaceKeys.scopeKey(scope)
        db.photoFeatureDao().upsertAll(
            (1L..6L).map { id ->
                PhotoFeatureEntity(
                    volumeName = VOLUME,
                    mediaId = id,
                    sourceRevision = "gen-$id",
                    algorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
                    embeddingVersion = AnalysisVersions.EMBEDDING_MODEL,
                    embedding = ByteArray(16) { 0 },
                    aestheticVersion = AnalysisVersions.NIMA_MODEL,
                    nimaDistribution = ByteArray(40) { 0 },
                    nimaMean = 99f,
                    aestheticStatus = WorkspaceRepository.STATUS_VALID,
                    qualitySignals = DefectCodec.encodePhotoSignals(eye(EyeState.OPEN), null),
                    validity = null,
                    status = WorkspaceRepository.STATUS_VALID,
                    error = null,
                    analyzedAtMs = 1L
                )
            }
        )
        db.similarGroupDao().replaceAll(
            staleScopeKey,
            listOf(
                app.sweepphoto.data.db.SimilarGroupEntity(
                    groupId = groupId(1, 2),
                    scopeKey = staleScopeKey,
                    day = "2026-10-22",
                    revision = 1,
                    algorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
                    recommendedVolumeName = VOLUME,
                    recommendedMediaId = 1L,
                    confidence = 99f,
                    defectRuleVersion = DefectRules.RULE_VERSION,
                    qualitySummary = null,
                    createdAtMs = 1L
                )
            ),
            listOf(
                app.sweepphoto.data.db.SimilarGroupMemberEntity(groupId(1, 2), VOLUME, 1L, 0),
                app.sweepphoto.data.db.SimilarGroupMemberEntity(groupId(1, 2), VOLUME, 2L, 1)
            )
        )

        val checker = FakeDefectChecker(
            eyes = mapOf(
                mediaKey(1L) to eye(EyeState.CLOSED),
                mediaKey(2L) to eye(EyeState.OPEN)
            )
        )
        controller = createController(checker, persistAnalysisCache = false)
        checker.onCheck = { controller.state.value.analysis }
        // Before any run finishes, HomeSummary with cache disabled ignores the seeded stale Room rows.
        assertEquals(0, controller.loadSummary(scope).groupCount)
        controller.start(scope)

        val ready1 = awaitReady()
        // Active session still exposes the in-memory computed groups on HomeSummary without writing Room.
        assertEquals(3, controller.loadSummary(scope).groupCount)
        assertEquals(1, analysisRunnerCalls)
        assertEquals(6, analyzedPhotoCount)
        assertEquals(1, checker.checkCount)
        // Fresh analysis beats stale cached recommendation 1L -> recommends OPEN 2L.
        assertEquals(
            2L,
            ready1.groups.first { it.groupId == groupId(1, 2) }.recommendedMediaId
        )

        // Room cache tables stay untouched (stale rows not overwritten, 0 analysis_jobs written).
        assertEquals(0, queryCount("SELECT COUNT(*) FROM analysis_jobs"))
        assertEquals(
            1L,
            db.similarGroupDao().groupsForScope(staleScopeKey).single().recommendedMediaId
        )
        assertTrue(
            db.photoFeatureDao().allForAlgorithm(AnalysisVersions.ANALYSIS_VERSION)
                .all { it.nimaMean == 99f }
        )

        // Second analysis run with cache disabled re-runs everything from scratch.
        controller.start(scope)
        withTimeout(10_000) {
            controller.state.first { it.analysis is AnalysisState.Ready && analyzedPhotoCount == 12 }
        }
        assertEquals(2, analysisRunnerCalls)
        assertEquals(12, analyzedPhotoCount)
        assertEquals(2, checker.checkCount)

        // User save/decisions STILL persist in Room even when analysis caching is disabled.
        val pick = controller.autoPick(1)
        assertEquals(listOf(groupId(1, 2)), pick.appliedGroupIds)
        val save = controller.save()
        assertNull(save.error)
        val decisions = db.photoDecisionDao().forMediaIds((1L..6L).toList()).associateBy { it.mediaId }
        assertEquals(PhotoDecision.KEEP, decisions.getValue(2L).decision)
        assertEquals(PhotoDecision.PENDING, decisions.getValue(1L).decision)
    }

    @Test
    fun overlappingScopeEditInvalidatesStaleGroupCache() = runBlocking {
        db.mediaItemDao().upsertAll(
            listOf(
                mediaItem(mediaId = 2L, dateKey = "2026-10-20"),
                mediaItem(mediaId = 1L, dateKey = "2026-10-22"),
                mediaItem(mediaId = 3L, dateKey = "2026-10-23")
            )
        )
        val scopeA = AnalysisScope("2026-10-20", "2026-10-22")
        val scopeB = AnalysisScope("2026-10-22", "2026-10-23")

        val eyeMap = mutableMapOf(
            mediaKey(1L) to eye(EyeState.OPEN),
            mediaKey(2L) to eye(EyeState.OPEN),
            mediaKey(3L) to eye(EyeState.OPEN)
        )
        val dynamicChecker = DefectCheckRunner { groups ->
            FakeDefectChecker(eyes = eyeMap.toMap()).check(groups)
        }
        val sameEmbedding = floatArrayOf(1f, 0f, 0f, 0f)
        fun controllerWithClusteredEmbedding(checker: DefectCheckRunner): DefaultWorkspaceController =
            DefaultWorkspaceController(
                repository = WorkspaceRepository(db),
                analysisRunner = AnalysisRunner { photos ->
                    analysisRunnerCalls++
                    photos.map { photo ->
                        analyzedPhotoCount++
                        success(photo).let { res ->
                            res.copy(feature = res.feature.copy(embedding = sameEmbedding))
                        }
                    }
                },
                permissionState = PermissionStateProvider { MediaPermissionState.FULL },
                defectChecker = checker,
                clock = System::currentTimeMillis,
                controllerScope = controllerScope,
                persistAnalysisCache = true
            )

        // 1. Analyze Scope A: p1 (OPEN, 9.0) + p2 (OPEN, 7.0) -> g12 recommends 1L.
        val ctrlA1 = controllerWithClusteredEmbedding(dynamicChecker)
        ctrlA1.start(scopeA)
        val readyA1 = withTimeout(10_000) {
            ctrlA1.state.first { it.analysis is AnalysisState.Ready && it.groups.isNotEmpty() }
        }
        assertEquals(1L, readyA1.groups.single().recommendedMediaId)

        // Advance clock > 1ms, edit p1 sourceRevision + flip p1 to CLOSED, and analyze overlapping Scope B (p1 + p3).
        delay(10)
        val editedP1 = db.mediaItemDao().photosByMediaIds(listOf(1L)).single()
            .copy(generationModified = "gen-1-v2")
        db.mediaItemDao().upsertAll(listOf(editedP1))
        eyeMap[mediaKey(1L)] = eye(EyeState.CLOSED)

        val ctrlB = controllerWithClusteredEmbedding(dynamicChecker)
        ctrlB.start(scopeB)
        withTimeout(10_000) {
            ctrlB.state.first { it.analysis is AnalysisState.Ready && it.groups.isNotEmpty() }
        }

        // 2. Return to Scope A: stale g12 (from rev1) must NOT be served by Tier 1 or Tier 2.
        var scopeACheckerCalls = 0
        val countingChecker = DefectCheckRunner { groups ->
            scopeACheckerCalls++
            dynamicChecker.check(groups)
        }
        val ctrlA2 = controllerWithClusteredEmbedding(countingChecker)
        val callsBefore = analyzedPhotoCount
        ctrlA2.start(scopeA)
        val readyA2 = withTimeout(10_000) {
            ctrlA2.state.first { it.analysis is AnalysisState.Ready && it.groups.isNotEmpty() }
        }
        assertEquals(callsBefore, analyzedPhotoCount)
        assertEquals(1, scopeACheckerCalls)
        assertEquals(2L, readyA2.groups.single().recommendedMediaId)
    }

    private fun queryCount(sql: String): Int =
        db.openHelper.readableDatabase.query(sql).use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }

    // ---------------------------------------------------------------- helpers

    private class FakeDefectChecker(
        private val eyes: Map<String, EyeEvidence> = emptyMap(),
        private val fail: Boolean = false
    ) : DefectCheckRunner {

        var checkCount: Int = 0
        var seenGroups: List<DefectCheckGroup> = emptyList()
        var lastResult: DefectCheckResult? = null
        /** Captures the controller state at the moment the check runs (set after construction). */
        var onCheck: (() -> AnalysisState)? = null
        var analysisAtCheck: AnalysisState? = null

        override suspend fun check(groups: List<DefectCheckGroup>): DefectCheckResult {
            checkCount++
            seenGroups = groups
            analysisAtCheck = onCheck?.invoke()
            if (fail) error("fake defect checker failure")
            val summaries = groups.associate { group ->
                val states = group.photos.map { photo ->
                    eyes[photo.mediaKey]?.state ?: EyeState.UNKNOWN
                }
                group.groupId to summaryJson(states)
            }
            return DefectCheckResult(
                eyeByMediaKey = eyes,
                groupSummaryByGroupId = summaries
            ).also { lastResult = it }
        }

        private fun summaryJson(states: List<EyeState>): String {
            val closed = states.count { it == EyeState.CLOSED }
            val unknown = states.count { it != EyeState.OPEN && it != EyeState.CLOSED }
            return """{"schema":1,"ruleVersion":${DefectRules.RULE_VERSION},""" +
                """"checked":${states.size},"closed":$closed,"unknown":$unknown}"""
        }
    }

    private fun createController(
        defectChecker: DefectCheckRunner?,
        delayPerPhotoMs: Long = 0,
        persistAnalysisCache: Boolean = true
    ): DefaultWorkspaceController = DefaultWorkspaceController(
        repository = WorkspaceRepository(db),
        analysisRunner = AnalysisRunner { photos ->
            analysisRunnerCalls++
            photos.map { photo ->
                if (delayPerPhotoMs > 0) delay(delayPerPhotoMs)
                analyzedPhotoCount++
                success(photo)
            }
        },
        permissionState = PermissionStateProvider { MediaPermissionState.FULL },
        defectChecker = defectChecker,
        clock = System::currentTimeMillis,
        controllerScope = controllerScope,
        persistAnalysisCache = persistAnalysisCache
    )

    private suspend fun startController(
        defectChecker: DefectCheckRunner?,
        delayPerPhotoMs: Long = 0,
        persistAnalysisCache: Boolean = true
    ) {
        controller = createController(defectChecker, delayPerPhotoMs, persistAnalysisCache)
        (defectChecker as? FakeDefectChecker)?.onCheck = { controller.state.value.analysis }
        controller.start(scope)
    }

    private suspend fun awaitReady(): WorkspaceState = withTimeout(10_000) {
        controller.state.first { state ->
            state.analysis is AnalysisState.Ready && state.groups.isNotEmpty()
        }
    }

    private fun eye(state: EyeState) = EyeEvidence(state = state)

    private fun mediaKey(mediaId: Long): String = "$VOLUME:$mediaId"

    private fun groupId(vararg mediaIds: Long): String =
        "g:" + mediaIds.joinToString(",") { mediaKey(it) }

    private fun success(photo: PhotoRef): AnalysisResult.Success {
        val embedding = when (photo.mediaId) {
            1L, 2L -> floatArrayOf(1f, 0f, 0f, 0f)
            3L, 4L -> floatArrayOf(0f, 1f, 0f, 0f)
            5L, 6L -> floatArrayOf(0f, 0f, 1f, 0f)
            else -> floatArrayOf(0f, 0f, 0f, 1f)
        }
        val mean = when (photo.mediaId) {
            1L, 5L, 7L -> 9.0
            2L, 3L, 6L, 8L -> 7.0
            else -> 6.5
        }
        return AnalysisResult.Success(
            feature = PhotoFeature(
                photo = photo,
                largeWidth = 100,
                largeHeight = 100,
                embedding = embedding,
                nimaDistribution = FloatArray(10) { 0.1f },
                nimaMean = mean,
                modelVersion = AnalysisVersions.MODEL_VERSION,
                analysisVersion = AnalysisVersions.ANALYSIS_VERSION,
                decodeMs = 0.0,
                preprocessMs = 0.0,
                embedMs = 0.0,
                nimaMs = 0.0
            ),
            diagnostics = AnalysisDiagnostics(
                sourceOrientation = 1,
                sourceWidth = 100,
                sourceHeight = 100,
                decodedWidth = 100,
                decodedHeight = 100,
                sourceColorSpace = "sRGB IEC61966-2.1",
                sourceIccSha256 = null,
                decodePath = "test",
                largeInputSha256 = "test",
                nimaInputSha256 = "test"
            )
        )
    }

    private suspend fun seedPhotos() = seedMediaItems(1L..6L)

    private suspend fun seedEightPhotos() = seedMediaItems(1L..8L)

    private suspend fun seedMediaItems(mediaIds: LongRange) {
        db.mediaItemDao().upsertAll(mediaIds.map { mediaItem(it) })
    }

    private fun mediaItem(mediaId: Long, dateKey: String = "2026-10-22") = MediaItemEntity(
        volumeName = VOLUME,
        mediaId = mediaId,
        uri = "content://media/$VOLUME/images/media/$mediaId",
        providerVersion = "prov",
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

    private companion object {
        const val VOLUME = "external_primary"
    }
}

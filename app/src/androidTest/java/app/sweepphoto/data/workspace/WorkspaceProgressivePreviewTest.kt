package app.sweepphoto.data.workspace

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sweepphoto.analysis.AnalysisDiagnostics
import app.sweepphoto.analysis.AnalysisResult
import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.analysis.PhotoFeature
import app.sweepphoto.analysis.PhotoRef
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ADR-0016 acceptance: while a scope analysis runs, the controller publishes the groups formed by
 * the already analysed photos as `previewGroups`; when it becomes Ready the exact final grouping
 * replaces them with the same membership. A deliberately slow fake runner keeps the analysis in the
 * `Analyzing` state long enough to observe the progressive states.
 */
@RunWith(AndroidJUnit4::class)
class WorkspaceProgressivePreviewTest {

    private lateinit var db: SweepPhotoDatabase
    private lateinit var controllerScope: CoroutineScope
    private lateinit var controller: DefaultWorkspaceController

    private val scope = AnalysisScope("2026-10-21", "2026-10-22")

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, SweepPhotoDatabase::class.java).build()
        controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        controller = DefaultWorkspaceController(
            repository = WorkspaceRepository(db),
            analysisRunner = AnalysisRunner { photos ->
                // ~120 ms per photo so the progressive states are observable.
                photos.map { photo ->
                    delay(120)
                    success(photo)
                }
            },
            permissionState = PermissionStateProvider { MediaPermissionState.FULL },
            clock = System::currentTimeMillis,
            controllerScope = controllerScope
        )
    }

    @After
    fun tearDown() {
        controllerScope.cancel()
        db.close()
    }

    @Test
    fun publishesGroupsWhileAnalysingThenReplacesThemWithTheExactFinalGrouping() = runBlocking {
        seedPhotos()
        controller.start(scope)

        val progressive = withTimeout(10_000) {
            controller.state.first { state ->
                state.analysis is AnalysisState.Analyzing && state.previewGroups.isNotEmpty()
            }
        }
        // The newest analysed photos are 2026-10-22 ids 8/7/6/5; their preview group must already
        // show while the remaining photos are still being analysed.
        assertTrue(progressive.analysis is AnalysisState.Analyzing)
        val previewGroup = progressive.previewGroups.first()
        assertEquals("2026-10-22", previewGroup.day)
        assertTrue(previewGroup.photos.size in 2..4)
        assertTrue(previewGroup.photos.all { it.mediaId in setOf(5L, 6L, 7L, 8L) })
        assertEquals(WorkspaceGroupState.PENDING, previewGroup.state)
        // Preview groups are display-only until Ready: no draft/selection is derived from them.
        assertEquals(emptyMap<String, Set<Long>>(), progressive.draft)

        val ready = withTimeout(10_000) {
            controller.state.first { it.analysis is AnalysisState.Ready }
        }
        assertTrue(ready.previewGroups.isEmpty())

        val multiGroups = ready.groups.filter { it.photos.size > 1 }
        assertEquals(2, multiGroups.size)
        // Same members and recommendation as the progressive preview.
        val newest = multiGroups.first { it.day == "2026-10-22" }
        assertEquals(listOf(5L, 6L, 7L, 8L), newest.photos.map { it.mediaId })
        assertEquals(6L, newest.recommendedMediaId)
        val oldest = multiGroups.first { it.day == "2026-10-21" }
        assertEquals(listOf(1L, 2L, 3L, 4L), oldest.photos.map { it.mediaId })
        assertEquals(3L, oldest.recommendedMediaId)
    }

    @Test
    fun pendingDecisionRefreshRemovesPhotoDuringAnalysisAndAtReady() = runBlocking {
        seedPhotos()
        controller.start(scope)
        val preview = withTimeout(10_000) {
            controller.state.first { it.analysis is AnalysisState.Analyzing && it.previewGroups.isNotEmpty() }
        }
        val photo = preview.previewGroups.first().photos.first()
        db.photoDecisionDao().upsert(PhotoDecisionEntity(
            volumeName = photo.volumeName, mediaId = photo.mediaId,
            sourceRevision = photo.sourceRevision, decision = PhotoDecision.PENDING,
            decidedAtMs = 1L, decisionRevision = 1, originGroupId = null
        ))
        controller.refreshFacts()
        assertTrue(controller.state.value.previewGroups.flatMap { it.photos }.none { it.mediaKey == photo.mediaKey })
        val ready = withTimeout(10_000) { controller.state.first { it.analysis is AnalysisState.Ready } }
        assertTrue(ready.groups.flatMap { it.photos }.none { it.mediaKey == photo.mediaKey })
        assertEquals(PhotoDecision.PENDING, db.photoDecisionDao().find(photo.volumeName, photo.mediaId)?.decision)
    }

    // ---------------------------------------------------------------- helpers

    /**
     * ADR-0016 follow-up: a re-entered scope whose features are already cached must still show its
     * groups right away. The cached prefix is grouped synchronously at analysis start, before the
     * remaining photos are decoded and before the eye/blur pass that ends with Ready.
     */
    @Test
    fun cachedPrefixPublishesPreviewBeforeTheRemainingPhotosAreAnalysed() = runBlocking {
        seedPhotos()
        seedCachedFeatures(1L..6L)
        controller.start(scope)
        val preview = withTimeout(5_000) {
            controller.state.first {
                it.analysis is AnalysisState.Analyzing && it.previewGroups.isNotEmpty()
            }
        }
        val analysing = preview.analysis as AnalysisState.Analyzing
        // The cached prefix is published as soon as the first decoded result arrives, before the
        // remaining photo is analysed (analysed count still below the scope total).
        assertTrue(analysing.processed < analysing.total)
        assertTrue(
            preview.previewGroups.first { it.day == "2026-10-22" }.photos.map { it.mediaId }
                .containsAll(listOf(5L, 6L))
        )
        val ready = withTimeout(10_000) { controller.state.first { it.analysis is AnalysisState.Ready } }
        // Photos 7/8 share the same embedding, so the final grouping adds them to the preview group.
        assertEquals(
            listOf(5L, 6L, 7L, 8L),
            ready.groups.first { it.day == "2026-10-22" }.photos.map { it.mediaId }
        )
    }

    private suspend fun seedCachedFeatures(ids: LongRange) {
        val repository = WorkspaceRepository(db)
        for (id in ids) {
            repository.saveFeatureSuccess(
                feature(
                    PhotoRef(
                        volumeName = VOLUME,
                        mediaId = id,
                        uri = "content://media/$VOLUME/images/media/$id",
                        sourceRevision = "gen-$id"
                    )
                ),
                analyzedAtMs = 1L
            )
        }
    }

    private fun feature(photo: PhotoRef): PhotoFeature {
        val embedding = if (photo.mediaId <= 4L) {
            floatArrayOf(1f, 0f, 0f)
        } else {
            floatArrayOf(0f, 1f, 0f)
        }
        val mean = when (photo.mediaId) {
            1L -> 5.0
            2L -> 6.0
            3L -> 7.0
            4L -> 6.0
            5L -> 6.0
            6L -> 7.0
            7L -> 5.0
            else -> 6.0
        }
        return PhotoFeature(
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
        )
    }

    private fun success(photo: PhotoRef): AnalysisResult.Success {
        return AnalysisResult.Success(
            feature = feature(photo),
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

    private suspend fun seedPhotos() {
        db.mediaItemDao().upsertAll(
            (1L..8L).map { mediaId ->
                val day = if (mediaId <= 4L) "2026-10-21" else "2026-10-22"
                MediaItemEntity(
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
                    dateKey = day,
                    dateSource = DateSource.TAKEN,
                    utcOffsetSeconds = null,
                    bucketId = null,
                    bucketName = null,
                    formatSafety = FormatSafety.STATIC_VERIFIED,
                    availability = Availability.AVAILABLE,
                    indexedAtMs = 1L
                )
            }
        )
    }

    private companion object {
        const val VOLUME = "external_primary"
    }
}

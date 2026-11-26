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
import app.sweepphoto.data.deletion.DefaultDeletionController
import app.sweepphoto.data.deletion.DeletionRepository
import app.sweepphoto.data.deletion.FormatInspectionSource
import app.sweepphoto.data.deletion.MediaKey
import app.sweepphoto.data.deletion.MediaPresence
import app.sweepphoto.data.deletion.MediaPresenceChecker
import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.DeletionBatchEntity
import app.sweepphoto.data.db.DeletionBatchState
import app.sweepphoto.data.db.DeletionItemEntity
import app.sweepphoto.data.db.DeletionItemState
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity
import app.sweepphoto.data.db.SweepPhotoDatabase
import app.sweepphoto.media.DetectedImageFormat
import app.sweepphoto.media.FormatInspection
import app.sweepphoto.media.MediaPermissionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/**
 * D5 acceptance support: exercises the real Room-backed controller end to end with a fake analysis
 * runner (no native models / no MediaStore), covering the atomic save/undo and the
 * permission/source/decision conflict paths that must never write a partial batch.
 */
@RunWith(AndroidJUnit4::class)
class WorkspaceControllerSaveTest {

    private lateinit var db: SweepPhotoDatabase
    private lateinit var controllerScope: CoroutineScope
    private lateinit var controller: DefaultWorkspaceController
    private var permission: MediaPermissionState = MediaPermissionState.FULL
    private val analysisCalls = AtomicInteger()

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
    fun autoPickWritesDraftOnlyThenSavesAndUndoesAtomically() = runBlocking {
        seedPhotos()
        startController()
        val ready = awaitReady()
        assertEquals(2, ready.groups.size)
        assertEquals(2, ready.counts.pendingGroups)
        assertEquals(2, ready.counts.autoPickableGroups)

        val pick = controller.autoPick(1)

        assertEquals(2, pick.available)
        assertEquals(listOf(FIRST_GROUP_ID), pick.appliedGroupIds)
        val afterPick = controller.state.value
        assertEquals(1, afterPick.counts.touchedGroups)
        assertEquals(1, afterPick.counts.autoPickableGroups)
        assertEquals(setOf(1L), afterPick.draft[FIRST_GROUP_ID])
        // autoPick is draft-only: decisions and originals untouched.
        assertEquals(0, decisionRows().size)
        assertEquals(4, db.mediaItemDao().photosByMediaIds(listOf(1L, 2L, 3L, 4L)).size)

        val save = controller.save()

        assertNull(save.error)
        assertEquals(1, save.savedGroups)
        assertEquals(1, save.keptCount)
        assertEquals(1, save.pendingCount)
        val decisions = decisionRows().associateBy { it.mediaId }
        assertEquals(2, decisions.size)
        assertEquals(PhotoDecision.KEEP, decisions.getValue(1L).decision)
        assertEquals(FIRST_GROUP_ID, decisions.getValue(1L).originGroupId)
        assertEquals(PhotoDecision.PENDING, decisions.getValue(2L).decision)
        assertNull(decisions[3L])
        assertNull(decisions[4L])
        val afterSave = controller.state.value
        assertEquals(emptyMap<String, Set<Long>>(), afterSave.draft)
        val savedGroup = afterSave.groups.first { it.groupId == FIRST_GROUP_ID }
        // ADR-0010: the save's PENDING (to-delete) member is a staged entry and is hidden from the
        // group preview, so only the kept photo remains visible.
        assertEquals(listOf(1L), savedGroup.photos.map { it.mediaId })
        assertEquals(WorkspaceGroupState.SINGLE_KEEP, savedGroup.state)
        assertEquals(setOf(1L), savedGroup.keptMediaIds)
        assertEquals(WorkspaceGroupState.PENDING, afterSave.groups.first { it.groupId != FIRST_GROUP_ID }.state)
        assertEquals(0, afterSave.counts.savedGroups)
        assertEquals(1, afterSave.counts.singleKeepGroups)
        // Saved choices never move or delete the originals.
        assertEquals(4, db.mediaItemDao().photosByMediaIds(listOf(1L, 2L, 3L, 4L)).size)

        val undo = controller.undoLastSave()

        assertTrue(undo.restored)
        assertEquals(0, decisionRows().size)
        val afterUndo = controller.state.value
        assertEquals(setOf(1L), afterUndo.draft[FIRST_GROUP_ID])
        assertEquals(WorkspaceGroupState.PENDING, afterUndo.groups.first { it.groupId == FIRST_GROUP_ID }.state)
        assertNull(afterUndo.lastSave)
        assertEquals(0, afterUndo.counts.savedGroups)
    }

    @Test
    fun reanalysisKeepsSavedChoicesAndServesFromCache() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.autoPick(1)
        controller.save()
        val callsAfterFirstRun = analysisCalls.get()

        controller.start(scope)
        val readyAgain = awaitReady()

        // Same scope + sourceRevision -> every photo came from the feature cache (no new decodes).
        assertEquals(callsAfterFirstRun, analysisCalls.get())
        val savedGroup = readyAgain.groups.first { it.groupId == FIRST_GROUP_ID }
        assertEquals(listOf(1L), savedGroup.photos.map { it.mediaId }) // staged PENDING member hidden
        assertEquals(WorkspaceGroupState.SINGLE_KEEP, savedGroup.state)
        assertEquals(setOf(1L), savedGroup.keptMediaIds)
        assertEquals(WorkspaceGroupState.PENDING, readyAgain.groups.first { it.groupId != FIRST_GROUP_ID }.state)
        assertEquals(2, decisionRows().size)
    }

    @Test
    fun groupCacheAndSavedDecisionsSurviveAControllerRestart() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.autoPick(1)
        controller.save()
        val callsBeforeRestart = analysisCalls.get()

        // Fresh controller over the same database = process restart with persisted facts.
        val restarted = createController()
        restarted.start(scope)
        val ready = withTimeout(10_000) {
            restarted.state.first { state ->
                state.analysis is AnalysisState.Ready && state.groups.isNotEmpty()
            }
        }

        assertEquals(callsBeforeRestart, analysisCalls.get())
        val saved = ready.groups.first { it.groupId == FIRST_GROUP_ID }
        assertEquals(listOf(1L), saved.photos.map { it.mediaId }) // staged PENDING member hidden
        assertEquals(WorkspaceGroupState.SINGLE_KEEP, saved.state)
        assertEquals(setOf(1L), saved.keptMediaIds)
        assertEquals(2, decisionRows().size)
        assertEquals(0, ready.counts.savedGroups)
        assertEquals(1, ready.counts.singleKeepGroups)
    }

    @Test
    fun decisionRevisionConflictRejectsWholeBatchAndKeepsDraft() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.autoPick(1)
        // Another writer changed a member decision after the draft snapshot was taken.
        db.photoDecisionDao().upsert(
            PhotoDecisionEntity(
                volumeName = VOLUME,
                mediaId = 2L,
                sourceRevision = "gen-2",
                decision = PhotoDecision.KEEP,
                decidedAtMs = 1L,
                decisionRevision = 1,
                originGroupId = "elsewhere"
            )
        )

        val result = controller.save()

        assertEquals(SaveError.Conflict(listOf("$VOLUME:2")), result.error)
        assertEquals(0, result.savedGroups)
        assertEquals(1, decisionRows().size)
        assertEquals("elsewhere", decisionRows().single().originGroupId)
        assertEquals(setOf(1L), controller.state.value.draft[FIRST_GROUP_ID])
    }

    @Test
    fun sourceChangeRejectsWholeBatchAndWritesNothing() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.autoPick(1)
        val changed = db.mediaItemDao().photosByMediaIds(listOf(2L)).single()
        db.mediaItemDao().upsertAll(listOf(changed.copy(generationModified = "gen-changed")))

        val result = controller.save()

        assertEquals(SaveError.SourceChanged(listOf("$VOLUME:2")), result.error)
        assertEquals(0, decisionRows().size)
        assertEquals(setOf(1L), controller.state.value.draft[FIRST_GROUP_ID])
    }

    @Test
    fun missingSourceRejectsWholeBatchAndWritesNothing() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.autoPick(1)
        val gone = db.mediaItemDao().photosByMediaIds(listOf(2L)).single()
        db.mediaItemDao().upsertAll(listOf(gone.copy(availability = Availability.MISSING)))

        val result = controller.save()

        assertEquals(SaveError.SourceChanged(listOf("$VOLUME:2")), result.error)
        assertEquals(0, decisionRows().size)
        assertEquals(setOf(1L), controller.state.value.draft[FIRST_GROUP_ID])
    }

    @Test
    fun revokedPermissionRejectsSaveAndKeepsDraft() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.autoPick(1)
        permission = MediaPermissionState.NONE

        val result = controller.save()

        assertEquals(SaveError.PermissionChanged, result.error)
        assertEquals(0, decisionRows().size)
        assertEquals(setOf(1L), controller.state.value.draft[FIRST_GROUP_ID])
    }

    @Test
    fun zeroKeepGroupIsRejectedWithoutWriting() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.setDraft(FIRST_GROUP_ID, emptySet())

        val result = controller.save()

        assertEquals(SaveError.EmptyKeep(listOf(FIRST_GROUP_ID)), result.error)
        assertEquals(0, decisionRows().size)
    }

    @Test
    fun saveWithoutTouchedGroupsDoesNothing() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()

        val result = controller.save()

        assertEquals(SaveError.EmptyKeep(emptyList()), result.error)
        assertEquals(0, decisionRows().size)
    }

    @Test
    fun protectedMemberIsNeverMarkedPending() = runBlocking {
        seedPhotos(specialMediaIds = setOf(2L))
        startController()
        awaitReady()
        controller.autoPick(1)

        val result = controller.save()

        assertNull(result.error)
        assertEquals(1, result.keptCount)
        assertEquals(0, result.pendingCount)
        val decisions = decisionRows().associateBy { it.mediaId }
        assertEquals(setOf(1L), decisions.keys)
        assertEquals(PhotoDecision.KEEP, decisions.getValue(1L).decision)
    }

    @Test
    fun saveRejectsGroupsLockedByAnActiveDeletionBatch() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.autoPick(1)
        // Simulate a D6 SYSTEM_PENDING batch covering the group's would-be PENDING member.
        db.deletionDao().upsertBatch(
            DeletionBatchEntity(
                batchId = "batch-lock",
                state = DeletionBatchState.SYSTEM_PENDING,
                createdAtMs = 1L,
                updatedAtMs = 1L,
                permissionEpoch = MediaPermissionState.FULL.ordinal,
                totalCount = 1,
                deletedCount = 0,
                remainedCount = 0,
                unverifiedCount = 0,
                cancelled = false
            )
        )
        db.deletionDao().upsertItems(
            listOf(
                DeletionItemEntity(
                    batchId = "batch-lock",
                    volumeName = VOLUME,
                    mediaId = 2L,
                    uri = "content://media/$VOLUME/images/media/2",
                    sourceRevision = "gen-2",
                    state = DeletionItemState.SYSTEM_PENDING,
                    resultAtMs = null,
                    error = null
                )
            )
        )

        val result = controller.save()

        assertEquals(SaveError.DeletionInProgress(listOf("$VOLUME:2")), result.error)
        assertEquals(0, decisionRows().size)
        // Draft is preserved so the user can retry after the deletion batch is verified.
        assertEquals(setOf(1L), controller.state.value.draft[FIRST_GROUP_ID])
    }

    @Test
    fun undoIsRejectedAndClearedWhenASavedDecisionChangedMeanwhile() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.autoPick(1)
        controller.save()
        val savedRow = db.photoDecisionDao().find(VOLUME, 1L)!!
        // Simulate a D6 restore/external writer bumping the revision of a row this save wrote.
        db.photoDecisionDao().upsert(savedRow.copy(decisionRevision = savedRow.decisionRevision + 1))

        val undo = controller.undoLastSave()

        assertFalse(undo.restored)
        assertNotNull(undo.error)
        // B4: the stale snapshot is cleared; it can never overwrite the newer facts.
        assertFalse(controller.undoLastSave().restored)
        assertEquals(
            savedRow.decisionRevision + 1,
            db.photoDecisionDao().find(VOLUME, 1L)!!.decisionRevision
        )
    }

    @Test
    fun undoIsRejectedWhenSavedPhotoIsNoLongerAvailable() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.autoPick(1)
        controller.save()
        val item = db.mediaItemDao().photosByMediaIds(listOf(1L)).single()
        db.mediaItemDao().upsertAll(listOf(item.copy(availability = Availability.MISSING)))

        val undo = controller.undoLastSave()

        assertFalse(undo.restored)
        assertEquals(2, decisionRows().size) // save facts untouched
    }

    @Test
    fun undoIsRejectedWhileADeletionLockCoversASavedPhoto() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.autoPick(1)
        controller.save()
        db.deletionDao().upsertBatch(
            DeletionBatchEntity(
                batchId = "batch-lock",
                state = DeletionBatchState.SYSTEM_PENDING,
                createdAtMs = 1L,
                updatedAtMs = 1L,
                permissionEpoch = MediaPermissionState.FULL.ordinal,
                totalCount = 1,
                deletedCount = 0,
                remainedCount = 0,
                unverifiedCount = 0,
                cancelled = false
            )
        )
        db.deletionDao().upsertItems(
            listOf(
                DeletionItemEntity(
                    batchId = "batch-lock",
                    volumeName = VOLUME,
                    mediaId = 2L,
                    uri = "content://media/$VOLUME/images/media/2",
                    sourceRevision = "gen-2",
                    state = DeletionItemState.SYSTEM_PENDING,
                    resultAtMs = null,
                    error = null
                )
            )
        )

        val undo = controller.undoLastSave()

        assertFalse(undo.restored)
        assertEquals(2, decisionRows().size)
    }

    @Test
    fun discardUndoPreventsALaterUndo() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.autoPick(1)
        controller.save()
        controller.discardUndo()

        val undo = controller.undoLastSave()

        assertFalse(undo.restored)
        assertEquals(2, decisionRows().size) // save facts untouched
    }

    @Test
    fun newEditInvalidatesTheLastUndo() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        controller.autoPick(1)
        controller.save()

        // ADR-0009/0010: the saved group is filtered to its kept members, so the D5-era
        // setDraft(...) edit no longer reaches it. The live "new edit" path is auto-pick on the
        // remaining untouched group.
        val pick = controller.autoPick(1)
        assertTrue(pick.appliedGroupIds.isNotEmpty())
        val undo = controller.undoLastSave()

        assertTrue(!undo.restored)
        // The save stays committed.
        assertEquals(2, decisionRows().size)
    }

    // ---------------------------------------------------------------- helpers

    // ---------------------------------------------------------------- ADR-0010 staged refresh

    @Test
    fun refreshFactsDropsStagedMembersWithoutReanalysis() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        val callsBefore = analysisCalls.get()
        val deletion = deletionController()

        assertEquals(2, deletion.stageSelection(listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 2L))).staged)
        controller.refreshFacts()

        val state = controller.state.value
        assertEquals(callsBefore, analysisCalls.get()) // cached groups reload only: no analysis/pipeline
        assertTrue(state.analysis is AnalysisState.Ready) // no progress flash
        assertTrue(state.groups.none { it.groupId == FIRST_GROUP_ID })
        assertEquals(2, state.counts.pendingDeletionPhotos)
        assertEquals(listOf(3L, 4L), state.groups.single().photos.map { it.mediaId })
    }

    @Test
    fun refreshFactsShrinksAGroupWhoseMemberWasStaged() = runBlocking {
        seedPhotos()
        startController()
        awaitReady()
        assertEquals(
            listOf(1L, 2L),
            controller.state.value.groups.first { it.groupId == FIRST_GROUP_ID }.photos.map { it.mediaId }
        )
        val deletion = deletionController()

        assertEquals(1, deletion.stageSelection(listOf(MediaKey(VOLUME, 2L))).staged)
        controller.refreshFacts()

        val state = controller.state.value
        val group = state.groups.first { it.groupId == FIRST_GROUP_ID }
        assertEquals(listOf(1L), group.photos.map { it.mediaId })
        assertEquals(WorkspaceGroupState.SINGLE_KEEP, group.state)
        assertEquals(1, state.counts.pendingDeletionPhotos)
        assertTrue(state.analysis is AnalysisState.Ready)
    }

    @Test
    fun scopeSwitchWaitsForThePreviousRunnerToReleaseResources() = runBlocking {
        assertRunnerStopsBeforeReplacement(pauseFirst = false)
    }

    @Test
    fun pauseThenResumeWaitsForThePreviousRunnerToReleaseResources() = runBlocking {
        assertRunnerStopsBeforeReplacement(pauseFirst = true)
    }

    private suspend fun assertRunnerStopsBeforeReplacement(pauseFirst: Boolean) {
        seedPhotos()
        val entered = CompletableDeferred<Unit>()
        val cleaningUp = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val replacementEntered = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        controller = DefaultWorkspaceController(
            repository = WorkspaceRepository(db),
            analysisRunner = AnalysisRunner { photos ->
                flow {
                    if (calls.incrementAndGet() == 1) {
                        entered.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                cleaningUp.complete(Unit)
                                release.await()
                            }
                        }
                    } else {
                        replacementEntered.complete(Unit)
                        photos.collect { emit(success(it)) }
                    }
                }
            },
            permissionState = PermissionStateProvider { permission },
            controllerScope = controllerScope
        )
        controller.start(scope)
        withTimeout(10_000) { entered.await() }
        val target = if (pauseFirst) scope else scope.copy(similarity = 0.65f)
        val switching = controllerScope.async {
            if (pauseFirst) {
                controller.pause()
                controller.resume()
            } else {
                controller.start(target)
            }
        }
        try {
            withTimeout(10_000) { cleaningUp.await() }
            assertNull(
                "The replacement must not use the shared runner before cancellation cleanup ends",
                withTimeoutOrNull(300) { replacementEntered.await() }
            )
        } finally {
            release.complete(Unit)
        }
        switching.await()
        withTimeout(10_000) { replacementEntered.await() }
        val ready = awaitReady()
        assertEquals(target, ready.scope)
        assertEquals(2, calls.get())
    }

    private fun deletionController(): DefaultDeletionController = DefaultDeletionController(
        DeletionRepository(
            database = db,
            permissionState = PermissionStateProvider { MediaPermissionState.FULL },
            formatInspector = FormatInspectionSource { FormatInspection(DetectedImageFormat.STATIC_JPEG) },
            presenceChecker = MediaPresenceChecker { MediaPresence.PRESENT },
            clock = { 1L },
            batchIdGenerator = { "batch-refresh-test" }
        )
    )

    private fun createController(): DefaultWorkspaceController = DefaultWorkspaceController(
        repository = WorkspaceRepository(db),
        analysisRunner = AnalysisRunner { photos ->
            analysisCalls.incrementAndGet()
            photos.map { photo -> success(photo) }
        },
        permissionState = PermissionStateProvider { permission },
        clock = System::currentTimeMillis,
        controllerScope = controllerScope
    )

    private suspend fun startController() {
        controller = createController()
        controller.start(scope)
    }

    private suspend fun awaitReady(): WorkspaceState = withTimeout(10_000) {
        controller.state.first { state ->
            state.analysis is AnalysisState.Ready && state.groups.isNotEmpty()
        }
    }

    private suspend fun decisionRows(): List<PhotoDecisionEntity> =
        db.photoDecisionDao().forMediaIds(listOf(1L, 2L, 3L, 4L))

    private fun success(photo: PhotoRef): AnalysisResult.Success {
        val embedding = when (photo.mediaId) {
            1L, 2L -> floatArrayOf(1f, 0f, 0f)
            else -> floatArrayOf(0f, 1f, 0f)
        }
        val mean = when (photo.mediaId) {
            1L -> 6.0
            2L -> 5.0
            3L -> 7.0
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

    private suspend fun seedPhotos(specialMediaIds: Set<Long> = emptySet()) {
        db.mediaItemDao().upsertAll(
            (1L..4L).map { mediaId ->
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
                    dateKey = "2026-10-22",
                    dateSource = DateSource.TAKEN,
                    utcOffsetSeconds = null,
                    bucketId = null,
                    bucketName = null,
                    formatSafety = if (mediaId in specialMediaIds) {
                        FormatSafety.SPECIAL
                    } else {
                        FormatSafety.STATIC_VERIFIED
                    },
                    availability = Availability.AVAILABLE,
                    indexedAtMs = 1L
                )
            }
        )
    }

    private companion object {
        const val VOLUME = "external_primary"
        val FIRST_GROUP_ID = "g:$VOLUME:1,$VOLUME:2"
    }
}

package app.sweepphoto.data.deletion

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.DeletionBatchOrigin
import app.sweepphoto.data.db.DeletionBatchState
import app.sweepphoto.data.db.DeletionItemState
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity
import app.sweepphoto.data.db.SweepPhotoDatabase
import app.sweepphoto.data.workspace.PermissionStateProvider
import app.sweepphoto.media.DetectedImageFormat
import app.sweepphoto.media.FormatInspection
import app.sweepphoto.media.MediaPermissionState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * D6 acceptance support (§7.1 amendments): exercises the real Room-backed deletion coordinator with
 * fake head+tail inspection and fake MediaStore presence, so every state (deleted/remained/
 * unverified/cancelled/interrupted/stale-plan) is testable **without touching any real photo or the
 * system delete dialog**.
 */
@RunWith(AndroidJUnit4::class)
class DeletionControllerTest {

    private lateinit var db: SweepPhotoDatabase
    private lateinit var controller: DefaultDeletionController
    private var permission: MediaPermissionState = MediaPermissionState.FULL
    private val formatByUri = HashMap<String, DetectedImageFormat>()
    private val presenceByUri = HashMap<String, MediaPresence>()
    private var now = 1_000L
    private var batchSequence = 0

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, SweepPhotoDatabase::class.java).build()
        val repository = DeletionRepository(
            database = db,
            permissionState = PermissionStateProvider { permission },
            formatInspector = FormatInspectionSource { uri ->
                FormatInspection(formatByUri[uri] ?: DetectedImageFormat.STATIC_JPEG)
            },
            presenceChecker = MediaPresenceChecker { uri ->
                presenceByUri[uri] ?: MediaPresence.PRESENT
            },
            clock = { now },
            batchIdGenerator = { "batch-${++batchSequence}" }
        )
        controller = DefaultDeletionController(repository)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ---------------------------------------------------------------- loadPending / M3

    @Test
    fun loadPendingListsOnlyPendingDecisionsWithTotals() = runBlocking {
        seed(1L to PhotoDecision.PENDING, 2L to PhotoDecision.PENDING, 3L to PhotoDecision.KEEP)

        val page = controller.loadPending()

        assertEquals(listOf(2L, 1L), page.items.map { it.mediaId }) // newest decided first
        assertEquals(2048L, page.totalBytes)
        assertNull(page.activeBatch)
        assertNull(controller.activeBatch.value)
        assertTrue(page.items.all { it.deletable && it.protectionReason == null })
        assertEquals(FormatSafety.STATIC_VERIFIED, page.items.first().formatSafety)
    }

    @Test
    fun loadPendingMarksProtectedUnavailableAndStaleItemsUndeletable() = runBlocking {
        formatByUri[uri(2L)] = DetectedImageFormat.MOTION_JPEG
        seed(
            1L to PhotoDecision.PENDING,
            2L to PhotoDecision.PENDING,
            3L to PhotoDecision.PENDING,
            4L to PhotoDecision.PENDING,
            unavailable = setOf(3L),
            decisionSourceRevisions = mapOf(4L to "gen-old")
        )

        val items = controller.loadPending().items.associateBy { it.mediaId }

        assertTrue(items.getValue(1L).deletable)
        assertNull(items.getValue(1L).protectionReason)
        assertFalse(items.getValue(2L).deletable)
        assertTrue(items.getValue(2L).protectionReason!!.contains("动态"))
        assertFalse(items.getValue(3L).deletable)
        assertTrue(items.getValue(3L).protectionReason!!.contains("不可访问"))
        assertFalse(items.getValue(3L).restorable) // media not available -> restore would fail too
        assertFalse(items.getValue(4L).deletable)
        assertTrue(items.getValue(4L).protectionReason!!.contains("已变化"))
        assertTrue(items.getValue(4L).restorable) // changed photo may still be restored (PENDING+available)
    }

    // ---------------------------------------------------------------- restore

    @Test
    fun restoreTurnsPendingIntoKeepAndBumpsRevision() = runBlocking {
        seed(1L to PhotoDecision.PENDING, 2L to PhotoDecision.PENDING)
        controller.loadPending()

        val result = controller.restore(listOf(MediaKey(VOLUME, 1L)))

        assertEquals(1, result.restored)
        assertNull(result.error)
        val restored = decision(1L)!!
        assertEquals(PhotoDecision.KEEP, restored.decision)
        assertEquals(3, restored.decisionRevision) // was 2 -> +1
        assertEquals("g:1", restored.originGroupId)
        assertEquals(PhotoDecision.PENDING, decision(2L)!!.decision)
        assertEquals(listOf(2L), controller.loadPending().items.map { it.mediaId })
        assertEquals(1L, controller.deletionRevision.value) // M2 refresh signal
    }

    @Test
    fun restoreRejectsItemsCoveredByAnActiveDeletionBatch() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        assertTrue(controller.markSystemPending(plan.batchId).ok)

        val result = controller.restore(listOf(MediaKey(VOLUME, 1L)))

        assertEquals(DeletionError.AlreadyInProgress, result.error)
        assertEquals(0, result.restored)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
    }

    @Test
    fun restoreInvalidatesAPreparedPlanCoveringTheRestoredItem() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))

        val result = controller.restore(listOf(MediaKey(VOLUME, 1L)))

        assertEquals(1, result.restored)
        assertEquals(DeletionBatchState.CANCELLED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(PhotoDecision.KEEP, decision(1L)!!.decision)
    }

    // ---------------------------------------------------------------- prepare

    @Test
    fun preparePersistsPreparedBatchAndPlan() = runBlocking {
        seed(1L to PhotoDecision.PENDING, 2L to PhotoDecision.PENDING)

        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 2L)))

        assertNull(plan.error)
        assertTrue(plan.batchId.isNotEmpty())
        assertEquals(2, plan.items.size)
        assertEquals(2048L, plan.totalBytes)
        assertEquals(0, plan.excludedCount)
        assertEquals(FormatSafety.STATIC_VERIFIED, plan.items.first().formatSafety)
        val batch = db.deletionDao().batch(plan.batchId)!!
        assertEquals(DeletionBatchState.PREPARED, batch.state)
        assertEquals(2, batch.totalCount)
        assertTrue(db.deletionDao().items(plan.batchId).all { it.state == DeletionItemState.PREPARED })
        // §7.1 M5: an unstarted PREPARED plan is not exposed as an active/locking batch.
        assertNull(controller.activeBatch.value)
    }

    @Test
    fun prepareAbortsOnProtectedHeaderAndWritesNothing() = runBlocking {
        seed(1L to PhotoDecision.PENDING, 2L to PhotoDecision.PENDING)
        formatByUri[uri(2L)] = DetectedImageFormat.HEIF

        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 2L)))

        assertEquals(DeletionError.Protected(listOf(mediaKey(2L))), plan.error)
        assertEquals(0, plan.items.size)
        assertNull(db.deletionDao().latestBatch())
        assertEquals(PhotoDecision.PENDING, decision(2L)!!.decision)
    }

    @Test
    fun prepareAbortsOnSelectionThatIsNoLongerPending() = runBlocking {
        seed(1L to PhotoDecision.PENDING, 2L to PhotoDecision.KEEP)

        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 2L)))

        assertEquals(DeletionError.SourceChanged(listOf(mediaKey(2L))), plan.error)
        assertNull(db.deletionDao().latestBatch())
    }

    @Test
    fun prepareAbortsOnUnavailableItem() = runBlocking {
        seed(1L to PhotoDecision.PENDING, unavailable = setOf(1L))

        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))

        assertEquals(DeletionError.SourceChanged(listOf(mediaKey(1L))), plan.error)
        assertNull(db.deletionDao().latestBatch())
    }

    @Test
    fun prepareAbortsWhenPendingDecisionSourceRevisionIsStale() = runBlocking {
        // §7.1 M1: the PENDING decision froze an older sourceRevision.
        seed(1L to PhotoDecision.PENDING, decisionSourceRevisions = mapOf(1L to "gen-old"))

        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))

        assertEquals(DeletionError.SourceChanged(listOf(mediaKey(1L))), plan.error)
        assertNull(db.deletionDao().latestBatch())
    }

    @Test
    fun prepareRejectsEmptyTooManyAndMissingPermission() = runBlocking {
        assertEquals(DeletionError.NoSelection, controller.prepare(emptyList()).error)

        val many = (1L..51L).map { MediaKey(VOLUME, it) }
        seed(*many.map { it.mediaId to PhotoDecision.PENDING }.toTypedArray())
        assertEquals(DeletionError.TooMany(51), controller.prepare(many).error)

        permission = MediaPermissionState.NONE
        assertEquals(DeletionError.PermissionLost, controller.prepare(listOf(MediaKey(VOLUME, 1L))).error)
        assertNull(db.deletionDao().latestBatch())
    }

    @Test
    fun newPrepareSupersedesPreviousPreparedBatch() = runBlocking {
        seed(1L to PhotoDecision.PENDING, 2L to PhotoDecision.PENDING)
        val first = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        val second = controller.prepare(listOf(MediaKey(VOLUME, 2L)))

        assertEquals(DeletionBatchState.CANCELLED, db.deletionDao().batch(first.batchId)!!.state)
        assertEquals(DeletionBatchState.PREPARED, db.deletionDao().batch(second.batchId)!!.state)
    }

    @Test
    fun prepareAbortsWhileAnotherBatchIsActiveEvenForOtherItems() = runBlocking {
        seed(1L to PhotoDecision.PENDING, 2L to PhotoDecision.PENDING)
        val active = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        assertTrue(controller.markSystemPending(active.batchId).ok)

        val plan = controller.prepare(listOf(MediaKey(VOLUME, 2L)))

        assertEquals(DeletionError.AlreadyInProgress, plan.error)
        assertNull(db.deletionDao().batch("batch-2"))
    }

    @Test
    fun cancelPreparedKeepsPendingMarksAndClearsActiveBatch() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))

        controller.cancelPrepared(plan.batchId)

        val batch = db.deletionDao().batch(plan.batchId)!!
        assertEquals(DeletionBatchState.CANCELLED, batch.state)
        assertTrue(batch.cancelled)
        assertTrue(db.deletionDao().items(plan.batchId).all { it.state == DeletionItemState.CANCELLED })
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
        assertNull(controller.activeBatch.value)
    }

    // ---------------------------------------------------------------- B3 markSystemPending

    @Test
    fun markSystemPendingPersistsLockAndExposesActiveBatch() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))

        val result = controller.markSystemPending(plan.batchId)

        assertTrue(result.ok)
        assertEquals(plan.batchId, result.batchId)
        assertEquals(DeletionBatchState.SYSTEM_PENDING, controller.activeBatch.value!!.state)
        assertEquals(DeletionItemState.SYSTEM_PENDING, db.deletionDao().items(plan.batchId).single().state)
    }

    @Test
    fun markSystemPendingRevalidatesThatSourceIsUnchanged() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        db.mediaItemDao().upsertAll(listOf(item(1L).copy(generationModified = "gen-changed")))

        val result = controller.markSystemPending(plan.batchId)

        assertFalse(result.ok)
        assertEquals(DeletionError.SourceChanged(listOf(mediaKey(1L))), result.error)
        assertEquals(DeletionBatchState.CANCELLED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
        assertNull(controller.activeBatch.value)
    }

    @Test
    fun markSystemPendingRejectsAPlanCancelledByRestore() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        controller.restore(listOf(MediaKey(VOLUME, 1L)))

        val result = controller.markSystemPending(plan.batchId)

        assertFalse(result.ok)
        assertNotNull(result.error)
        assertEquals(PhotoDecision.KEEP, decision(1L)!!.decision)
    }

    @Test
    fun markSystemPendingTwiceIsRejected() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))

        assertTrue(controller.markSystemPending(plan.batchId).ok)
        val second = controller.markSystemPending(plan.batchId)

        assertFalse(second.ok)
        assertEquals(DeletionError.AlreadyInProgress, second.error)
    }

    // ---------------------------------------------------------------- Major-4: FULL permission

    @Test
    fun prepareRequiresFullPermission() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        permission = MediaPermissionState.PARTIAL

        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))

        assertEquals(DeletionError.PermissionLost, plan.error)
        assertEquals(0, plan.items.size)
        assertNull(db.deletionDao().latestBatch()) // 0 batch writes, no system request possible
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
    }

    @Test
    fun markSystemPendingRequiresFullPermission() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        permission = MediaPermissionState.PARTIAL

        val result = controller.markSystemPending(plan.batchId)

        assertFalse(result.ok)
        assertEquals(DeletionError.PermissionLost, result.error)
        assertEquals(DeletionBatchState.CANCELLED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
        assertNull(controller.activeBatch.value)
    }

    // ---------------------------------------------------------------- reconcile / B2 / M7

    @Test
    fun reconcileApprovedOnPreparedBatchIsRejectedWithoutWrites() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))

        val result = controller.reconcile(plan.batchId, approved = true)

        assertEquals(0, result.deleted)
        assertNotNull(result.error)
        assertEquals(DeletionBatchState.PREPARED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
    }

    @Test
    fun approveReconcileVerifiesEachItemAndOnlyRemovesVerifiedDeletions() = runBlocking {
        seed(1L to PhotoDecision.PENDING, 2L to PhotoDecision.PENDING, 3L to PhotoDecision.PENDING)
        presenceByUri[uri(1L)] = MediaPresence.MISSING
        presenceByUri[uri(2L)] = MediaPresence.PRESENT
        presenceByUri[uri(3L)] = MediaPresence.UNVERIFIABLE
        val plan = controller.prepare((1L..3L).map { MediaKey(VOLUME, it) })
        assertTrue(controller.markSystemPending(plan.batchId).ok)

        val result = controller.reconcile(plan.batchId, approved = true)

        assertEquals(1, result.deleted)
        assertEquals(1, result.remained)
        assertEquals(1, result.unverified)
        assertFalse(result.cancelled)
        val batch = db.deletionDao().batch(plan.batchId)!!
        assertEquals(DeletionBatchState.PARTIAL, batch.state)
        assertEquals(1, batch.deletedCount)
        assertEquals(1, batch.remainedCount)
        assertEquals(1, batch.unverifiedCount)
        assertNull(decision(1L))
        assertEquals(PhotoDecision.PENDING, decision(2L)!!.decision)
        assertEquals(PhotoDecision.PENDING, decision(3L)!!.decision)
        assertNull(controller.activeBatch.value)
        assertEquals(1L, controller.deletionRevision.value)
        // §7.1 M2: the verified-deleted photo is no longer available to the index/workspace.
        assertEquals(Availability.MISSING, availabilityOf(1L))
        assertEquals(Availability.AVAILABLE, availabilityOf(2L))
    }

    @Test
    fun approveReconcileAllDeletedCompletesAndEmptiesPendingList() = runBlocking {
        seed(1L to PhotoDecision.PENDING, 2L to PhotoDecision.PENDING)
        presenceByUri[uri(1L)] = MediaPresence.MISSING
        presenceByUri[uri(2L)] = MediaPresence.MISSING
        val plan = controller.prepare((1L..2L).map { MediaKey(VOLUME, it) })
        assertTrue(controller.markSystemPending(plan.batchId).ok)

        val result = controller.reconcile(plan.batchId, approved = true)

        assertEquals(2, result.deleted)
        assertEquals(DeletionBatchState.COMPLETED, db.deletionDao().batch(plan.batchId)!!.state)
        assertTrue(controller.loadPending().items.isEmpty())
        assertTrue(listOf(1L, 2L).all { availabilityOf(it) == Availability.MISSING })
    }

    @Test
    fun approveReconcileRequiresFullPermission() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        presenceByUri[uri(1L)] = MediaPresence.MISSING
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        assertTrue(controller.markSystemPending(plan.batchId).ok)
        permission = MediaPermissionState.PARTIAL

        val result = controller.reconcile(plan.batchId, approved = true)

        assertEquals(0, result.deleted)
        assertEquals(1, result.unverified)
        assertEquals(DeletionBatchState.UNVERIFIED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
    }

    @Test
    fun systemCancellationKeepsPendingMarks() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        assertTrue(controller.markSystemPending(plan.batchId).ok)

        val result = controller.reconcile(plan.batchId, approved = false)

        assertTrue(result.cancelled)
        assertEquals(0, result.deleted)
        val batch = db.deletionDao().batch(plan.batchId)!!
        assertEquals(DeletionBatchState.CANCELLED, batch.state)
        assertTrue(batch.cancelled)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
    }

    @Test
    fun permissionLossDuringReconcileMarksEverythingUnverified() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        presenceByUri[uri(1L)] = MediaPresence.MISSING
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        assertTrue(controller.markSystemPending(plan.batchId).ok)
        permission = MediaPermissionState.NONE

        val result = controller.reconcile(plan.batchId, approved = true)

        assertEquals(0, result.deleted)
        assertEquals(1, result.unverified)
        assertEquals(DeletionBatchState.UNVERIFIED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
    }

    // ---------------------------------------------------------------- recovery / M5 / M7

    @Test
    fun recoveryCancelsStalePreparedPlansAndReturnsNull() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))

        val result = controller.recoverInterrupted()

        assertNull(result)
        assertEquals(DeletionBatchState.CANCELLED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
    }

    @Test
    fun recoveryAfterProcessDeathNeverClaimsDeletion() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        presenceByUri[uri(1L)] = MediaPresence.MISSING // file is gone, but the callback was lost
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        assertTrue(controller.markSystemPending(plan.batchId).ok)

        val result = controller.recoverInterrupted()

        assertNotNull(result)
        assertEquals(0, result!!.deleted)
        assertEquals(1, result.unverified)
        assertEquals(DeletionBatchState.UNVERIFIED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
        assertNull(controller.recoverInterrupted()) // terminal batch -> nothing left to recover
    }

    @Test
    fun recoveryHandlesAReconcilingBatch() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        presenceByUri[uri(1L)] = MediaPresence.MISSING
        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        assertTrue(controller.markSystemPending(plan.batchId).ok)
        // Simulate a process death after RECONCILING was persisted but before item results.
        db.deletionDao().upsertBatch(
            db.deletionDao().batch(plan.batchId)!!.copy(state = DeletionBatchState.RECONCILING)
        )

        val result = controller.recoverInterrupted()

        assertNotNull(result)
        assertEquals(0, result!!.deleted)
        assertEquals(1, result.unverified)
        assertEquals(DeletionBatchState.UNVERIFIED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
    }

    @Test
    fun recoveryFindsNothingWhenNoInterruptedBatchExists() = runBlocking {
        seed(1L to PhotoDecision.PENDING)

        assertNull(controller.recoverInterrupted())
    }

    // ---------------------------------------------------------------- ADR-0009 selection path

    @Test
    fun reviewSelectionReturnsCurrentItemsWithoutAnyWrites() = runBlocking {
        seedMediaItems(1L, 2L)
        formatByUri[uri(2L)] = DetectedImageFormat.MOTION_JPEG

        val review = controller.reviewSelection(listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 2L)))

        assertEquals(2, review.items.size)
        assertEquals(2048L, review.totalBytes)
        assertTrue(review.items[0].deletable)
        assertNull(review.items[0].protectionReason)
        assertFalse(review.items[1].deletable)
        assertTrue(review.items[1].protectionReason!!.contains("动态"))
        assertNull(review.activeBatch)
        assertNull(db.deletionDao().latestBatch()) // no batch writes
        assertEquals(0, decisionCount()) // no PENDING/decision writes
    }

    @Test
    fun reviewSelectionSkipsUnknownKeysAndPreservesRequestedOrder() = runBlocking {
        seedMediaItems(1L, 3L)

        val review = controller.reviewSelection(
            listOf(MediaKey(VOLUME, 3L), MediaKey(VOLUME, 2L), MediaKey(VOLUME, 1L))
        )

        // Unknown key 2 is skipped (never throws); requested order is preserved.
        assertEquals(listOf(3L, 1L), review.items.map { it.mediaId })
        assertEquals(2048L, review.totalBytes)
        assertEquals(0, decisionCount())
        assertNull(db.deletionDao().latestBatch())
    }

    @Test
    fun reviewSelectionReportsUnavailableRowsAsNonDeletable() = runBlocking {
        seedMediaItems(1L)
        seedMediaItems(2L, unavailable = setOf(2L))

        val review = controller.reviewSelection(listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 2L)))

        assertEquals(2, review.items.size)
        assertTrue(review.items[0].deletable)
        assertFalse(review.items[1].deletable)
        assertTrue(review.items[1].protectionReason!!.contains("不可访问"))
    }

    @Test
    fun prepareSelectionAcceptsMatchingReviewedSourceRevisionSnapshot() = runBlocking {
        seedMediaItems(1L, 2L)
        val keys = listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 2L))
        val expected = controller.reviewSelection(keys).items.associate {
            MediaKey(it.volumeName, it.mediaId) to it.sourceRevision
        }

        val plan = controller.prepareSelection(keys, expected)

        assertNull(plan.error)
        assertEquals(2, plan.items.size)
        assertEquals(DeletionBatchState.PREPARED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(0, decisionCount())
    }

    @Test
    fun prepareSelectionAbortsWhenReviewedSourceRevisionChanged() = runBlocking {
        seedMediaItems(1L)
        val key = MediaKey(VOLUME, 1L)
        val reviewed = controller.reviewSelection(listOf(key)).items.single().sourceRevision
        // The file/index changed after the S15 review snapshot was taken.
        db.mediaItemDao().upsertAll(listOf(item(1L).copy(generationModified = "gen-changed")))

        val plan = controller.prepareSelection(listOf(key), mapOf(key to reviewed))

        assertEquals(DeletionError.SourceChanged(listOf(mediaKey(1L))), plan.error)
        assertEquals(0, plan.items.size)
        assertNull(db.deletionDao().latestBatch())
        assertEquals(0, decisionCount())
        assertEquals(Availability.AVAILABLE, availabilityOf(1L))
    }

    @Test
    fun prepareSelectionCreatesPreparedBatchWithoutDecisionWrites() = runBlocking {
        seedMediaItems(1L, 2L)

        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 2L)))

        assertNull(plan.error)
        assertEquals(2, plan.items.size)
        assertEquals(2048L, plan.totalBytes)
        assertTrue(plan.items.all { it.deletable })
        val batch = db.deletionDao().batch(plan.batchId)!!
        assertEquals(DeletionBatchState.PREPARED, batch.state)
        assertTrue(db.deletionDao().items(plan.batchId).all { it.state == DeletionItemState.PREPARED })
        assertEquals(0, decisionCount()) // selection never writes a decision/PENDING row
        assertNull(controller.activeBatch.value)
    }

    @Test
    fun prepareSelectionAbortsOnProtectedHeaderWithoutWrites() = runBlocking {
        seedMediaItems(1L, 2L)
        formatByUri[uri(2L)] = DetectedImageFormat.HEIF

        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 2L)))

        assertEquals(DeletionError.Protected(listOf(mediaKey(2L))), plan.error)
        assertEquals(0, plan.items.size)
        assertNull(db.deletionDao().latestBatch())
        assertEquals(0, decisionCount())
    }

    @Test
    fun prepareSelectionAbortsOnUnavailableItem() = runBlocking {
        seedMediaItems(1L, unavailable = setOf(1L))

        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L)))

        assertEquals(DeletionError.SourceChanged(listOf(mediaKey(1L))), plan.error)
        assertNull(db.deletionDao().latestBatch())
    }

    @Test
    fun prepareSelectionRequiresFullPermission() = runBlocking {
        seedMediaItems(1L)
        permission = MediaPermissionState.PARTIAL
        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L)))

        assertEquals(DeletionError.PermissionLost, plan.error)
        assertNull(db.deletionDao().latestBatch())
    }

    @Test
    fun prepareSelectionRejectsEmptyTooManyAndActiveBatch() = runBlocking {
        assertEquals(DeletionError.NoSelection, controller.prepareSelection(emptyList()).error)

        val mediaIds = (1L..51L).toList()
        mediaIds.forEach { id -> seedMediaItems(id) }
        assertEquals(
            DeletionError.TooMany(51),
            controller.prepareSelection(mediaIds.map { MediaKey(VOLUME, it) }).error
        )

        seedMediaItems(60L, 61L)
        val active = controller.prepareSelection(listOf(MediaKey(VOLUME, 60L)))
        assertNull(active.error)
        assertTrue(controller.markSystemPending(active.batchId).ok)
        assertEquals(
            DeletionError.AlreadyInProgress,
            controller.prepareSelection(listOf(MediaKey(VOLUME, 61L))).error
        )
    }

    @Test
    fun prepareSelectionFullSystemFlowWithoutAnyDecisions() = runBlocking {
        seedMediaItems(1L)
        presenceByUri[uri(1L)] = MediaPresence.MISSING

        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L)))
        assertNull(plan.error)
        assertTrue(controller.markSystemPending(plan.batchId).ok)
        val result = controller.reconcile(plan.batchId, approved = true)

        assertEquals(1, result.deleted)
        assertEquals(DeletionBatchState.COMPLETED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(Availability.MISSING, availabilityOf(1L))
        assertEquals(0, decisionCount()) // selection flow never created a decision
    }

    @Test
    fun reconcileDeletedClearsLegacyKeepAndPendingDecisions() = runBlocking {
        seed(1L to PhotoDecision.KEEP, 2L to PhotoDecision.PENDING)
        presenceByUri[uri(1L)] = MediaPresence.MISSING
        presenceByUri[uri(2L)] = MediaPresence.MISSING
        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 2L)))
        assertNull(plan.error)
        assertTrue(controller.markSystemPending(plan.batchId).ok)

        val result = controller.reconcile(plan.batchId, approved = true)

        assertEquals(2, result.deleted)
        assertNull(decision(1L))
        assertNull(decision(2L))
        assertEquals(0, decisionCount())
        assertEquals(Availability.MISSING, availabilityOf(1L))
        assertEquals(Availability.MISSING, availabilityOf(2L))
    }

    @Test
    fun cancelledSelectionTouchesNoDecisionOrAvailability() = runBlocking {
        seed(1L to PhotoDecision.KEEP)
        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L)))
        assertNull(plan.error)
        assertTrue(controller.markSystemPending(plan.batchId).ok)

        val result = controller.reconcile(plan.batchId, approved = false)

        assertTrue(result.cancelled)
        assertEquals(DeletionBatchState.CANCELLED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(PhotoDecision.KEEP, decision(1L)!!.decision) // legacy fact untouched
        assertEquals(Availability.AVAILABLE, availabilityOf(1L))
    }

    @Test
    fun unverifiedSelectionKeepsLegacyDecisionAndAvailability() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        presenceByUri[uri(1L)] = MediaPresence.UNVERIFIABLE
        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L)))
        assertNull(plan.error)
        assertTrue(controller.markSystemPending(plan.batchId).ok)

        val result = controller.reconcile(plan.batchId, approved = true)

        assertEquals(0, result.deleted)
        assertEquals(1, result.unverified)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
        assertEquals(Availability.AVAILABLE, availabilityOf(1L))
    }

    // ---------------------------------------------------------------- ADR-0009 batch origin

    @Test
    fun preparePersistsBatchOriginForBothFlows() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        seedMediaItems(2L)

        val legacy = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        assertNull(legacy.error)
        assertEquals(
            DeletionBatchOrigin.LEGACY_PENDING,
            db.deletionDao().batch(legacy.batchId)!!.origin
        )

        // A new prepare supersedes the unstarted plan; each row keeps the origin it was created with.
        val selection = controller.prepareSelection(listOf(MediaKey(VOLUME, 2L)))
        assertNull(selection.error)
        assertEquals(DeletionBatchOrigin.SELECTION, db.deletionDao().batch(selection.batchId)!!.origin)
        assertEquals(DeletionBatchState.CANCELLED, db.deletionDao().batch(legacy.batchId)!!.state)
        assertEquals(
            DeletionBatchOrigin.LEGACY_PENDING,
            db.deletionDao().batch(legacy.batchId)!!.origin
        )
    }

    @Test
    fun markSystemPendingForSelectionDoesNotRequirePendingDecision() = runBlocking {
        seedMediaItems(1L)
        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L)))
        assertNull(plan.error)
        assertEquals(0, decisionCount())

        val mark = controller.markSystemPending(plan.batchId)

        assertTrue(mark.ok) // B1 fix: no PENDING decision is required for a SELECTION batch
        assertEquals(DeletionBatchState.SYSTEM_PENDING, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(DeletionItemState.SYSTEM_PENDING, db.deletionDao().items(plan.batchId).single().state)
        assertEquals(0, decisionCount())
    }

    @Test
    fun markSystemPendingForSelectionAllowsLegacyKeepDecision() = runBlocking {
        seed(1L to PhotoDecision.KEEP)
        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L)))
        assertNull(plan.error)

        val mark = controller.markSystemPending(plan.batchId)

        assertTrue(mark.ok)
        assertEquals(DeletionBatchState.SYSTEM_PENDING, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(PhotoDecision.KEEP, decision(1L)!!.decision) // legacy fact untouched pre-reconcile
    }

    @Test
    fun markSystemPendingForSelectionRejectsChangedSource() = runBlocking {
        seedMediaItems(1L)
        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L)))
        assertNull(plan.error)
        db.mediaItemDao().upsertAll(listOf(item(1L).copy(generationModified = "gen-changed")))

        val mark = controller.markSystemPending(plan.batchId)

        assertFalse(mark.ok)
        assertEquals(DeletionError.SourceChanged(listOf(mediaKey(1L))), mark.error)
        assertEquals(DeletionBatchState.CANCELLED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(0, decisionCount())
    }

    @Test
    fun markSystemPendingForSelectionRequiresFullPermission() = runBlocking {
        seedMediaItems(1L)
        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L)))
        assertNull(plan.error)
        permission = MediaPermissionState.PARTIAL

        val mark = controller.markSystemPending(plan.batchId)

        assertFalse(mark.ok)
        assertEquals(DeletionError.PermissionLost, mark.error)
        assertEquals(DeletionBatchState.CANCELLED, db.deletionDao().batch(plan.batchId)!!.state)
    }

    @Test
    fun recoveryHandlesSelectionBatch() = runBlocking {
        seedMediaItems(1L)
        presenceByUri[uri(1L)] = MediaPresence.MISSING
        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L)))
        assertNull(plan.error)
        assertTrue(controller.markSystemPending(plan.batchId).ok)

        val result = controller.recoverInterrupted()

        assertNotNull(result)
        assertEquals(0, result!!.deleted)
        assertEquals(1, result.unverified)
        assertEquals(DeletionBatchState.UNVERIFIED, db.deletionDao().batch(plan.batchId)!!.state)
        assertEquals(0, decisionCount())
        assertEquals(Availability.AVAILABLE, availabilityOf(1L))
    }

    // ---------------------------------------------------------------- ADR-0010 staged deletion

    @Test
    fun stageSelectionWritesPendingDecisionsWithoutBatchOrOriginalChange() = runBlocking {
        seedMediaItems(1L, 2L)
        val revisionBefore = controller.deletionRevision.value

        val result = controller.stageSelection(listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 2L)))

        assertEquals(2, result.staged)
        assertNull(result.error)
        val rows = db.photoDecisionDao().forMediaIds(listOf(1L, 2L)).associateBy { it.mediaId }
        assertEquals(PhotoDecision.PENDING, rows.getValue(1L).decision)
        assertEquals("gen-1", rows.getValue(1L).sourceRevision)
        assertEquals(1, rows.getValue(1L).decisionRevision)
        assertEquals(PhotoDecision.PENDING, rows.getValue(2L).decision)
        // Staging never creates a deletion batch, moves files or changes availability.
        assertNull(db.deletionDao().latestBatch())
        assertEquals(Availability.AVAILABLE, availabilityOf(1L))
        assertEquals(Availability.AVAILABLE, availabilityOf(2L))
        // Successful stage bumps the refresh signal and shows up in the pending page.
        assertEquals(revisionBefore + 1, controller.deletionRevision.value)
        assertEquals(2, controller.loadPending().items.size)
    }

    @Test
    fun stageSelectionIsAllOrNothing() = runBlocking {
        seedMediaItems(1L, 2L)
        formatByUri[uri(2L)] = DetectedImageFormat.MOTION_JPEG

        val protected = controller.stageSelection(listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 2L)))

        assertEquals(DeletionError.Protected(listOf(mediaKey(2L))), protected.error)
        assertEquals(0, protected.staged)
        assertEquals(0, decisionCount()) // no partial staging

        seedMediaItems(3L, unavailable = setOf(3L))
        val unavailable = controller.stageSelection(listOf(MediaKey(VOLUME, 1L), MediaKey(VOLUME, 3L)))

        assertEquals(DeletionError.SourceChanged(listOf(mediaKey(3L))), unavailable.error)
        assertEquals(0, decisionCount())
        assertNull(db.deletionDao().latestBatch())
    }

    @Test
    fun stageSelectionRejectsEmptyTooManyAndBadPermissionOrActiveBatch() = runBlocking {
        assertEquals(DeletionError.NoSelection, controller.stageSelection(emptyList()).error)

        val many = (1L..51L).map { MediaKey(VOLUME, it) }
        assertEquals(DeletionError.TooMany(51), controller.stageSelection(many).error)

        seedMediaItems(1L)
        permission = MediaPermissionState.PARTIAL
        assertEquals(
            DeletionError.PermissionLost,
            controller.stageSelection(listOf(MediaKey(VOLUME, 1L))).error
        )
        permission = MediaPermissionState.FULL

        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L)))
        assertNull(plan.error)
        assertTrue(controller.markSystemPending(plan.batchId).ok)
        seedMediaItems(2L)
        assertEquals(
            DeletionError.AlreadyInProgress,
            controller.stageSelection(listOf(MediaKey(VOLUME, 2L))).error
        )
        assertEquals(0, decisionCount())
    }

    @Test
    fun stagingAgainBumpsRevisionAndRefreshesSourceRevision() = runBlocking {
        seedMediaItems(1L)
        assertEquals(1, controller.stageSelection(listOf(MediaKey(VOLUME, 1L))).staged)
        db.mediaItemDao().upsertAll(listOf(item(1L).copy(generationModified = "gen-2")))

        val second = controller.stageSelection(listOf(MediaKey(VOLUME, 1L)))

        assertEquals(1, second.staged)
        val row = decision(1L)!!
        assertEquals(PhotoDecision.PENDING, row.decision)
        assertEquals("gen-2", row.sourceRevision) // current revision becomes the new staged baseline
        assertEquals(2, row.decisionRevision)
    }

    @Test
    fun restoreBringsStagedPhotoBackToKeep() = runBlocking {
        seedMediaItems(1L)
        controller.stageSelection(listOf(MediaKey(VOLUME, 1L)))
        assertEquals(1, controller.loadPending().items.size)

        val result = controller.restore(listOf(MediaKey(VOLUME, 1L)))

        assertEquals(1, result.restored)
        assertEquals(PhotoDecision.KEEP, decision(1L)!!.decision)
        assertTrue(controller.loadPending().items.isEmpty())
    }

    @Test
    fun pendingPageDeleteFlowWorksForStagedItems() = runBlocking {
        seedMediaItems(1L)
        controller.stageSelection(listOf(MediaKey(VOLUME, 1L)))
        val page = controller.loadPending()
        val item = page.items.single()
        assertTrue(item.deletable) // staged items are selectable/deletable from the pending page
        presenceByUri[uri(1L)] = MediaPresence.MISSING

        val expected = page.items.associate { MediaKey(it.volumeName, it.mediaId) to it.sourceRevision }
        val plan = controller.prepareSelection(page.items.map { MediaKey(it.volumeName, it.mediaId) }, expected)
        assertNull(plan.error)
        assertEquals(DeletionBatchOrigin.SELECTION, db.deletionDao().batch(plan.batchId)!!.origin)
        assertTrue(controller.markSystemPending(plan.batchId).ok) // SELECTION allows existing PENDING
        val result = controller.reconcile(plan.batchId, approved = true)

        assertEquals(1, result.deleted)
        assertNull(decision(1L)) // verified deletion clears the staged decision
        assertEquals(Availability.MISSING, availabilityOf(1L))
        assertTrue(controller.loadPending().items.isEmpty())
    }

    @Test
    fun pendingPageCancelKeepsTheStagedPendingEntry() = runBlocking {
        seedMediaItems(1L)
        controller.stageSelection(listOf(MediaKey(VOLUME, 1L)))
        val page = controller.loadPending()
        val expected = page.items.associate { MediaKey(it.volumeName, it.mediaId) to it.sourceRevision }
        val plan = controller.prepareSelection(
            page.items.map { MediaKey(it.volumeName, it.mediaId) },
            expected
        )
        assertTrue(controller.markSystemPending(plan.batchId).ok)

        val result = controller.reconcile(plan.batchId, approved = false)

        assertTrue(result.cancelled)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision) // still staged
        assertEquals(Availability.AVAILABLE, availabilityOf(1L))
        assertEquals(1, controller.loadPending().items.size)
    }

    @Test
    fun stagedDeleteIsBlockedWhenThePhotoChangedAfterStaging() = runBlocking {
        seedMediaItems(1L)
        controller.stageSelection(listOf(MediaKey(VOLUME, 1L)))
        val page = controller.loadPending()
        // File changed after staging; the pending item stays selectable/restorable but deletion needs
        // a refreshed review (aggregated SourceChanged), never a silent delete.
        db.mediaItemDao().upsertAll(listOf(item(1L).copy(generationModified = "gen-changed")))
        val expected = page.items.associate { MediaKey(it.volumeName, it.mediaId) to it.sourceRevision }

        val plan = controller.prepareSelection(
            page.items.map { MediaKey(it.volumeName, it.mediaId) },
            expected
        )

        assertEquals(DeletionError.SourceChanged(listOf(mediaKey(1L))), plan.error)
        assertNull(db.deletionDao().latestBatch())
        // Restore still works for the staged entry (PENDING + AVAILABLE).
        assertEquals(1, controller.restore(listOf(MediaKey(VOLUME, 1L))).restored)
        assertEquals(PhotoDecision.KEEP, decision(1L)!!.decision)
    }

    @Test
    fun legacyPendingPrepareAndRestoreStillWork() = runBlocking {
        seed(1L to PhotoDecision.PENDING)

        val plan = controller.prepare(listOf(MediaKey(VOLUME, 1L)))
        assertNull(plan.error)
        assertEquals(DeletionBatchOrigin.LEGACY_PENDING, db.deletionDao().batch(plan.batchId)!!.origin)

        assertEquals(1, controller.restore(listOf(MediaKey(VOLUME, 1L))).restored)
        assertEquals(PhotoDecision.KEEP, decision(1L)!!.decision)
    }

    @Test
    fun stagedItemChangedAfterStagingBecomesNonDeletableButRestorable() = runBlocking {
        seedMediaItems(1L)
        assertEquals(1, controller.stageSelection(listOf(MediaKey(VOLUME, 1L))).staged)
        // The photo changed after staging: the frozen staged sourceRevision no longer matches.
        db.mediaItemDao().upsertAll(listOf(item(1L).copy(generationModified = "gen-changed")))

        val item = controller.loadPending().items.single()

        assertFalse(item.deletable) // refresh makes it non-deletable -> excluded from default selection
        assertTrue(item.protectionReason!!.contains("已变化"))
        assertTrue(item.restorable)
        // Restore stays available and clears the staged entry.
        assertEquals(1, controller.restore(listOf(MediaKey(VOLUME, 1L))).restored)
        assertEquals(PhotoDecision.KEEP, decision(1L)!!.decision)
        assertTrue(controller.loadPending().items.isEmpty())
    }

    // ---------------------------------------------------------------- ADR-0010 pending cleanup

    @Test
    fun cleanupPermissionRestrictedPendingRestoresToKeepAndRegrantDoesNotRestage() = runBlocking {
        seed(1L to PhotoDecision.PENDING, 2L to PhotoDecision.PENDING, 3L to PhotoDecision.KEEP)
        db.mediaItemDao().upsertAll(listOf(item(1L).copy(availability = Availability.INACCESSIBLE)))
        permission = MediaPermissionState.PARTIAL
        val revisionBefore = controller.deletionRevision.value

        val result = controller.cleanupUnavailablePending()

        assertEquals(1, result.cleared)
        assertNull(result.error)
        assertEquals(revisionBefore + 1, controller.deletionRevision.value)
        assertEquals(PhotoDecision.KEEP, decision(1L)!!.decision)
        assertEquals(3, decision(1L)!!.decisionRevision)
        assertEquals(Availability.INACCESSIBLE, availabilityOf(1L))
        assertEquals(PhotoDecision.PENDING, decision(2L)!!.decision)
        assertEquals(PhotoDecision.KEEP, decision(3L)!!.decision)

        // Regaining access changes availability, never recreates a user's PENDING decision.
        db.mediaItemDao().upsertAll(listOf(item(1L)))
        permission = MediaPermissionState.FULL
        assertEquals(0, controller.cleanupUnavailablePending().cleared)
        assertEquals(PhotoDecision.KEEP, decision(1L)!!.decision)
        assertEquals(listOf(2L), controller.loadPending().items.map { it.mediaId })
    }

    @Test
    fun cleanupUnavailablePendingRestoresInertEntriesToKeep() = runBlocking {
        seed(1L to PhotoDecision.PENDING) // available pending -> must stay untouched
        seedMediaItems(2L)
        db.mediaItemDao().upsertAll(listOf(item(2L).copy(availability = Availability.MISSING)))
        seedPendingDecisionOnly(2L)
        seedPendingDecisionOnly(3L) // decision without any media row (index lost it)
        val revisionBefore = controller.deletionRevision.value

        val result = controller.cleanupUnavailablePending()

        assertEquals(2, result.cleared)
        assertNull(result.error)
        assertEquals(revisionBefore + 1, controller.deletionRevision.value) // page/workspace refresh
        val available = decision(1L)!!
        assertEquals(PhotoDecision.PENDING, available.decision)
        assertEquals(2, available.decisionRevision) // untouched
        val unavailable = decision(2L)!!
        assertEquals(PhotoDecision.KEEP, unavailable.decision)
        assertEquals(3, unavailable.decisionRevision) // restore semantics: +1
        val missingRow = decision(3L)!!
        assertEquals(PhotoDecision.KEEP, missingRow.decision)
        assertEquals(3, missingRow.decisionRevision)
        // No originals/availability/rows were changed by the cleanup.
        assertEquals(Availability.MISSING, availabilityOf(2L))
        assertTrue(db.mediaItemDao().photosByMediaIdsIncludingMissing(listOf(3L)).isEmpty())
        // Cleared entries disappear from the pending page; the available entry stays.
        assertEquals(listOf(1L), controller.loadPending().items.map { it.mediaId })
    }

    @Test
    fun cleanupUnavailablePendingIsNoOpWhenAllPendingAreAvailable() = runBlocking {
        seed(1L to PhotoDecision.PENDING, 2L to PhotoDecision.PENDING)
        val revisionBefore = controller.deletionRevision.value

        val result = controller.cleanupUnavailablePending()

        assertEquals(0, result.cleared)
        assertNull(result.error)
        assertEquals(revisionBefore, controller.deletionRevision.value) // no change -> no refresh
        assertEquals(2, controller.loadPending().items.size)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
        assertEquals(PhotoDecision.PENDING, decision(2L)!!.decision)
    }

    @Test
    fun cleanupUnavailablePendingSkipsItemsLockedByAnActiveBatch() = runBlocking {
        seed(1L to PhotoDecision.PENDING)
        val plan = controller.prepareSelection(listOf(MediaKey(VOLUME, 1L)))
        assertNull(plan.error)
        assertTrue(controller.markSystemPending(plan.batchId).ok)
        // The active batch still owns the item; reconcile/recovery must resolve it, not cleanup.
        db.mediaItemDao().upsertAll(listOf(item(1L).copy(availability = Availability.MISSING)))

        val result = controller.cleanupUnavailablePending()

        assertEquals(0, result.cleared)
        assertEquals(PhotoDecision.PENDING, decision(1L)!!.decision)
    }

    // ---------------------------------------------------------------- helpers

    private suspend fun seed(
        vararg decisions: Pair<Long, PhotoDecision>,
        unavailable: Set<Long> = emptySet(),
        decisionSourceRevisions: Map<Long, String?> = emptyMap()
    ) {
        db.mediaItemDao().upsertAll(
            decisions.map { (mediaId, _) ->
                item(mediaId).copy(
                    availability = if (mediaId in unavailable) Availability.MISSING else Availability.AVAILABLE
                )
            }
        )
        db.photoDecisionDao().upsertAll(
            decisions.map { (mediaId, decision) ->
                PhotoDecisionEntity(
                    volumeName = VOLUME,
                    mediaId = mediaId,
                    sourceRevision = decisionSourceRevisions[mediaId] ?: "gen-$mediaId",
                    decision = decision,
                    decidedAtMs = mediaId,
                    decisionRevision = 2,
                    originGroupId = "g:$mediaId"
                )
            }
        )
    }

    /** Seed media rows only (ADR-0009 selections do not require PENDING decisions). */
    private suspend fun seedMediaItems(vararg mediaIds: Long, unavailable: Set<Long> = emptySet()) {
        db.mediaItemDao().upsertAll(
            mediaIds.map { mediaId ->
                item(mediaId).copy(
                    availability = if (mediaId in unavailable) Availability.MISSING else Availability.AVAILABLE
                )
            }
        )
    }

    private suspend fun seedPendingDecisionOnly(mediaId: Long, revision: Int = 2) {
        db.photoDecisionDao().upsert(
            PhotoDecisionEntity(
                volumeName = VOLUME,
                mediaId = mediaId,
                sourceRevision = "gen-$mediaId",
                decision = PhotoDecision.PENDING,
                decidedAtMs = 1L,
                decisionRevision = revision,
                originGroupId = null
            )
        )
    }

    private fun decisionCount(): Int =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM photo_decisions").use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

    private suspend fun decision(mediaId: Long): PhotoDecisionEntity? =
        db.photoDecisionDao().find(VOLUME, mediaId)

    /** Availability regardless of the AVAILABLE-only DAO filter (photosByMediaIds hides MISSING). */
    private fun availabilityOf(mediaId: Long): Availability? =
        db.openHelper.readableDatabase.query(
            "SELECT availability FROM media_items WHERE volumeName = ? AND mediaId = ?",
            arrayOf<Any>(VOLUME, mediaId)
        ).use { cursor ->
            if (cursor.moveToFirst()) Availability.valueOf(cursor.getString(0)) else null
        }

    private fun uri(mediaId: Long) = "content://media/$VOLUME/images/media/$mediaId"

    private fun mediaKey(mediaId: Long) = "$VOLUME:$mediaId"

    private fun item(mediaId: Long) = MediaItemEntity(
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
        formatSafety = FormatSafety.STATIC_VERIFIED,
        availability = Availability.AVAILABLE,
        indexedAtMs = 1L
    )

    private companion object {
        const val VOLUME = "external_primary"
    }
}

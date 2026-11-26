package app.sweepphoto.data.deletion

import app.sweepphoto.diagnostics.DiagnosticsSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Observable wrapper over [DeletionRepository] (D6_HANDOFF §3 + §7.1). All state-changing calls are
 * serialized with a [Mutex] (B3): prepare/markSystemPending/reconcile/cancelPrepared/restore/
 * recoverInterrupted cannot interleave, so a double-tap or a stale UI cannot produce a real delete
 * without a matching SYSTEM_PENDING log.
 */
class DefaultDeletionController internal constructor(
    private val repository: DeletionRepository,
    private val diagnostics: DiagnosticsSink = DiagnosticsSink.None
) : DeletionController {

    private val mutex = Mutex()

    private val _activeBatch = MutableStateFlow<ActiveDeletionBatch?>(null)
    override val activeBatch: StateFlow<ActiveDeletionBatch?> = _activeBatch.asStateFlow()

    private val _deletionRevision = MutableStateFlow(0L)
    override val deletionRevision: StateFlow<Long> = _deletionRevision.asStateFlow()

    override suspend fun loadPending(): PendingDeletionPage {
        val page = repository.loadPending()
        _activeBatch.value = page.activeBatch
        return page
    }

    override suspend fun cleanupUnavailablePending(): CleanupResult = mutex.withLock {
        val result = repository.cleanupUnavailablePending()
        if (result.cleared > 0) bumpDeletionRevision()
        refreshActiveBatch()
        if (result.cleared > 0) {
            diagnostics.event("deletion:cleanup cleared=${result.cleared}")
        }
        result
    }

    override suspend fun restore(mediaKeys: List<MediaKey>): RestoreResult = mutex.withLock {
        val result = repository.restore(mediaKeys)
        if (result.restored > 0) bumpDeletionRevision()
        refreshActiveBatch()
        diagnostics.event(
            "deletion:restore requested=${mediaKeys.size} restored=${result.restored}"
        )
        result
    }

    override suspend fun prepare(mediaKeys: List<MediaKey>): DeletionPlan = mutex.withLock {
        val plan = repository.prepare(mediaKeys)
        refreshActiveBatch()
        diagnostics.event(
            "deletion:prepare items=${plan.items.size} bytes=${plan.totalBytes} " +
                "excluded=${plan.excludedCount}"
        )
        plan
    }

    override suspend fun markSystemPending(batchId: String): MarkPendingResult = mutex.withLock {
        val result = repository.markSystemPending(batchId)
        refreshActiveBatch()
        diagnostics.event("deletion:system_pending ok=${result.ok}")
        result
    }

    override suspend fun reconcile(batchId: String, approved: Boolean): ReconcileResult = mutex.withLock {
        val result = repository.reconcile(batchId, approved)
        if (result.deleted > 0) bumpDeletionRevision()
        refreshActiveBatch()
        diagnostics.event(
            "deletion:reconcile deleted=${result.deleted} remained=${result.remained} " +
                "unverified=${result.unverified} cancelled=${result.cancelled}"
        )
        result
    }

    override suspend fun recoverInterrupted(): ReconcileResult? = mutex.withLock {
        val result = repository.recoverInterrupted()
        if (result != null && result.deleted > 0) bumpDeletionRevision()
        refreshActiveBatch()
        if (result != null) {
            diagnostics.event(
                "deletion:recover deleted=${result.deleted} remained=${result.remained} " +
                    "unverified=${result.unverified}"
            )
        }
        result
    }

    override suspend fun cancelPrepared(batchId: String) = mutex.withLock {
        repository.cancelPrepared(batchId)
        refreshActiveBatch()
        diagnostics.event("deletion:cancel_prepared")
    }

    override suspend fun reviewSelection(mediaKeys: List<MediaKey>): SelectionReview = mutex.withLock {
        val review = repository.reviewSelection(mediaKeys)
        _activeBatch.value = review.activeBatch
        review
    }

    override suspend fun stageSelection(mediaKeys: List<MediaKey>): StageResult = mutex.withLock {
        val result = repository.stageSelection(mediaKeys)
        if (result.staged > 0) bumpDeletionRevision()
        refreshActiveBatch()
        diagnostics.event("deletion:stage requested=${mediaKeys.size} staged=${result.staged}")
        result
    }

    override suspend fun prepareSelection(
        mediaKeys: List<MediaKey>,
        expectedSourceRevisions: Map<MediaKey, String>
    ): DeletionPlan = mutex.withLock {
        val plan = repository.prepareSelection(mediaKeys, expectedSourceRevisions)
        refreshActiveBatch()
        diagnostics.event(
            "deletion:prepare_review items=${plan.items.size} bytes=${plan.totalBytes}"
        )
        plan
    }

    private suspend fun refreshActiveBatch() {
        _activeBatch.value = runCatching { repository.activeBatch() }.getOrNull()
    }

    private fun bumpDeletionRevision() {
        _deletionRevision.value = _deletionRevision.value + 1
    }
}

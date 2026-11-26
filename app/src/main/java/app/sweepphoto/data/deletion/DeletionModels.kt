package app.sweepphoto.data.deletion

import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DeletionBatchState as DbDeletionBatchState
import app.sweepphoto.data.db.DeletionItemState as DbDeletionItemState
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.PhotoDecision
import kotlinx.coroutines.flow.StateFlow

/**
 * Frozen D6 data contract (docs/D6_HANDOFF.md §3 + §7.1 amendments); the UI only depends on the
 * types here. The enums physically live in `data/db` for Room; the typealiases expose the frozen
 * names from `data.deletion` so UI imports stay as specified.
 */
typealias DeletionBatchState = DbDeletionBatchState

typealias DeletionItemState = DbDeletionItemState

data class MediaKey(val volumeName: String, val mediaId: Long) {
    val mediaKey: String get() = "$volumeName:$mediaId"
}

data class PendingDeletionItem(
    val volumeName: String,
    val mediaId: Long,
    val uri: String,
    val dateKey: String,
    val sizeBytes: Long,
    val sourceRevision: String,
    /** Header-inspected safety (§7.1 M3), not the index-time MIME hint. */
    val formatSafety: FormatSafety,
    /**
     * §7.1 M3: S15 selects only deletable items by default. False when the bounded head+tail
     * inspection is not static, the photo is currently unavailable, or the PENDING decision's
     * frozen sourceRevision no longer matches the current media item.
     */
    val deletable: Boolean = true,
    /** Human-readable protection reason for non-deletable items; null when deletable. */
    val protectionReason: String? = null,
    /**
     * ADR-0010: a pending item can be restored (PENDING→KEEP) when its media is currently
     * AVAILABLE. This stays true even for a non-deletable item whose photo changed after staging,
     * so S15 can offer restore without re-showing per-photo "photo changed" warnings.
     */
    val restorable: Boolean = true
) {
    val mediaKey: String get() = "$volumeName:$mediaId"
}

/** §7.1 B3: verify the batch is still PREPARED and its items/permission/source are still valid. */
data class MarkPendingResult(
    val ok: Boolean,
    val batchId: String = "",
    val error: DeletionError? = null
)

data class ActiveDeletionBatch(
    val batchId: String,
    val state: DeletionBatchState,
    val targetCount: Int,
    val message: String?
)

data class PendingDeletionPage(
    val items: List<PendingDeletionItem>,
    val totalBytes: Long,
    val activeBatch: ActiveDeletionBatch?
)

/**
 * ADR-0009 delete-first review: what the current workspace selection looks like right now.
 * Produced by [DeletionController.reviewSelection]; read-only (no batch/PENDING writes) and feeds
 * the S15 review route (items + total size + active-batch warning).
 */
data class SelectionReview(
    val items: List<PendingDeletionItem>,
    val totalBytes: Long,
    val activeBatch: ActiveDeletionBatch?
)

sealed interface DeletionError {
    data object NoSelection : DeletionError
    data object PermissionLost : DeletionError
    data class Protected(val mediaKeys: List<String>) : DeletionError
    data class SourceChanged(val mediaKeys: List<String>) : DeletionError
    data object AlreadyInProgress : DeletionError
    data class TooMany(val count: Int) : DeletionError
    data class Unsupported(val message: String) : DeletionError
    data class Unexpected(val message: String) : DeletionError
}

data class DeletionPlan(
    val batchId: String,
    val items: List<PendingDeletionItem>,
    val totalBytes: Long,
    /** D6 aborts instead of silently shrinking the target set, so this is 0 for every plan. */
    val excludedCount: Int,
    val error: DeletionError? = null
)

data class RestoreResult(
    val restored: Int,
    val error: DeletionError? = null
)

/**
 * ADR-0010 staged deletion: the number of photos moved into the pending list
 * (`photo_decisions.PENDING`) by [DeletionController.stageSelection]. No original file is touched.
 */
data class StageResult(
    val staged: Int,
    val error: DeletionError? = null
)

/**
 * Result of [DeletionController.cleanupUnavailablePending]: PENDING entries whose media row vanished
 * or is no longer AVAILABLE are turned back into KEEP (no original/availability change) so they stop
 * being inert pending items and the pending count clears.
 */
data class CleanupResult(
    val cleared: Int,
    val error: DeletionError? = null
)

data class ReconcileResult(
    val deleted: Int,
    val remained: Int,
    val unverified: Int,
    val cancelled: Boolean,
    val message: String? = null,
    val error: DeletionError? = null
)

interface DeletionController {
    /** Latest locking batch (SYSTEM_PENDING/RECONCILING); §7.1 M5. */
    val activeBatch: StateFlow<ActiveDeletionBatch?>

    /**
     * §7.1 M2: increments whenever decision facts change (restore, verified deletions, recovery).
     * Home/workspace collect it to refresh pending counts/thumbnails without polling.
     */
    val deletionRevision: StateFlow<Long>

    suspend fun loadPending(): PendingDeletionPage

    /** Restore selected items: PENDING→KEEP, revision+1; items covered by an active batch are refused. */
    suspend fun restore(mediaKeys: List<MediaKey>): RestoreResult

    /** Validate and persist a PREPARED batch; the UI then starts MediaStore.createDeleteRequest. */
    suspend fun prepare(mediaKeys: List<MediaKey>): DeletionPlan

    /**
     * §7.1 B3: persist "system request is starting", re-validating the batch/items/permission/source.
     * UI may launch the system request **only** when [MarkPendingResult.ok] is true.
     */
    suspend fun markSystemPending(batchId: String): MarkPendingResult

    /** After the system result: verify item by item. approved=false means the user cancelled. */
    suspend fun reconcile(batchId: String, approved: Boolean): ReconcileResult

    /** Called at app/page start: cancel stale PREPARED, verify interrupted batches, never re-request. */
    suspend fun recoverInterrupted(): ReconcileResult?

    suspend fun cancelPrepared(batchId: String)

    /**
     * ADR-0010: move the current workspace selection into the pending list as
     * `photo_decisions.PENDING` (persistent staged deletion; no system request and no file touched).
     * All-or-nothing: any protected/unavailable/changed photo aborts the whole call with 0 writes.
     */
    suspend fun stageSelection(mediaKeys: List<MediaKey>): StageResult

    /**
     * ADR-0010 maintenance: drop inert pending entries — PENDING decisions whose media row is
     * missing or no longer AVAILABLE are transactionally set back to KEEP (decisionRevision+1, no
     * original/availability change). Available PENDING entries are untouched. The pending page calls
     * this on load and shows one aggregated line when `cleared > 0`.
     */
    suspend fun cleanupUnavailablePending(): CleanupResult

    /**
     * ADR-0009: read the current selection for S15 review. Does not require PENDING decisions and
     * writes nothing; each item carries `deletable`/`protectionReason`.
     */
    suspend fun reviewSelection(mediaKeys: List<MediaKey>): SelectionReview

    /**
     * ADR-0009: create a PREPARED deletion batch straight from the current selection (no
     * `photo_decisions` requirement or writes). Current media must be AVAILABLE, source-stable,
     * header-static, FULL permission, no active locking batch, ≤50 — any failure aborts the whole
     * batch with 0 writes. The D6 markSystemPending/reconcile/recover path continues from here.
     */
    suspend fun prepareSelection(
        mediaKeys: List<MediaKey>,
        /**
         * ADR-0009 reviewed snapshot: `MediaKey -> photo_features/media_items sourceRevision` as
         * returned by [reviewSelection]. When non-empty every key's current sourceRevision must
         * still equal the reviewed value, otherwise the whole batch aborts with
         * `DeletionError.SourceChanged` and 0 writes. Empty map = no snapshot check.
         */
        expectedSourceRevisions: Map<MediaKey, String> = emptyMap()
    ): DeletionPlan
}

/** Internal view of a pending item used by the pure prepare/restore rules. */
internal data class PendingItemFacts(
    val volumeName: String,
    val mediaId: Long,
    val uri: String,
    val dateKey: String,
    val sizeBytes: Long,
    /** Current media-item sourceRevision. */
    val sourceRevision: String,
    /** sourceRevision frozen on the PENDING decision row when it was written (§7.1 M1). */
    val decisionSourceRevision: String?,
    val availability: Availability,
    val decision: PhotoDecision,
    val decisionRevision: Int,
    val originGroupId: String?,
    /** Header-inspected safety; the index-time MIME classification is only a hint. */
    val headerFormatSafety: FormatSafety
) {
    val mediaKey: String get() = "$volumeName:$mediaId"
    val isAvailable: Boolean get() = availability == Availability.AVAILABLE
    val isPending: Boolean get() = decision == PhotoDecision.PENDING

    /** §7.1 M1: the photo changed after the PENDING mark → the deletion plan is stale. */
    val isSourceRevisionStale: Boolean
        get() = decisionSourceRevision != null && decisionSourceRevision != sourceRevision
}

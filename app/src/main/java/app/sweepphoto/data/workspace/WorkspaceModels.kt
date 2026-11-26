package app.sweepphoto.data.workspace

import app.sweepphoto.data.db.PhotoDecision
import kotlinx.coroutines.flow.StateFlow

/**
 * Frozen UI ↔ data/controller contract for the D5 workspace vertical slice
 * (docs/D5_HANDOFF.md §3). The UI stream depends only on the types in this file; keep the
 * names/semantics stable and never write Room or decode photos from the UI layer.
 */
/**
 * Three product presets over the cosine complete-link threshold. These are provisional values
 * until the real-photo calibration set is labelled; keep all thresholds here instead of scattering
 * floats across UI/controller code, and record the calibrated values with the algorithm version.
 */
enum class SimilarityLevel(val threshold: Float) {
    LOOSE(0.55f),
    BALANCED(0.60f),
    STRICT(0.65f)
}

data class AnalysisScope(
    /** Inclusive ISO local date key, yyyy-MM-dd. */
    val startDateKey: String,
    /** Inclusive ISO local date key, yyyy-MM-dd. */
    val endDateKey: String,
    /** Cosine threshold for complete-link grouping; see [SimilarityLevel]. */
    val similarity: Float = SimilarityLevel.BALANCED.threshold
)

sealed interface AnalysisState {
    data object Idle : AnalysisState
    data class Preparing(val total: Int) : AnalysisState
    data class Analyzing(val processed: Int, val total: Int, val stage: String) : AnalysisState
    data class Grouping(val total: Int) : AnalysisState
    data class Ready(val groupCount: Int, val photoCount: Int) : AnalysisState
    data class Paused(val reason: String) : AnalysisState
    data class Failed(val message: String) : AnalysisState
    /** A real local write failed because the device has no usable space left. */
    data class StorageFull(val message: String) : AnalysisState
}

enum class WorkspaceGroupState {
    PENDING,
    SAVED,
    SKIPPED,
    SINGLE_KEEP
}

data class WorkspacePhoto(
    val volumeName: String,
    val mediaId: Long,
    val uri: String,
    /** generationModified ?: providerVersion ?: stable size/taken fallback (HANDOFF §3). */
    val sourceRevision: String,
    val dateKey: String
) {
    val mediaKey: String get() = "$volumeName:$mediaId"
}

data class WorkspaceGroup(
    val groupId: String,
    val day: String,
    /** Stable order (mediaKey order); single-photo groups are returned as SINGLE_KEEP. */
    val photos: List<WorkspacePhoto>,
    /** Non-null only for multi-photo groups whose analysis produced a valid NIMA score. */
    val recommendedMediaId: Long?,
    /** NIMA mean of the recommended photo; display/sort hint only. */
    val confidence: Float?,
    val state: WorkspaceGroupState,
    /**
     * Current KEEP facts for a SAVED group (empty for unsaved groups). S3 renders these marks and
     * S4 seeds editing from them; kept stays empty while a group only has an in-memory draft
     * (that draft lives in [WorkspaceState.draft]).
     */
    val keptMediaIds: Set<Long> = emptySet()
)

data class WorkspaceCounts(
    /** N: multi-photo, analysis done, not saved/skipped/split. */
    val pendingGroups: Int,
    /** K: N where NIMA is valid and the group is untouched this session. */
    val autoPickableGroups: Int,
    /** R: N minus K (missing NIMA or touched); N = K + R. */
    val manualPendingGroups: Int,
    /** T: groups with a draft that is not saved yet. */
    val touchedGroups: Int,
    /** M: groups still being analysed and not decidable yet. */
    val analyzingGroups: Int,
    /** P: saved (confirmed) multi-photo groups. */
    val savedGroups: Int,
    /** S: single-photo groups; not counted in N/K/T and never auto-picked. */
    val singleKeepGroups: Int,
    /** In-app pending-deletion marks (never real deletions); shown in the S0 top chip. */
    val pendingDeletionPhotos: Int = 0
)

data class AutoPickResult(
    val appliedGroupIds: List<String>,
    val requested: Int,
    /** K before this call. */
    val available: Int,
    /** K < N / analysing explanation for the S1T toast; null when fully applied. */
    val message: String?
)

sealed interface SaveError {
    data object PermissionChanged : SaveError
    data class SourceChanged(val mediaKeys: List<String>) : SaveError
    data class EmptyKeep(val groupIds: List<String>) : SaveError
    data class Conflict(val mediaKeys: List<String>) : SaveError

    /** D6: a touched group contains photos locked by an active SYSTEM_PENDING/RECONCILING deletion. */
    data class DeletionInProgress(val mediaKeys: List<String>) : SaveError
    data class Database(val message: String) : SaveError
    data class Unexpected(val message: String) : SaveError
}

data class SaveResult(
    val savedGroups: Int,
    val keptCount: Int,
    /** In-app "pending deletion" marks (never a real deletion); protected items are excluded. */
    val pendingCount: Int,
    val error: SaveError? = null
)

data class UndoResult(val restored: Boolean, val error: String? = null)

/** Read-only summary for the S12 home hero card and pending row; computed from cached rows. */
data class HomeSummary(
    val groupCount: Int,
    val photoCount: Int,
    val totalBytes: Long,
    val pendingCount: Int,
    val pendingBytes: Long,
    /**
     * Verified system deletions in the rolling 7-day cleanup window. Only DELETED items count and
     * the bytes are an index-time estimate; the home strip hides the line when the count is zero.
     */
    val recentDeletedCount: Int = 0,
    val recentDeletedBytes: Long = 0,
    val coverUris: List<String> = emptyList(),
    /**
     * SWP-001-20261026-29: cached-NIMA "best-looking" cover rotation (similar-group and single
     * photos), pending items excluded, topped up with recent photos before the first analysis.
     */
    val showcaseUris: List<String> = emptyList()
)

data class WorkspaceState(
    val scope: AnalysisScope?,
    val analysis: AnalysisState,
    val groups: List<WorkspaceGroup>,
    val counts: WorkspaceCounts,
    /** groupId -> kept mediaIds for groups touched in this session (draft only, not saved). */
    val draft: Map<String, Set<Long>>,
    val lastSave: SaveResult?,
    /** Groups formed by analysed photos while the scope is running. */
    val previewGroups: List<WorkspaceGroup> = emptyList()
) {
    val reviewGroups: List<WorkspaceGroup>
        get() = (if (analysis is AnalysisState.Ready) groups else previewGroups)
            .filter { it.photos.size > 1 }
}

interface WorkspaceController {
    val state: StateFlow<WorkspaceState>

    /** Prewarm or enter the selected scope. May suspend for prior-run cleanup; analysis runs in the app scope. */
    suspend fun start(scope: AnalysisScope): String

    fun pause()
    fun resume()
    fun cancel()

    /** Edit one group's draft; an empty set blocks saving until corrected. */
    fun setDraft(groupId: String, keptMediaIds: Set<Long>)
    fun clearDraft()

    /** Read cached features only (never decodes); writes the draft, never decisions. */
    suspend fun autoPick(count: Int): AutoPickResult

    /** One-tap save: only touched groups, whole batch or nothing. */
    suspend fun save(): SaveResult

    /** Undo the most recent successful save; a new edit/save invalidates it. */
    suspend fun undoLastSave(): UndoResult

    /** Read cached groups/decisions only; used by the S12 home card before starting analysis. */
    suspend fun loadSummary(scope: AnalysisScope): HomeSummary

    /**
     * ADR-0010: reload cached groups/decisions/counts from the database without running analysis
     * (no progress state, no pipeline, no decode). Used after staged deletion so the similar preview
     * removes staged photos immediately instead of a full [start] cycle; no-op unless the current
     * workspace is already [AnalysisState.Ready].
     */
    suspend fun refreshFacts()

    /**
     * D6 B4: drop the pending save-undo snapshot. S15 must call this when the user enters the
     * pending-deletion page and after a restore/delete, so a D5 undo can never overwrite those
     * newer decision facts.
     */
    fun discardUndo()
}

/**
 * D6 B4 internal undo expectation: the decision row written by the save, exactly as persisted.
 * Undo verifies these current rows before restoring the pre-save snapshot.
 */
internal data class SavedDecisionRow(
    val volumeName: String,
    val mediaId: Long,
    val decision: PhotoDecision,
    val decisionRevision: Int
)

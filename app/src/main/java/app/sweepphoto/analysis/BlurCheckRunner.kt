package app.sweepphoto.analysis

/**
 * S4 blur-check contract for the workspace controller (ADR-0020).
 *
 * Like [DefectCheckRunner] for eyes, the controller only knows "check these groups and return
 * internal blur evidence"; decoding/MediaPipe/alignment stay behind this seam so tests can inject
 * fake signals. Per-photo failures must become [BlurState.UNKNOWN] and must not abort the batch;
 * cancellation must propagate.
 */
data class BlurCheckResult(
    /** Keyed by [PhotoRef.mediaKey]; missing keys are treated as UNKNOWN/not computed. */
    val blurByMediaKey: Map<String, BlurEvidence>,
    /** Internal JSON summary keyed by groupId; persisted in `similar_groups.qualitySummary`, never shown in UI. */
    val groupSummaryByGroupId: Map<String, String>
)

fun interface BlurCheckRunner {
    suspend fun check(groups: List<DefectCheckGroup>): BlurCheckResult
}

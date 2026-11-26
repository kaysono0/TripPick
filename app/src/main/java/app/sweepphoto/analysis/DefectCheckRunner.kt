package app.sweepphoto.analysis

/**
 * Phase B defect-check contract used by the workspace controller (ADR-0019).
 *
 * The controller only knows "check these multi-photo groups and return internal eye evidence";
 * decoding and MediaPipe stay behind this seam so controller tests can inject fake signals.
 *
 * Implementations must never throw for per-photo decode/model failures: the affected photo is
 * reported as [EyeState.UNKNOWN] and processing continues. Cancellation must propagate.
 */
data class DefectCheckGroup(
    val groupId: String,
    val photos: List<PhotoRef>
)

data class DefectCheckResult(
    /** Keyed by [PhotoRef.mediaKey]; missing keys are treated as unknown. */
    val eyeByMediaKey: Map<String, EyeEvidence>,
    /** S4 blur evidence keyed by [PhotoRef.mediaKey]; empty means not computed. */
    val blurByMediaKey: Map<String, BlurEvidence> = emptyMap(),
    /** Internal eye JSON summary keyed by groupId; persisted in `similar_groups.qualitySummary`, never shown in UI. */
    val groupSummaryByGroupId: Map<String, String>,
    /** Internal blur JSON summary keyed by groupId (S4); merged with the eye summary by the controller. */
    val blurGroupSummaryByGroupId: Map<String, String> = emptyMap()
)

fun interface DefectCheckRunner {
    suspend fun check(groups: List<DefectCheckGroup>): DefectCheckResult
}

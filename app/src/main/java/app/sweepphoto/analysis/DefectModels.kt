package app.sweepphoto.analysis

/**
 * Per-photo eye state produced by the Phase B evaluator (ADR-0011/ADR-0019).
 *
 * [CLOSED] is the only state that can exclude a photo from a recommendation; every other state is
 * treated as eligible. Unknown, no-face, small/occluded faces and half-closed states are never
 * excluded and are never shown in the UI (ADR-0019).
 */
enum class EyeState {
    OPEN,
    CLOSED,
    UNKNOWN,
    NO_FACE,
    PARTIAL
}

/** Internal, non-UI eye evidence persisted in `photo_features.qualitySignals`. */
data class EyeEvidence(
    val state: EyeState,
    val ruleVersion: Int = DefectRules.RULE_VERSION,
    val faceCount: Int = 0,
    val reliableFaceCount: Int = 0,
    val minEyeBlink: Float? = null
) {
    val excludedFromRecommendation: Boolean get() = state == EyeState.CLOSED
}

/** Internal defect signals for one photo; JSON encoding is handled by [DefectCodec]. */
data class PhotoDefectSignals(
    val eye: EyeEvidence? = null,
    val ruleVersion: Int = DefectRules.RULE_VERSION
)

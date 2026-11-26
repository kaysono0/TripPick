package app.sweepphoto.analysis

/**
 * Internal S4 blur signal (ADR-0020). Only [BlurState.HARD_BLUR] can remove a photo from the
 * recommendation candidate set; every other state remains eligible and is never shown in UI.
 */
enum class BlurState {
    SHARP,
    HARD_BLUR,
    UNCERTAIN,
    UNKNOWN
}

data class BlurEvidence(
    val state: BlurState,
    val ruleVersion: Int = DefectRules.RULE_VERSION,
    /** candidate/reference face-ROI sharpness ratio; null when no reliable face pair. */
    val faceRatio: Float? = null,
    /** candidate/reference aligned whole-frame Laplacian ratio; null when alignment failed. */
    val fullRatio: Float? = null,
    /** true when exposure/contrast makes the two photos not comparable. */
    val confound: Boolean = false
) {
    val excludedFromRecommendation: Boolean get() = state == BlurState.HARD_BLUR
}

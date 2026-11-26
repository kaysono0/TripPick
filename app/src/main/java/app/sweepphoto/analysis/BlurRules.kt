package app.sweepphoto.analysis

/**
 * S4 blur rules (ADR-0020) — single source of truth for the silent blur exclusion.
 *
 * The HARD/UNCERTAIN/SHARP semantics come from the S1b v2 Mac gate (provisional). The pipeline
 * computes the measurements; this object only decides, so it is JVM-testable.
 */
object BlurRules {
    /** Blur applies to multi-photo groups only, same 2–24 range as the defect plan. */
    const val MIN_GROUP_SIZE = 2
    const val MAX_GROUP_SIZE = 24

    /** Portrait face-ROI ratio thresholds (S1b v2 provisional). */
    const val FACE_RATIO_HARD = 0.60f
    const val FACE_RATIO_BORDERLINE = 0.70f
    const val FACE_RATIO_UNCERTAIN = 0.80f

    /** Whole-frame v1 lv ratio thresholds (landscape path / portrait cross-check). */
    const val FULL_RATIO_HARD = 0.60f
    const val FULL_RATIO_BORDERLINE = 0.70f
    const val FULL_RATIO_PORTRAIT_SOFT = 0.75f

    /**
     * P3 (ADR-0021, user decision 2026-11-10): minimal eye distance (px on the 1024 preview) for a
     * comparable 512px face crop. Smaller faces are not treated as reliable (their verdict becomes
     * UNKNOWN and never HARD); the previous 45px value produced a confirmed false HARD on a clear
     * group photo (eye distance 55.2px vs the 87px reference).
     */
    const val MIN_RELIABLE_EYE_DISTANCE_PX = 60

    /** Option 2: minimum eye-distance ratio between portrait candidate and reference to stay comparable. */
    const val PORTRAIT_SCALE_GUARD_MIN = 0.80

    /** Option 2: portrait blur requires at least 2 group members with a compatible face sharpness source. */
    const val MIN_PORTRAIT_MEMBERS = 2

    /**
     * P3: the landscape/no-reliable-face path stays research-only and never produces HARD_BLUR, so
     * it can never silently exclude a photo from the recommendation. The measurements are still
     * computed (parity evidence, future recalibration), but the behaviour is portrait-only.
     */
    const val LANDSCAPE_EXCLUSION_ENABLED = false

    /**
     * Portrait face usable for the blur comparison: frozen face-size rule + P3 eye-distance rule.
     * Pure so the reliability contract is JVM-testable.
     */
    fun isPortraitFaceUsable(
        shortSidePx: Double,
        eyeDistancePx: Double,
        analysisLongEdgePx: Int
    ): Boolean =
        shortSidePx.isFinite() && eyeDistancePx.isFinite() &&
            shortSidePx >= DefectRules.minReliableFaceShortSidePx(analysisLongEdgePx) &&
            eyeDistancePx >= MIN_RELIABLE_EYE_DISTANCE_PX

    /** Luma/contrast confound gates: treat as uncertain/exposure, never hard blur. */
    const val LUMA_DIFF_MAX = 0.08f
    const val CONTRAST_RATIO_MIN = 0.70f
    const val CONTRAST_RATIO_MAX = 1.40f

    fun appliesToGroup(groupSize: Int): Boolean = groupSize in MIN_GROUP_SIZE..MAX_GROUP_SIZE
}

object BlurDecision {
    /**
     * One pre-computed blur measurement. [faceRatio] is candidate/reference face-ROI sharpness
     * (null when no reliable face pair); [fullRatio] is the aligned whole-frame v1 `lv_ratio`
     * (null when alignment/response failed). [confound] is true when luma/contrast differ too much.
     */
    data class Measurement(
        val faceRatio: Float?,
        val fullRatio: Float?,
        val aligned: Boolean,
        val confound: Boolean,
        val hasReliableFace: Boolean = faceRatio != null,
        /**
         * Frozen `@1024 >= 60 px` guard: `false` prevents soft/OrigCrop-only portraits from
         * triggering `HARD_BLUR` exclusion (they degrade to `UNCERTAIN` instead).
         */
        val allowHardBlur: Boolean = true
    )

    fun decide(measurement: Measurement, ruleVersion: Int = DefectRules.RULE_VERSION): BlurEvidence {
        val faceRatio = measurement.faceRatio
        val fullRatio = measurement.fullRatio
        if (faceRatio != null) {
            val hardSignal = faceRatio < BlurRules.FACE_RATIO_HARD ||
                (faceRatio < BlurRules.FACE_RATIO_BORDERLINE &&
                    fullRatio != null && fullRatio < BlurRules.FULL_RATIO_PORTRAIT_SOFT &&
                    !measurement.confound)
            val hard = measurement.allowHardBlur && hardSignal
            val uncertain = !hard && (
                hardSignal ||
                    faceRatio < BlurRules.FACE_RATIO_UNCERTAIN ||
                    (fullRatio != null && fullRatio < BlurRules.FULL_RATIO_HARD)
                )
            return BlurEvidence(
                state = when {
                    hard -> BlurState.HARD_BLUR
                    uncertain -> BlurState.UNCERTAIN
                    else -> BlurState.SHARP
                },
                ruleVersion = ruleVersion,
                faceRatio = faceRatio,
                fullRatio = fullRatio,
                confound = measurement.confound
            )
        }
        if (!measurement.aligned || fullRatio == null) {
            return BlurEvidence(
                state = BlurState.UNKNOWN,
                ruleVersion = ruleVersion,
                faceRatio = null,
                fullRatio = fullRatio,
                confound = measurement.confound
            )
        }
        // P3: landscape/no-face exclusion is research-only; a low ratio is reported as UNCERTAIN
        // (never HARD), so it can never silently exclude a photo from the recommendation.
        val hard = BlurRules.LANDSCAPE_EXCLUSION_ENABLED &&
            fullRatio < BlurRules.FULL_RATIO_HARD && !measurement.confound
        val uncertain = !hard && (fullRatio < BlurRules.FULL_RATIO_BORDERLINE || measurement.confound)
        return BlurEvidence(
            state = when {
                hard -> BlurState.HARD_BLUR
                uncertain -> BlurState.UNCERTAIN
                else -> BlurState.SHARP
            },
            ruleVersion = ruleVersion,
            faceRatio = null,
            fullRatio = fullRatio,
            confound = measurement.confound
        )
    }
}

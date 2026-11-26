package app.sweepphoto.analysis

/**
 * Single source of truth for defect-signal thresholds and versions (ADR-0017/ADR-0019).
 * Product rules must read constants from here; probes/scripts record the same version in evidence.
 */
object DefectRules {
    /**
     * Bump when any eye rule/threshold or signal interpretation changes; cached recommendations
     * must be recomputed. Version 6 = Option 2 BlazeFace full-range pre-detection + 2.4x ROI crop,
     * Guard 1 small-face eye distance gate, OrigCrop full-res face sharpness, scale-guard
     * landscape fallback, and Guard 2 portrait fullRatio fallback penalty.
     */
    const val RULE_VERSION = 6

    /** Option 2 Guard 2: portrait aligned non-confounded full-frame ratio knee for severe-blur fallback penalty. */
    const val PORTRAIT_FULL_SHARPNESS_KNEE = 0.75f

    /** ADR-0025: portrait aligned face-ROI sharpness deficit penalty weight on `max(0, 1 - faceRatio)`. */
    const val FACE_SHARPNESS_WEIGHT = 0.50

    /** ADR-0025: aligned non-confounded full-frame ratio knee below which sharpness deficit is penalized. */
    const val FULL_SHARPNESS_KNEE = 0.85f

    /** ADR-0025: aligned non-confounded full-frame sharpness deficit weight on `(1 - fullRatio)`. */
    const val FULL_SHARPNESS_WEIGHT = 0.45

    /** ADR-0025: maximum bonus when a reliable open face has `minEyeBlink < EYE_HALF_CLOSED_THRESHOLD`. */
    const val EYE_OPEN_BONUS_MAX = 0.08

    /** ADR-0025: penalty slope when a reliable non-closed face is in the half-closed band `[0.23, 0.40)`. */
    const val EYE_HALF_CLOSED_WEIGHT = 0.35

    /** MediaPipe Face Detector (BlazeFace full-range) + 2.4x ROI crop options (Option 2). */
    const val BLAZEFACE_MIN_CONFIDENCE = 0.5f
    const val BLAZEFACE_MIN_SUPPRESSION = 0.3f
    const val ROI_CROP_SCALE = 2.4
    const val ROI_MIN_SIDE_PX = 160
    const val ROI_MIN_CROP_DIM_PX = 32
    const val ROI_DEDUP_CENTER_RATIO = 0.4

    /** MediaPipe Face Landmarker options frozen by S1/S2 (Mac and P60). */
    const val MAX_FACES = 10
    const val MIN_FACE_DETECTION_CONFIDENCE = 0.4f
    const val MIN_FACE_PRESENCE_CONFIDENCE = 0.4f
    const val MIN_TRACKING_CONFIDENCE = 0.4f

    /** Reliable closed eye: min(left, right) eyeBlink >= 0.40 (CEW calibration, ADR-0011). */
    const val EYE_CLOSED_THRESHOLD = 0.40f

    /** Half-closed band; not excluded and not displayed (ADR-0019). Kept for evidence/versioning. */
    const val EYE_HALF_CLOSED_THRESHOLD = 0.23f

    /** Reliable face short side: max(60 px, 6% of the analysis long edge) (S1 frozen rule). */
    const val MIN_FACE_SHORT_SIDE_PX = 60
    const val MIN_FACE_SHORT_SIDE_FRACTION = 0.06f

    /**
     * Option 2 Guard 1 (Option A unified): minimum inter-eye distance on 1024 preview (`24 px`,
     * scaling proportionally above 1024) required for reliable eye classification.
     */
    const val MIN_RELIABLE_EYE_DISTANCE_PX = 24f
    const val MIN_RELIABLE_EYE_DISTANCE_RATIO = MIN_RELIABLE_EYE_DISTANCE_PX / 1024f

    fun minReliableFaceShortSidePx(analysisLongEdgePx: Int): Int =
        maxOf(MIN_FACE_SHORT_SIDE_PX, (analysisLongEdgePx * MIN_FACE_SHORT_SIDE_FRACTION).toInt())

    fun minReliableEyeDistancePx(analysisLongEdgePx: Int): Float =
        maxOf(MIN_RELIABLE_EYE_DISTANCE_PX, analysisLongEdgePx * MIN_RELIABLE_EYE_DISTANCE_RATIO)
}

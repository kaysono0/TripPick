package app.sweepphoto.analysis

import android.content.Context
import android.graphics.Bitmap

/**
 * One detected face reduced to the only measurements the photo-level eye rule needs.
 *
 * Pixel bounding-box sizes and inter-eye distance are computed on the oriented analysis preview;
 * the blink pair is `null` when the model returned no blendshapes for this face, and
 * [eyeDistancePx] is optional for legacy tests (when non-null it must pass Guard 1).
 */
data class FaceObservation(
    val bboxWidthPx: Float,
    val bboxHeightPx: Float,
    val eyeBlinkLeft: Float?,
    val eyeBlinkRight: Float?,
    val eyeDistancePx: Float? = null
)

/**
 * Photo-level eye decision (ADR-0011/ADR-0019 + Option 2 Guard 1). Deliberately pure.
 *
 * Only [EyeState.CLOSED] can exclude a photo from a recommendation; every other state is eligible
 * and is never shown in the UI. Semantics:
 * - reliable face = bbox short side >= [DefectRules.minReliableFaceShortSidePx] AND (if present)
 *   inter-eye distance >= [DefectRules.minReliableEyeDistancePx] for the preview;
 * - any reliable face with `min(eyeBlinkLeft, eyeBlinkRight) >= EYE_CLOSED_THRESHOLD` -> [EyeState.CLOSED];
 * - reliable faces all report both blinks and none is reliably closed -> [EyeState.OPEN]
 *   (the 0.23–0.40 half-closed band stays below the closed threshold, so half-closed is OPEN here,
 *   matching the "half-closed is never excluded" contract; raw blink is kept in [EyeEvidence]);
 * - reliable but incomplete evidence (a reliable face without blendshapes) -> [EyeState.PARTIAL];
 * - faces exist but none is reliable -> [EyeState.UNKNOWN];
 * - no faces -> [EyeState.NO_FACE].
 */
object EyeDecision {
    fun decide(observations: List<FaceObservation>, analysisLongEdgePx: Int): EyeEvidence {
        if (observations.isEmpty()) {
            return EyeEvidence(state = EyeState.NO_FACE, faceCount = 0)
        }
        val minReliableShortSide = DefectRules.minReliableFaceShortSidePx(analysisLongEdgePx).toFloat()
        val minReliableEyeDist = DefectRules.minReliableEyeDistancePx(analysisLongEdgePx)
        var reliableFaceCount = 0
        var reliableFaceWithBlinkCount = 0
        var closedFace = false
        var minEyeBlink: Float? = null

        for (face in observations) {
            val shortSidePx = minOf(face.bboxWidthPx, face.bboxHeightPx)
            if (!shortSidePx.isFinite() || shortSidePx < minReliableShortSide) continue
            val eyeDistPx = face.eyeDistancePx
            if (eyeDistPx != null && (!eyeDistPx.isFinite() || eyeDistPx < minReliableEyeDist)) continue
            reliableFaceCount++
            val left = face.eyeBlinkLeft
            val right = face.eyeBlinkRight
            if (left == null || right == null || !left.isFinite() || !right.isFinite()) continue
            reliableFaceWithBlinkCount++
            val blink = minOf(left, right)
            minEyeBlink = if (minEyeBlink == null) blink else minOf(minEyeBlink!!, blink)
            if (blink >= DefectRules.EYE_CLOSED_THRESHOLD) closedFace = true
        }

        val state = when {
            closedFace -> EyeState.CLOSED
            reliableFaceCount == 0 -> EyeState.UNKNOWN
            reliableFaceWithBlinkCount == reliableFaceCount -> EyeState.OPEN
            else -> EyeState.PARTIAL
        }
        return EyeEvidence(
            state = state,
            faceCount = observations.size,
            reliableFaceCount = reliableFaceCount,
            minEyeBlink = minEyeBlink
        )
    }
}

/** Anything that can turn an oriented analysis preview into eye evidence; [EyeStateEvaluator] is the production one. */
fun interface EyeBitmapEvaluator {
    /** [bitmap] is borrowed: the caller owns and recycles it. */
    fun evaluate(bitmap: Bitmap): EyeEvidence
}

/**
 * MediaPipe Face Landmarker eye evaluator (Phase B, ADR-0017/ADR-0019).
 *
 * Frozen configuration (S1 Mac / S2 P60 probe): CPU, IMAGE mode, numFaces = 10, blendshapes on,
 * detection/presence/tracking confidence 0.4. Input is the already-oriented ~1024-long-edge
 * analysis preview; the caller owns the bitmap.
 *
 * The detection comes from a [FaceLandmarkerSession]: the standalone `(Context)` constructor owns
 * its own session (eye-only release path), while the combined Phase B runner injects a session so
 * the eye and blur measurements share one detection (S4-2c-2). A failed init surfaces as an
 * exception and the pipeline degrades that photo to UNKNOWN (NIMA recommendation is unaffected).
 *
 * Not thread-safe: evaluate previews serially (the Phase B pipeline does). [AutoCloseable] to
 * release an owned landmarker.
 */
class EyeStateEvaluator private constructor(
    private val session: FaceLandmarkerSession,
    private val ownsSession: Boolean
) : EyeBitmapEvaluator, AutoCloseable {

    constructor(context: Context) : this(FaceLandmarkerSession(context), ownsSession = true)

    constructor(session: FaceLandmarkerSession) : this(session, ownsSession = false)

    override fun evaluate(bitmap: Bitmap): EyeEvidence =
        evaluateWithDetection(session.detect(bitmap), bitmap.width, bitmap.height)

    /**
     * Shared-detection entry used by the combined Phase B runner: one BlazeFace + Face Landmarker
     * result feeds both the eye decision and the blur measurement for the same preview.
     */
    fun evaluateWithDetection(
        result: FaceDetectionResult,
        previewWidth: Int,
        previewHeight: Int
    ): EyeEvidence {
        val longEdge = maxOf(previewWidth, previewHeight)
        return EyeDecision.decide(toObservations(result), longEdge)
    }

    private fun toObservations(result: FaceDetectionResult): List<FaceObservation> =
        result.faces.map { face ->
            FaceObservation(
                bboxWidthPx = face.bboxWidthPx,
                bboxHeightPx = face.bboxHeightPx,
                eyeBlinkLeft = face.eyeBlinkLeft,
                eyeBlinkRight = face.eyeBlinkRight,
                eyeDistancePx = face.eyeDistancePx
            )
        }

    override fun close() {
        if (ownsSession) session.close()
    }
}

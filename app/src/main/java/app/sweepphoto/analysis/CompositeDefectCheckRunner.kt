package app.sweepphoto.analysis

import android.content.Context
import app.sweepphoto.media.AnalysisDecoder
import app.sweepphoto.media.OrigCropFaceSharpnessReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** One photo's combined Phase B measurement: eye evidence plus raw blur metrics (when requested). */
data class PhotoDefectMeasurement(
    val eye: EyeEvidence,
    /** Null when the caller did not need blur for this photo; a failed blur measurement is also null. */
    val blur: BlurEvaluator.Raw?
)

/**
 * Seam for the combined Phase B pass (S4-2c-2): one 1024 decode + one Face Landmarker detection per
 * photo feeds both signals. Returns null when decode/model failed for that photo; cancellation must
 * propagate.
 */
fun interface PhotoDefectMeasurementSource {
    suspend fun measure(photo: PhotoRef, measureBlur: Boolean): PhotoDefectMeasurement?
}

/**
 * Combined Phase B runner (ADR-0019/ADR-0020) — S4-2c-2.
 *
 * The eye and blur signals used to run as two pipelines that each decoded the 1024 preview and ran
 * their own MediaPipe Face Landmarker (measured 311 s for 1005 photos vs the 180 s budget). This
 * runner measures each photo **once** through [PhotoDefectMeasurementSource] and reuses the same
 * detection for both signals, then applies the unchanged decision rules: eye evidence per photo,
 * [BlurGroupEvaluator] per 2–24-photo group.
 *
 * Product semantics are unchanged: per-photo failures become UNKNOWN (never exclude); groups outside
 * the blur group range get no blur evidence; cancellation propagates; no UI/DB writes here.
 */
class CompositeDefectCheckRunner(
    private val source: PhotoDefectMeasurementSource,
    private val blurGroupEvaluator: BlurGroupEvaluator = BlurGroupEvaluator()
) : DefectCheckRunner, AutoCloseable {

    constructor(context: Context) : this(createMediaPipeDefectMeasurementSource(context))

    override suspend fun check(groups: List<DefectCheckGroup>): DefectCheckResult =
        withContext(Dispatchers.IO) {
            val blurScopeMediaKeys = defectBlurScopeMediaKeys(groups)
            val measuredByMediaKey = LinkedHashMap<String, PhotoDefectMeasurement?>()
            for (group in groups) {
                for (photo in group.photos) {
                    currentCoroutineContext().ensureActive()
                    if (measuredByMediaKey.containsKey(photo.mediaKey)) continue
                    measuredByMediaKey[photo.mediaKey] =
                        measureSafely(photo, photo.mediaKey in blurScopeMediaKeys)
                }
            }
            DefectEvidenceAssembler.assemble(
                groups = groups,
                measuredByMediaKey = measuredByMediaKey,
                blurGroupEvaluator = blurGroupEvaluator
            )
        }

    private suspend fun measureSafely(
        photo: PhotoRef,
        measureBlur: Boolean
    ): PhotoDefectMeasurement? = try {
        source.measure(photo, measureBlur)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Throwable) {
        // Same failure policy as the single-signal pipelines: one broken photo becomes UNKNOWN and
        // must never abort the batch or block NIMA recommendations.
        null
    }

    override fun close() {
        (source as? AutoCloseable)?.close()
    }
}

/**
 * Production combined measurement: one 1024 decode + one shared Face Landmarker detection, then the
 * eye decision and (optionally) the blur raw metrics on the same preview. The session, evaluators
 * and decoder live for the runner's lifetime and are released together.
 */
private class MediaPipeDefectMeasurementSource(
    private val decoder: AnalysisDecoder,
    private val session: FaceLandmarkerSession,
    private val eyeEvaluator: EyeStateEvaluator,
    private val blurEvaluator: BlurEvaluator,
    private val origCropReader: OrigCropSharpnessSource
) : PhotoDefectMeasurementSource, AutoCloseable {

    override suspend fun measure(photo: PhotoRef, measureBlur: Boolean): PhotoDefectMeasurement {
        val decoded = decoder.decode(photo, AnalysisVersions.ANALYSIS_EDGE)
        return try {
            val bitmap = decoded.bitmap
            val width = bitmap.width
            val height = bitmap.height
            val blurPixels = if (measureBlur) blurEvaluator.capture(bitmap) else null
            val faces = session.detect(bitmap)
            val eye = eyeEvaluator.evaluateWithDetection(faces, width, height)
            val blur = blurPixels?.let {
                blurEvaluator.analyze(
                    it,
                    faces,
                    origCropReader.asBlurCallback(
                        photo = photo,
                        previewWidth = width,
                        previewHeight = height,
                        sourceWidth = decoded.sourceWidth,
                        sourceHeight = decoded.sourceHeight,
                        sourceOrientation = decoded.sourceOrientation
                    )
                )
            }
            PhotoDefectMeasurement(eye = eye, blur = blur)
        } finally {
            decoded.close()
        }
    }

    override fun close() {
        session.close()
    }
}

internal fun createMediaPipeDefectMeasurementSource(context: Context): PhotoDefectMeasurementSource {
    val session = FaceLandmarkerSession(context)
    return MediaPipeDefectMeasurementSource(
        decoder = AnalysisDecoder(context),
        session = session,
        eyeEvaluator = EyeStateEvaluator(session),
        blurEvaluator = BlurEvaluator(session),
        origCropReader = OrigCropFaceSharpnessReader(context)
    )
}

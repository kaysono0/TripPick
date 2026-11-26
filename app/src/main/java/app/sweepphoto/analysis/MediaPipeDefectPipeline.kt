package app.sweepphoto.analysis

import android.content.Context
import android.util.Log
import app.sweepphoto.media.AnalysisDecoder
import app.sweepphoto.media.OrigCropFaceSharpnessReader

/**
 * Production wiring for the overlapped Phase B runner (S4-2c-2 "D2'").
 *
 * Owns the 1024 decoder, the shared [FaceLandmarkerSession] (BlazeFace + FaceLandmarker ROI),
 * bounded full-res face sharpness reader, and eye/blur evaluators for the runner's lifetime.
 * The measured pixels, detection options and decision rules are identical to [CompositeDefectCheckRunner];
 * only the decode/measure scheduling changes.
 */
class MediaPipeDefectPipeline(
    context: Context,
    decodeWorkers: Int = DEFAULT_DECODE_WORKERS
) : AutoCloseable {

    private val decoder = AnalysisDecoder(context)
    private val session = FaceLandmarkerSession(context)
    private val eyeEvaluator = EyeStateEvaluator(session)
    private val blurEvaluator = BlurEvaluator(session)
    private val origCropReader: OrigCropSharpnessSource = OrigCropFaceSharpnessReader(context)

    val runner: DefectCheckRunner = PipelinedDefectCheckRunner<AnalysisDecoder.DecodedPhoto>(
        decodePreview = { photo ->
            decoder.decode(photo, AnalysisVersions.ANALYSIS_EDGE)
        },
        measurePreview = { photo, decoded, measureBlur ->
            val bitmap = decoded.bitmap
            val width = bitmap.width
            val height = bitmap.height
            // Capture blur pixels before MediaPipe detection (belt-and-suspenders bitmap safety).
            val pixels = if (measureBlur) blurEvaluator.capture(bitmap) else null
            val faces = session.detect(bitmap)
            val eye = eyeEvaluator.evaluateWithDetection(faces, width, height)
            val blur = pixels?.let {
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
        },
        decodeWorkers = decodeWorkers,
        onStats = { stats ->
            Log.i(
                PERF_TAG,
                "defect pipeline photos=${stats.photos} measurements=${stats.measurements} " +
                    "decodeWorkers=${stats.decodeWorkers} decodeFailures=${stats.decodeFailures} " +
                    "measureFailures=${stats.measureFailures} decodeMs=${stats.decodeMs} " +
                    "measureMs=${stats.measureMs} wallMs=${stats.wallMs}"
            )
        },
        onClose = { session.close() }
    )

    override fun close() {
        (runner as AutoCloseable).close()
    }

    private companion object {
        const val PERF_TAG = "SweepPhotoPerf"

        /**
         * S4-2c-4: two parallel decoders keep the single measurer busy (decode is ~3x the measure
         * cost on P60); the preview channel stays depth-2 so the PSS increase is bounded.
         */
        const val DEFAULT_DECODE_WORKERS = 2
    }
}

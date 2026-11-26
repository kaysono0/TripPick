package app.sweepphoto.analysis

import android.content.Context
import app.sweepphoto.media.AnalysisDecoder
import app.sweepphoto.media.OrigCropFaceSharpnessReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** One photo's raw portrait blur measurements; injectable so group logic is JVM-testable. */
fun interface PhotoBlurSource {
    suspend fun measure(photo: PhotoRef): BlurEvaluator.Raw
}

/**
 * S4-1a portrait blur grouping/decision pipeline (ADR-0020).
 *
 * S4-1b adds the landscape/no-reliable-face path: a small 256px luma preview is translation-
 * aligned by [BlurAlignment] (coarse-to-fine NCC) and the aligned whole-frame Laplacian ratio is
 * fed to the landscape branch. Portrait stays face-ROI-primary with the aligned full ratio as the
 * borderline secondary signal. Both alignments are bounded approximations; S4-2 must compare them
 * against the Mac aligned 768 contract before enabling product exclusion.
 *
 * Measurement lines are decoded once per photo; group decisions are delegated to the pure
 * [BlurGroupEvaluator] so the combined Phase B runner (S4-2c-2) reuses the same rules after its
 * shared measurement pass.
 *
 * Per-photo failures become UNKNOWN and never abort the batch; cancellation propagates. No UI/DB.
 */
class BlurCheckPipeline(
    private val source: PhotoBlurSource,
    private val groupEvaluator: BlurGroupEvaluator = BlurGroupEvaluator()
) : BlurCheckRunner, AutoCloseable {

    constructor(context: Context) : this(mediaPipeSource(context))

    override suspend fun check(groups: List<DefectCheckGroup>): BlurCheckResult = withContext(Dispatchers.IO) {
        val blurByMediaKey = LinkedHashMap<String, BlurEvidence>()
        val groupSummaries = LinkedHashMap<String, String>()
        // Decode+measure each photo once, even when it appears in more than one group. A failed
        // measurement is cached as null too, so a broken decode is not retried per group.
        val measuredByMediaKey = HashMap<String, BlurEvaluator.Raw?>()
        for (group in groups) {
            currentCoroutineContext().ensureActive()
            if (!BlurRules.appliesToGroup(group.photos.size)) {
                // Out-of-scope groups are never evaluated; missing entries are UNKNOWN for the policy.
                continue
            }
            val raw = LinkedHashMap<String, BlurEvaluator.Raw>()
            for (photo in group.photos) {
                currentCoroutineContext().ensureActive()
                val measurement = if (measuredByMediaKey.containsKey(photo.mediaKey)) {
                    measuredByMediaKey[photo.mediaKey]
                } else {
                    measurePhoto(photo).also { measuredByMediaKey[photo.mediaKey] = it }
                }
                if (measurement != null) raw[photo.mediaKey] = measurement
            }
            val outcome = groupEvaluator.evaluate(group, raw)
            blurByMediaKey.putAll(outcome.evidenceByMediaKey)
            groupSummaries[group.groupId] = outcome.summary
        }
        BlurCheckResult(blurByMediaKey = blurByMediaKey, groupSummaryByGroupId = groupSummaries)
    }

    /** Per-photo decode/model failure becomes a null measurement (UNKNOWN); cancellation propagates. */
    private suspend fun measurePhoto(photo: PhotoRef): BlurEvaluator.Raw? = try {
        source.measure(photo)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Throwable) {
        null
    }

    override fun close() {
        (source as? AutoCloseable)?.close()
    }

    private class MediaPipePhotoBlurSource(context: Context) : PhotoBlurSource, AutoCloseable {
        private val decoder = AnalysisDecoder(context)
        private val session = FaceLandmarkerSession(context)
        private val evaluator = BlurEvaluator(session)
        private val origCropReader: OrigCropSharpnessSource = OrigCropFaceSharpnessReader(context)

        override suspend fun measure(photo: PhotoRef): BlurEvaluator.Raw {
            val decoded = decoder.decode(photo, AnalysisVersions.ANALYSIS_EDGE)
            return try {
                val bitmap = decoded.bitmap
                val pixels = evaluator.capture(bitmap)
                val faces = session.detect(bitmap)
                evaluator.analyze(
                    pixels,
                    faces,
                    origCropReader.asBlurCallback(
                        photo = photo,
                        previewWidth = bitmap.width,
                        previewHeight = bitmap.height,
                        sourceWidth = decoded.sourceWidth,
                        sourceHeight = decoded.sourceHeight,
                        sourceOrientation = decoded.sourceOrientation
                    )
                )
            } finally {
                decoded.close()
            }
        }

        override fun close() = session.close()
    }

    private companion object {
        fun mediaPipeSource(context: Context): PhotoBlurSource = MediaPipePhotoBlurSource(context)
    }
}

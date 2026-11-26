package app.sweepphoto.analysis

import android.content.Context
import app.sweepphoto.media.AnalysisDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Phase B defect-check runner (ADR-0017/ADR-0019): re-decodes each group member once at the frozen
 * 1024 analysis-preview long edge, evaluates the eye signal, and returns internal evidence plus a
 * compact group summary. No UI, no DB writes and no recommendation logic live here.
 *
 * Failure contract (also documented on [DefectCheckRunner]):
 * - a per-photo decode/model failure becomes [EyeState.UNKNOWN] and the batch continues;
 * - `CancellationException` propagates (the analysis job stays cancellable);
 * - every photo of every passed group gets a [DefectCheckResult.eyeByMediaKey] entry.
 *
 * Instances are not concurrent: the owned MediaPipe landmarker runs in IMAGE mode on one preview at
 * a time (the workspace controller calls [check] once per analysis job). Create through the
 * `(Context)` constructor in production and close when the owning container is torn down.
 */
class DefectCheckPipeline(
    /** Decode+evaluate seam; production implementation wraps [AnalysisDecoder] and [EyeStateEvaluator]. */
    private val checker: PhotoEyeChecker
) : DefectCheckRunner, AutoCloseable {

    constructor(context: Context) : this(createMediaPipePhotoEyeChecker(context))

    override suspend fun check(groups: List<DefectCheckGroup>): DefectCheckResult =
        withContext(Dispatchers.IO) {
            val eyeByMediaKey = LinkedHashMap<String, EyeEvidence>()
            val groupSummaryByGroupId = LinkedHashMap<String, String>()
            for (group in groups) {
                currentCoroutineContext().ensureActive()
                var checked = 0
                var closed = 0
                var unknown = 0
                for (photo in group.photos) {
                    currentCoroutineContext().ensureActive()
                    val evidence = eyeByMediaKey[photo.mediaKey] ?: checkPhoto(photo)
                    eyeByMediaKey[photo.mediaKey] = evidence
                    checked++
                    when (evidence.state) {
                        EyeState.CLOSED -> closed++
                        EyeState.OPEN -> Unit
                        EyeState.UNKNOWN, EyeState.NO_FACE, EyeState.PARTIAL -> unknown++
                    }
                }
                groupSummaryByGroupId[group.groupId] = DefectCodec.encodeGroupSummary(
                    ruleVersion = DefectRules.RULE_VERSION,
                    checked = checked,
                    closed = closed,
                    unknown = unknown
                )
            }
            DefectCheckResult(
                eyeByMediaKey = eyeByMediaKey,
                groupSummaryByGroupId = groupSummaryByGroupId
            )
        }

    private suspend fun checkPhoto(photo: PhotoRef): EyeEvidence = try {
        checker.check(photo)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Throwable) {
        // Same per-photo failure policy as AnalysisPipeline: a broken decode/model/native path must
        // degrade this photo to UNKNOWN, never abort the batch or block the NIMA recommendation.
        EyeEvidence(state = EyeState.UNKNOWN)
    }

    override fun close() {
        (checker as? AutoCloseable)?.close()
    }
}

/** Seam that turns one photo into eye evidence; the production one decodes a 1024 preview and runs MediaPipe. */
interface PhotoEyeChecker {
    /**
     * Decodes the frozen 1024 analysis preview and evaluates the eye signal. May throw for decode or
     * model failures; [DefectCheckPipeline] converts those to UNKNOWN. Cancellation must propagate.
     */
    suspend fun check(photo: PhotoRef): EyeEvidence
}

/** Production [PhotoEyeChecker]: 1024 preview decode + MediaPipe Face Landmarker, closed together. */
internal class MediaPipePhotoEyeChecker(
    private val decodePreview: suspend (PhotoRef) -> AnalysisDecoder.DecodedPhoto,
    private val evaluateEye: EyeBitmapEvaluator,
    private val onClose: () -> Unit
) : PhotoEyeChecker, AutoCloseable {

    override suspend fun check(photo: PhotoRef): EyeEvidence {
        val decoded = decodePreview(photo)
        return try {
            evaluateEye.evaluate(decoded.bitmap)
        } finally {
            decoded.close()
        }
    }

    override fun close() = onClose()
}

internal fun createMediaPipePhotoEyeChecker(context: Context): PhotoEyeChecker {
    val decoder = AnalysisDecoder(context)
    val evaluator = EyeStateEvaluator(context)
    return MediaPipePhotoEyeChecker(
        decodePreview = { photo -> decoder.decode(photo, AnalysisVersions.ANALYSIS_EDGE) },
        evaluateEye = evaluator,
        onClose = evaluator::close
    )
}

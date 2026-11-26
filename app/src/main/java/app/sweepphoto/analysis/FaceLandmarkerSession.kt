package app.sweepphoto.analysis

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import kotlin.math.hypot

/** Single face measurement mapped into the oriented 1024 analysis preview coordinate space. */
data class DetectedFace(
    val bboxWidthPx: Float,
    val bboxHeightPx: Float,
    val centerX: Float,
    val centerY: Float,
    val leftEyeX: Float,
    val leftEyeY: Float,
    val rightEyeX: Float,
    val rightEyeY: Float,
    val eyeDistancePx: Float,
    val eyeBlinkLeft: Float?,
    val eyeBlinkRight: Float?
)

/** Combined Phase B BlazeFace + ROI FaceLandmarker result for one preview bitmap. */
data class FaceDetectionResult(
    val faces: List<DetectedFace>,
    val blazeFaceCount: Int
)

/**
 * Shared MediaPipe BlazeFace full-range detector + Face Landmarker session for Phase B (Option 2).
 *
 * Pre-detects candidates with BlazeFace full-range (`blobs` -> `2.4×` square ROI crop, minimum
 * side 160 px), runs Face Landmarker on each ROI crop with center-distance deduplication, and
 * falls back to direct full-frame Face Landmarker only when ROI yields zero faces (required for
 * close-up / tight-crop recall). Caller retains ownership of the passed preview [Bitmap] — short-
 * lived copies/crops are recycled around every `MPImage.close()`.
 *
 * Not thread-safe: callers evaluate previews serially (the Phase B pipeline does). [AutoCloseable]
 * releases both native MediaPipe runtimes.
 */
class FaceLandmarkerSession(context: Context) : AutoCloseable {

    private val appContext = context.applicationContext

    private val faceDetector = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        FaceDetector.createFromOptions(
            appContext,
            FaceDetector.FaceDetectorOptions.builder()
                .setBaseOptions(
                    BaseOptions.builder()
                        .setModelAssetBuffer(
                            AssetModels.map(appContext, AnalysisVersions.BLAZEFACE_FULL_RANGE_ASSET)
                        )
                        .setDelegate(Delegate.CPU)
                        .build()
                )
                .setRunningMode(RunningMode.IMAGE)
                .setMinDetectionConfidence(DefectRules.BLAZEFACE_MIN_CONFIDENCE)
                .setMinSuppressionThreshold(DefectRules.BLAZEFACE_MIN_SUPPRESSION)
                .build()
        )
    }

    private val landmarker = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        FaceLandmarker.createFromOptions(
            appContext,
            FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(
                    BaseOptions.builder()
                        .setModelAssetBuffer(
                            AssetModels.map(appContext, AnalysisVersions.FACE_LANDMARKER_ASSET)
                        )
                        .setDelegate(Delegate.CPU)
                        .build()
                )
                .setRunningMode(RunningMode.IMAGE)
                .setNumFaces(DefectRules.MAX_FACES)
                .setMinFaceDetectionConfidence(DefectRules.MIN_FACE_DETECTION_CONFIDENCE)
                .setMinFacePresenceConfidence(DefectRules.MIN_FACE_PRESENCE_CONFIDENCE)
                .setMinTrackingConfidence(DefectRules.MIN_TRACKING_CONFIDENCE)
                .setOutputFaceBlendshapes(true)
                .build()
        )
    }

    /**
     * Runs BlazeFace + ROI FaceLandmarker (with direct fallback on empty ROI) on [bitmap].
     * Caller owns [bitmap]: this method never recycles [bitmap].
     */
    fun detect(bitmap: Bitmap): FaceDetectionResult {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return FaceDetectionResult(emptyList(), blazeFaceCount = 0)

        val detectorCopy = copyArgb8888(bitmap)
        val detResult = try {
            BitmapImageBuilder(detectorCopy).build().use { faceDetector.value.detect(it) }
        } finally {
            if (!detectorCopy.isRecycled) detectorCopy.recycle()
        }

        val detections = detResult.detections()
            .sortedByDescending { it.categories().firstOrNull()?.score() ?: 0f }
            .take(DefectRules.MAX_FACES)

        val candidates = ArrayList<DetectedFace>()
        val centers = ArrayList<FaceCenter>()
        for (detection in detections) {
            val box = detection.boundingBox()
            val cropRect = FaceRoiGeometry.roiCropForDetection(
                boxLeft = box.left.toDouble(),
                boxTop = box.top.toDouble(),
                boxRight = box.right.toDouble(),
                boxBottom = box.bottom.toDouble(),
                imageWidth = width,
                imageHeight = height
            ) ?: continue
            val crop = copyArgb8888Crop(bitmap, cropRect)
            val lmResult = try {
                BitmapImageBuilder(crop).build().use { landmarker.value.detect(it) }
            } finally {
                if (!crop.isRecycled) crop.recycle()
            }
            for (face in extractFaces(lmResult, cropRect.left, cropRect.top, cropRect.width, cropRect.height)) {
                if (FaceRoiGeometry.isDuplicateFace(
                        centerX = face.centerX.toDouble(),
                        centerY = face.centerY.toDouble(),
                        bboxWidth = face.bboxWidthPx.toDouble(),
                        bboxHeight = face.bboxHeightPx.toDouble(),
                        existingCenters = centers
                    )
                ) {
                    continue
                }
                candidates += face
                centers += FaceCenter(face.centerX.toDouble(), face.centerY.toDouble())
            }
        }

        if (candidates.isEmpty()) {
            val fallbackCopy = copyArgb8888(bitmap)
            val fallbackResult = try {
                BitmapImageBuilder(fallbackCopy).build().use { landmarker.value.detect(it) }
            } finally {
                if (!fallbackCopy.isRecycled) fallbackCopy.recycle()
            }
            candidates += extractFaces(fallbackResult, 0, 0, width, height)
        }

        return FaceDetectionResult(faces = candidates, blazeFaceCount = detections.size)
    }

    override fun close() {
        var firstError: Throwable? = null
        if (faceDetector.isInitialized()) {
            try {
                faceDetector.value.close()
            } catch (t: Throwable) {
                firstError = t
            }
        }
        if (landmarker.isInitialized()) {
            try {
                landmarker.value.close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
        }
        if (firstError != null) throw firstError
    }

    /**
     * Returns an independent `ARGB_8888` crop owned by the caller of this helper.
     *
     * AOSP's `Bitmap.createBitmap(src, 0, 0, w, h)` returns `src` itself without copying when
     * `src` is immutable (e.g. `AnalysisDecoder`'s output) and the clamped ROI spans the full
     * frame, so we must detach (`cropped === bitmap`) and normalize non-`ARGB_8888` configs before
     * handing the bitmap to `BitmapImageBuilder` (`MPImage.close()` recycles it).
     */
    internal fun copyArgb8888Crop(bitmap: Bitmap, cropRect: CropRect): Bitmap {
        val cropped = Bitmap.createBitmap(
            bitmap,
            cropRect.left,
            cropRect.top,
            cropRect.width,
            cropRect.height
        )
        if (cropped !== bitmap && cropped.config == Bitmap.Config.ARGB_8888) {
            return cropped
        }
        return try {
            copyArgb8888(cropped)
        } finally {
            if (cropped !== bitmap && !cropped.isRecycled) cropped.recycle()
        }
    }

    private fun copyArgb8888(bitmap: Bitmap): Bitmap =
        bitmap.copy(Bitmap.Config.ARGB_8888, false)
            ?: throw IllegalStateException("Failed to copy bitmap for MediaPipe detection")

    private fun extractFaces(
        result: FaceLandmarkerResult,
        offsetX: Int,
        offsetY: Int,
        cropWidth: Int,
        cropHeight: Int
    ): List<DetectedFace> {
        val landmarksPerFace = result.faceLandmarks()
        if (landmarksPerFace.isEmpty()) return emptyList()
        val blendshapesPerFace = result.faceBlendshapes().orElse(null)
        return landmarksPerFace.mapIndexed { index, landmarks ->
            var minX = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            for (pt in landmarks) {
                val x = offsetX + pt.x() * cropWidth
                val y = offsetY + pt.y() * cropHeight
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
            val bw = maxX - minX
            val bh = maxY - minY
            val cx = (minX + maxX) / 2f
            val cy = (minY + maxY) / 2f
            val leX = offsetX + ((landmarks[LEFT_EYE_OUTER_CORNER].x() + landmarks[LEFT_EYE_INNER_CORNER].x()) / 2f) * cropWidth
            val leY = offsetY + ((landmarks[LEFT_EYE_OUTER_CORNER].y() + landmarks[LEFT_EYE_INNER_CORNER].y()) / 2f) * cropHeight
            val reX = offsetX + ((landmarks[RIGHT_EYE_INNER_CORNER].x() + landmarks[RIGHT_EYE_OUTER_CORNER].x()) / 2f) * cropWidth
            val reY = offsetY + ((landmarks[RIGHT_EYE_INNER_CORNER].y() + landmarks[RIGHT_EYE_OUTER_CORNER].y()) / 2f) * cropHeight
            val eyeDistance = hypot((reX - leX).toDouble(), (reY - leY).toDouble()).toFloat()

            var blinkLeft: Float? = null
            var blinkRight: Float? = null
            for (category in blendshapesPerFace?.getOrNull(index).orEmpty()) {
                when (category.categoryName()) {
                    BLINK_LEFT_CATEGORY -> blinkLeft = category.score()
                    BLINK_RIGHT_CATEGORY -> blinkRight = category.score()
                }
            }
            DetectedFace(
                bboxWidthPx = bw,
                bboxHeightPx = bh,
                centerX = cx,
                centerY = cy,
                leftEyeX = leX,
                leftEyeY = leY,
                rightEyeX = reX,
                rightEyeY = reY,
                eyeDistancePx = eyeDistance,
                eyeBlinkLeft = blinkLeft,
                eyeBlinkRight = blinkRight
            )
        }
    }

    private companion object {
        const val BLINK_LEFT_CATEGORY = "eyeBlinkLeft"
        const val BLINK_RIGHT_CATEGORY = "eyeBlinkRight"
        const val LEFT_EYE_OUTER_CORNER = 33
        const val LEFT_EYE_INNER_CORNER = 133
        const val RIGHT_EYE_INNER_CORNER = 362
        const val RIGHT_EYE_OUTER_CORNER = 263
    }
}

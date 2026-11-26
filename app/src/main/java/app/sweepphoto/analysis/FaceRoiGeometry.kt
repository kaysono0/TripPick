package app.sweepphoto.analysis

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot

/** Pure crop rectangle in pixel coordinates with exclusive [right] and [bottom]. */
data class CropRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/** 2D face bounding-box center on the analysis preview. */
data class FaceCenter(val x: Double, val y: Double)

/** Planned bounded region crop in unoriented sensor coordinates for [OrigCropFaceSharpnessReader]. */
data class OrigCropPlan(
    val rawRect: CropRect,
    val inSampleSize: Int,
    val rawLeftEyeX: Double,
    val rawLeftEyeY: Double,
    val rawRightEyeX: Double,
    val rawRightEyeY: Double,
    val localLeftEyeX: Double,
    val localLeftEyeY: Double,
    val localRightEyeX: Double,
    val localRightEyeY: Double,
    val localEyeDistancePx: Double,
    val origEyeDistancePx: Double,
    val mirrored: Boolean
) {
    /**
     * Maps raw sensor eye coordinates into the actually decoded crop dimensions, accounting for
     * any platform rounding of [inSampleSize] bounds and optional horizontal mirroring.
     */
    fun eyeCoordsInDecodedCrop(decodedWidth: Int, decodedHeight: Int): DoubleArray {
        val sx = decodedWidth.toDouble() / rawRect.width.toDouble()
        val sy = decodedHeight.toDouble() / rawRect.height.toDouble()
        val rawLx = (rawLeftEyeX - rawRect.left) * sx
        val ly = (rawLeftEyeY - rawRect.top) * sy
        val rawRx = (rawRightEyeX - rawRect.left) * sx
        val ry = (rawRightEyeY - rawRect.top) * sy
        return if (mirrored) {
            doubleArrayOf(decodedWidth.toDouble() - rawLx, ly, decodedWidth.toDouble() - rawRx, ry)
        } else {
            doubleArrayOf(rawLx, ly, rawRx, ry)
        }
    }
}

/** Full-resolution bounded face sharpness result (Option 2 soft portrait signal). */
data class OrigCropSharpness(
    val sharpness: Double,
    val origEyeDistancePx: Double
)

/** Seam to read full-resolution face sharpness from original image pixels without holding an entire decoded photo. */
fun interface OrigCropSharpnessSource {
    fun measure(
        photo: PhotoRef,
        leftEye1024X: Double,
        leftEye1024Y: Double,
        rightEye1024X: Double,
        rightEye1024Y: Double,
        previewWidth: Int,
        previewHeight: Int,
        sourceWidth: Int,
        sourceHeight: Int,
        sourceOrientation: Int
    ): OrigCropSharpness?
}

internal fun OrigCropSharpnessSource.asBlurCallback(
    photo: PhotoRef,
    previewWidth: Int,
    previewHeight: Int,
    sourceWidth: Int,
    sourceHeight: Int,
    sourceOrientation: Int
): (Double, Double, Double, Double) -> OrigCropSharpness? = { leX, leY, reX, reY ->
    measure(
        photo = photo,
        leftEye1024X = leX,
        leftEye1024Y = leY,
        rightEye1024X = reX,
        rightEye1024Y = reY,
        previewWidth = previewWidth,
        previewHeight = previewHeight,
        sourceWidth = sourceWidth,
        sourceHeight = sourceHeight,
        sourceOrientation = sourceOrientation
    )
}

/**
 * Pure Option 2 geometry helpers for BlazeFace ROI expansion, center-distance deduplication,
 * and bounded full-res `OrigCrop` coordinate planning across all 8 EXIF orientations.
 */
object FaceRoiGeometry {

    const val BLUR_CROP_SIZE = 512
    const val BLUR_TARGET_EYE_PX = 180.0
    const val ORIG_CROP_HALF_DIAG_FACTOR = 0.80
    const val MAX_ORIG_CROP_DECODE_EDGE = 1536

    fun roiCropForDetection(
        boxLeft: Double,
        boxTop: Double,
        boxRight: Double,
        boxBottom: Double,
        imageWidth: Int,
        imageHeight: Int
    ): CropRect? {
        if (!boxLeft.isFinite() || !boxTop.isFinite() ||
            !boxRight.isFinite() || !boxBottom.isFinite() ||
            imageWidth <= 0 || imageHeight <= 0
        ) {
            return null
        }
        val bw = (boxRight - boxLeft).coerceAtLeast(0.0)
        val bh = (boxBottom - boxTop).coerceAtLeast(0.0)
        val cx = boxLeft + bw / 2.0
        val cy = boxTop + bh / 2.0
        val side = maxOf(
            DefectRules.ROI_MIN_SIDE_PX.toDouble(),
            DefectRules.ROI_CROP_SCALE * maxOf(bw, bh)
        )
        val x0 = floor(cx - side / 2.0).toInt().coerceIn(0, imageWidth)
        val y0 = floor(cy - side / 2.0).toInt().coerceIn(0, imageHeight)
        val x1 = ceil(cx + side / 2.0).toInt().coerceIn(0, imageWidth)
        val y1 = ceil(cy + side / 2.0).toInt().coerceIn(0, imageHeight)
        if (x1 - x0 < DefectRules.ROI_MIN_CROP_DIM_PX || y1 - y0 < DefectRules.ROI_MIN_CROP_DIM_PX) {
            return null
        }
        return CropRect(left = x0, top = y0, right = x1, bottom = y1)
    }

    fun isDuplicateFace(
        centerX: Double,
        centerY: Double,
        bboxWidth: Double,
        bboxHeight: Double,
        existingCenters: List<FaceCenter>
    ): Boolean {
        if (!centerX.isFinite() || !centerY.isFinite() ||
            !bboxWidth.isFinite() || !bboxHeight.isFinite()
        ) {
            return false
        }
        val threshold = DefectRules.ROI_DEDUP_CENTER_RATIO *
            maxOf(1.0, minOf(bboxWidth, bboxHeight))
        return existingCenters.any { hypot(centerX - it.x, centerY - it.y) < threshold }
    }

    fun planOrigCrop(
        leftEye1024X: Double,
        leftEye1024Y: Double,
        rightEye1024X: Double,
        rightEye1024Y: Double,
        previewWidth: Int,
        previewHeight: Int,
        rawWidth: Int,
        rawHeight: Int,
        sourceOrientation: Int
    ): OrigCropPlan? {
        if (previewWidth <= 0 || previewHeight <= 0 || rawWidth <= 0 || rawHeight <= 0) return null
        if (!leftEye1024X.isFinite() || !leftEye1024Y.isFinite() ||
            !rightEye1024X.isFinite() || !rightEye1024Y.isFinite()
        ) {
            return null
        }

        val orient = if (sourceOrientation in 1..8) sourceOrientation else 1
        val swapped = orient >= 5
        val orientedWidth = if (swapped) rawHeight else rawWidth
        val orientedHeight = if (swapped) rawWidth else rawHeight

        val sx = orientedWidth.toDouble() / previewWidth.toDouble()
        val sy = orientedHeight.toDouble() / previewHeight.toDouble()
        val oxLe = leftEye1024X * sx
        val oyLe = leftEye1024Y * sy
        val oxRe = rightEye1024X * sx
        val oyRe = rightEye1024Y * sy
        val origEyeDist = hypot(oxRe - oxLe, oyRe - oyLe)
        if (!origEyeDist.isFinite() || origEyeDist < BlurRules.MIN_RELIABLE_EYE_DISTANCE_PX) {
            return null
        }

        val cx = (oxLe + oxRe) / 2.0
        val cy = (oyLe + oyRe) / 2.0
        val halfDiag = ceil(
            ORIG_CROP_HALF_DIAG_FACTOR * BLUR_CROP_SIZE * (origEyeDist / BLUR_TARGET_EYE_PX)
        )
        val ox0 = floor(cx - halfDiag).toInt().coerceIn(0, orientedWidth)
        val oy0 = floor(cy - halfDiag).toInt().coerceIn(0, orientedHeight)
        val ox1 = ceil(cx + halfDiag).toInt().coerceIn(0, orientedWidth)
        val oy1 = ceil(cy + halfDiag).toInt().coerceIn(0, orientedHeight)
        if (ox1 - ox0 < DefectRules.ROI_MIN_CROP_DIM_PX ||
            oy1 - oy0 < DefectRules.ROI_MIN_CROP_DIM_PX
        ) {
            return null
        }

        val (rxCorner0, ryCorner0) = orientedToRaw(ox0.toDouble(), oy0.toDouble(), rawWidth, rawHeight, orient)
        val (rxCorner1, ryCorner1) = orientedToRaw(ox1.toDouble(), oy1.toDouble(), rawWidth, rawHeight, orient)
        val rawRect = CropRect(
            left = minOf(rxCorner0, rxCorner1).toInt().coerceIn(0, rawWidth),
            top = minOf(ryCorner0, ryCorner1).toInt().coerceIn(0, rawHeight),
            right = maxOf(rxCorner0, rxCorner1).toInt().coerceIn(0, rawWidth),
            bottom = maxOf(ryCorner0, ryCorner1).toInt().coerceIn(0, rawHeight)
        )
        if (rawRect.width < DefectRules.ROI_MIN_CROP_DIM_PX ||
            rawRect.height < DefectRules.ROI_MIN_CROP_DIM_PX
        ) {
            return null
        }

        var inSampleSize = 1
        while (maxOf(rawRect.width, rawRect.height) / inSampleSize > MAX_ORIG_CROP_DECODE_EDGE &&
            origEyeDist / (inSampleSize * 2) >= BLUR_TARGET_EYE_PX
        ) {
            inSampleSize *= 2
        }

        val (rawLeX, rawLeY) = orientedToRaw(oxLe, oyLe, rawWidth, rawHeight, orient)
        val (rawReX, rawReY) = orientedToRaw(oxRe, oyRe, rawWidth, rawHeight, orient)
        val mirrored = orient == 2 || orient == 4 || orient == 5 || orient == 7

        val localLeX = (rawLeX - rawRect.left) / inSampleSize
        val localLeY = (rawLeY - rawRect.top) / inSampleSize
        val localReX = (rawReX - rawRect.left) / inSampleSize
        val localReY = (rawReY - rawRect.top) / inSampleSize
        val localEyeDist = hypot(localReX - localLeX, localReY - localLeY)

        return OrigCropPlan(
            rawRect = rawRect,
            inSampleSize = inSampleSize,
            rawLeftEyeX = rawLeX,
            rawLeftEyeY = rawLeY,
            rawRightEyeX = rawReX,
            rawRightEyeY = rawReY,
            localLeftEyeX = localLeX,
            localLeftEyeY = localLeY,
            localRightEyeX = localReX,
            localRightEyeY = localReY,
            localEyeDistancePx = localEyeDist,
            origEyeDistancePx = origEyeDist,
            mirrored = mirrored
        )
    }

    /** Maps continuous oriented coordinates `[0, orientedW]×[0, orientedH]` to unoriented raw `[0, rawW]×[0, rawH]`. */
    internal fun orientedToRaw(
        ox: Double,
        oy: Double,
        rawWidth: Int,
        rawHeight: Int,
        orientation: Int
    ): Pair<Double, Double> = when (orientation) {
        2 -> (rawWidth - ox) to oy
        3 -> (rawWidth - ox) to (rawHeight - oy)
        4 -> ox to (rawHeight - oy)
        5 -> oy to ox
        6 -> oy to (rawHeight - ox)
        7 -> (rawWidth - oy) to (rawHeight - ox)
        8 -> (rawWidth - oy) to ox
        else -> ox to oy
    }
}

package app.sweepphoto.analysis

import android.content.Context
import android.graphics.Bitmap
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** Provenance of the portrait face sharpness measurement in [BlurEvaluator.Raw]. */
enum class FaceSharpnessSource {
    NONE,
    PREVIEW_1024,
    ORIG_CROP
}

/**
 * S4-1a / Option 2 portrait blur measurements (ADR-0020 / ADR-0027).
 *
 * Input is one already-oriented 1024 analysis preview (plus optional bounded full-resolution crop
 * via [OrigCropSharpnessSource]). The evaluator returns the raw measurements; [BlurGroupEvaluator]
 * does group reference selection and relative comparison. The metric math is in [BlurMetrics] and
 * [EyeAlignment] so the contract can be unit-tested on the JVM without MediaPipe or a device.
 *
 * Detection comes from a [FaceLandmarkerSession]: the `(Context)` constructor owns a session for
 * the standalone blur pipeline, while the combined Phase B runner injects the shared session so
 * eye and blur consume one BlazeFace + Face Landmarker detection per photo.
 */
class BlurEvaluator private constructor(
    private val session: FaceLandmarkerSession,
    private val ownsSession: Boolean
) : AutoCloseable {

    constructor(context: Context) : this(FaceLandmarkerSession(context), ownsSession = true)

    constructor(session: FaceLandmarkerSession) : this(session, ownsSession = false)

    data class Raw(
        val hasReliableFace: Boolean,
        /** 99.9th percentile Sobel gradient on the 512px eye-aligned face crop; null without a reliable, alignable face. */
        val faceSharpness: Double?,
        /** Laplacian variance of the whole 1024 preview (direct, no alignment); used as secondary. */
        val fullLaplacianVariance: Double,
        val meanLuma: Double,
        val lumaStdDev: Double,
        /** Frozen-reliability face short side in preview pixels; 0 when no reliable face. */
        val faceShortSidePx: Double = 0.0,
        /** Small whole-frame luma preview for translation alignment; null only in tests/fakes. */
        val previewGray: ByteArray? = null,
        val previewWidth: Int = 0,
        val previewHeight: Int = 0,
        /** 8×8 texture-filtered p90 patch sharpness for landscape reference selection (ADR-0026). */
        val patchSharpness: Double = fullLaplacianVariance,
        /** Source coordinate space of [faceSharpness]; group comparison only pairs matching sources. */
        val faceSharpnessSource: FaceSharpnessSource =
            if (hasReliableFace && faceSharpness != null) FaceSharpnessSource.PREVIEW_1024
            else FaceSharpnessSource.NONE,
        /** Eye distance in the coordinate space where [faceSharpness] was measured (used for scale guard). */
        val faceEyeDistancePx: Double =
            if (hasReliableFace && faceSharpness != null) BlurRules.MIN_RELIABLE_EYE_DISTANCE_PX.toDouble()
            else 0.0,
        /** True only when the face also clears the frozen `@1024 >= 60 px` inter-eye gate for `HARD_BLUR`. */
        val hardBlurFaceEligible: Boolean = hasReliableFace && faceSharpness != null
    )

    fun analyze(bitmap: Bitmap): Raw {
        val pixels = capture(bitmap)
        return analyze(pixels, session.detect(bitmap))
    }

    /**
     * Pixel measurements captured before MediaPipe recycles the preview. Immutable so the combined
     * runner can capture, detect once, and then finish the blur measurement from the captured data.
     */
    class Pixels(
        val width: Int,
        val height: Int,
        val gray: ByteArray,
        val meanLuma: Double,
        val lumaStdDev: Double,
        val fullLaplacianVariance: Double,
        val previewGray: ByteArray,
        val previewWidth: Int,
        val previewHeight: Int,
        val patchSharpness: Double = fullLaplacianVariance
    )

    /**
     * Pixel-only phase. MUST run before [FaceLandmarkerSession.detect] for the same preview:
     * MediaPipe's `MPImage.close()` recycles the source bitmap, so `getPixels()` afterwards throws.
     */
    fun capture(bitmap: Bitmap): Pixels {
        val width = bitmap.width
        val height = bitmap.height
        val argb = IntArray(width * height)
        bitmap.getPixels(argb, 0, width, 0, 0, width, height)
        val gray = BlurMetrics.grayscale(argb)
        val luma = BlurMetrics.lumaStats(gray)
        val fullLaplacianVariance = BlurMetrics.laplacianVariance(gray, width, height)
        val patchSharpness = BlurMetrics.patchSharpness(gray, width, height)
        val preview = BlurMetrics.resizeLongEdge(gray, width, height, BlurAlignment.PREVIEW_LONG_EDGE)
        return Pixels(
            width = width,
            height = height,
            gray = gray,
            meanLuma = luma.mean,
            lumaStdDev = luma.stdDev,
            fullLaplacianVariance = fullLaplacianVariance,
            previewGray = preview.gray,
            previewWidth = preview.width,
            previewHeight = preview.height,
            patchSharpness = patchSharpness
        )
    }

    /**
     * Shared-detection entry used by the combined Phase B runner: [pixels] was captured from the
     * preview and [detection] is the shared [FaceLandmarkerSession] result for that preview.
     * When [origCropMeasure] is supplied, full-resolution face sharpness (`OrigCrop`) is preferred
     * while `HARD_BLUR` eligibility stays anchored to `@1024 eyeDist >= 60 px`.
     */
    fun analyze(
        pixels: Pixels,
        detection: FaceDetectionResult,
        origCropMeasure: ((Double, Double, Double, Double) -> OrigCropSharpness?)? = null
    ): Raw {
        val width = pixels.width
        val height = pixels.height
        val longEdge = maxOf(width, height)
        val minReliableShortSidePx = DefectRules.minReliableFaceShortSidePx(longEdge).toDouble()
        val face = largestReliableFace(
            faces = detection.faces,
            minReliableShortSidePx = minReliableShortSidePx
        ) ?: return Raw(
            hasReliableFace = false,
            faceSharpness = null,
            fullLaplacianVariance = pixels.fullLaplacianVariance,
            meanLuma = pixels.meanLuma,
            lumaStdDev = pixels.lumaStdDev,
            previewGray = pixels.previewGray,
            previewWidth = pixels.previewWidth,
            previewHeight = pixels.previewHeight,
            patchSharpness = pixels.patchSharpness
        )

        val hardBlurEligible = BlurRules.isPortraitFaceUsable(
            shortSidePx = face.shortSidePx,
            eyeDistancePx = face.eyeDistancePx,
            analysisLongEdgePx = longEdge
        )

        val origCrop = origCropMeasure?.invoke(
            face.leftEyeX,
            face.leftEyeY,
            face.rightEyeX,
            face.rightEyeY
        )
        if (origCrop != null && origCrop.sharpness.isFinite() && origCrop.origEyeDistancePx.isFinite()) {
            return Raw(
                hasReliableFace = true,
                faceSharpness = origCrop.sharpness,
                fullLaplacianVariance = pixels.fullLaplacianVariance,
                meanLuma = pixels.meanLuma,
                lumaStdDev = pixels.lumaStdDev,
                faceShortSidePx = face.shortSidePx,
                previewGray = pixels.previewGray,
                previewWidth = pixels.previewWidth,
                previewHeight = pixels.previewHeight,
                patchSharpness = pixels.patchSharpness,
                faceSharpnessSource = FaceSharpnessSource.ORIG_CROP,
                faceEyeDistancePx = origCrop.origEyeDistancePx,
                hardBlurFaceEligible = hardBlurEligible
            )
        }

        if (!hardBlurEligible) {
            return Raw(
                hasReliableFace = false,
                faceSharpness = null,
                fullLaplacianVariance = pixels.fullLaplacianVariance,
                meanLuma = pixels.meanLuma,
                lumaStdDev = pixels.lumaStdDev,
                faceShortSidePx = face.shortSidePx,
                previewGray = pixels.previewGray,
                previewWidth = pixels.previewWidth,
                previewHeight = pixels.previewHeight,
                patchSharpness = pixels.patchSharpness,
                faceSharpnessSource = FaceSharpnessSource.NONE,
                faceEyeDistancePx = face.eyeDistancePx,
                hardBlurFaceEligible = false
            )
        }

        val sharpness1024 = BlurMetrics.alignedFaceSharpness(
            gray = pixels.gray,
            width = width,
            height = height,
            leftEyeX = face.leftEyeX.toFloat(),
            leftEyeY = face.leftEyeY.toFloat(),
            rightEyeX = face.rightEyeX.toFloat(),
            rightEyeY = face.rightEyeY.toFloat()
        )
        return Raw(
            hasReliableFace = true,
            faceSharpness = sharpness1024,
            fullLaplacianVariance = pixels.fullLaplacianVariance,
            meanLuma = pixels.meanLuma,
            lumaStdDev = pixels.lumaStdDev,
            faceShortSidePx = face.shortSidePx,
            previewGray = pixels.previewGray,
            previewWidth = pixels.previewWidth,
            previewHeight = pixels.previewHeight,
            patchSharpness = pixels.patchSharpness,
            faceSharpnessSource = FaceSharpnessSource.PREVIEW_1024,
            faceEyeDistancePx = face.eyeDistancePx,
            hardBlurFaceEligible = true
        )
    }

    private fun largestReliableFace(
        faces: List<DetectedFace>,
        minReliableShortSidePx: Double
    ): ReliableFace? {
        var largest: ReliableFace? = null
        for (face in faces) {
            val shortSidePx = minOf(face.bboxWidthPx.toDouble(), face.bboxHeightPx.toDouble())
            val eyeDistancePx = face.eyeDistancePx.toDouble()
            if (!shortSidePx.isFinite() || shortSidePx < minReliableShortSidePx) continue
            if (!eyeDistancePx.isFinite() || eyeDistancePx <= 0.0) continue
            if (!face.leftEyeX.isFinite() || !face.leftEyeY.isFinite() ||
                !face.rightEyeX.isFinite() || !face.rightEyeY.isFinite()
            ) {
                continue
            }
            val current = largest
            if (current != null && shortSidePx <= current.shortSidePx) continue
            largest = ReliableFace(
                leftEyeX = face.leftEyeX.toDouble(),
                leftEyeY = face.leftEyeY.toDouble(),
                rightEyeX = face.rightEyeX.toDouble(),
                rightEyeY = face.rightEyeY.toDouble(),
                shortSidePx = shortSidePx,
                eyeDistancePx = eyeDistancePx
            )
        }
        return largest
    }

    override fun close() {
        if (ownsSession) session.close()
    }

    private class ReliableFace(
        val leftEyeX: Double,
        val leftEyeY: Double,
        val rightEyeX: Double,
        val rightEyeY: Double,
        val shortSidePx: Double,
        val eyeDistancePx: Double
    )

    internal companion object {
        /** Computes the 512px aligned face Sobel p99.9 sharpness directly from a software ARGB bitmap. */
        internal fun computeFaceSobelP999(
            bitmap: Bitmap,
            leftEyeX: Double,
            leftEyeY: Double,
            rightEyeX: Double,
            rightEyeY: Double,
            mirrored: Boolean = false
        ): Double? {
            val width = bitmap.width
            val height = bitmap.height
            if (width < 3 || height < 3) return null
            if (!leftEyeX.isFinite() || !leftEyeY.isFinite() ||
                !rightEyeX.isFinite() || !rightEyeY.isFinite()
            ) {
                return null
            }
            if (hypot(rightEyeX - leftEyeX, rightEyeY - leftEyeY) <= 0.0) return null
            val argb = IntArray(width * height)
            bitmap.getPixels(argb, 0, width, 0, 0, width, height)
            val gray = BlurMetrics.grayscale(argb)
            return BlurMetrics.alignedFaceSharpness(
                gray = if (mirrored) BlurMetrics.flipHorizontal(gray, width, height) else gray,
                width = width,
                height = height,
                leftEyeX = leftEyeX.toFloat(),
                leftEyeY = leftEyeY.toFloat(),
                rightEyeX = rightEyeX.toFloat(),
                rightEyeY = rightEyeY.toFloat()
            )
        }
    }
}

/**
 * Pure blur metric helpers over an 8-bit luma plane (no Android types, JVM-testable).
 *
 * Parity with `scripts/defect_blur_v2_probe.py` / `defect_gate_mac.py`:
 * - luma is BT.601 `0.299R + 0.587G + 0.114B` (Pillow `convert("L")`), rounded to 8 bit;
 * - face sharpness is the 99.9th percentile of the OpenCV 3×3 Sobel magnitude on luma /255;
 * - the full-frame variance uses the OpenCV `ksize=1` Laplacian
 *   kernel `[[0,1,0],[1,-4,1],[0,1,0]]`;
 * - standard deviation is the population statistic (`np.std`);
 * - the 1-pixel border is skipped instead of reflected (OpenCV default): it has no measurable
 *   effect on the percentile or the between-photo ratios and keeps the helpers branch-free.
 */
internal object BlurMetrics {
    /** S1b face-ROI sharpness crop & percentile. */
    const val FACE_CROP_SIZE = 512
    const val TARGET_EYE_DISTANCE_PX = 180
    const val FACE_SOBEL_PERCENTILE = 0.999

    fun flipHorizontal(gray: ByteArray, width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                out[row + x] = gray[row + (width - 1 - x)]
            }
        }
        return out
    }

    /** S1b / Option 2 pure 512×512 eye-aligned face crop Sobel p99.9 on an 8-bit luma plane. */
    fun alignedFaceSharpness(
        gray: ByteArray,
        width: Int,
        height: Int,
        leftEyeX: Float,
        leftEyeY: Float,
        rightEyeX: Float,
        rightEyeY: Float
    ): Double {
        val alignment = EyeAlignment.fromEyes(
            leftEyeX = leftEyeX,
            leftEyeY = leftEyeY,
            rightEyeX = rightEyeX,
            rightEyeY = rightEyeY,
            targetEyeDistancePx = TARGET_EYE_DISTANCE_PX.toFloat()
        )
        val crop = ByteArray(FACE_CROP_SIZE * FACE_CROP_SIZE)
        val radians = Math.toRadians(alignment.angleDegrees.toDouble())
        val cos = cos(radians).toFloat()
        val sin = sin(radians).toFloat()
        val center = FACE_CROP_SIZE / 2f
        var out = 0
        for (destY in 0 until FACE_CROP_SIZE) {
            for (destX in 0 until FACE_CROP_SIZE) {
                val relX = (destX + 0.5f - center) / alignment.scale
                val relY = (destY + 0.5f - center) / alignment.scale
                val sourceX = alignment.pivotX + relX * cos - relY * sin
                val sourceY = alignment.pivotY + relX * sin + relY * cos
                crop[out++] = bicubicSample(gray, width, height, sourceX, sourceY)
            }
        }
        return sobelMagnitudePercentile(crop, FACE_CROP_SIZE, FACE_CROP_SIZE)
    }

    private fun bicubicSample(gray: ByteArray, width: Int, height: Int, x: Float, y: Float): Byte {
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val fx = x - x0
        val fy = y - y0
        val wx = cubicWeights(fx)
        val wy = cubicWeights(fy)
        var sum = 0.0
        for (j in 0..3) {
            val sy = y0 - 1 + j
            if (sy < 0 || sy >= height) continue
            for (i in 0..3) {
                val sx = x0 - 1 + i
                if (sx < 0 || sx >= width) continue
                val value = (gray[sy * width + sx].toInt() and 0xFF) / 255.0
                sum += value * wx[i] * wy[j]
            }
        }
        return (sum.coerceIn(0.0, 1.0) * 255.0 + 0.5).toInt().toByte()
    }

    private fun cubicWeights(t: Float): FloatArray {
        val a = -0.75f
        val t2 = t * t
        val t3 = t2 * t
        return floatArrayOf(
            a * (t3 - 2 * t2 + t),
            (a + 2) * t3 - (a + 3) * t2 + 1,
            -(a + 2) * t3 + (2 * a + 3) * t2 - a * t,
            -a * (t3 - t2)
        )
    }

    data class LumaStats(val mean: Double, val stdDev: Double)

    /** BT.601 luma (rounded to 8 bit), one byte per ARGB_8888 pixel. */
    fun grayscale(pixels: IntArray): ByteArray {
        val gray = ByteArray(pixels.size)
        for (index in pixels.indices) {
            val color = pixels[index]
            val red = (color shr 16) and 0xFF
            val green = (color shr 8) and 0xFF
            val blue = color and 0xFF
            gray[index] = ((299 * red + 587 * green + 114 * blue + 500) / 1000).toByte()
        }
        return gray
    }

    /** Mean and population standard deviation of luma in [0,1]. */
    fun lumaStats(gray: ByteArray): LumaStats {
        if (gray.isEmpty()) return LumaStats(0.0, 0.0)
        var sum = 0.0
        var sumSquared = 0.0
        for (value in gray) {
            val normalized = (value.toInt() and 0xFF) / 255.0
            sum += normalized
            sumSquared += normalized * normalized
        }
        val mean = sum / gray.size
        val stdDev = sqrt((sumSquared / gray.size - mean * mean).coerceAtLeast(0.0))
        return LumaStats(mean, stdDev)
    }

    /** Population variance of the `ksize=1` Laplacian over the preview interior, luma in [0,1]. */
    fun laplacianVariance(gray: ByteArray, width: Int, height: Int): Double =
        regionLaplacianVariance(gray, width, height, 0, 0, width, height)

    /**
     * S1/S4 8×8 texture-filtered p90 patch sharpness (ADR-0026): skips flat patches (`std < 0.02`)
     * when at least 8 textured patches exist, matching the Mac `patch_sharpness` rule.
     */
    fun patchSharpness(gray: ByteArray, width: Int, height: Int): Double {
        if (width < 3 || height < 3 || gray.size.toLong() < width.toLong() * height.toLong()) return 0.0
        val vals = DoubleArray(64)
        val texs = DoubleArray(64)
        var nPatches = 0
        var nTextured = 0
        for (r in 0 until 8) {
            val y1 = ((height.toLong() * r) / 8).toInt()
            val y2 = ((height.toLong() * (r + 1)) / 8).toInt()
            val ph = y2 - y1
            if (ph < 3) continue
            for (c in 0 until 8) {
                val x1 = ((width.toLong() * c) / 8).toInt()
                val x2 = ((width.toLong() * (c + 1)) / 8).toInt()
                val pw = x2 - x1
                if (pw < 3 || pw.toLong() * ph.toLong() < 100L) continue
                val std = regionStdDev(gray, width, x1, y1, x2, y2)
                vals[nPatches] = regionLaplacianVariance(gray, width, height, x1, y1, x2, y2)
                texs[nPatches] = std
                if (std >= PATCH_TEXTURE_MIN_STD) nTextured++
                nPatches++
            }
        }
        if (nPatches == 0) return laplacianVariance(gray, width, height)
        val selected = if (nTextured >= PATCH_TEXTURE_MIN_KEEP) {
            DoubleArray(nTextured).also { dst ->
                var k = 0
                for (i in 0 until nPatches) {
                    if (texs[i] >= PATCH_TEXTURE_MIN_STD) dst[k++] = vals[i]
                }
            }
        } else {
            vals.copyOf(nPatches)
        }
        selected.sort()
        val pos = 0.90 * (selected.size - 1)
        val lo = floor(pos).toInt()
        val hi = minOf(selected.size - 1, lo + 1)
        val frac = pos - lo
        return selected[lo] * (1.0 - frac) + selected[hi] * frac
    }

    private const val PATCH_TEXTURE_MIN_STD = 0.02
    private const val PATCH_TEXTURE_MIN_KEEP = 8

    private fun regionStdDev(
        gray: ByteArray,
        width: Int,
        xStart: Int,
        yStart: Int,
        xEnd: Int,
        yEnd: Int
    ): Double {
        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        for (y in yStart until yEnd) {
            val row = y * width
            for (x in xStart until xEnd) {
                val v = (gray[row + x].toInt() and 0xFF) / 255.0
                sum += v
                sumSq += v * v
                count++
            }
        }
        if (count == 0) return 0.0
        val mean = sum / count
        return sqrt((sumSq / count - mean * mean).coerceAtLeast(0.0))
    }

    private fun regionLaplacianVariance(
        gray: ByteArray,
        width: Int,
        height: Int,
        xStart: Int,
        yStart: Int,
        xEnd: Int,
        yEnd: Int
    ): Double {
        val minY = maxOf(yStart + 1, 1)
        val maxY = minOf(yEnd - 1, height - 1)
        val minX = maxOf(xStart + 1, 1)
        val maxX = minOf(xEnd - 1, width - 1)
        if (minY >= maxY || minX >= maxX) return 0.0
        var sum = 0.0
        var sumSquared = 0.0
        var count = 0
        for (y in minY until maxY) {
            val row = y * width
            for (x in minX until maxX) {
                val index = row + x
                val value = gray[index].toInt() and 0xFF
                val laplacian = 4 * value - (gray[index - 1].toInt() and 0xFF) -
                    (gray[index + 1].toInt() and 0xFF) -
                    (gray[index - width].toInt() and 0xFF) -
                    (gray[index + width].toInt() and 0xFF)
                val normalized = laplacian / 255.0
                sum += normalized
                sumSquared += normalized * normalized
                count++
            }
        }
        if (count == 0) return 0.0
        val mean = sum / count
        return (sumSquared / count - mean * mean).coerceAtLeast(0.0)
    }

    data class GrayPreview(val gray: ByteArray, val width: Int, val height: Int)

    /** Box-resizes the luma plane so its long edge is [targetLongEdge] (S4 alignment preview). */
    fun resizeLongEdge(gray: ByteArray, width: Int, height: Int, targetLongEdge: Int): GrayPreview {
        if (width <= 0 || height <= 0 || targetLongEdge <= 0) {
            return GrayPreview(gray, width, height)
        }
        val scale = targetLongEdge.toDouble() / maxOf(width, height)
        val outWidth = maxOf(1, (width * scale).toInt())
        val outHeight = maxOf(1, (height * scale).toInt())
        if (outWidth == width && outHeight == height) return GrayPreview(gray, width, height)
        val out = ByteArray(outWidth * outHeight)
        for (y in 0 until outHeight) {
            val srcY0 = y * height / outHeight
            val srcY1 = maxOf(srcY0 + 1, (y + 1) * height / outHeight)
            for (x in 0 until outWidth) {
                val srcX0 = x * width / outWidth
                val srcX1 = maxOf(srcX0 + 1, (x + 1) * width / outWidth)
                var sum = 0
                var count = 0
                for (sy in srcY0 until srcY1) {
                    val row = sy * width
                    for (sx in srcX0 until srcX1) {
                        sum += gray[row + sx].toInt() and 0xFF
                        count++
                    }
                }
                out[y * outWidth + x] = ((sum + count / 2) / count.coerceAtLeast(1)).toByte()
            }
        }
        return GrayPreview(out, outWidth, outHeight)
    }

    /** [percentile] of the Sobel gradient magnitude over the interior, luma in [0,1]. */
    fun sobelMagnitudePercentile(
        gray: ByteArray,
        width: Int,
        height: Int,
        percentile: Double = FACE_SOBEL_PERCENTILE
    ): Double {
        if (width < 3 || height < 3) return 0.0
        val magnitudes = DoubleArray((width - 2) * (height - 2))
        var out = 0
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val index = row + x
                val topLeft = gray[index - width - 1].toInt() and 0xFF
                val top = gray[index - width].toInt() and 0xFF
                val topRight = gray[index - width + 1].toInt() and 0xFF
                val left = gray[index - 1].toInt() and 0xFF
                val right = gray[index + 1].toInt() and 0xFF
                val bottomLeft = gray[index + width - 1].toInt() and 0xFF
                val bottom = gray[index + width].toInt() and 0xFF
                val bottomRight = gray[index + width + 1].toInt() and 0xFF
                val gradientX = (topRight + 2 * right + bottomRight) -
                    (topLeft + 2 * left + bottomLeft)
                val gradientY = (bottomLeft + 2 * bottom + bottomRight) -
                    (topLeft + 2 * top + topRight)
                magnitudes[out++] = sqrt(
                    gradientX.toDouble() * gradientX + gradientY.toDouble() * gradientY
                ) / 255.0
            }
        }
        magnitudes.sort()
        val rank = (magnitudes.size * percentile).toInt().coerceIn(0, magnitudes.size - 1)
        return magnitudes[rank]
    }
}

/** Destination position of a preview pixel inside the aligned face crop. */
internal data class CropPoint(val x: Float, val y: Float)

/**
 * Pure S1b eye-alignment geometry for the 512px face crop.
 *
 * Mirrors `cv2.getRotationMatrix2D(eyeMidpoint, angle, targetEye / eyeDistance)` plus the centre
 * shift of the Mac probe: the eye midpoint maps to the crop centre, the inter-eye vector becomes
 * horizontal and the eye distance is scaled to [targetEyeDistancePx]. [mapToCrop] expresses the
 * same affine transform as the Android [Matrix] form, so the contract is JVM-testable
 * (`android.graphics.Matrix` is a stub in unit tests).
 */
internal data class EyeAlignment(
    val pivotX: Float,
    val pivotY: Float,
    val angleDegrees: Float,
    val scale: Float
) {
    /** Where the preview point ([x],[y]) lands in an aligned [cropSizePx] square crop. */
    fun mapToCrop(x: Float, y: Float, cropSizePx: Int): CropPoint {
        val radians = Math.toRadians(angleDegrees.toDouble())
        val cos = cos(radians).toFloat()
        val sin = sin(radians).toFloat()
        val deltaX = x - pivotX
        val deltaY = y - pivotY
        val center = cropSizePx / 2f
        return CropPoint(
            x = center + scale * (deltaX * cos + deltaY * sin),
            y = center + scale * (-deltaX * sin + deltaY * cos)
        )
    }

    /** Caller must guarantee a positive eye distance (reliability gate). */
    companion object {
        fun fromEyes(
            leftEyeX: Float,
            leftEyeY: Float,
            rightEyeX: Float,
            rightEyeY: Float,
            targetEyeDistancePx: Float
        ): EyeAlignment {
            val deltaX = rightEyeX - leftEyeX
            val deltaY = rightEyeY - leftEyeY
            val eyeDistance = hypot(deltaX.toDouble(), deltaY.toDouble()).toFloat()
            require(eyeDistance > 0f) { "eye distance must be positive: $eyeDistance" }
            return EyeAlignment(
                pivotX = (leftEyeX + rightEyeX) / 2f,
                pivotY = (leftEyeY + rightEyeY) / 2f,
                angleDegrees = Math.toDegrees(atan2(deltaY.toDouble(), deltaX.toDouble())).toFloat(),
                scale = targetEyeDistancePx / eyeDistance
            )
        }
    }
}

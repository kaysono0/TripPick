package app.sweepphoto.analysis

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * S4-1b whole-frame translation alignment on a small (256px) luma preview.
 *
 * Used as the aligned full-frame ratio for the portrait borderline branch and as the landscape
 * path's primary signal. The design deliberately uses a coarse-to-fine SSD/NCC search instead of
 * OpenCV's phase correlation (no FFT/native dependency in the app). It is a bounded approximation:
 * - both previews must have the same dimensions (the caller uses one analysis aspect);
 * - a shift with too little overlap or too little correlation is rejected -> fullRatio null;
 * - thresholds are provisional and only validated for S4-1b; S4-2 must compare against the Mac
 *   aligned 768 lv_ratio before product enablement.
 */
internal object BlurAlignment {
    const val PREVIEW_LONG_EDGE = 256
    const val MIN_OVERLAP = 0.40
    /** Tightened from 0.10 to reject unrelated compositions (ADR-0026: A/V1 sweep). */
    const val MIN_SCORE = 0.40
    private const val COARSE_FACTOR = 4
    private const val MID_FACTOR = 2

    data class Result(
        val fullRatio: Double,
        val shiftX: Int,
        val shiftY: Int,
        val score: Double,
        val overlap: Double
    )

    fun alignAndRatio(
        refGray: ByteArray,
        refWidth: Int,
        refHeight: Int,
        candidateGray: ByteArray,
        candidateWidth: Int,
        candidateHeight: Int
    ): Result? {
        if (refWidth != candidateWidth || refHeight != candidateHeight) return null
        if (refWidth < 32 || refHeight < 32 || refGray.size != refWidth * refHeight ||
            candidateGray.size != candidateWidth * candidateHeight
        ) {
            return null
        }
        val coarseRef = downsample(refGray, refWidth, refHeight, COARSE_FACTOR)
        val coarseCandidate = downsample(candidateGray, refWidth, refHeight, COARSE_FACTOR)
        val coarseRadius = maxOf(6, minOf(coarseRef.width, coarseRef.height) / 8)
        val coarse = search(coarseRef, coarseCandidate, 0, 0, coarseRadius)
        if (coarse.score < MIN_SCORE) return null

        val midRef = downsample(refGray, refWidth, refHeight, MID_FACTOR)
        val midCandidate = downsample(candidateGray, refWidth, refHeight, MID_FACTOR)
        val mid = search(
            midRef,
            midCandidate,
            coarse.dx * MID_FACTOR,
            coarse.dy * MID_FACTOR,
            3
        )
        if (mid.score < MIN_SCORE) return null

        val full = search(
            Preview(refGray, refWidth, refHeight),
            Preview(candidateGray, refWidth, refHeight),
            mid.dx * MID_FACTOR,
            mid.dy * MID_FACTOR,
            2
        )
        if (full.score < MIN_SCORE || full.overlap < MIN_OVERLAP) return null

        val referenceVariance = laplacianVariance(refGray, refWidth, refHeight, full.dx, full.dy, false)
        val candidateVariance = laplacianVariance(candidateGray, refWidth, refHeight, full.dx, full.dy, true)
        if (referenceVariance <= 1e-12 || candidateVariance <= 1e-12) return null
        return Result(
            fullRatio = (candidateVariance / referenceVariance).coerceFinite(),
            shiftX = full.dx,
            shiftY = full.dy,
            score = full.score,
            overlap = full.overlap
        )
    }

    private data class Preview(val gray: ByteArray, val width: Int, val height: Int)

    private data class Search(val dx: Int, val dy: Int, val score: Double, val overlap: Double)

    private fun downsample(gray: ByteArray, width: Int, height: Int, factor: Int): Preview {
        if (factor <= 1) return Preview(gray, width, height)
        val outWidth = maxOf(1, width / factor)
        val outHeight = maxOf(1, height / factor)
        val out = ByteArray(outWidth * outHeight)
        var index = 0
        for (y in 0 until outHeight) {
            for (x in 0 until outWidth) {
                var sum = 0
                var count = 0
                for (dy in 0 until factor) {
                    val sy = y * factor + dy
                    if (sy >= height) break
                    for (dx in 0 until factor) {
                        val sx = x * factor + dx
                        if (sx >= width) break
                        sum += gray[sy * width + sx].toInt() and 0xFF
                        count++
                    }
                }
                out[index++] = ((sum + count / 2) / count.coerceAtLeast(1)).toByte()
            }
        }
        return Preview(out, outWidth, outHeight)
    }

    private fun search(preview: Preview, candidate: Preview, shiftX: Int, shiftY: Int, radius: Int): Search {
        var best = Search(shiftX, shiftY, -1.0, 0.0)
        for (dy in -radius..radius) {
            for (dx in -radius..radius) {
                val scored = score(preview, candidate, shiftX + dx, shiftY + dy)
                if (scored.score > best.score) {
                    best = Search(shiftX + dx, shiftY + dy, scored.score, scored.overlap)
                }
            }
        }
        return best
    }

    private fun score(reference: Preview, candidate: Preview, dx: Int, dy: Int): Search {
        var minX = maxOf(0, -dx)
        var maxX = minOf(reference.width, candidate.width - dx)
        var minY = maxOf(0, -dy)
        var maxY = minOf(reference.height, candidate.height - dy)
        if (maxX - minX < 8 || maxY - minY < 8) return Search(dx, dy, 0.0, 0.0)
        val overlap = ((maxX - minX).toDouble() * (maxY - minY)) /
            (reference.width.toDouble() * reference.height)
        val step = maxOf(1, minOf(maxX - minX, maxY - minY) / 64)
        var n = 0
        var sumRef = 0.0
        var sumCand = 0.0
        var sumRefSq = 0.0
        var sumCandSq = 0.0
        var sumProd = 0.0
        var y = minY
        while (y < maxY) {
            val refRow = y * reference.width
            val candRow = (y + dy) * candidate.width
            var x = minX
            while (x < maxX) {
                val a = (reference.gray[refRow + x].toInt() and 0xFF) / 255.0
                val b = (candidate.gray[candRow + x + dx].toInt() and 0xFF) / 255.0
                sumRef += a
                sumCand += b
                sumRefSq += a * a
                sumCandSq += b * b
                sumProd += a * b
                n++
                x += step
            }
            y += step
        }
        if (n < 16) return Search(dx, dy, 0.0, overlap)
        val meanRef = sumRef / n
        val meanCand = sumCand / n
        val varRef = (sumRefSq / n - meanRef * meanRef).coerceAtLeast(0.0)
        val varCand = (sumCandSq / n - meanCand * meanCand).coerceAtLeast(0.0)
        if (varRef < 1e-12 || varCand < 1e-12) return Search(dx, dy, 0.0, overlap)
        val covariance = sumProd / n - meanRef * meanCand
        val score = covariance / sqrt(varRef * varCand)
        return Search(dx, dy, score.coerceIn(-1.0, 1.0), overlap)
    }

    private fun laplacianVariance(
        gray: ByteArray,
        width: Int,
        height: Int,
        shiftX: Int,
        shiftY: Int,
        candidate: Boolean
    ): Double {
        val minX = maxOf(1, if (candidate) 1 - shiftX else 1)
        val maxX = minOf(width - 1, if (candidate) width - 1 - shiftX else width - 1)
        val minY = maxOf(1, if (candidate) 1 - shiftY else 1)
        val maxY = minOf(height - 1, if (candidate) height - 1 - shiftY else height - 1)
        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        for (y in minY until maxY) {
            var x = minX
            while (x < maxX) {
                val sx = x + (if (candidate) shiftX else 0)
                val sy = y + (if (candidate) shiftY else 0)
                val index = sy * width + sx
                val center = gray[index].toInt() and 0xFF
                val lap = 4 * center - (gray[index - 1].toInt() and 0xFF) -
                    (gray[index + 1].toInt() and 0xFF) - (gray[index - width].toInt() and 0xFF) -
                    (gray[index + width].toInt() and 0xFF)
                val v = lap / 255.0
                sum += v
                sumSq += v * v
                count++
                x += 2
            }
        }
        if (count == 0) return 0.0
        val mean = sum / count
        return (sumSq / count - mean * mean).coerceAtLeast(0.0)
    }

    private fun Double.coerceFinite(): Double = if (isFinite() && this > 0.0) this else 0.0
}

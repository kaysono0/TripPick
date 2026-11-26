package app.sweepphoto.data.workspace

import kotlin.math.sqrt

/**
 * Hasler–Süsstrunk colorfulness for a cover candidate's small thumbnail (SWP-001-20261026-29).
 * Used only as a cheap guard that keeps receipts/documents, wall/floor shots and near-monochrome
 * images out of the home cover rotation; it is not an aesthetic score.
 */
object HomeCoverColorfulness {

    /** Below this, the image is treated as a document/blank rather than a photo. */
    const val MIN_COLORFULNESS = 12.0

    /** ARGB pixels (alpha is ignored) as returned by `Bitmap.getPixels`. */
    fun of(pixels: IntArray): Double {
        if (pixels.isEmpty()) return 0.0
        var sumRg = 0.0
        var sumYb = 0.0
        var squareRg = 0.0
        var squareYb = 0.0
        for (pixel in pixels) {
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val rg = (r - g).toDouble()
            val yb = 0.5 * (r + g) - b
            sumRg += rg
            sumYb += yb
            squareRg += rg * rg
            squareYb += yb * yb
        }
        val count = pixels.size.toDouble()
        val meanRg = sumRg / count
        val meanYb = sumYb / count
        val stdRg = sqrt((squareRg / count - meanRg * meanRg).coerceAtLeast(0.0))
        val stdYb = sqrt((squareYb / count - meanYb * meanYb).coerceAtLeast(0.0))
        return sqrt(stdRg * stdRg + stdYb * stdYb) +
            0.3 * sqrt(meanRg * meanRg + meanYb * meanYb)
    }
}

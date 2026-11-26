package app.sweepphoto.analysis

/**
 * S5 internal exposure statistics (ADR-0020). These values are recorded for calibration only:
 * they never affect recommendation, ordering, deletion, or UI.
 *
 * Luma follows the frozen plan definition: BT.601 `0.299R + 0.587G + 0.114B`, normalized to
 * [0,1]; bright = fraction of pixels with luma >= 0.98, dark = fraction with luma <= 0.02.
 */
data class ExposureEvidence(
    val brightFraction: Float,
    val darkFraction: Float,
    val meanLuma: Float,
    val ruleVersion: Int = ExposureRules.RULE_VERSION
) {
    /** Clipping fraction = bright + dark (not an exclusion signal in S5). */
    val clippedFraction: Float get() = (brightFraction + darkFraction).coerceIn(0f, 1f)
}

object ExposureRules {
    /** Bump when the statistics definition changes. */
    const val RULE_VERSION = 1

    const val BRIGHT_LUMA = 0.98f
    const val DARK_LUMA = 0.02f
}

object ExposureEvaluator {
    /**
     * Computes exposure statistics from the packed RGB8 1024-bounded analysis image.
     * Returns null for missing/mismatched buffers; callers simply omit the internal signal.
     */
    fun fromRgb(rgb: ByteArray, width: Int, height: Int): ExposureEvidence? {
        if (width <= 0 || height <= 0 || rgb.size != width * height * 3) return null
        var bright = 0
        var dark = 0
        var sum = 0.0
        var index = 0
        val pixels = width * height
        repeat(pixels) {
            val r = rgb[index].toInt() and 0xFF
            val g = rgb[index + 1].toInt() and 0xFF
            val b = rgb[index + 2].toInt() and 0xFF
            index += 3
            val luma = (299 * r + 587 * g + 114 * b) / 255000.0
            if (luma >= ExposureRules.BRIGHT_LUMA) bright++
            if (luma <= ExposureRules.DARK_LUMA) dark++
            sum += luma
        }
        return ExposureEvidence(
            brightFraction = (bright.toDouble() / pixels).toFloat(),
            darkFraction = (dark.toDouble() / pixels).toFloat(),
            meanLuma = (sum / pixels).toFloat()
        )
    }
}

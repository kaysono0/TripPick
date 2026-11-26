package app.sweepphoto.data.workspace

import kotlin.math.max

/**
 * Bounded pixel checks for home cover candidates (SWP-001-20261026-30), computed on the 96 px
 * thumbnail: colorfulness plus dead/blown exposure fractions. This is only a cheap cover guard —
 * the full V2-A clarity/exposure vetoes for the analysis pipeline remain a separate integration.
 */
object HomeCoverPixelStats {

    /** Blown-out or dead frames are not a good cover; real photos rarely reach these fractions. */
    const val MAX_NEAR_WHITE_FRACTION = 0.75f
    const val MAX_NEAR_BLACK_FRACTION = 0.75f

    data class Stats(
        val colorfulness: Double,
        val nearWhiteFraction: Float,
        val nearBlackFraction: Float
    )

    fun of(pixels: IntArray): Stats {
        if (pixels.isEmpty()) return Stats(colorfulness = 0.0, nearWhiteFraction = 1f, nearBlackFraction = 1f)
        var nearWhite = 0
        var nearBlack = 0
        for (pixel in pixels) {
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val maxChannel = max(r, max(g, b))
            val minChannel = minOf(r, g, b)
            val saturation = if (maxChannel == 0) 0f else (maxChannel - minChannel).toFloat() / maxChannel
            if (maxChannel >= 240 && saturation <= 0.12f) nearWhite++
            if (maxChannel <= 12) nearBlack++
        }
        val count = pixels.size.toFloat()
        return Stats(
            colorfulness = HomeCoverColorfulness.of(pixels),
            nearWhiteFraction = nearWhite / count,
            nearBlackFraction = nearBlack / count
        )
    }

    fun isCoverPhoto(stats: Stats): Boolean =
        stats.colorfulness >= HomeCoverColorfulness.MIN_COLORFULNESS &&
            stats.nearWhiteFraction <= MAX_NEAR_WHITE_FRACTION &&
            stats.nearBlackFraction <= MAX_NEAR_BLACK_FRACTION
}

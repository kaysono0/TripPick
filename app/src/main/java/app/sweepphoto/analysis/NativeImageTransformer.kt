package app.sweepphoto.analysis

import android.content.Context
import android.graphics.Bitmap
import app.sweepphoto.analysis.AnalysisVersions.SRGB_PROFILE_ASSET
import app.sweepphoto.nimaprobe.LargeNative
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max

/**
 * Thin wrapper over the frozen native transform. The probe's validated production configuration for
 * the 1536-software-decode golden run is `resize-first` (mode 6, ADR-0001): EXIF copy, Lanczos
 * resize to <=1024 in source space, then LittleCMS ICC to sRGB (4 workers).
 */
class NativeImageTransformer(context: Context) {

    private val srgbProfile: ByteArray = context.assets.open(SRGB_PROFILE_ASSET).use { it.readBytes() }

    /** Same thumbnail geometry as the probe (`LargeNative.thumbnailSize`), needed for verification. */
    fun thumbnailSize(rawWidth: Int, rawHeight: Int, orientation: Int): IntArray {
        val width = if (orientation >= 5) rawHeight else rawWidth
        val height = if (orientation >= 5) rawWidth else rawHeight
        if (width <= AnalysisVersions.ANALYSIS_EDGE && height <= AnalysisVersions.ANALYSIS_EDGE) {
            return intArrayOf(width, height)
        }
        val aspect = width / height.toDouble()
        var x = AnalysisVersions.ANALYSIS_EDGE
        var y = AnalysisVersions.ANALYSIS_EDGE
        if (aspect <= 1) {
            val ideal = y * aspect
            val lo = floor(ideal).toInt()
            val hi = Math.ceil(ideal).toInt()
            x = max(1, if (abs(aspect - lo / y.toDouble()) <= abs(aspect - hi / y.toDouble())) lo else hi)
        } else {
            val ideal = x / aspect
            val lo = floor(ideal).toInt()
            val hi = Math.ceil(ideal).toInt()
            val lowError = if (lo == 0) 0.0 else abs(aspect - x / lo.toDouble())
            val highError = if (hi == 0) 0.0 else abs(aspect - x / hi.toDouble())
            y = max(1, if (lowError <= highError) lo else hi)
        }
        return intArrayOf(x, y)
    }

    /** Returns packed RGB8 for the 1024-bounded analysis image. Bitmap must be RGBA_8888 software. */
    fun transform(bitmap: Bitmap, orientation: Int, sourceIcc: ByteArray?): ByteArray {
        LargeNative.configure(MODE_RESIZE_FIRST)
        val size = thumbnailSize(bitmap.width, bitmap.height, orientation)
        val rgb = LargeNative.transform(bitmap, orientation, sourceIcc, srgbProfile)
        val expected = size[0] * size[1] * 3
        check(rgb.size == expected) { "Unexpected RGB length ${rgb.size}, expected $expected" }
        return rgb
    }

    private companion object {
        const val MODE_RESIZE_FIRST = 6
    }
}

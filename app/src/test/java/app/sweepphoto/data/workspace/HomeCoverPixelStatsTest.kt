package app.sweepphoto.data.workspace

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Home cover pixel guard (SWP-001-20261026-30): dead/blown frames are rejected, ordinary and dark
 * night photos with colourful lights still pass.
 */
class HomeCoverPixelStatsTest {

    @Test
    fun blownOutWhiteFrameIsNotACoverPhoto() {
        val white = IntArray(96 * 96) { 0xFFFFFFFF.toInt() }
        assertFalse(HomeCoverPixelStats.isCoverPhoto(HomeCoverPixelStats.of(white)))
    }

    @Test
    fun deadBlackFrameIsNotACoverPhoto() {
        val black = IntArray(96 * 96) { 0xFF000000.toInt() }
        assertFalse(HomeCoverPixelStats.isCoverPhoto(HomeCoverPixelStats.of(black)))
    }

    @Test
    fun colourfulPhotoPasses() {
        val pixels = IntArray(96 * 96) { index ->
            when ((index / 96) % 3) {
                0 -> 0xFFE8B45A.toInt()
                1 -> 0xFF3C7D46.toInt()
                else -> 0xFF5B8FB8.toInt()
            }
        }
        assertTrue(HomeCoverPixelStats.isCoverPhoto(HomeCoverPixelStats.of(pixels)))
    }

    @Test
    fun darkNightPhotoWithColourfulLightsStillPasses() {
        val pixels = IntArray(96 * 96) { index ->
            if (index % 10 < 6) {
                0xFF050505.toInt()
            } else {
                when (index % 3) {
                    0 -> 0xFFE8B45A.toInt()
                    1 -> 0xFF3C7D46.toInt()
                    else -> 0xFF5B8FB8.toInt()
                }
            }
        }
        assertTrue(HomeCoverPixelStats.isCoverPhoto(HomeCoverPixelStats.of(pixels)))
    }
}

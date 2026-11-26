package app.sweepphoto.data.workspace

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Home cover pixel guard (SWP-001-20261026-29): near-monochrome documents/screenshots fall below
 * the colorfulness floor, while ordinary photos stay above it.
 */
class HomeCoverColorfulnessTest {

    @Test
    fun nearMonochromeImagesAreTreatedAsNonPhotos() {
        val whiteDocument = IntArray(96 * 96) { 0xFFF2F0EA.toInt() }
        val grayFloor = IntArray(96 * 96) { index ->
            val shade = if ((index / 96) % 8 == 0) 0xE2 else 0xD8
            (0xFF000000.toInt() or (shade shl 16) or (shade shl 8) or shade)
        }
        assertFalse(HomeCoverColorfulness.of(whiteDocument) >= HomeCoverColorfulness.MIN_COLORFULNESS)
        assertFalse(HomeCoverColorfulness.of(grayFloor) >= HomeCoverColorfulness.MIN_COLORFULNESS)
    }

    @Test
    fun ordinaryColourfulPhotosPassTheFloor() {
        // Rough colour spread: warm highlight, green foliage band, blue-ish sky.
        val pixels = IntArray(96 * 96) { index ->
            when ((index / 96) % 3) {
                0 -> 0xFFE8B45A.toInt()
                1 -> 0xFF3C7D46.toInt()
                else -> 0xFF5B8FB8.toInt()
            }
        }
        assertTrue(HomeCoverColorfulness.of(pixels) >= HomeCoverColorfulness.MIN_COLORFULNESS)
    }

    @Test
    fun emptyInputScoresZero() {
        assertFalse(HomeCoverColorfulness.of(IntArray(0)) >= HomeCoverColorfulness.MIN_COLORFULNESS)
    }
}

package app.sweepphoto.analysis

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BlurAlignmentTest {

    @Test
    fun shiftedFrameIsAlignedAndRatioStaysPositive() {
        val ref = pattern(WIDTH, HEIGHT)
        val candidate = shift(ref, WIDTH, HEIGHT, dx = 4, dy = -2)
        val result = BlurAlignment.alignAndRatio(ref, WIDTH, HEIGHT, candidate, WIDTH, HEIGHT)

        assertNotNull(result)
        assertTrue("score=${result!!.score}", result.score >= BlurAlignment.MIN_SCORE)
        assertTrue("ratio=${result.fullRatio}", result.fullRatio in 0.5..1.8)
    }

    @Test
    fun smoothedCandidateHasMuchLowerWholeFrameRatio() {
        val ref = pattern(WIDTH, HEIGHT)
        val smoothed = boxBlur(ref, WIDTH, HEIGHT)
        val candidate = shift(smoothed, WIDTH, HEIGHT, dx = 3, dy = 2)
        val result = BlurAlignment.alignAndRatio(ref, WIDTH, HEIGHT, candidate, WIDTH, HEIGHT)

        assertNotNull(result)
        assertTrue("ratio=${result!!.fullRatio}", result.fullRatio < 0.9)
    }

    @Test
    fun differentPreviewDimensionsAreRejected() {
        val ref = pattern(WIDTH, HEIGHT)
        val candidate = pattern(WIDTH - 8, HEIGHT)
        assertNull(BlurAlignment.alignAndRatio(ref, WIDTH, HEIGHT, candidate, WIDTH - 8, HEIGHT))
    }

    @Test
    fun unrelatedCompositionsBelowMinScoreAreRejected() {
        val ref = ByteArray(WIDTH * HEIGHT) { idx ->
            val x = idx % WIDTH
            val y = idx / WIDTH
            if (x < WIDTH / 2 && y < HEIGHT / 2) 220.toByte() else 20.toByte()
        }
        val candidate = ByteArray(WIDTH * HEIGHT) { idx ->
            val x = idx % WIDTH
            val y = idx / WIDTH
            if (x >= WIDTH / 2 && y >= HEIGHT / 2) 220.toByte() else 20.toByte()
        }
        assertNull(BlurAlignment.alignAndRatio(ref, WIDTH, HEIGHT, candidate, WIDTH, HEIGHT))
    }

    private fun pattern(width: Int, height: Int): ByteArray = ByteArray(width * height) { index ->
        val x = index % width
        val y = index / width
        (((x * 13 + y * 7) % 251) * 3).toByte()
    }

    private fun shift(source: ByteArray, width: Int, height: Int, dx: Int, dy: Int): ByteArray {
        val out = ByteArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val sx = x - dx
                val sy = y - dy
                out[y * width + x] = if (sx in 0 until width && sy in 0 until height) {
                    source[sy * width + sx]
                } else {
                    0
                }
            }
        }
        return out
    }

    private fun boxBlur(source: ByteArray, width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var sum = 0
                var count = 0
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val sx = x + dx
                        val sy = y + dy
                        if (sx in 0 until width && sy in 0 until height) {
                            sum += source[sy * width + sx].toInt() and 0xFF
                            count++
                        }
                    }
                }
                out[y * width + x] = (sum / count).toByte()
            }
        }
        return out
    }

    private companion object {
        const val WIDTH = 256
        const val HEIGHT = 192
    }
}

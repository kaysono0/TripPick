package app.sweepphoto.analysis

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NimaStripSamplerTest {

    @Test
    fun sampleStripsMatchesOrientedReferenceAcrossAllExifOrientations() {
        val dimensions = listOf(400 to 180, 180 to 400)
        val budgets = listOf(64 * 1024, NimaInput.MAX_STRIP_BYTES)

        for ((rawW, rawH) in dimensions) {
            val rawPixels = IntArray(rawW * rawH) { idx ->
                val x = idx % rawW
                val y = idx / rawW
                val r = (x * 17 + y * 5 + 31) and 0xFF
                val g = (x * 7 + y * 19 + 73) and 0xFF
                val b = (x * 23 + y * 11 + 113) and 0xFF
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }

            for (orientation in 1..8) {
                val expected = referenceOrientedNearest(rawPixels, rawW, rawH, orientation)
                for (budget in budgets) {
                    val sh = NimaInput.stripHeight(rawW, rawH, budget)
                    val readStripBounds = ArrayList<IntRange>()
                    val actual = NimaInput.sampleStrips(rawW, rawH, orientation, budget) { top, bottom, consume ->
                        assertTrue("strip height ${bottom - top} exceeded $sh", bottom - top in 1..sh)
                        readStripBounds += top until bottom
                        consume { localRow, dstArgb ->
                            val rawRow = top + localRow
                            System.arraycopy(rawPixels, rawRow * rawW, dstArgb, 0, rawW)
                        }
                    }

                    assertArrayEquals(
                        "Mismatch for ${rawW}x$rawH exif=$orientation budget=$budget",
                        expected,
                        actual
                    )
                    assertEquals(readStripBounds.size, readStripBounds.distinct().size)
                }
            }
        }
    }

    @Test
    fun sampleStripsSkipsEmptyStripsWhenHeightExceedsSampledRows() {
        val rawW = 200
        val rawH = 600
        val rawPixels = IntArray(rawW * rawH) { 0xFF336699.toInt() }
        // With budget = 1600 bytes -> stripHeight = 2 rows, at least one strip has no sampled row.
        val visitedStrips = mutableListOf<IntRange>()
        val totalStrips = (rawH + 1) / NimaInput.stripHeight(rawW, rawH, 1600)
        NimaInput.sampleStrips(rawW, rawH, orientation = 1, maxStripBytes = 1600) { top, bottom, consume ->
            visitedStrips += top until bottom
            consume { localRow, dst ->
                System.arraycopy(rawPixels, (top + localRow) * rawW, dst, 0, rawW)
            }
        }
        assertTrue(
            "Expected empty strips to be skipped: visited=${visitedStrips.size}, total=$totalStrips",
            visitedStrips.size < totalStrips
        )
    }

    @Test
    fun stripHeightStrictlyRespectsByteBudget() {
        val cases = listOf(
            4000 to 1808,
            8192 to 6144,
            20_000 to 1000,
            100 to 32
        )
        for ((w, h) in cases) {
            val sh = NimaInput.stripHeight(w, h)
            assertTrue("stripHeight=$sh must be in 1..$h", sh in 1..h)
            val bytes = sh.toLong() * w * 4L
            if (sh > 1) {
                assertTrue(
                    "Strip $w x $sh = $bytes exceeds MAX_STRIP_BYTES=${NimaInput.MAX_STRIP_BYTES}",
                    bytes <= NimaInput.MAX_STRIP_BYTES
                )
            }
        }
        assertEquals(1, NimaInput.stripHeight(1_073_741_824, 100))
    }

    private fun referenceOrientedNearest(raw: IntArray, rawW: Int, rawH: Int, orientation: Int): ByteArray {
        val swapped = orientation >= 5
        val oriW = if (swapped) rawH else rawW
        val oriH = if (swapped) rawW else rawH
        val oriented = IntArray(oriW * oriH)

        for (y in 0 until oriH) {
            for (x in 0 until oriW) {
                val (sx, sy) = when (orientation) {
                    1 -> x to y
                    2 -> (rawW - 1 - x) to y
                    3 -> (rawW - 1 - x) to (rawH - 1 - y)
                    4 -> x to (rawH - 1 - y)
                    5 -> y to x
                    6 -> y to (rawH - 1 - x)
                    7 -> (rawW - 1 - y) to (rawH - 1 - x)
                    8 -> (rawW - 1 - y) to x
                    else -> x to y
                }
                oriented[y * oriW + x] = raw[sy * rawW + sx]
            }
        }

        val xs = NimaInput.nearestCoordinates(oriW)
        val ys = NimaInput.nearestCoordinates(oriH)
        val out = ByteArray(NimaInput.SIDE * NimaInput.SIDE * 3)
        var idx = 0
        for (oy in 0 until NimaInput.SIDE) {
            val row = ys[oy] * oriW
            for (ox in 0 until NimaInput.SIDE) {
                val p = oriented[row + xs[ox]]
                out[idx++] = ((p shr 16) and 255).toByte()
                out[idx++] = ((p shr 8) and 255).toByte()
                out[idx++] = (p and 255).toByte()
            }
        }
        return out
    }
}

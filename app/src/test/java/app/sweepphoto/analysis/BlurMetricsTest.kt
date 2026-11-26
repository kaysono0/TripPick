package app.sweepphoto.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * JVM contract of the pure S4 blur math (S1b Mac parity, ADR-0020). No MediaPipe, Bitmap, device or
 * private photo is involved; [BlurEvaluator] only wraps these helpers with the Android decode/crop.
 */
class BlurMetricsTest {

    @Test
    fun grayscaleUsesBt601AndRoundsTo8Bit() {
        val gray = BlurMetrics.grayscale(
            intArrayOf(
                0xFFFF0000.toInt(), // red
                0xFF00FF00.toInt(), // green
                0xFF0000FF.toInt(), // blue
                0xFFFFFFFF.toInt(), // white
                0xFF333333.toInt() // neutral 51
            )
        )

        assertEquals(76, gray[0].u8())
        assertEquals(150, gray[1].u8())
        assertEquals(29, gray[2].u8())
        assertEquals(255, gray[3].u8())
        assertEquals(51, gray[4].u8())
    }

    @Test
    fun lumaStatsOfFlatPlane() {
        val stats = BlurMetrics.lumaStats(ByteArray(64) { 51 })

        assertEquals(0.2, stats.mean, 1e-9)
        assertEquals(0.0, stats.stdDev, 1e-6)
    }

    @Test
    fun lumaStatsOfHalfBlackHalfWhite() {
        val gray = ByteArray(64) { index -> if (index < 32) 0 else 255.toByte() }

        val stats = BlurMetrics.lumaStats(gray)

        assertEquals(0.5, stats.mean, 1e-9)
        assertEquals(0.5, stats.stdDev, 1e-9)
    }

    @Test
    fun laplacianVarianceOfFlatPlaneIsZero() {
        val gray = ByteArray(32 * 32) { 128.toByte() }

        assertEquals(0.0, BlurMetrics.laplacianVariance(gray, 32, 32), 1e-9)
    }

    @Test
    fun laplacianVarianceDropsForASofterEdge() {
        val sharp = verticalStep(width = 32, height = 32, edge = 16)
        val soft = softVerticalStep(width = 32, height = 32, edgeStart = 12, rampWidth = 8)

        val sharpVariance = BlurMetrics.laplacianVariance(sharp, 32, 32)
        val softVariance = BlurMetrics.laplacianVariance(soft, 32, 32)

        assertTrue("a hard 0/255 edge must have positive variance", sharpVariance > 0.0)
        assertTrue(
            "the ramped edge must be softer than the hard edge ($softVariance vs $sharpVariance)",
            softVariance < sharpVariance
        )
    }

    @Test
    fun sobelPercentileOfFlatCropIsZero() {
        val gray = ByteArray(32 * 32) { 200.toByte() }

        assertEquals(0.0, BlurMetrics.sobelMagnitudePercentile(gray, 32, 32), 1e-9)
    }

    @Test
    fun sobelPercentileOfVerticalStepMatchesOpenCvSobel() {
        // 3x3 Sobel on a 0/255 step gives |gx| = 4 * 255 at the two boundary columns; divided by 255
        // that is the S1b magnitude 4.0 (x and y kernels are transposed for the horizontal step).
        val gray = verticalStep(width = 32, height = 32, edge = 16)

        assertEquals(4.0, BlurMetrics.sobelMagnitudePercentile(gray, 32, 32), 1e-9)
        assertEquals(
            4.0,
            BlurMetrics.sobelMagnitudePercentile(
                horizontalStep(width = 32, height = 32, edge = 16),
                32,
                32
            ),
            1e-9
        )
    }

    @Test
    fun sobelPercentileIsMonotonicAndSkipsTheBorder() {
        val gray = verticalStep(width = 32, height = 32, edge = 16)

        val median = BlurMetrics.sobelMagnitudePercentile(gray, 32, 32, 0.5)
        val tail = BlurMetrics.sobelMagnitudePercentile(gray, 32, 32, 0.999)

        assertEquals("most interior pixels are flat", 0.0, median, 1e-9)
        assertTrue(tail >= median)
        assertEquals("less than a 3x3 interior has no samples", 0.0, BlurMetrics.sobelMagnitudePercentile(ByteArray(4), 2, 2), 1e-9)
    }

    @Test
    fun eyeAlignmentPutsEyesHorizontalAtTheTargetDistance() {
        val alignment = EyeAlignment.fromEyes(
            leftEyeX = 400f,
            leftEyeY = 300f,
            rightEyeX = 500f,
            rightEyeY = 340f,
            targetEyeDistancePx = 180f
        )

        assertEquals(Math.toDegrees(atan2(40.0, 100.0)).toFloat(), alignment.angleDegrees, 1e-3f)
        assertEquals((180.0 / hypot(100.0, 40.0)).toFloat(), alignment.scale, 1e-6f)
        assertEquals(450f, alignment.pivotX, 1e-4f)
        assertEquals(320f, alignment.pivotY, 1e-4f)

        val left = alignment.mapToCrop(400f, 300f, 512)
        val right = alignment.mapToCrop(500f, 340f, 512)
        assertEquals(166f, left.x, 1e-2f)
        assertEquals(256f, left.y, 1e-2f)
        assertEquals(346f, right.x, 1e-2f)
        assertEquals(256f, right.y, 1e-2f)
        assertEquals(256f, alignment.mapToCrop(alignment.pivotX, alignment.pivotY, 512).y, 1e-2f)
    }

    @Test
    fun eyeAlignmentHandlesAVerticalEyePair() {
        // A 90-degree head tilt must still produce a horizontal left-to-right eye pair.
        val alignment = EyeAlignment.fromEyes(
            leftEyeX = 100f,
            leftEyeY = 100f,
            rightEyeX = 100f,
            rightEyeY = 200f,
            targetEyeDistancePx = 180f
        )

        val left = alignment.mapToCrop(100f, 100f, 512)
        val right = alignment.mapToCrop(100f, 200f, 512)
        assertEquals(166f, left.x, 1e-2f)
        assertEquals(256f, left.y, 1e-2f)
        assertEquals(346f, right.x, 1e-2f)
        assertEquals(256f, right.y, 1e-2f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun eyeAlignmentRejectsAZeroEyeDistance() {
        EyeAlignment.fromEyes(10f, 10f, 10f, 10f, targetEyeDistancePx = 180f)
    }

    private fun Byte.u8(): Int = toInt() and 0xFF

    private fun verticalStep(width: Int, height: Int, edge: Int): ByteArray =
        ByteArray(width * height) { index -> if (index % width < edge) 0 else 255.toByte() }

    private fun horizontalStep(width: Int, height: Int, edge: Int): ByteArray =
        ByteArray(width * height) { index -> if (index / width < edge) 0 else 255.toByte() }

    private fun softVerticalStep(
        width: Int,
        height: Int,
        edgeStart: Int,
        rampWidth: Int
    ): ByteArray = ByteArray(width * height) { index ->
        val x = index % width
        (((x - edgeStart) * 255) / rampWidth).coerceIn(0, 255).toByte()
    }
}

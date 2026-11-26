package app.sweepphoto.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class FaceRoiGeometryTest {

    @Test
    fun roiCropExpandsBy24xWith160PxMinimumAndClamping() {
        // Large face: 2.4 * 100 = 240 around center (550, 550) -> [430, 430, 670, 670]
        val medium = FaceRoiGeometry.roiCropForDetection(500.0, 500.0, 600.0, 600.0, 1024, 768)
        assertEquals(CropRect(430, 430, 670, 670), medium)

        // Tiny face: 2.4 * 20 = 48 < 160 -> expanded to 160 around center (410, 310) -> [330, 230, 490, 390]
        val tiny = FaceRoiGeometry.roiCropForDetection(400.0, 300.0, 420.0, 320.0, 1024, 768)
        assertEquals(CropRect(330, 230, 490, 390), tiny)

        // Corner face clamped cleanly
        val corner = FaceRoiGeometry.roiCropForDetection(0.0, 0.0, 40.0, 40.0, 1024, 768)
        assertEquals(CropRect(0, 0, 100, 100), corner)

        // Out-of-bounds crop smaller than 32 px is rejected
        assertNull(FaceRoiGeometry.roiCropForDetection(-200.0, -200.0, -180.0, -180.0, 1024, 768))
    }

    @Test
    fun dedupSuppressesSameFaceWithin04ShortSideRatio() {
        val existing = listOf(FaceCenter(500.0, 400.0))
        // 0.4 * 100 = 40 px radius -> 25 px away is duplicate, 50 px away is distinct.
        assertTrue(FaceRoiGeometry.isDuplicateFace(515.0, 420.0, 100.0, 120.0, existing))
        assertFalse(FaceRoiGeometry.isDuplicateFace(550.0, 400.0, 100.0, 120.0, existing))
    }

    @Test
    fun planOrigCropRejectsSub60EyeDistanceAndBoundsLargeCloseUpInSampleSize() {
        // 4000x3000 with 1024x768 preview -> scale ~3.90625.
        // Preview eye distance 14 px -> orig eye distance ~54.7 < 60 -> null.
        assertNull(
            FaceRoiGeometry.planOrigCrop(
                leftEye1024X = 200.0,
                leftEye1024Y = 200.0,
                rightEye1024X = 214.0,
                rightEye1024Y = 200.0,
                previewWidth = 1024,
                previewHeight = 768,
                rawWidth = 4000,
                rawHeight = 3000,
                sourceOrientation = 1
            )
        )

        // Normal 1024 preview eye distance 38 px on 4000x3000 -> orig ~148 px (>= 60), crop < 1536 -> inSampleSize = 1.
        val normalPlan = FaceRoiGeometry.planOrigCrop(
            leftEye1024X = 300.0,
            leftEye1024Y = 200.0,
            rightEye1024X = 338.0,
            rightEye1024Y = 200.0,
            previewWidth = 1024,
            previewHeight = 768,
            rawWidth = 4000,
            rawHeight = 3000,
            sourceOrientation = 1
        )
        assertNotNull(normalPlan)
        assertEquals(1, normalPlan!!.inSampleSize)

        // 50MP sensor (8192x6144) close-up: preview eye distance 110 px -> orig ~880 px, raw crop ~4000x4000.
        // Power-of-2 inSampleSize bounds decoded edge <= 1536 while preserving local eye distance >= 180 px.
        val closeUpPlan = FaceRoiGeometry.planOrigCrop(
            leftEye1024X = 450.0,
            leftEye1024Y = 384.0,
            rightEye1024X = 560.0,
            rightEye1024Y = 384.0,
            previewWidth = 1024,
            previewHeight = 768,
            rawWidth = 8192,
            rawHeight = 6144,
            sourceOrientation = 1
        )
        assertNotNull(closeUpPlan)
        assertTrue(closeUpPlan!!.inSampleSize >= 2)
        assertTrue(closeUpPlan.rawRect.width / closeUpPlan.inSampleSize <= FaceRoiGeometry.MAX_ORIG_CROP_DECODE_EDGE)
        assertTrue(closeUpPlan.localEyeDistancePx >= FaceRoiGeometry.BLUR_TARGET_EYE_PX)
    }

    @Test
    fun origCropMatchesFullImageSobelSharpnessAcrossAllEightExifOrientations() {
        val orientedW = 640
        val orientedH = 480
        // Asymmetric high-contrast texture across the oriented scene so any flip/rotation error shifts Sobel p99.9.
        val orientedGray = ByteArray(orientedW * orientedH) { idx ->
            val x = idx % orientedW
            val y = idx / orientedW
            val stripe = if (((x + 2 * y) / 7) % 2 == 0) 210 else 40
            val edgeBoost = if (x in 250..275 && y in 160..210) 250 else stripe
            edgeBoost.coerceIn(0, 255).toByte()
        }
        val leX = 210.0
        val leY = 175.0
        val reX = 315.0
        val reY = 192.0

        val referenceSharpness = BlurMetrics.alignedFaceSharpness(
            gray = orientedGray,
            width = orientedW,
            height = orientedH,
            leftEyeX = leX.toFloat(),
            leftEyeY = leY.toFloat(),
            rightEyeX = reX.toFloat(),
            rightEyeY = reY.toFloat()
        )
        assertTrue(referenceSharpness > 0.1)

        for (orientation in 1..8) {
            val swapped = orientation >= 5
            val rawW = if (swapped) orientedH else orientedW
            val rawH = if (swapped) orientedW else orientedH
            val rawGray = encodeRawFromOriented(orientedGray, orientedW, orientedH, rawW, rawH, orientation)

            val plan = FaceRoiGeometry.planOrigCrop(
                leftEye1024X = leX,
                leftEye1024Y = leY,
                rightEye1024X = reX,
                rightEye1024Y = reY,
                previewWidth = orientedW,
                previewHeight = orientedH,
                rawWidth = rawW,
                rawHeight = rawH,
                sourceOrientation = orientation
            )
            assertNotNull("orientation=$orientation must produce OrigCropPlan", plan)
            plan!!

            val cropW = plan.rawRect.width
            val cropH = plan.rawRect.height
            val cropGray = ByteArray(cropW * cropH)
            for (y in 0 until cropH) {
                System.arraycopy(
                    rawGray,
                    (plan.rawRect.top + y) * rawW + plan.rawRect.left,
                    cropGray,
                    y * cropW,
                    cropW
                )
            }
            val decodedGray = if (plan.mirrored) BlurMetrics.flipHorizontal(cropGray, cropW, cropH) else cropGray
            val coords = plan.eyeCoordsInDecodedCrop(cropW, cropH)
            val sharp = BlurMetrics.alignedFaceSharpness(
                gray = decodedGray,
                width = cropW,
                height = cropH,
                leftEyeX = coords[0].toFloat(),
                leftEyeY = coords[1].toFloat(),
                rightEyeX = coords[2].toFloat(),
                rightEyeY = coords[3].toFloat()
            )
            val relDiff = abs(sharp - referenceSharpness) / referenceSharpness
            assertTrue(
                "orientation=$orientation sharp=$sharp ref=$referenceSharpness relDiff=$relDiff",
                relDiff < 0.02
            )
        }
    }

    /** Generates raw sensor pixels whose EXIF-[orientation]-corrected display matches [orientedGray]. */
    private fun encodeRawFromOriented(
        orientedGray: ByteArray,
        orientedW: Int,
        orientedH: Int,
        rawW: Int,
        rawH: Int,
        orientation: Int
    ): ByteArray {
        val raw = ByteArray(rawW * rawH)
        for (oy in 0 until orientedH) {
            for (ox in 0 until orientedW) {
                val (rx, ry) = when (orientation) {
                    2 -> (rawW - 1 - ox) to oy
                    3 -> (rawW - 1 - ox) to (rawH - 1 - oy)
                    4 -> ox to (rawH - 1 - oy)
                    5 -> oy to ox
                    6 -> oy to (rawH - 1 - ox)
                    7 -> (rawW - 1 - oy) to (rawH - 1 - ox)
                    8 -> (rawW - 1 - oy) to ox
                    else -> ox to oy
                }
                raw[ry * rawW + rx] = orientedGray[oy * orientedW + ox]
            }
        }
        return raw
    }
}

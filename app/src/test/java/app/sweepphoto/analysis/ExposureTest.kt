package app.sweepphoto.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExposureTest {

    @Test
    fun blackFrameIsFullyDark() {
        val stats = ExposureEvaluator.fromRgb(ByteArray(4 * 4 * 3), 4, 4)
        assertNotNull(stats)
        assertEquals(1f, stats!!.darkFraction, 1e-6f)
        assertEquals(0f, stats.brightFraction, 1e-6f)
        assertEquals(0f, stats.meanLuma, 1e-6f)
    }

    @Test
    fun whiteFrameIsFullyBright() {
        val rgb = ByteArray(4 * 4 * 3) { 0xFF.toByte() }
        val stats = ExposureEvaluator.fromRgb(rgb, 4, 4)!!
        assertEquals(1f, stats.brightFraction, 1e-6f)
        assertEquals(0f, stats.darkFraction, 1e-6f)
        assertEquals(1f, stats.meanLuma, 1e-6f)
    }

    @Test
    fun midGrayHasNoClippingAndHalfMean() {
        val rgb = ByteArray(4 * 4 * 3) { 128.toByte() }
        val stats = ExposureEvaluator.fromRgb(rgb, 4, 4)!!
        assertEquals(0f, stats.brightFraction, 1e-6f)
        assertEquals(0f, stats.darkFraction, 1e-6f)
        assertTrue(stats.meanLuma in 0.49f..0.51f)
    }

    @Test
    fun mismatchedBufferIsNull() {
        assertNull(ExposureEvaluator.fromRgb(ByteArray(10), 4, 4))
    }

    @Test
    fun exposureCodecRoundTripsAndMergePreservesPhaseA() {
        val exposure = ExposureEvidence(0.12f, 0.03f, 0.42f, ExposureRules.RULE_VERSION)
        val phaseA = DefectCodec.encodeExposureSignals(exposure)
        assertTrue(phaseA.contains("\"exposure\""))
        val phaseB = DefectCodec.encodePhotoSignals(
            eye = EyeEvidence(EyeState.OPEN),
            blur = BlurEvidence(BlurState.SHARP)
        )
        val merged = DefectCodec.mergeExposure(existing = phaseA, incoming = phaseB)
        assertTrue(merged.contains("\"eye\""))
        assertTrue(merged.contains("\"blur\""))
        assertTrue(merged.contains("\"exposure\""))
        val expected = "\"exposure\":${DefectCodec.encodeExposure(exposure)}"
        assertTrue(merged.contains(expected))
        val exposureObject = DefectCodec.extractForTest(merged, "exposure")!!
        assertEquals(exposure, DefectCodec.decodeExposure(exposureObject))
        // No Phase A payload -> Phase B is unchanged.
        assertEquals(phaseB, DefectCodec.mergeExposure(existing = phaseB, incoming = phaseB))
    }

    @Test
    fun ruleVersionIsPersisted() {
        val exposure = DefectCodec.decodeExposure(DefectCodec.encodeExposure(
            ExposureEvidence(0.1f, 0.2f, 0.3f, 7)
        ))!!
        assertEquals(7, exposure.ruleVersion)
    }
}

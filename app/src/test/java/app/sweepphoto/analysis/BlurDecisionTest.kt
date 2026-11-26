package app.sweepphoto.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BlurDecisionTest {

    @Test
    fun faceRatioBelowHardThresholdIsHardBlur() {
        val evidence = decide(faceRatio = 0.45f, fullRatio = 0.95f)
        assertEquals(BlurState.HARD_BLUR, evidence.state)
    }

    @Test
    fun borderlineFaceRatioWithSharpWholeFrameIsNotHard() {
        // Background stays sharp (full ratio high), so face-only softness at 0.65 stays uncertain.
        val evidence = decide(faceRatio = 0.65f, fullRatio = 0.92f)
        assertEquals(BlurState.UNCERTAIN, evidence.state)
    }

    @Test
    fun borderlineFaceRatioWithSoftWholeFrameIsHard() {
        val evidence = decide(faceRatio = 0.65f, fullRatio = 0.60f)
        assertEquals(BlurState.HARD_BLUR, evidence.state)
    }

    @Test
    fun exposureConfoundBlocksHardBlurForBorderlineFace() {
        val evidence = decide(faceRatio = 0.65f, fullRatio = 0.60f, confound = true)
        assertEquals(BlurState.UNCERTAIN, evidence.state)
    }

    @Test
    fun landscapeAlignedRatioNeverBecomesHardUnderP3() {
        // ADR-0021 P3: the landscape path is research-only; even a very low ratio stays UNCERTAIN
        // so it can never silently exclude a photo from the recommendation.
        val evidence = decide(faceRatio = null, fullRatio = 0.20f, aligned = true)
        assertEquals(BlurState.UNCERTAIN, evidence.state)
    }

    @Test
    fun landscapeAlignedRatioAboveHardIsUncertain() {
        val evidence = decide(faceRatio = null, fullRatio = 0.65f, aligned = true)
        assertEquals(BlurState.UNCERTAIN, evidence.state)
    }

    @Test
    fun landscapeWithoutAlignmentIsUnknown() {
        val evidence = decide(faceRatio = null, fullRatio = 0.20f, aligned = false)
        assertEquals(BlurState.UNKNOWN, evidence.state)
    }

    @Test
    fun missingFullRatioWithReliableFaceUsesFaceEvidenceOnly() {
        val evidence = decide(faceRatio = 0.50f, fullRatio = null)
        assertEquals(BlurState.HARD_BLUR, evidence.state)
    }

    @Test
    fun missingBothMeasurementsIsUnknown() {
        val evidence = decide(faceRatio = null, fullRatio = null, aligned = false)
        assertEquals(BlurState.UNKNOWN, evidence.state)
    }

    @Test
    fun sharpMeasurementsStaySharp() {
        val evidence = decide(faceRatio = 0.95f, fullRatio = 0.98f)
        assertEquals(BlurState.SHARP, evidence.state)
    }

    @Test
    fun blurEvidenceRoundTripsThroughCodec() {
        val evidence = BlurEvidence(
            state = BlurState.HARD_BLUR,
            ruleVersion = DefectRules.RULE_VERSION,
            faceRatio = 0.54f,
            fullRatio = 0.91f,
            confound = false
        )
        val json = DefectCodec.encodeBlur(evidence)
        assertEquals(evidence, DefectCodec.decodeBlur(json))
        assertNull(DefectCodec.decodeBlur("{\"schema\":99}"))
        assertEquals("null", DefectCodec.encodeBlur(null))
    }

    @Test
    fun p3PortraitFaceBelowMinEyeDistanceIsNotUsable() {
        // The confirmed false positive: 55.2 px eyes vs an 87 px reference -> not comparable.
        assertEquals(false, BlurRules.isPortraitFaceUsable(shortSidePx = 146.5, eyeDistancePx = 55.2, analysisLongEdgePx = 1024))
    }

    @Test
    fun p3PortraitFaceAtEyeDistanceBoundaryIsUsable() {
        assertEquals(true, BlurRules.isPortraitFaceUsable(shortSidePx = 146.5, eyeDistancePx = 60.0, analysisLongEdgePx = 1024))
    }

    @Test
    fun p3PortraitFaceMustStillClearTheFrozenShortSideRule() {
        // 1024 long edge -> min reliable short side = max(60, 6% * 1024) = 61.44 px.
        assertEquals(false, BlurRules.isPortraitFaceUsable(shortSidePx = 55.0, eyeDistancePx = 120.0, analysisLongEdgePx = 1024))
        assertEquals(true, BlurRules.isPortraitFaceUsable(shortSidePx = 70.0, eyeDistancePx = 120.0, analysisLongEdgePx = 1024))
    }

    @Test
    fun nonFiniteMeasurementsAreNotUsable() {
        assertEquals(false, BlurRules.isPortraitFaceUsable(Double.NaN, 120.0, 1024))
        assertEquals(false, BlurRules.isPortraitFaceUsable(146.5, Double.NaN, 1024))
    }

    @Test
    fun allowHardBlurFalseDemotesOrigCropOnlyFacesToUncertain() {
        val evidence = BlurDecision.decide(
            BlurDecision.Measurement(
                faceRatio = 0.45f,
                fullRatio = 0.55f,
                aligned = true,
                confound = false,
                hasReliableFace = true,
                allowHardBlur = false
            )
        )
        assertEquals(BlurState.UNCERTAIN, evidence.state)
    }

    private fun decide(
        faceRatio: Float?,
        fullRatio: Float?,
        aligned: Boolean = true,
        confound: Boolean = false
    ): BlurEvidence = BlurDecision.decide(
        BlurDecision.Measurement(
            faceRatio = faceRatio,
            fullRatio = fullRatio,
            aligned = aligned,
            confound = confound,
            hasReliableFace = faceRatio != null
        )
    )
}

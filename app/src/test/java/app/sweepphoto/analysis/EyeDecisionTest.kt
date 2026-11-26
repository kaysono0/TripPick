package app.sweepphoto.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure photo-level eye rule (ADR-0011/ADR-0019, frozen S1 semantics). No MediaPipe/device: this is
 * the same function [EyeStateEvaluator] calls with real face observations.
 */
class EyeDecisionTest {

    @Test
    fun noDetectedFacesIsNoFace() {
        val evidence = EyeDecision.decide(emptyList(), ANALYSIS_LONG_EDGE)

        assertEquals(EyeState.NO_FACE, evidence.state)
        assertEquals(0, evidence.faceCount)
        assertEquals(0, evidence.reliableFaceCount)
        assertNull(evidence.minEyeBlink)
        assertEquals(DefectRules.RULE_VERSION, evidence.ruleVersion)
    }

    @Test
    fun singleReliableOpenFaceIsOpen() {
        val evidence = EyeDecision.decide(
            listOf(face(bbox = 200f, left = 0.04f, right = 0.07f)),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.OPEN, evidence.state)
        assertEquals(1, evidence.faceCount)
        assertEquals(1, evidence.reliableFaceCount)
        assertEquals(0.04f, evidence.minEyeBlink!!, 0f)
    }

    @Test
    fun oneReliableClosedFaceClosesThePhoto() {
        val evidence = EyeDecision.decide(
            listOf(
                face(bbox = 200f, left = 0.03f, right = 0.03f),
                face(bbox = 180f, left = 0.62f, right = 0.71f)
            ),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.CLOSED, evidence.state)
        assertEquals(2, evidence.reliableFaceCount)
        assertEquals(0.03f, evidence.minEyeBlink!!, 0f)
        assertTrue(evidence.excludedFromRecommendation)
    }

    @Test
    fun closedThresholdIsInclusiveAndAnythingBelowStaysOpen() {
        val atThreshold = EyeDecision.decide(
            listOf(face(bbox = 200f, left = 0.40f, right = 0.90f)),
            ANALYSIS_LONG_EDGE
        )
        val belowThreshold = EyeDecision.decide(
            listOf(face(bbox = 200f, left = 0.39f, right = 0.39f)),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.CLOSED, atThreshold.state)
        assertEquals(EyeState.OPEN, belowThreshold.state)
    }

    @Test
    fun winkCountsByTheLowerEyeSoOneOpenEyeIsNotClosed() {
        val evidence = EyeDecision.decide(
            listOf(face(bbox = 200f, left = 0.95f, right = 0.05f)),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.OPEN, evidence.state)
        assertEquals(0.05f, evidence.minEyeBlink!!, 0f)
    }

    @Test
    fun halfClosedBandIsNotClosed() {
        // 0.23–0.40 is the "half closed" band: never excluded per ADR-0019, so it stays OPEN here
        // and the raw blink is kept as evidence for later calibration.
        val evidence = EyeDecision.decide(
            listOf(face(bbox = 200f, left = 0.31f, right = 0.33f)),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.OPEN, evidence.state)
        assertEquals(0.31f, evidence.minEyeBlink!!, 0f)
    }

    @Test
    fun facesBelowTheReliableSizeAreUnknown() {
        val evidence = EyeDecision.decide(
            listOf(face(bbox = 40f, left = 0.95f, right = 0.95f)),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.UNKNOWN, evidence.state)
        assertEquals(1, evidence.faceCount)
        assertEquals(0, evidence.reliableFaceCount)
        assertNull(evidence.minEyeBlink)
        assertTrue(!evidence.excludedFromRecommendation)
    }

    @Test
    fun unreliableClosedFaceDoesNotCloseAPhotoWithAnOpenReliableFace() {
        val evidence = EyeDecision.decide(
            listOf(
                face(bbox = 200f, left = 0.02f, right = 0.02f),
                face(bbox = 50f, left = 0.90f, right = 0.90f)
            ),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.OPEN, evidence.state)
        assertEquals(2, evidence.faceCount)
        assertEquals(1, evidence.reliableFaceCount)
    }

    @Test
    fun reliableOpenFaceWithAnotherFaceMissingBlendshapesIsPartial() {
        val evidence = EyeDecision.decide(
            listOf(
                face(bbox = 200f, left = 0.02f, right = 0.03f),
                FaceObservation(bboxWidthPx = 200f, bboxHeightPx = 200f, eyeBlinkLeft = null, eyeBlinkRight = null)
            ),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.PARTIAL, evidence.state)
        assertEquals(2, evidence.reliableFaceCount)
        assertEquals(0.02f, evidence.minEyeBlink!!, 0f)
        assertTrue(!evidence.excludedFromRecommendation)
    }

    @Test
    fun reliableFaceWithoutAnyBlendshapesIsPartialNotUnknown() {
        val evidence = EyeDecision.decide(
            listOf(FaceObservation(bboxWidthPx = 300f, bboxHeightPx = 200f, null, null)),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.PARTIAL, evidence.state)
        assertEquals(1, evidence.reliableFaceCount)
        assertNull(evidence.minEyeBlink)
    }

    @Test
    fun bboxReliabilityUsesTheFrozenLongEdgeThreshold() {
        val threshold = DefectRules.minReliableFaceShortSidePx(ANALYSIS_LONG_EDGE)
        assertEquals(61, threshold)

        val exactlyAtThreshold = EyeDecision.decide(
            listOf(face(bbox = threshold.toFloat(), left = 0.01f, right = 0.02f)),
            ANALYSIS_LONG_EDGE
        )
        val justBelow = EyeDecision.decide(
            listOf(face(bbox = threshold - 0.5f, left = 0.01f, right = 0.02f)),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.OPEN, exactlyAtThreshold.state)
        assertEquals(EyeState.UNKNOWN, justBelow.state)
    }

    @Test
    fun thresholdGrowsWithThePreviewLongEdge() {
        val thresholdAt2048 = DefectRules.minReliableFaceShortSidePx(2048)
        assertEquals(122, thresholdAt2048)

        val justBelow = EyeDecision.decide(
            listOf(face(bbox = 121f, left = 0.01f, right = 0.02f)),
            2048
        )
        val atThreshold = EyeDecision.decide(
            listOf(face(bbox = 122f, left = 0.01f, right = 0.02f)),
            2048
        )

        assertEquals(EyeState.UNKNOWN, justBelow.state)
        assertEquals(EyeState.OPEN, atThreshold.state)
    }

    @Test
    fun worstReliableBlinkIsTheReportedMinimum() {
        val evidence = EyeDecision.decide(
            listOf(
                face(bbox = 200f, left = 0.20f, right = 0.30f),
                face(bbox = 200f, left = 0.05f, right = 0.07f)
            ),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.OPEN, evidence.state)
        assertEquals(0.05f, evidence.minEyeBlink!!, 0f)
    }

    @Test
    fun nonFiniteBboxIsTreatedAsUnreliable() {
        val evidence = EyeDecision.decide(
            listOf(FaceObservation(Float.NaN, 200f, 0.01f, 0.01f)),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.UNKNOWN, evidence.state)
        assertEquals(0, evidence.reliableFaceCount)
        assertNull(evidence.minEyeBlink)
    }

    @Test
    fun nonFiniteBlinkIsTreatedAsMissingEvidence() {
        val evidence = EyeDecision.decide(
            listOf(FaceObservation(200f, 200f, Float.NaN, 0.02f)),
            ANALYSIS_LONG_EDGE
        )

        assertEquals(EyeState.PARTIAL, evidence.state)
        assertEquals(1, evidence.reliableFaceCount)
        assertNull(evidence.minEyeBlink)
    }

    @Test
    fun guard1SuppressesSmallEyeDistanceFacesEvenAboveShortSideMinimum() {
        // Mirrors A-set Group 28 (Q158): face bbox passes >= 61 px short side,
        // but eye distance 17.4 px (< 24 px) causes false closed-eye predictions.
        val tinyInterEye = EyeDecision.decide(
            listOf(
                FaceObservation(
                    bboxWidthPx = 71f,
                    bboxHeightPx = 92f,
                    eyeBlinkLeft = 0.474f,
                    eyeBlinkRight = 0.670f,
                    eyeDistancePx = 17.4f
                )
            ),
            ANALYSIS_LONG_EDGE
        )
        assertEquals(EyeState.UNKNOWN, tinyInterEye.state)
        assertEquals(0, tinyInterEye.reliableFaceCount)

        // Foreground open face + background tiny closed face -> photo stays OPEN.
        val mixed = EyeDecision.decide(
            listOf(
                FaceObservation(90f, 100f, 0.10f, 0.12f, eyeDistancePx = 30f),
                FaceObservation(71f, 92f, 0.474f, 0.670f, eyeDistancePx = 22.4f)
            ),
            ANALYSIS_LONG_EDGE
        )
        assertEquals(EyeState.OPEN, mixed.state)
        assertEquals(1, mixed.reliableFaceCount)

        // Exactly at 24 px eye distance @1024 IS reliable and excludes when closed.
        val boundary = EyeDecision.decide(
            listOf(FaceObservation(75f, 90f, 0.40f, 0.55f, eyeDistancePx = 24f)),
            ANALYSIS_LONG_EDGE
        )
        assertEquals(EyeState.CLOSED, boundary.state)

        // Above 1024 long edge (2048 -> 48 px threshold), 47 px stays UNKNOWN while 48 px is CLOSED.
        assertEquals(
            EyeState.UNKNOWN,
            EyeDecision.decide(listOf(FaceObservation(140f, 160f, 0.80f, 0.80f, eyeDistancePx = 47f)), 2048).state
        )
        assertEquals(
            EyeState.CLOSED,
            EyeDecision.decide(listOf(FaceObservation(140f, 160f, 0.80f, 0.80f, eyeDistancePx = 48f)), 2048).state
        )
    }

    private fun face(bbox: Float, left: Float? = null, right: Float? = null) =
        FaceObservation(
            bboxWidthPx = bbox,
            bboxHeightPx = bbox,
            eyeBlinkLeft = left,
            eyeBlinkRight = right
        )

    private companion object {
        /** Phase B production preview long edge (S2 frozen). */
        const val ANALYSIS_LONG_EDGE = AnalysisVersions.ANALYSIS_EDGE
    }
}

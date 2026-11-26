package app.sweepphoto.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-0019 silent eye policy: mixed groups prefer non-closed NIMA; all-closed groups fall back to NIMA. */
class DefectSelectionPolicyTest {

    @Test
    fun closedPhotoWithHighestNimaIsExcludedWhenAnOpenCandidateExists() {
        val choice = DefectSelectionPolicy.recommend(
            listOf(
                candidate("a:1", 9.0, EyeState.CLOSED),
                candidate("a:2", 7.0, EyeState.OPEN),
                candidate("a:3", 8.0, EyeState.UNKNOWN)
            )
        )

        assertEquals("a:3", choice?.mediaKey)
        assertFalse(choice!!.usedNimaFallback)
    }

    @Test
    fun allClosedFallsBackToNimaOnly() {
        val choice = DefectSelectionPolicy.recommend(
            listOf(
                candidate("a:1", 9.0, EyeState.CLOSED),
                candidate("a:2", 8.0, EyeState.CLOSED)
            )
        )

        assertEquals("a:1", choice?.mediaKey)
        assertTrue(choice!!.usedNimaFallback)
    }

    @Test
    fun unknownNoFaceAndPartialAreNeverExcluded() {
        val choice = DefectSelectionPolicy.recommend(
            listOf(
                candidate("a:1", 9.0, EyeState.CLOSED),
                candidate("a:2", 7.0, EyeState.NO_FACE),
                candidate("a:3", 8.0, EyeState.PARTIAL),
                candidate("a:4", 6.0, EyeState.UNKNOWN)
            )
        )

        assertEquals("a:3", choice?.mediaKey)
        assertFalse(choice!!.usedNimaFallback)
    }

    @Test
    fun noValidNimaMeansNoRecommendation() {
        assertNull(
            DefectSelectionPolicy.recommend(
                listOf(
                    candidate("a:1", null, EyeState.OPEN),
                    candidate("a:2", null, EyeState.CLOSED)
                )
            )
        )
    }

    @Test
    fun equalNimaUsesStableMediaKeyTieBreak() {
        val choice = DefectSelectionPolicy.recommend(
            listOf(
                candidate("a:2", 8.0, EyeState.OPEN),
                candidate("a:1", 8.0, EyeState.OPEN)
            )
        )

        assertEquals("a:1", choice?.mediaKey)
    }

    @Test
    fun hardBlurPhotoIsExcludedWhenANonBlurredCandidateExists() {
        val choice = DefectSelectionPolicy.recommend(
            listOf(
                candidate("a:1", 9.0, EyeState.OPEN, BlurState.HARD_BLUR),
                candidate("a:2", 7.0, EyeState.OPEN, BlurState.SHARP)
            )
        )

        assertEquals("a:2", choice?.mediaKey)
        assertFalse(choice!!.usedNimaFallback)
    }

    @Test
    fun closedAndHardBlurPhotosAreBothExcluded() {
        val choice = DefectSelectionPolicy.recommend(
            listOf(
                candidate("a:1", 9.0, EyeState.CLOSED, BlurState.SHARP),
                candidate("a:2", 8.0, EyeState.OPEN, BlurState.HARD_BLUR),
                candidate("a:3", 7.0, EyeState.OPEN, BlurState.UNCERTAIN)
            )
        )

        assertEquals("a:3", choice?.mediaKey)
    }

    @Test
    fun allCandidatesExcludedByBlurFallBackToNima() {
        val choice = DefectSelectionPolicy.recommend(
            listOf(
                candidate("a:1", 9.0, EyeState.OPEN, BlurState.HARD_BLUR),
                candidate("a:2", 8.0, EyeState.OPEN, BlurState.HARD_BLUR)
            )
        )

        assertEquals("a:1", choice?.mediaKey)
        assertTrue(choice!!.usedNimaFallback)
    }

    @Test
    fun uncertainBlurDoesNotExclude() {
        val choice = DefectSelectionPolicy.recommend(
            listOf(
                candidate("a:1", 9.0, EyeState.OPEN, BlurState.UNCERTAIN),
                candidate("a:2", 8.0, EyeState.OPEN, BlurState.SHARP)
            )
        )

        assertEquals("a:1", choice?.mediaKey)
    }

    @Test
    fun recommendationThatIsClosedOnlyFallsBackInsteadOfDisappearing() {
        val choice = DefectSelectionPolicy.recommend(
            listOf(candidate("a:1", 8.0, EyeState.CLOSED))
        )

        assertEquals("a:1", choice?.mediaKey)
        assertTrue(choice!!.usedNimaFallback)
    }

    @Test
    fun sharperPortraitFaceBeatsSlightlyHigherNimaSoftFace() {
        // Mirrors A-set Group 26: Q097 (nima 5.5162, faceRatio 0.979) vs Q096 (nima 5.5262, faceRatio 0.906).
        val choice = DefectSelectionPolicy.recommend(
            listOf(
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:soft_face",
                    nimaMean = 5.5262,
                    eyeState = EyeState.OPEN,
                    blurState = BlurState.SHARP,
                    faceRatio = 0.906f
                ),
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:sharp_face",
                    nimaMean = 5.5162,
                    eyeState = EyeState.OPEN,
                    blurState = BlurState.SHARP,
                    faceRatio = 0.979f
                )
            )
        )

        assertEquals("a:sharp_face", choice?.mediaKey)
        assertFalse(choice!!.usedNimaFallback)
    }

    @Test
    fun alignedLandscapeSharpnessBeatsSlightlyHigherNimaSoftFrameUnlessConfounded() {
        // Mirrors A-set Group 7: reference Q031 (nima 5.5468, fullRatio 1.0) vs Q032 (nima 5.5968, fullRatio 0.577).
        val unconfounded = DefectSelectionPolicy.recommend(
            listOf(
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:soft_landscape",
                    nimaMean = 5.5968,
                    eyeState = EyeState.NO_FACE,
                    blurState = BlurState.UNCERTAIN,
                    fullRatio = 0.577f,
                    confound = false
                ),
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:sharp_landscape",
                    nimaMean = 5.5468,
                    eyeState = EyeState.NO_FACE,
                    blurState = BlurState.SHARP,
                    fullRatio = 1.0f,
                    confound = false
                )
            )
        )
        assertEquals("a:sharp_landscape", unconfounded?.mediaKey)

        // When exposure/contrast confound is true, fullRatio is not penalized.
        val confounded = DefectSelectionPolicy.recommend(
            listOf(
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:confounded",
                    nimaMean = 5.5968,
                    eyeState = EyeState.NO_FACE,
                    blurState = BlurState.UNCERTAIN,
                    fullRatio = 0.577f,
                    confound = true
                ),
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:ref",
                    nimaMean = 5.5468,
                    eyeState = EyeState.NO_FACE,
                    blurState = BlurState.SHARP,
                    fullRatio = 1.0f,
                    confound = false
                )
            )
        )
        assertEquals("a:confounded", confounded?.mediaKey)
    }

    @Test
    fun wideOpenEyesBeatHalfClosedOrMissingFaceOnNearTiedNima() {
        // Mirrors V1-SUP01: 110504 (nima 5.3027, OPEN blink 0.084) vs 110501_1 (nima 5.3474, NO_FACE).
        val openVsNoFace = DefectSelectionPolicy.recommend(
            listOf(
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:no_face",
                    nimaMean = 5.3474,
                    eyeState = EyeState.NO_FACE,
                    blurState = BlurState.SHARP,
                    fullRatio = 0.989f
                ),
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:open_face",
                    nimaMean = 5.3027,
                    eyeState = EyeState.OPEN,
                    blurState = BlurState.SHARP,
                    minEyeBlink = 0.084f,
                    fullRatio = 1.0f
                )
            )
        )
        assertEquals("a:open_face", openVsNoFace?.mediaKey)

        // Half-closed (0.33 >= 0.23) is penalized relative to wide-open (0.03).
        val openVsHalfClosed = DefectSelectionPolicy.recommend(
            listOf(
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:half_closed",
                    nimaMean = 5.10,
                    eyeState = EyeState.OPEN,
                    minEyeBlink = 0.33f
                ),
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:wide_open",
                    nimaMean = 5.02,
                    eyeState = EyeState.OPEN,
                    minEyeBlink = 0.03f
                )
            )
        )
        assertEquals("a:wide_open", openVsHalfClosed?.mediaKey)
    }

    @Test
    fun nonFiniteContinuousSignalsDegradeSafelyToNima() {
        val choice = DefectSelectionPolicy.recommend(
            listOf(
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:1",
                    nimaMean = 6.0,
                    eyeState = EyeState.OPEN,
                    minEyeBlink = Float.NaN,
                    faceRatio = Float.NaN,
                    fullRatio = Float.POSITIVE_INFINITY
                ),
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:2",
                    nimaMean = 5.9,
                    eyeState = EyeState.OPEN,
                    minEyeBlink = 0.05f,
                    faceRatio = 1.0f
                )
            )
        )

        assertEquals("a:1", choice?.mediaKey)
    }

    @Test
    fun nonFiniteNimaIsFilteredAndUnknownBlurFullRatioIsIgnored() {
        val filtered = DefectSelectionPolicy.recommend(
            listOf(
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:nan",
                    nimaMean = Double.NaN,
                    eyeState = EyeState.OPEN
                ),
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:inf",
                    nimaMean = Double.POSITIVE_INFINITY,
                    eyeState = EyeState.OPEN
                ),
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:valid",
                    nimaMean = 5.0,
                    eyeState = EyeState.OPEN
                )
            )
        )
        assertEquals("a:valid", filtered?.mediaKey)

        // BlurState.UNKNOWN with a leaked fullRatio must never be penalized.
        val unknownBlur = DefectSelectionPolicy.recommend(
            listOf(
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:unknown_blur",
                    nimaMean = 5.60,
                    eyeState = EyeState.NO_FACE,
                    blurState = BlurState.UNKNOWN,
                    fullRatio = 0.20f
                ),
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:sharp",
                    nimaMean = 5.55,
                    eyeState = EyeState.NO_FACE,
                    blurState = BlurState.SHARP,
                    fullRatio = 1.0f
                )
            )
        )
        assertEquals("a:unknown_blur", unknownBlur?.mediaKey)
    }

    @Test
    fun guard2PenalizesSevereFullFrameBlurEvenWhenPortraitFaceRatioIsHigh() {
        // Mirrors A-set Group 25: blurry candidate (faceRatio=0.924, fullRatio=0.470 < 0.75) vs sharp reference.
        val unconfounded = DefectSelectionPolicy.recommend(
            listOf(
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:blurry_full",
                    nimaMean = 5.5674,
                    eyeState = EyeState.OPEN,
                    blurState = BlurState.UNCERTAIN,
                    minEyeBlink = 0.02f,
                    faceRatio = 0.924f,
                    fullRatio = 0.470f,
                    confound = false
                ),
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:sharp_ref",
                    nimaMean = 5.4638,
                    eyeState = EyeState.OPEN,
                    blurState = BlurState.SHARP,
                    minEyeBlink = 0.05f,
                    faceRatio = 1.0f,
                    fullRatio = 1.0f,
                    confound = false
                )
            )
        )
        assertEquals("a:sharp_ref", unconfounded?.mediaKey)

        // Guard 2 must NOT fire when confound=true or when fullRatio >= PORTRAIT_FULL_SHARPNESS_KNEE (0.75).
        val confounded = DefectSelectionPolicy.recommend(
            listOf(
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:confounded",
                    nimaMean = 5.5674,
                    eyeState = EyeState.OPEN,
                    blurState = BlurState.UNCERTAIN,
                    minEyeBlink = 0.02f,
                    faceRatio = 0.924f,
                    fullRatio = 0.470f,
                    confound = true
                ),
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:sharp_ref",
                    nimaMean = 5.4638,
                    eyeState = EyeState.OPEN,
                    blurState = BlurState.SHARP,
                    minEyeBlink = 0.05f,
                    faceRatio = 1.0f,
                    fullRatio = 1.0f,
                    confound = false
                )
            )
        )
        assertEquals("a:confounded", confounded?.mediaKey)

        val shallowDof = DefectSelectionPolicy.recommend(
            listOf(
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:shallow_dof",
                    nimaMean = 5.5674,
                    eyeState = EyeState.OPEN,
                    blurState = BlurState.SHARP,
                    minEyeBlink = 0.02f,
                    faceRatio = 0.98f,
                    fullRatio = 0.78f,
                    confound = false
                ),
                DefectSelectionPolicy.RecommendationCandidate(
                    mediaKey = "a:sharp_ref",
                    nimaMean = 5.4638,
                    eyeState = EyeState.OPEN,
                    blurState = BlurState.SHARP,
                    minEyeBlink = 0.05f,
                    faceRatio = 1.0f,
                    fullRatio = 1.0f,
                    confound = false
                )
            )
        )
        assertEquals("a:shallow_dof", shallowDof?.mediaKey)
    }

    private fun candidate(
        mediaKey: String,
        nimaMean: Double?,
        eyeState: EyeState,
        blurState: BlurState = BlurState.UNKNOWN
    ) = DefectSelectionPolicy.RecommendationCandidate(mediaKey, nimaMean, eyeState, blurState)
}

package app.sweepphoto.analysis

/**
 * Silent defect-exclusion and intra-group relative multi-signal recommendation policy
 * (ADR-0011/ADR-0019/ADR-0020/ADR-0021/ADR-0025).
 *
 * Semantics:
 * - [RecommendationCandidate.eyeState] CLOSED and [RecommendationCandidate.blurState] HARD_BLUR are
 *   excluded only when at least one non-excluded candidate exists;
 * - mixed/non-excluded group: highest [relativeScore] wins (combining NIMA with relative face/full
 *   sharpness deficit penalties and reliable eye-openness adjustments); ties break by raw NIMA mean
 *   descending, then stable media key;
 * - all-excluded group: fall back to NIMA-only and take the highest NIMA among all candidates;
 * - unknown / no-face / partial / missing / non-finite continuous signals receive zero adjustment;
 * - no valid NIMA means no recommendation.
 *
 * This object deliberately contains no UI or persistence logic. "Auto-pick" continues to select
 * every deletable photo except the recommended one, including reliable-closed photos.
 */
object DefectSelectionPolicy {
    data class RecommendationCandidate(
        val mediaKey: String,
        val nimaMean: Double?,
        val eyeState: EyeState,
        val blurState: BlurState = BlurState.UNKNOWN,
        val minEyeBlink: Float? = null,
        val faceRatio: Float? = null,
        val fullRatio: Float? = null,
        val confound: Boolean = false
    )

    data class Recommendation(
        val mediaKey: String,
        /** True when every NIMA-valid photo was excluded and NIMA-only fallback was used. */
        val usedNimaFallback: Boolean
    )

    /**
     * Intra-group composite ranking score (ADR-0025). Degrades to [RecommendationCandidate.nimaMean]
     * when continuous Phase B signals are absent, non-finite, or confounded.
     */
    fun relativeScore(candidate: RecommendationCandidate): Double {
        val nima = candidate.nimaMean?.takeIf { it.isFinite() } ?: return Double.NEGATIVE_INFINITY
        var score = nima
        val faceRatio = candidate.faceRatio?.takeIf { it.isFinite() }
        val fullRatio = candidate.fullRatio?.takeIf { it.isFinite() }
        if (faceRatio != null) {
            val faceDeficit = 1.0 - faceRatio.toDouble().coerceIn(0.0, 1.0)
            val facePenalty = DefectRules.FACE_SHARPNESS_WEIGHT * faceDeficit
            val severeFullPenalty = if (
                candidate.blurState != BlurState.UNKNOWN &&
                fullRatio != null &&
                !candidate.confound &&
                fullRatio < DefectRules.PORTRAIT_FULL_SHARPNESS_KNEE
            ) {
                val fullDeficit = 1.0 - fullRatio.toDouble().coerceIn(0.0, 1.0)
                DefectRules.FULL_SHARPNESS_WEIGHT * fullDeficit
            } else {
                0.0
            }
            score -= maxOf(facePenalty, severeFullPenalty)
        } else if (
            candidate.blurState != BlurState.UNKNOWN &&
            fullRatio != null &&
            !candidate.confound &&
            fullRatio < DefectRules.FULL_SHARPNESS_KNEE
        ) {
            val deficit = 1.0 - fullRatio.toDouble().coerceIn(0.0, 1.0)
            score -= DefectRules.FULL_SHARPNESS_WEIGHT * deficit
        }

        val minBlink = candidate.minEyeBlink?.takeIf { it.isFinite() }
        if (candidate.eyeState == EyeState.OPEN && minBlink != null) {
            val halfThreshold = DefectRules.EYE_HALF_CLOSED_THRESHOLD.toDouble()
            val blink = minBlink.toDouble().coerceIn(0.0, 1.0)
            if (blink < halfThreshold) {
                score += DefectRules.EYE_OPEN_BONUS_MAX * ((halfThreshold - blink) / halfThreshold)
            } else {
                score -= DefectRules.EYE_HALF_CLOSED_WEIGHT * (blink - halfThreshold)
            }
        }
        return score
    }

    fun recommend(candidates: List<RecommendationCandidate>): Recommendation? {
        val scored = candidates.filter { it.nimaMean != null && it.nimaMean.isFinite() }
        if (scored.isEmpty()) return null
        val nonClosed = scored.filter {
            it.eyeState != EyeState.CLOSED && it.blurState != BlurState.HARD_BLUR
        }
        if (nonClosed.isEmpty()) {
            val fallbackWinner = scored.sortedWith(
                compareByDescending<RecommendationCandidate> { it.nimaMean }
                    .thenBy { it.mediaKey }
            ).first()
            return Recommendation(fallbackWinner.mediaKey, usedNimaFallback = true)
        }
        val winner = nonClosed.sortedWith(
            compareByDescending<RecommendationCandidate> { relativeScore(it) }
                .thenByDescending { it.nimaMean }
                .thenBy { it.mediaKey }
        ).first()
        return Recommendation(winner.mediaKey, usedNimaFallback = false)
    }
}

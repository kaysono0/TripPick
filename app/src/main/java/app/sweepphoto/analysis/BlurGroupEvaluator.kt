package app.sweepphoto.analysis

import kotlin.math.abs

/**
 * Pure group-level S4 blur decisions (ADR-0020), extracted from [BlurCheckPipeline] so the combined
 * Phase B runner (S4-2c-2) can reuse the exact same rules after one shared measurement pass.
 *
 * Input is the per-photo [BlurEvaluator.Raw] measurements of one 2–24-photo group; a missing entry
 * means the measurement failed and becomes UNKNOWN. No decoding/MediaPipe here, so the decision
 * contract stays JVM-testable.
 */
class BlurGroupEvaluator {

    data class Outcome(
        /** Keyed by [PhotoRef.mediaKey]; every photo of the group gets one entry. */
        val evidenceByMediaKey: Map<String, BlurEvidence>,
        /** Internal JSON summary for `similar_groups.qualitySummary`. */
        val summary: String
    )

    /** Caller must guarantee [BlurRules.appliesToGroup] for [group]. */
    fun evaluate(group: DefectCheckGroup, rawByKey: Map<String, BlurEvaluator.Raw>): Outcome {
        val orderedRaws = group.photos.mapNotNull { rawByKey[it.mediaKey] }
        val origCands = orderedRaws.filter {
            it.faceSharpnessSource == FaceSharpnessSource.ORIG_CROP && it.faceSharpness != null
        }
        val previewCands = orderedRaws.filter {
            it.faceSharpnessSource == FaceSharpnessSource.PREVIEW_1024 && it.faceSharpness != null
        }
        // Require MIN_PORTRAIT_MEMBERS (2) compatible faces in multi-member groups so a single
        // detected face among landscape frames falls back to patchSharpness landscape comparison.
        // When only 1 member decoded cleanly (sibling decode/measure failure), keep it SHARP.
        val requiredPortraitMembers = if (orderedRaws.size == 1) 1 else BlurRules.MIN_PORTRAIT_MEMBERS
        val (chosenSource, reference) = when {
            origCands.size >= requiredPortraitMembers ->
                FaceSharpnessSource.ORIG_CROP to origCands.maxByOrNull { it.faceSharpness!! }
            previewCands.size >= requiredPortraitMembers ->
                FaceSharpnessSource.PREVIEW_1024 to previewCands.maxByOrNull { it.faceSharpness!! }
            else -> FaceSharpnessSource.NONE to null
        }
        // Fewer than MIN_PORTRAIT_MEMBERS with a compatible face source -> landscape/object path.
        // Reference = highest texture-filtered 8×8 p90 patch sharpness (ADR-0026).
        val landscapeReference = if (reference == null &&
            orderedRaws.isNotEmpty() &&
            orderedRaws.all { it.previewGray != null }
        ) {
            orderedRaws.maxByOrNull { it.patchSharpness }?.takeIf { it.patchSharpness > 0.0 }
        } else {
            null
        }
        val evidenceByMediaKey = LinkedHashMap<String, BlurEvidence>()
        var hard = 0
        var unknown = 0
        for (photo in group.photos) {
            val candidate = rawByKey[photo.mediaKey]
            val evidence = when {
                candidate == null -> BlurEvidence(state = BlurState.UNKNOWN)
                reference != null -> {
                    if (candidate === reference) {
                        BlurEvidence(state = BlurState.SHARP, faceRatio = 1f, fullRatio = 1f)
                    } else if (!isScaleCompatible(candidate, reference, chosenSource)) {
                        // Members without the matching face source or failing scale guard fall back
                        // to aligned landscape fullRatio against the portrait reference.
                        decideLandscape(candidate, reference)
                    } else {
                        decidePortrait(candidate, reference)
                    }
                }
                landscapeReference != null -> {
                    if (candidate === landscapeReference) {
                        BlurEvidence(state = BlurState.SHARP, fullRatio = 1f)
                    } else {
                        decideLandscape(candidate, landscapeReference)
                    }
                }
                else -> BlurEvidence(state = BlurState.UNKNOWN)
            }
            evidenceByMediaKey[photo.mediaKey] = evidence
            when (evidence.state) {
                BlurState.HARD_BLUR -> hard++
                BlurState.UNKNOWN -> unknown++
                BlurState.SHARP, BlurState.UNCERTAIN -> Unit
            }
        }
        return Outcome(
            evidenceByMediaKey = evidenceByMediaKey,
            summary = DefectCodec.encodeBlurGroupSummary(
                ruleVersion = DefectRules.RULE_VERSION,
                checked = group.photos.size,
                hard = hard,
                unknown = unknown
            )
        )
    }

    private fun isScaleCompatible(
        candidate: BlurEvaluator.Raw,
        reference: BlurEvaluator.Raw,
        requiredSource: FaceSharpnessSource
    ): Boolean {
        if (candidate.faceSharpnessSource != requiredSource || candidate.faceSharpness == null) {
            return false
        }
        val cEd = candidate.faceEyeDistancePx
        val rEd = reference.faceEyeDistancePx
        val maxEd = maxOf(cEd, rEd)
        if (!cEd.isFinite() || !rEd.isFinite() || maxEd <= 0.0) return false
        return minOf(cEd, rEd) / maxEd >= BlurRules.PORTRAIT_SCALE_GUARD_MIN
    }

    /**
     * Relative portrait comparison. The face ratio is the primary signal; the whole-frame
     * Laplacian ratio is translation-aligned on the 256px preview and feeds both borderline checks
     * and Guard 2 severe blur penalties. `HARD_BLUR` stays frozen to `@1024 >= 60 px` faces.
     */
    private fun decidePortrait(candidate: BlurEvaluator.Raw, reference: BlurEvaluator.Raw): BlurEvidence {
        val faceRatio = finiteRatio(candidate.faceSharpness!!, reference.faceSharpness!!)
            ?: return BlurEvidence(state = BlurState.UNKNOWN)
        val aligned = alignPreview(candidate, reference)
        val fullRatio = aligned?.fullRatio?.toFloat() ?: finiteRatio(
            candidate.fullLaplacianVariance,
            reference.fullLaplacianVariance
        )
        val contrastRatio = finiteRatio(candidate.lumaStdDev, reference.lumaStdDev)
        val confound = abs(candidate.meanLuma - reference.meanLuma) > BlurRules.LUMA_DIFF_MAX ||
            contrastRatio == null ||
            contrastRatio < BlurRules.CONTRAST_RATIO_MIN ||
            contrastRatio > BlurRules.CONTRAST_RATIO_MAX
        return BlurDecision.decide(
            BlurDecision.Measurement(
                faceRatio = faceRatio,
                fullRatio = fullRatio,
                aligned = true,
                confound = confound,
                hasReliableFace = true,
                allowHardBlur = candidate.hardBlurFaceEligible && reference.hardBlurFaceEligible
            )
        )
    }

    /** Landscape/object path: translation-aligned whole-frame ratio, no face metric. */
    private fun decideLandscape(
        candidate: BlurEvaluator.Raw,
        reference: BlurEvaluator.Raw
    ): BlurEvidence {
        val aligned = alignPreview(candidate, reference)
            ?: return BlurEvidence(state = BlurState.UNKNOWN)
        val contrastRatio = finiteRatio(candidate.lumaStdDev, reference.lumaStdDev)
        val confound = abs(candidate.meanLuma - reference.meanLuma) > BlurRules.LUMA_DIFF_MAX ||
            contrastRatio == null ||
            contrastRatio < BlurRules.CONTRAST_RATIO_MIN ||
            contrastRatio > BlurRules.CONTRAST_RATIO_MAX
        return BlurDecision.decide(
            BlurDecision.Measurement(
                faceRatio = null,
                fullRatio = aligned.fullRatio.toFloat(),
                aligned = true,
                confound = confound,
                hasReliableFace = false
            )
        )
    }

    private fun alignPreview(
        candidate: BlurEvaluator.Raw,
        reference: BlurEvaluator.Raw
    ): BlurAlignment.Result? {
        val candidateGray = candidate.previewGray ?: return null
        val referenceGray = reference.previewGray ?: return null
        return BlurAlignment.alignAndRatio(
            refGray = referenceGray,
            refWidth = reference.previewWidth,
            refHeight = reference.previewHeight,
            candidateGray = candidateGray,
            candidateWidth = candidate.previewWidth,
            candidateHeight = candidate.previewHeight
        )
    }

    /** Null when the denominator cannot produce a finite ratio (zero/NaN/infinite). */
    private fun finiteRatio(numerator: Double, denominator: Double): Float? {
        if (denominator <= 0.0) return null
        return (numerator / denominator).takeIf { it.isFinite() }?.toFloat()
    }
}

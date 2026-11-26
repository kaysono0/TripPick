package app.sweepphoto.analysis

/**
 * Media keys of all photos that belong to a group inside the frozen 2–24 blur scope. Only these
 * photos need the (more expensive) blur pixel metrics; the eye evidence is still checked for every
 * multi-photo group member.
 */
internal fun defectBlurScopeMediaKeys(groups: List<DefectCheckGroup>): Set<String> {
    val keys = HashSet<String>()
    for (group in groups) {
        if (BlurRules.appliesToGroup(group.photos.size)) {
            group.photos.mapTo(keys) { it.mediaKey }
        }
    }
    return keys
}

/**
 * Shared decision/persistence assembly for the Phase B runners (S4-2c / S4-2c-2).
 *
 * Turns the per-photo measurements into the unchanged ADR-0019/ADR-0020 output:
 * - eye evidence for every photo of every group + one internal eye summary per group;
 * - blur evidence for groups inside the 2–24 range + one internal blur summary per group;
 * - missing/failed measurements stay UNKNOWN and never exclude a photo.
 *
 * Both the sequential [CompositeDefectCheckRunner] and the overlapped
 * [PipelinedDefectCheckRunner] use this object, so the two execution strategies cannot drift apart.
 */
internal object DefectEvidenceAssembler {

    fun assemble(
        groups: List<DefectCheckGroup>,
        measuredByMediaKey: Map<String, PhotoDefectMeasurement?>,
        blurGroupEvaluator: BlurGroupEvaluator
    ): DefectCheckResult {
        // Eye evidence + per-group summary: same contract as DefectCheckPipeline.
        val eyeByMediaKey = LinkedHashMap<String, EyeEvidence>()
        val groupSummaryByGroupId = LinkedHashMap<String, String>()
        for (group in groups) {
            var closed = 0
            var unknown = 0
            for (photo in group.photos) {
                val evidence = measuredByMediaKey[photo.mediaKey]?.eye
                    ?: EyeEvidence(state = EyeState.UNKNOWN)
                eyeByMediaKey[photo.mediaKey] = evidence
                when (evidence.state) {
                    EyeState.CLOSED -> closed++
                    EyeState.OPEN -> Unit
                    EyeState.UNKNOWN, EyeState.NO_FACE, EyeState.PARTIAL -> unknown++
                }
            }
            groupSummaryByGroupId[group.groupId] = DefectCodec.encodeGroupSummary(
                ruleVersion = DefectRules.RULE_VERSION,
                checked = group.photos.size,
                closed = closed,
                unknown = unknown
            )
        }

        // Blur evidence only for groups inside the frozen 2–24 group range; failed measurements are
        // simply absent from the raw map and the group evaluator turns them into UNKNOWN.
        val blurByMediaKey = LinkedHashMap<String, BlurEvidence>()
        val blurGroupSummaryByGroupId = LinkedHashMap<String, String>()
        for (group in groups) {
            if (!BlurRules.appliesToGroup(group.photos.size)) continue
            val rawByKey = LinkedHashMap<String, BlurEvaluator.Raw>()
            for (photo in group.photos) {
                measuredByMediaKey[photo.mediaKey]?.blur?.let { rawByKey[photo.mediaKey] = it }
            }
            val outcome = blurGroupEvaluator.evaluate(group, rawByKey)
            blurByMediaKey.putAll(outcome.evidenceByMediaKey)
            blurGroupSummaryByGroupId[group.groupId] = outcome.summary
        }

        return DefectCheckResult(
            eyeByMediaKey = eyeByMediaKey,
            blurByMediaKey = blurByMediaKey,
            groupSummaryByGroupId = groupSummaryByGroupId,
            blurGroupSummaryByGroupId = blurGroupSummaryByGroupId
        )
    }
}

package app.sweepphoto.data.workspace

import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.analysis.BlurEvidence
import app.sweepphoto.analysis.BlurState
import app.sweepphoto.analysis.DefectRules
import app.sweepphoto.analysis.EyeEvidence
import app.sweepphoto.analysis.EyeState
import app.sweepphoto.analysis.SimilarGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ADR-0019 S3b: persisted group rows must take the silent eye recommendation policy into account and
 * record whether Phase B actually ran (`defectRuleVersion` / `qualitySummary`), while the pre-S3
 * default (no checker) keeps exactly the old NIMA-only recommendation.
 *
 * Pure JVM coverage of [buildWorkspaceGroupRows]; the Room/controller path is covered by the
 * instrumented WorkspaceDefectIntegrationTest (run on the P60 by QA/Lead).
 */
class WorkspaceGroupRowsTest {

    @Test
    fun mixedGroupRecommendsNonClosedPhotoEvenWhenClosedHasHigherNima() {
        val rows = build(
            records = listOf(record("g:1", 1, 2)),
            analysed = analysed(1L to 9.0, 2L to 8.0),
            eyes = eyes(1L to EyeState.CLOSED, 2L to EyeState.OPEN),
            summaries = mapOf("g:1" to GROUP_SUMMARY),
            checked = true
        )

        val group = rows.first.single()
        assertEquals(2L, group.recommendedMediaId)
        assertEquals(WorkspaceFixtures.VOLUME, group.recommendedVolumeName)
        assertEquals(8.0f, group.confidence)
        assertEquals(AnalysisVersions.ANALYSIS_VERSION, group.algorithmVersion)
        assertEquals(DefectRules.RULE_VERSION, group.defectRuleVersion)
        assertEquals(GROUP_SUMMARY, group.qualitySummary)
        assertEquals(CREATED_AT_MS, group.createdAtMs)
        // The closed photo is still persisted as a member: auto-pick may mark it for deletion.
        assertEquals(listOf(1L, 2L), rows.second.map { it.mediaId })
    }

    @Test
    fun allClosedGroupFallsBackToHighestNima() {
        val rows = build(
            records = listOf(record("g:1", 1, 2)),
            analysed = analysed(1L to 6.0, 2L to 7.0),
            eyes = eyes(1L to EyeState.CLOSED, 2L to EyeState.CLOSED),
            summaries = mapOf("g:1" to GROUP_SUMMARY),
            checked = true
        )

        val group = rows.first.single()
        assertEquals(2L, group.recommendedMediaId)
        assertEquals(7.0f, group.confidence)
        assertEquals(DefectRules.RULE_VERSION, group.defectRuleVersion)
    }

    @Test
    fun unknownNoFaceAndPartialAreNeverExcluded() {
        val rows = build(
            records = listOf(record("g:1", 1, 2, 3, 4)),
            analysed = analysed(1L to 9.0, 2L to 8.2, 3L to 8.5, 4L to 8.0),
            eyes = eyes(
                1L to EyeState.CLOSED,
                2L to EyeState.NO_FACE,
                3L to EyeState.PARTIAL,
                4L to EyeState.UNKNOWN
            ),
            summaries = mapOf("g:1" to GROUP_SUMMARY),
            checked = true
        )

        // Highest NIMA among the non-closed candidates, exactly like an all-open group.
        assertEquals(3L, rows.first.single().recommendedMediaId)
    }

    @Test
    fun missingEyeEvidenceIsUnknownAndNeverExcluded() {
        val rows = build(
            records = listOf(record("g:1", 1, 2)),
            analysed = analysed(1L to 9.0, 2L to 8.0),
            // Photo 1 has no evidence entry (contract says missing = UNKNOWN), photo 2 is closed.
            eyes = eyes(2L to EyeState.CLOSED),
            summaries = mapOf("g:1" to GROUP_SUMMARY),
            checked = true
        )

        assertEquals(1L, rows.first.single().recommendedMediaId)
    }

    @Test
    fun mixedGroupRecommendsNonBlurredPhotoEvenWhenBlurredHasHigherNima() {
        val rows = build(
            records = listOf(record("g:1", 1, 2)),
            analysed = analysed(1L to 9.0, 2L to 8.0),
            blurs = blurs(1L to BlurState.HARD_BLUR, 2L to BlurState.SHARP),
            summaries = mapOf("g:1" to GROUP_SUMMARY),
            checked = true
        )

        assertEquals(2L, rows.first.single().recommendedMediaId)
    }

    @Test
    fun allBlurredGroupFallsBackToHighestNima() {
        val rows = build(
            records = listOf(record("g:1", 1, 2)),
            analysed = analysed(1L to 6.0, 2L to 7.0),
            blurs = blurs(1L to BlurState.HARD_BLUR, 2L to BlurState.HARD_BLUR),
            summaries = mapOf("g:1" to GROUP_SUMMARY),
            checked = true
        )

        assertEquals(2L, rows.first.single().recommendedMediaId)
    }

    @Test
    fun uncertainBlurDoesNotExclude() {
        val rows = build(
            records = listOf(record("g:1", 1, 2)),
            analysed = analysed(1L to 9.0, 2L to 8.0),
            blurs = blurs(1L to BlurState.UNCERTAIN, 2L to BlurState.SHARP),
            summaries = mapOf("g:1" to GROUP_SUMMARY),
            checked = true
        )

        assertEquals(1L, rows.first.single().recommendedMediaId)
    }

    @Test
    fun noValidNimaMeansNoRecommendationButTheCheckIsStillRecorded() {
        val rows = build(
            records = listOf(record("g:1", 1, 2)),
            analysed = analysed(1L to null, 2L to null),
            eyes = eyes(1L to EyeState.OPEN, 2L to EyeState.OPEN),
            summaries = mapOf("g:1" to GROUP_SUMMARY),
            checked = true
        )

        val group = rows.first.single()
        assertNull(group.recommendedVolumeName)
        assertNull(group.recommendedMediaId)
        assertNull(group.confidence)
        assertEquals(DefectRules.RULE_VERSION, group.defectRuleVersion)
        assertEquals(GROUP_SUMMARY, group.qualitySummary)
    }

    @Test
    fun uncheckedRunKeepsNimaOnlyAndZeroDefectVersion() {
        val rows = build(
            records = listOf(record("g:1", 1, 2)),
            analysed = analysed(1L to 6.0, 2L to 7.0)
        )

        val group = rows.first.single()
        assertEquals(2L, group.recommendedMediaId)
        assertEquals(7.0f, group.confidence)
        assertEquals(0, group.defectRuleVersion)
        assertNull(group.qualitySummary)
    }

    @Test
    fun singlePhotoGroupHasNoRecommendationOrDefectColumns() {
        val rows = build(
            records = listOf(record("g:1", 1)),
            analysed = analysed(1L to 8.0),
            eyes = eyes(1L to EyeState.CLOSED),
            summaries = mapOf("g:1" to GROUP_SUMMARY),
            checked = true
        )

        val group = rows.first.single()
        assertNull(group.recommendedVolumeName)
        assertNull(group.recommendedMediaId)
        assertNull(group.confidence)
        assertEquals(0, group.defectRuleVersion)
        assertNull(group.qualitySummary)
    }

    @Test
    fun equalNimaTieBreaksByStableMediaKey() {
        val rows = build(
            records = listOf(record("g:1", 2, 1)),
            analysed = analysed(1L to 7.0, 2L to 7.0),
            eyes = eyes(1L to EyeState.OPEN, 2L to EyeState.OPEN),
            summaries = mapOf("g:1" to GROUP_SUMMARY),
            checked = true
        )

        assertEquals(1L, rows.first.single().recommendedMediaId)
    }

    @Test
    fun qualitySummaryAndRuleVersionArePersistedPerCheckedGroup() {
        val rows = build(
            records = listOf(record("g:1", 1, 2), record("g:2", 3, 4)),
            analysed = analysed(1L to 7.0, 2L to 6.0, 3L to 7.0, 4L to 6.0),
            eyes = eyes(
                1L to EyeState.OPEN,
                2L to EyeState.CLOSED,
                3L to EyeState.CLOSED,
                4L to EyeState.OPEN
            ),
            summaries = mapOf("g:1" to "summary-1", "g:2" to "summary-2"),
            checked = true
        )

        val byId = rows.first.associateBy { it.groupId }
        assertEquals("summary-1", byId.getValue("g:1").qualitySummary)
        assertEquals("summary-2", byId.getValue("g:2").qualitySummary)
        assertEquals(DefectRules.RULE_VERSION, byId.getValue("g:1").defectRuleVersion)
        // g:1 = photo 1 open 7.0 vs photo 2 closed 6.0; g:2 = photo 3 closed 7.0 vs photo 4 open 6.0.
        assertEquals(1L, byId.getValue("g:1").recommendedMediaId)
        assertEquals(4L, byId.getValue("g:2").recommendedMediaId)
    }

    @Test
    fun relativeBlurAndEyeSignalsPropagateToGroupRecommendation() {
        val rows = build(
            records = listOf(record("g:1", 1, 2)),
            analysed = analysed(1L to 5.5968, 2L to 5.5468),
            eyes = mapOf(
                mediaKey(1L) to EyeEvidence(state = EyeState.NO_FACE),
                mediaKey(2L) to EyeEvidence(state = EyeState.OPEN, minEyeBlink = 0.05f)
            ),
            blurs = mapOf(
                mediaKey(1L) to BlurEvidence(
                    state = BlurState.UNCERTAIN,
                    fullRatio = 0.577f,
                    confound = false
                ),
                mediaKey(2L) to BlurEvidence(
                    state = BlurState.SHARP,
                    fullRatio = 1.0f,
                    confound = false
                )
            ),
            summaries = mapOf("g:1" to GROUP_SUMMARY),
            checked = true
        )

        val group = rows.first.single()
        assertEquals(2L, group.recommendedMediaId)
        assertEquals(5.5468f, group.confidence!!, 1e-4f)
    }

    // ---------------------------------------------------------------- helpers

    private fun build(
        records: List<SimilarGroup>,
        analysed: Map<String, AnalysedPhoto>,
        eyes: Map<String, EyeEvidence> = emptyMap(),
        blurs: Map<String, BlurEvidence> = emptyMap(),
        summaries: Map<String, String> = emptyMap(),
        checked: Boolean = false
    ): Pair<List<app.sweepphoto.data.db.SimilarGroupEntity>, List<app.sweepphoto.data.db.SimilarGroupMemberEntity>> =
        buildWorkspaceGroupRows(
            scopeKey = SCOPE,
            groupRecords = records,
            analysed = analysed,
            itemsByKey = records.asSequence()
                .flatMap { it.photoKeys.asSequence() }
                .distinct()
                .associateWith { mediaKey ->
                    WorkspaceFixtures.item(mediaKey.substringAfter(':').toLong())
                },
            createdAtMs = CREATED_AT_MS,
            eyeByMediaKey = eyes,
            blurByMediaKey = blurs,
            groupSummaryByGroupId = summaries,
            defectChecked = checked
        )

    private fun record(groupId: String, vararg mediaIds: Long) =
        SimilarGroup(groupId = groupId, photoKeys = mediaIds.map(::mediaKey))

    private fun analysed(vararg rows: Pair<Long, Double?>): Map<String, AnalysedPhoto> =
        rows.associate { (mediaId, nimaMean) ->
            mediaKey(mediaId) to AnalysedPhoto(embedding = FloatArray(0), nimaMean = nimaMean)
        }

    private fun eyes(vararg rows: Pair<Long, EyeState>): Map<String, EyeEvidence> =
        rows.associate { (mediaId, state) -> mediaKey(mediaId) to EyeEvidence(state = state) }

    private fun blurs(vararg rows: Pair<Long, BlurState>): Map<String, BlurEvidence> =
        rows.associate { (mediaId, state) -> mediaKey(mediaId) to BlurEvidence(state = state) }

    private fun mediaKey(mediaId: Long): String = "${WorkspaceFixtures.VOLUME}:$mediaId"

    private companion object {
        const val SCOPE = "scope"
        const val CREATED_AT_MS = 42L
        const val GROUP_SUMMARY = """{"schema":1,"ruleVersion":1,"checked":2,"closed":1,"unknown":0}"""
    }
}

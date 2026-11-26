package app.sweepphoto.data.workspace

import app.sweepphoto.BuildConfig
import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.analysis.BlurEvidence
import app.sweepphoto.analysis.BlurState
import app.sweepphoto.analysis.DefectCodec
import app.sweepphoto.analysis.DefectRules
import app.sweepphoto.analysis.ExposureEvidence
import app.sweepphoto.analysis.EyeEvidence
import app.sweepphoto.analysis.EyeState
import app.sweepphoto.analysis.SimilarGroup
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoFeatureEntity
import app.sweepphoto.data.db.SimilarGroupEntity
import app.sweepphoto.data.db.SimilarGroupMemberEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalysisCachePolicyTest {

    @Test
    fun debugBuildDisablesAnalysisCachePersistenceByDefault() {
        assertTrue(BuildConfig.DEBUG)
        assertFalse(BuildConfig.PERSIST_ANALYSIS_CACHE)
    }

    @Test
    fun defectCodecEnvelopeHelpersDecodeEyeSignalsAcrossFormats() {
        val eye = EyeEvidence(
            state = EyeState.OPEN,
            ruleVersion = DefectRules.RULE_VERSION,
            faceCount = 1,
            reliableFaceCount = 1,
            minEyeBlink = 0.08f
        )
        val blur = BlurEvidence(state = BlurState.SHARP, ruleVersion = DefectRules.RULE_VERSION)
        val combined = DefectCodec.encodePhotoSignals(eye, blur)
        val exposure = DefectCodec.encodeExposureSignals(ExposureEvidence(0.1f, 0.1f, 0.5f, DefectRules.RULE_VERSION))
        val merged = DefectCodec.mergeExposure(exposure, combined)
        val legacyFlat = DefectCodec.encodeEye(eye)
        val staleVersion = DefectCodec.encodePhotoSignals(
            eye.copy(ruleVersion = DefectRules.RULE_VERSION - 1),
            blur
        )

        assertEquals(eye, DefectCodec.decodeEyeFromSignals(combined))
        assertEquals(eye, DefectCodec.decodeEyeFromSignals(merged))
        assertEquals(eye, DefectCodec.decodeEyeFromSignals(legacyFlat))
        assertTrue(DefectCodec.hasEyeRuleVersion(combined, DefectRules.RULE_VERSION))
        assertTrue(DefectCodec.hasEyeRuleVersion(merged, DefectRules.RULE_VERSION))
        assertTrue(DefectCodec.hasEyeRuleVersion(legacyFlat, DefectRules.RULE_VERSION))

        assertNull(DefectCodec.decodeEyeFromSignals(exposure))
        assertNull(DefectCodec.decodeEyeFromSignals(null))
        assertNull(DefectCodec.decodeEyeFromSignals("not-json"))
        assertFalse(DefectCodec.hasEyeRuleVersion(exposure, DefectRules.RULE_VERSION))
        assertFalse(DefectCodec.hasEyeRuleVersion(staleVersion, DefectRules.RULE_VERSION))
    }

    @Test
    fun canReuseScopeGroupsEnforcesAllExactMatchInvariants() {
        val photos = listOf(item(1), item(2), item(3))
        val groups = listOf(multiGroup("g1", 2L), singleGroup("s3"))
        val members = listOf(member("g1", 1, 0), member("g1", 2, 1), member("s3", 3, 0))
        val features = photos.associate { item ->
            item.mediaKey to validFeature(item, DefectCodec.encodePhotoSignals(openEye(), null))
        }

        assertTrue(reuse(photos, groups, members, features))

        // Photo added in scope -> member keys != photo keys.
        assertFalse(reuse(photos + item(4), groups, members, features + (item(4).mediaKey to validFeature(item(4)))))

        // Photo deleted from scope -> cached member keys exceed current photos.
        assertFalse(reuse(photos.take(2), groups, members, features))

        // Photo sourceRevision changed -> cached feature revision is stale.
        val edited = item(1).copy(generationModified = "gen-1-edited")
        assertFalse(reuse(listOf(edited, item(2), item(3)), groups, members, features))

        // Feature missing or FAILED.
        assertFalse(reuse(photos, groups, members, features - item(2).mediaKey))
        val failedFeatures = features.toMutableMap().apply {
            this[item(2).mediaKey] = features.getValue(item(2).mediaKey).copy(status = WorkspaceRepository.STATUS_FAILED)
        }
        assertFalse(reuse(photos, groups, members, failedFeatures))

        // Missing or stale eye rule version when defect checks are required.
        val missingEyeFeatures = features.toMutableMap().apply {
            this[item(1).mediaKey] = features.getValue(item(1).mediaKey).copy(qualitySignals = null)
        }
        assertFalse(reuse(photos, groups, members, missingEyeFeatures))
        assertTrue(reuse(photos, groups, members, missingEyeFeatures, requireDefectCheck = false))

        // Group defectRuleVersion == 0 or stale (4 vs 5).
        assertFalse(reuse(photos, listOf(multiGroup("g1", 2L, defectRuleVersion = 0), singleGroup("s3")), members, features))
        assertFalse(reuse(photos, listOf(multiGroup("g1", 2L, defectRuleVersion = DefectRules.RULE_VERSION - 1), singleGroup("s3")), members, features))

        // algorithmVersion or GROUP_REVISION mismatch.
        assertFalse(reuse(photos, listOf(multiGroup("g1", 2L, algorithmVersion = AnalysisVersions.ANALYSIS_VERSION - 1), singleGroup("s3")), members, features))
        assertFalse(reuse(photos, listOf(multiGroup("g1", 2L, revision = 99), singleGroup("s3")), members, features))

        // Overlapping scope stole one shared groupId -> scope query omits it -> member sets diverge.
        assertFalse(reuse(photos, listOf(singleGroup("s3")), members.filter { it.groupId == "s3" }, features))

        // Feature analyzed more recently than the cached group's createdAtMs (e.g. edited in
        // another overlapping scope) must invalidate both multi-photo and single-photo Tier 1 reuse.
        val newerMultiFeatures = features.toMutableMap().apply {
            this[item(1).mediaKey] = features.getValue(item(1).mediaKey).copy(analyzedAtMs = 101L)
        }
        assertFalse(reuse(photos, groups, members, newerMultiFeatures))
        val newerSingleFeatures = features.toMutableMap().apply {
            this[item(3).mediaKey] = features.getValue(item(3).mediaKey).copy(analyzedAtMs = 101L)
        }
        assertFalse(reuse(photos, groups, members, newerSingleFeatures))

        // Recommended member missing from group.
        assertFalse(reuse(photos, listOf(multiGroup("g1", 999L), singleGroup("s3")), members, features))
    }

    @Test
    fun selectReusableMultiGroupsIsolatesModifiedGroupsAndPreservesRecommendations() {
        val g12Id = "g:$VOLUME:1,$VOLUME:2"
        val g34Id = "g:$VOLUME:3,$VOLUME:4"
        val g56Id = "g:$VOLUME:5,$VOLUME:6"
        val p1 = item(1)
        val p2 = item(2)
        val p3 = item(3)
        val p4 = item(4)
        val p5 = item(5)
        val p6 = item(6)

        val records = listOf(
            SimilarGroup(g12Id, listOf(p1.mediaKey, p2.mediaKey)),
            SimilarGroup(g34Id, listOf(p3.mediaKey, p4.mediaKey)),
            SimilarGroup(g56Id, listOf(p5.mediaKey, p6.mediaKey))
        )

        val cachedGroups = mapOf(
            g12Id to multiGroup(g12Id, 2L, scopeKey = "other-overlapping-scope"),
            g34Id to multiGroup(g34Id, 4L),
            g56Id to multiGroup(g56Id, 6L)
        )
        val cachedMembers = mapOf(
            g12Id to listOf(member(g12Id, 1, 0), member(g12Id, 2, 1)),
            g34Id to listOf(member(g34Id, 3, 0), member(g34Id, 4, 1)),
            g56Id to listOf(member(g56Id, 5, 0), member(g56Id, 6, 1))
        )
        val validSignal = DefectCodec.encodePhotoSignals(openEye(), null)
        val staleSignal = DefectCodec.encodePhotoSignals(openEye(ruleVersion = DefectRules.RULE_VERSION - 1), null)
        val features = mapOf(
            p1.mediaKey to validFeature(p1, validSignal),
            p2.mediaKey to validFeature(p2, validSignal),
            p3.mediaKey to validFeature(p3, validSignal),
            p4.mediaKey to validFeature(p4, validSignal),
            p5.mediaKey to validFeature(p5, staleSignal),
            p6.mediaKey to validFeature(p6, validSignal)
        )

        // Photo 3 was freshly analyzed -> g34 must re-run defect check; p5 has stale signals -> g56
        // must re-run defect check; g12 (even from an overlapping scope) stays reusable!
        val reusable = AnalysisCachePolicy.selectReusableMultiGroups(
            groupRecords = records,
            cachedGroupsById = cachedGroups,
            cachedMembersByGroupId = cachedMembers,
            cachedFeaturesByKey = features,
            freshlyAnalyzedKeys = setOf(p3.mediaKey),
            requireDefectCheck = true,
            expectedGroupRevision = 1,
            expectedAlgorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
            expectedDefectRuleVersion = DefectRules.RULE_VERSION
        )

        assertEquals(setOf(g12Id), reusable.keys)

        // Even with freshlyAnalyzedKeys empty and defect check off, a feature whose analyzedAtMs >
        // cachedGroup.createdAtMs (updated in another scope) invalidates Tier 2 reuse.
        val newerFeatures = features.toMutableMap().apply {
            this[p1.mediaKey] = features.getValue(p1.mediaKey).copy(analyzedAtMs = 101L)
        }
        val reusableAfterExternalEdit = AnalysisCachePolicy.selectReusableMultiGroups(
            groupRecords = listOf(SimilarGroup(g12Id, listOf(p1.mediaKey, p2.mediaKey))),
            cachedGroupsById = cachedGroups,
            cachedMembersByGroupId = cachedMembers,
            cachedFeaturesByKey = newerFeatures,
            freshlyAnalyzedKeys = emptySet(),
            requireDefectCheck = false,
            expectedGroupRevision = 1,
            expectedAlgorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
            expectedDefectRuleVersion = DefectRules.RULE_VERSION
        )
        assertTrue(reusableAfterExternalEdit.isEmpty())

        val rows = buildWorkspaceGroupRows(
            scopeKey = "target-scope",
            groupRecords = records,
            analysed = listOf(p1, p2, p3, p4, p5, p6).associate {
                it.mediaKey to AnalysedPhoto(floatArrayOf(1f), 5.0)
            },
            itemsByKey = listOf(p1, p2, p3, p4, p5, p6).associateBy { it.mediaKey },
            createdAtMs = 999L,
            reusedGroupsById = reusable,
            defectChecked = true
        ).first.associateBy { it.groupId }

        val reusedRow = rows.getValue(g12Id)
        assertEquals("target-scope", reusedRow.scopeKey)
        assertEquals(2L, reusedRow.recommendedMediaId)
        assertEquals(DefectRules.RULE_VERSION, reusedRow.defectRuleVersion)
        assertEquals("{\"summary\":true}", reusedRow.qualitySummary)
    }

    private fun reuse(
        photos: List<MediaItemEntity>,
        groups: List<SimilarGroupEntity>,
        members: List<SimilarGroupMemberEntity>,
        features: Map<String, PhotoFeatureEntity>,
        requireDefectCheck: Boolean = true
    ): Boolean = AnalysisCachePolicy.canReuseScopeGroups(
        photos = photos,
        cachedGroups = groups,
        cachedMembers = members,
        cachedFeaturesByKey = features,
        requireDefectCheck = requireDefectCheck,
        expectedGroupRevision = 1,
        expectedAlgorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
        expectedDefectRuleVersion = DefectRules.RULE_VERSION
    )

    private fun item(id: Long) = MediaItemEntity(
        volumeName = VOLUME,
        mediaId = id,
        uri = "content://media/$VOLUME/images/media/$id",
        providerVersion = "p",
        generationModified = "gen-$id",
        sizeBytes = 1024L,
        mimeType = "image/jpeg",
        width = 100,
        height = 100,
        takenAtMs = 1_700_000_000_000L + id,
        dateKey = "2026-10-22",
        dateSource = DateSource.TAKEN,
        utcOffsetSeconds = null,
        bucketId = null,
        bucketName = null,
        formatSafety = FormatSafety.STATIC_VERIFIED,
        availability = Availability.AVAILABLE,
        indexedAtMs = 1L
    )

    private fun validFeature(item: MediaItemEntity, qualitySignals: String? = null) = PhotoFeatureEntity(
        volumeName = item.volumeName,
        mediaId = item.mediaId,
        sourceRevision = WorkspaceKeys.sourceRevision(item),
        algorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
        embeddingVersion = AnalysisVersions.EMBEDDING_MODEL,
        embedding = ByteArray(16) { 1 },
        aestheticVersion = AnalysisVersions.NIMA_MODEL,
        nimaDistribution = ByteArray(40) { 1 },
        nimaMean = 6.0f,
        aestheticStatus = WorkspaceRepository.STATUS_VALID,
        qualitySignals = qualitySignals,
        validity = null,
        status = WorkspaceRepository.STATUS_VALID,
        error = null,
        analyzedAtMs = 100L
    )

    private fun openEye(ruleVersion: Int = DefectRules.RULE_VERSION) = EyeEvidence(
        state = EyeState.OPEN,
        ruleVersion = ruleVersion,
        faceCount = 1,
        reliableFaceCount = 1,
        minEyeBlink = 0.05f
    )

    private fun multiGroup(
        groupId: String,
        recommendedMediaId: Long,
        scopeKey: String = "scope",
        revision: Int = 1,
        algorithmVersion: Int = AnalysisVersions.ANALYSIS_VERSION,
        defectRuleVersion: Int = DefectRules.RULE_VERSION
    ) = SimilarGroupEntity(
        groupId = groupId,
        scopeKey = scopeKey,
        day = "2026-10-22",
        revision = revision,
        algorithmVersion = algorithmVersion,
        recommendedVolumeName = VOLUME,
        recommendedMediaId = recommendedMediaId,
        confidence = 6.0f,
        defectRuleVersion = defectRuleVersion,
        qualitySummary = "{\"summary\":true}",
        createdAtMs = 100L
    )

    private fun singleGroup(groupId: String) = SimilarGroupEntity(
        groupId = groupId,
        scopeKey = "scope",
        day = "2026-10-22",
        revision = 1,
        algorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
        recommendedVolumeName = null,
        recommendedMediaId = null,
        confidence = null,
        defectRuleVersion = 0,
        qualitySummary = null,
        createdAtMs = 100L
    )

    private fun member(groupId: String, mediaId: Long, position: Int) = SimilarGroupMemberEntity(
        groupId = groupId,
        volumeName = VOLUME,
        mediaId = mediaId,
        position = position
    )

    private companion object {
        const val VOLUME = "external_primary"
    }
}

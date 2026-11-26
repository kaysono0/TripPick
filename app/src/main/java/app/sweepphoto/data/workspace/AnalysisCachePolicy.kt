package app.sweepphoto.data.workspace

import app.sweepphoto.analysis.DefectCodec
import app.sweepphoto.analysis.SimilarGroup
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoFeatureEntity
import app.sweepphoto.data.db.SimilarGroupEntity
import app.sweepphoto.data.db.SimilarGroupMemberEntity

/**
 * Pure cache-validation and reuse policy for Tier 1 (exact-scope group cache hit) and Tier 2
 * (per-group Phase B defect-check reuse). No Android or Room access, keeping all boundary cases
 * unit-testable on the JVM.
 */
internal object AnalysisCachePolicy {

    fun canReuseScopeGroups(
        photos: List<MediaItemEntity>,
        cachedGroups: List<SimilarGroupEntity>,
        cachedMembers: List<SimilarGroupMemberEntity>,
        cachedFeaturesByKey: Map<String, PhotoFeatureEntity>,
        requireDefectCheck: Boolean,
        expectedGroupRevision: Int,
        expectedAlgorithmVersion: Int,
        expectedDefectRuleVersion: Int
    ): Boolean {
        if (photos.isEmpty() || cachedGroups.isEmpty()) return false

        val cachedGroupIds = cachedGroups.mapTo(HashSet(cachedGroups.size)) { it.groupId }
        if (cachedGroupIds.size != cachedGroups.size) return false
        for (group in cachedGroups) {
            if (group.revision != expectedGroupRevision) return false
            if (group.algorithmVersion != expectedAlgorithmVersion) return false
        }

        val membersByGroupId = HashMap<String, MutableList<SimilarGroupMemberEntity>>(cachedGroups.size)
        val persistedMemberKeys = HashSet<String>(cachedMembers.size)
        for (member in cachedMembers) {
            if (member.groupId !in cachedGroupIds) return false
            val key = WorkspaceKeys.mediaKey(member.volumeName, member.mediaId)
            if (!persistedMemberKeys.add(key)) return false
            membersByGroupId.getOrPut(member.groupId) { ArrayList() }.add(member)
        }

        val currentPhotoKeys = HashSet<String>(photos.size)
        for (item in photos) {
            val key = WorkspaceKeys.mediaKey(item.volumeName, item.mediaId)
            if (!currentPhotoKeys.add(key)) return false
            val feature = cachedFeaturesByKey[key] ?: return false
            if (feature.status != WorkspaceRepository.STATUS_VALID) return false
            if (feature.sourceRevision != WorkspaceKeys.sourceRevision(item)) return false
            if (feature.embedding == null) return false
        }

        if (persistedMemberKeys != currentPhotoKeys) return false

        for (group in cachedGroups) {
            val members = membersByGroupId[group.groupId] ?: return false
            if (members.isEmpty()) return false

            val memberKeys = members.mapTo(HashSet(members.size)) {
                WorkspaceKeys.mediaKey(it.volumeName, it.mediaId)
            }
            for (memberKey in memberKeys) {
                val feature = cachedFeaturesByKey[memberKey] ?: return false
                if (feature.analyzedAtMs > group.createdAtMs) return false
            }
            if (members.size <= 1) continue

            if (!hasValidRecommendation(group, memberKeys)) return false
            if (requireDefectCheck) {
                if (group.defectRuleVersion != expectedDefectRuleVersion) return false
                for (memberKey in memberKeys) {
                    val signals = cachedFeaturesByKey[memberKey]?.qualitySignals
                    if (!DefectCodec.hasEyeRuleVersion(signals, expectedDefectRuleVersion)) {
                        return false
                    }
                }
            }
        }
        return true
    }

    fun selectReusableMultiGroups(
        groupRecords: List<SimilarGroup>,
        cachedGroupsById: Map<String, SimilarGroupEntity>,
        cachedMembersByGroupId: Map<String, List<SimilarGroupMemberEntity>>,
        cachedFeaturesByKey: Map<String, PhotoFeatureEntity>,
        freshlyAnalyzedKeys: Set<String>,
        requireDefectCheck: Boolean,
        expectedGroupRevision: Int,
        expectedAlgorithmVersion: Int,
        expectedDefectRuleVersion: Int
    ): Map<String, SimilarGroupEntity> {
        val reusable = LinkedHashMap<String, SimilarGroupEntity>()
        for (record in groupRecords) {
            if (record.photoKeys.size < 2) continue
            val cachedGroup = cachedGroupsById[record.groupId] ?: continue
            if (cachedGroup.revision != expectedGroupRevision) continue
            if (cachedGroup.algorithmVersion != expectedAlgorithmVersion) continue

            val persistedMembers = cachedMembersByGroupId[record.groupId].orEmpty()
            val expectedKeys = record.photoKeys.toSet()
            if (expectedKeys.size != record.photoKeys.size) continue
            if (persistedMembers.size != expectedKeys.size) continue
            val persistedKeys = persistedMembers.mapTo(HashSet(persistedMembers.size)) {
                WorkspaceKeys.mediaKey(it.volumeName, it.mediaId)
            }
            if (persistedKeys != expectedKeys) continue

            if (record.photoKeys.any { it in freshlyAnalyzedKeys }) continue
            val featuresPredateGroup = record.photoKeys.all { key ->
                val feature = cachedFeaturesByKey[key]
                feature != null &&
                    feature.status == WorkspaceRepository.STATUS_VALID &&
                    feature.analyzedAtMs <= cachedGroup.createdAtMs
            }
            if (!featuresPredateGroup) continue
            if (!hasValidRecommendation(cachedGroup, expectedKeys)) continue

            if (requireDefectCheck) {
                if (cachedGroup.defectRuleVersion != expectedDefectRuleVersion) continue
                val allHaveSignals = record.photoKeys.all { key ->
                    DefectCodec.hasEyeRuleVersion(
                        qualitySignals = cachedFeaturesByKey[key]?.qualitySignals,
                        expectedRuleVersion = expectedDefectRuleVersion
                    )
                }
                if (!allHaveSignals) continue
            }

            reusable[record.groupId] = cachedGroup
        }
        return reusable
    }

    private fun hasValidRecommendation(
        group: SimilarGroupEntity,
        memberKeys: Set<String>
    ): Boolean {
        val vol = group.recommendedVolumeName
        val id = group.recommendedMediaId
        if (vol == null && id == null) return true
        if (vol == null || id == null) return false
        return WorkspaceKeys.mediaKey(vol, id) in memberKeys
    }
}

package app.sweepphoto.data.workspace

import androidx.room.withTransaction
import app.sweepphoto.analysis.AnalysisFailure
import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.analysis.DefectCodec
import app.sweepphoto.analysis.PhotoFeature
import app.sweepphoto.analysis.PhotoRef
import app.sweepphoto.data.db.AnalysisJobEntity
import app.sweepphoto.data.db.AnalysisJobState
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity
import app.sweepphoto.data.db.PhotoFeatureEntity
import app.sweepphoto.data.db.SimilarGroupEntity
import app.sweepphoto.data.db.SimilarGroupMemberEntity
import app.sweepphoto.data.db.SweepPhotoDatabase
import app.sweepphoto.media.HomeCoverQualityGuard
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** One touched group handed to the atomic save transaction (D5_HANDOFF §5). */
internal data class SaveRequest(
    val permissionUnchanged: Boolean,
    val groups: List<SaveGroupRequest>
)

internal data class SaveGroupRequest(
    val groupId: String,
    val members: List<SaveMemberSnapshot>,
    val keptMediaIds: Set<Long>
)

internal data class SaveMemberSnapshot(
    val volumeName: String,
    val mediaId: Long,
    /** sourceRevision captured when the draft was created. */
    val sourceRevision: String,
    /** decisionRevision captured when the draft was created (0 when no row existed). */
    val expectedDecisionRevision: Int
)

/**
 * One photo's Phase B eye evidence (ADR-0019), keyed by the exact analysis-cache identity. Written
 * into `photo_features.qualitySignals` as internal JSON; never read by product UI or cache lookup.
 */
internal data class QualitySignalsUpdate(
    val volumeName: String,
    val mediaId: Long,
    val sourceRevision: String,
    val qualitySignals: String
)

/**
 * All Room access for the D5 workspace: analysis cache (features/jobs/groups) and the atomic
 * decision save/undo transaction. No UI, decode or MediaStore logic lives here.
 *
 * The save transaction re-reads every member inside `withTransaction` and only writes when
 * [SavePlanner] accepts the whole batch, so a permission/source/decision change can never leave a
 * partial save behind.
 */
internal class WorkspaceRepository(
    private val database: SweepPhotoDatabase,
    /** Optional pixel guard for the home cover rotation; null in JVM tests/fakes. */
    private val coverQualityGuard: HomeCoverQualityGuard? = null,
    /** Injectable clock for the rolling cleanup-stat window; tests pin it. */
    private val clock: () -> Long = System::currentTimeMillis
) {

    private val mediaItems = database.mediaItemDao()
    private val features = database.photoFeatureDao()
    private val similarGroups = database.similarGroupDao()
    private val jobs = database.analysisJobDao()
    private val decisions = database.photoDecisionDao()
    private val deletions = database.deletionDao()

    // ---------------------------------------------------------------- analysis scope / cache

    suspend fun photosInScope(scope: AnalysisScope): List<MediaItemEntity> =
        mediaItems.photosInRange(scope.startDateKey, scope.endDateKey, Availability.AVAILABLE)

    suspend fun photosByMediaIds(mediaIds: List<Long>): List<MediaItemEntity> =
        if (mediaIds.isEmpty()) {
            emptyList()
        } else {
            mediaIds.distinct().chunked(SQL_CHUNK).flatMap { mediaItems.photosByMediaIds(it) }
        }

    suspend fun featuresForAlgorithm(algorithmVersion: Int): List<PhotoFeatureEntity> =
        features.allForAlgorithm(algorithmVersion)

    suspend fun saveFeatureSuccess(feature: PhotoFeature, analyzedAtMs: Long) {
        features.upsert(feature.toEntity(analyzedAtMs))
    }

    suspend fun saveFeatureFailure(photo: PhotoRef, failure: AnalysisFailure, analyzedAtMs: Long) {
        features.upsert(failure.toEntity(photo, analyzedAtMs))
    }

    /**
     * ADR-0019 Phase B cache enrichment: write each photo's internal eye evidence JSON into the
     * exact (volumeName, mediaId, sourceRevision, algorithmVersion) `photo_features` row. Only the
     * `qualitySignals` column is touched, in one transaction; a row whose identity changed is left
     * as-is (the signal is best-effort and never part of the feature cache identity).
     */
    suspend fun saveQualitySignals(updates: List<QualitySignalsUpdate>) {
        if (updates.isEmpty()) return
        database.withTransaction {
            for (update in updates) {
                val existing = features.find(
                    volumeName = update.volumeName,
                    mediaId = update.mediaId,
                    sourceRevision = update.sourceRevision,
                    algorithmVersion = AnalysisVersions.ANALYSIS_VERSION
                )
                features.updateQualitySignals(
                    volumeName = update.volumeName,
                    mediaId = update.mediaId,
                    sourceRevision = update.sourceRevision,
                    algorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
                    qualitySignals = DefectCodec.mergeExposure(
                        existing = existing?.qualitySignals,
                        incoming = update.qualitySignals
                    )
                )
            }
        }
    }

    data class LoadedGroups(
        val groups: List<SimilarGroupEntity>,
        val members: List<SimilarGroupMemberEntity>
    )

    suspend fun replaceGroups(
        scopeKey: String,
        groups: List<SimilarGroupEntity>,
        members: List<SimilarGroupMemberEntity>
    ) = similarGroups.replaceAll(scopeKey, groups, members)

    suspend fun loadGroups(scopeKey: String): LoadedGroups {
        val groupRows = similarGroups.groupsForScope(scopeKey)
        val members = if (groupRows.isEmpty()) {
            emptyList()
        } else {
            groupRows.map { it.groupId }.chunked(SQL_CHUNK)
                .flatMap { similarGroups.membersForGroupIds(it) }
        }
        return LoadedGroups(groupRows, members)
    }

    suspend fun loadGroupsByIds(groupIds: List<String>): LoadedGroups {
        if (groupIds.isEmpty()) return LoadedGroups(emptyList(), emptyList())
        val distinctIds = groupIds.distinct()
        val groupRows = distinctIds.chunked(SQL_CHUNK).flatMap { similarGroups.groupsByIds(it) }
        val members = distinctIds.chunked(SQL_CHUNK).flatMap { similarGroups.membersForGroupIds(it) }
        return LoadedGroups(groupRows, members)
    }

    /** Home S12 summary: cached group/photo/byte counts + global pending deletions + covers. */
    suspend fun loadSummary(
        scope: AnalysisScope,
        allowAnalysisCacheReads: Boolean = true,
        overrideLoadedGroups: LoadedGroups? = null,
        overrideNimaByMediaKey: Map<String, Float> = emptyMap()
    ): HomeSummary {
        val scopeKey = WorkspaceKeys.scopeKey(scope)
        val loaded = if (allowAnalysisCacheReads) {
            loadGroups(scopeKey)
        } else {
            overrideLoadedGroups ?: LoadedGroups(emptyList(), emptyList())
        }
        // ADR-0010: staged-for-deletion (PENDING) photos are not part of group/home facts.
        val allPending = decisions.allPending()
        val pendingKeys = allPending.mapTo(HashSet()) {
            WorkspaceKeys.mediaKey(it.volumeName, it.mediaId)
        }
        val memberIds = loaded.members.map { it.mediaId }.distinct()
        val items = photosByMediaIds(memberIds).filter {
            WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) !in pendingKeys
        }
        val itemsByKey = items.associateBy { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) }
        // D6 M2: only AVAILABLE members count; a verified-deleted photo must not survive as a ghost
        // group/member/count/cover on the home card.
        val availableMembersByGroup = HashMap<String, Int>()
        for (member in loaded.members) {
            val key = WorkspaceKeys.mediaKey(member.volumeName, member.mediaId)
            if (itemsByKey.containsKey(key)) {
                availableMembersByGroup[member.groupId] =
                    (availableMembersByGroup[member.groupId] ?: 0) + 1
            }
        }
        // Product rule: a "similar photo" exists only when at least two members are available.
        // Single-photo groups stay out of the home counts, bytes and covers as well as the preview.
        val multiGroupIds = availableMembersByGroup.filterValues { it > 1 }.keys
        val multiMemberKeys = loaded.members.asSequence()
            .filter { it.groupId in multiGroupIds }
            .map { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) }
            .toSet()
        val multiItems = items.filter {
            WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) in multiMemberKeys
        }
        val pending = allPending
        val pendingItems = photosByMediaIds(pending.map { it.mediaId }.distinct())
        val recommendedUris = loaded.groups.asSequence()
            .filter { it.groupId in multiGroupIds }
            .mapNotNull { group ->
                val volume = group.recommendedVolumeName ?: return@mapNotNull null
                val mediaId = group.recommendedMediaId ?: return@mapNotNull null
                itemsByKey[WorkspaceKeys.mediaKey(volume, mediaId)]?.uri
            }
            .toList()
        // Before the first analysis (or when the scope has no multi-photo groups), use raw indexed
        // photos for the home cover preview. They are visual placeholders only; counts and cover
        // replacement still follow the multi-photo rule once analysis is available.
        val scopePhotos = photosInScope(scope)
            .filter { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) !in pendingKeys }
        val recentUris = scopePhotos.take(HomeShowcasePolicy.MAX_PICKS).map { it.uri }
        val fallbackUris = if (multiItems.isEmpty()) {
            recentUris.take(3)
        } else {
            scopePhotos
                .filter { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) in multiMemberKeys }
                .take(3)
                .map { it.uri }
        }
        // SWP-001-20261026-29: home cover rotation. Cached values only, no new analysis here:
        // 1) each similar group's recommended photo (best of that group) has priority;
        // 2) the highest cached NIMA scores in scope fill the rest (single photos included);
        // 3) cold cache / first install falls back to recent photos, and the background scope
        //    prewarm fills the scores so the next summary load swaps to the aesthetic picks.
        val (scoreByMediaKey, aestheticCandidates) = if (allowAnalysisCacheReads) {
            val aestheticRows = features.topAestheticInScope(
                algorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
                startDateKey = scope.startDateKey,
                endDateKey = scope.endDateKey,
                limit = HOME_SHOWCASE_SCAN_LIMIT
            )
            val scores = aestheticRows.mapNotNull { row ->
                row.nimaMean?.let { row.mediaKey to it }
            }.toMap()
            val candidates = aestheticRows.mapNotNull { row ->
                val score = row.nimaMean ?: return@mapNotNull null
                HomeShowcaseCandidate(
                    mediaKey = row.mediaKey,
                    uri = row.uri,
                    dateKey = row.dateKey,
                    score = score,
                    bucketName = row.bucketName,
                    width = row.width,
                    height = row.height
                )
            }
            scores to candidates
        } else {
            val candidates = scopePhotos.mapNotNull { item ->
                val score = overrideNimaByMediaKey[item.mediaKey] ?: return@mapNotNull null
                HomeShowcaseCandidate(
                    mediaKey = item.mediaKey,
                    uri = item.uri,
                    dateKey = item.dateKey,
                    score = score,
                    bucketName = item.bucketName,
                    width = item.width,
                    height = item.height
                )
            }.sortedByDescending { it.score }.take(HOME_SHOWCASE_SCAN_LIMIT)
            overrideNimaByMediaKey to candidates
        }
        val winnerCandidates = loaded.groups.asSequence()
            .filter { it.groupId in multiGroupIds }
            .mapNotNull { group ->
                val volume = group.recommendedVolumeName ?: return@mapNotNull null
                val mediaId = group.recommendedMediaId ?: return@mapNotNull null
                val key = WorkspaceKeys.mediaKey(volume, mediaId)
                val item = itemsByKey[key] ?: return@mapNotNull null
                HomeShowcaseCandidate(
                    mediaKey = key,
                    uri = item.uri,
                    dateKey = item.dateKey,
                    score = scoreByMediaKey[key] ?: 0f,
                    bucketName = item.bucketName,
                    width = item.width,
                    height = item.height,
                    groupWinner = true
                )
            }
            .distinctBy { it.mediaKey }
            .toList()
        val staticCandidates = (winnerCandidates + aestheticCandidates)
            .filter { HomeShowcasePolicy.isCoverSuitable(it) }
            .distinctBy { it.mediaKey }
        // Only a bounded head of the ranking pays the thumbnail pixel guard; the unchecked tail is
        // appended after it so the guarded photos still order first.
        val candidates = coverQualityGuard?.let { guard ->
            val guardable = staticCandidates.take(HOME_SHOWCASE_GUARD_LIMIT)
            val verdicts = coroutineScope {
                guardable.map { candidate ->
                    async { candidate to guard.isCoverPhoto(candidate.uri) }
                }.awaitAll()
            }
            verdicts.filter { it.second }.map { it.first } +
                staticCandidates.drop(HOME_SHOWCASE_GUARD_LIMIT)
        } ?: staticCandidates
        val showcaseUris = HomeShowcasePolicy.pick(
            candidates = candidates,
            excludedMediaKeys = pendingKeys,
            fallbackUris = recentUris
        )
        val recentDeleted = deletions.recentDeletionStats(clock() - RECENT_DELETION_WINDOW_MS)
        return HomeSummary(
            groupCount = multiGroupIds.size,
            photoCount = multiItems.size,
            totalBytes = multiItems.sumOf { it.sizeBytes },
            pendingCount = pending.size,
            pendingBytes = pendingItems.sumOf { it.sizeBytes },
            recentDeletedCount = recentDeleted.deletedCount,
            recentDeletedBytes = recentDeleted.deletedBytes,
            coverUris = (recommendedUris + multiItems.map { it.uri } + fallbackUris).distinct().take(3),
            showcaseUris = showcaseUris
        )
    }

    /** Global in-app pending-deletion count (same source as [HomeSummary.pendingCount]). */
    suspend fun pendingDeletionCount(): Int = decisions.allPending().size

    suspend fun decisionsByMediaIds(mediaIds: List<Long>): Map<String, PhotoDecisionEntity> =
        if (mediaIds.isEmpty()) {
            emptyMap()
        } else {
            mediaIds.distinct().chunked(SQL_CHUNK)
                .flatMap { decisions.forMediaIds(it) }
                .associateBy { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) }
        }

    // ---------------------------------------------------------------- analysis jobs

    suspend fun upsertJob(job: AnalysisJobEntity) = jobs.upsert(job)

    suspend fun updateJob(
        jobId: String,
        state: AnalysisJobState,
        processed: Int,
        total: Int,
        currentDay: String?,
        updatedAtMs: Long,
        retryAfterMs: Long? = null
    ) = jobs.updateProgress(jobId, state, currentDay, processed, total, updatedAtMs, retryAfterMs)

    /** Process start recovery: long-stale RUNNING rows become PAUSED (facts kept, no auto restart). */
    suspend fun markInterruptedJobs(beforeMs: Long, updatedAtMs: Long) =
        jobs.markInterrupted(AnalysisJobState.RUNNING, AnalysisJobState.PAUSED, beforeMs, updatedAtMs)

    // ---------------------------------------------------------------- atomic save / undo

    /** Runs the full validation + write inside one Room transaction; writes nothing on rejection. */
    suspend fun saveDecisions(request: SaveRequest, nowMs: Long): SavePlan =
        database.withTransaction {
            val mediaIds = request.groups.flatMap { group -> group.members.map { it.mediaId } }.distinct()
            val itemsByKey = photosByMediaIds(mediaIds)
                .associateBy { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) }
            val currentDecisions = decisionsByMediaIds(mediaIds)

            val facts = request.groups.map { group ->
                SaveGroupFacts(
                    groupId = group.groupId,
                    members = group.members.map { member ->
                        val key = WorkspaceKeys.mediaKey(member.volumeName, member.mediaId)
                        // A row marked MISSING by a completed scan means the source disappeared;
                        // the save must reject it as SourceChanged instead of writing a decision.
                        val item = itemsByKey[key]?.takeIf { it.availability == Availability.AVAILABLE }
                        val existing = currentDecisions[key]
                        SaveMemberFacts(
                            volumeName = member.volumeName,
                            mediaId = member.mediaId,
                            sourceRevision = item?.let { WorkspaceKeys.sourceRevision(it) }
                                ?: MISSING_SOURCE_REVISION,
                            available = item != null,
                            formatSafety = item?.formatSafety ?: FormatSafety.UNKNOWN,
                            decision = existing?.decision ?: PhotoDecision.NONE,
                            decisionRevision = existing?.decisionRevision ?: 0,
                            originGroupId = existing?.originGroupId,
                            expectedSourceRevision = member.sourceRevision,
                            expectedDecisionRevision = member.expectedDecisionRevision
                        )
                    },
                    keptMediaIds = group.keptMediaIds
                )
            }

            // D6 lock: photos covered by an active deletion batch cannot be edited/restored by a
            // save. Read inside the same transaction as the decision write.
            val lockedMediaKeys = database.deletionDao()
                .lockedItems(LOCKING_DELETION_STATES)
                .mapTo(HashSet()) { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) }
            val plan = SavePlanner.plan(
                permissionUnchanged = request.permissionUnchanged,
                groups = facts,
                lockedMediaKeys = lockedMediaKeys
            )
            if (plan is SavePlan.Ready && plan.writes.isNotEmpty()) {
                decisions.upsertAll(plan.writes.map { it.toEntity(nowMs) })
            }
            plan
        }

    /**
     * D6 B4: restores the exact pre-save rows for the last save, but only after verifying that every
     * decision row this save wrote is still exactly as persisted (decision + revision), the photo
     * still exists/available, and no active deletion batch locks it. Any mismatch rejects the whole
     * undo with no writes; the caller clears the snapshot.
     *
     * @return true when the undo was applied, false when it was rejected.
     */
    suspend fun undoDecisions(
        prior: List<PriorDecisionState>,
        savedRows: List<SavedDecisionRow>,
        nowMs: Long
    ): Boolean = database.withTransaction {
        val mediaIds = savedRows.map { it.mediaId }.distinct()
        val items = if (mediaIds.isEmpty()) {
            emptyMap()
        } else {
            mediaIds.chunked(SQL_CHUNK)
                .flatMap { mediaItems.photosByMediaIds(it) }
                .associateBy { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) }
        }
        val lockedKeys = database.deletionDao()
            .lockedItems(LOCKING_DELETION_STATES)
            .mapTo(HashSet()) { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) }
        for (expected in savedRows) {
            val key = WorkspaceKeys.mediaKey(expected.volumeName, expected.mediaId)
            if (key in lockedKeys) return@withTransaction false
            val current = decisions.find(expected.volumeName, expected.mediaId)
                ?: return@withTransaction false
            if (current.decision != expected.decision ||
                current.decisionRevision != expected.decisionRevision
            ) {
                return@withTransaction false
            }
            val item = items[key] ?: return@withTransaction false
            if (item.availability != Availability.AVAILABLE) return@withTransaction false
        }
        for (state in prior) {
                val decision = state.decision
                if (decision == null) {
                    decisions.delete(state.volumeName, state.mediaId)
                } else {
                    decisions.upsert(
                        PhotoDecisionEntity(
                            volumeName = state.volumeName,
                            mediaId = state.mediaId,
                            sourceRevision = state.sourceRevision ?: MISSING_SOURCE_REVISION,
                            decision = decision,
                            decidedAtMs = nowMs,
                            decisionRevision = state.decisionRevision,
                            originGroupId = state.originGroupId
                        )
                    )
                }
            }
            true
        }

    // ---------------------------------------------------------------- entity mapping

    private fun PhotoFeature.toEntity(analyzedAtMs: Long) = PhotoFeatureEntity(
        volumeName = photo.volumeName,
        mediaId = photo.mediaId,
        sourceRevision = photo.sourceRevision,
        algorithmVersion = analysisVersion,
        embeddingVersion = AnalysisVersions.EMBEDDING_MODEL,
        embedding = FeatureCodec.encode(embedding),
        aestheticVersion = AnalysisVersions.NIMA_MODEL,
        nimaDistribution = FeatureCodec.encode(nimaDistribution),
        nimaMean = nimaMean.toFloat(),
        aestheticStatus = STATUS_VALID,
        qualitySignals = exposure?.let { DefectCodec.encodeExposureSignals(it) },
        validity = null,
        status = STATUS_VALID,
        error = null,
        analyzedAtMs = analyzedAtMs
    )

    private fun AnalysisFailure.toEntity(photo: PhotoRef, analyzedAtMs: Long) = PhotoFeatureEntity(
        volumeName = photo.volumeName,
        mediaId = photo.mediaId,
        sourceRevision = photo.sourceRevision,
        algorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
        embeddingVersion = AnalysisVersions.EMBEDDING_MODEL,
        embedding = null,
        aestheticVersion = AnalysisVersions.NIMA_MODEL,
        nimaDistribution = null,
        nimaMean = null,
        aestheticStatus = STATUS_FAILED,
        qualitySignals = null,
        validity = kind(),
        status = STATUS_FAILED,
        error = describe(),
        analyzedAtMs = analyzedAtMs
    )

    private fun PlannedDecisionWrite.toEntity(decidedAtMs: Long) = PhotoDecisionEntity(
        volumeName = volumeName,
        mediaId = mediaId,
        sourceRevision = sourceRevision,
        decision = decision,
        decidedAtMs = decidedAtMs,
        decisionRevision = decisionRevision,
        originGroupId = originGroupId
    )

    private fun AnalysisFailure.kind(): String = when (this) {
        AnalysisFailure.PermissionLost -> "PermissionLost"
        AnalysisFailure.SourceMissing -> "SourceMissing"
        AnalysisFailure.SourceChanged -> "SourceChanged"
        AnalysisFailure.UnsupportedFormat -> "UnsupportedFormat"
        is AnalysisFailure.DecodeFailed -> "DecodeFailed"
        is AnalysisFailure.ModelUnavailable -> "ModelUnavailable"
        is AnalysisFailure.Unexpected -> "Unexpected"
    }

    private fun AnalysisFailure.describe(): String = when (this) {
        AnalysisFailure.PermissionLost -> "照片访问权限已变更"
        AnalysisFailure.SourceMissing -> "源文件不可访问"
        AnalysisFailure.SourceChanged -> "源文件已变化"
        AnalysisFailure.UnsupportedFormat -> "D5 未验证的图片格式"
        is AnalysisFailure.DecodeFailed -> message
        is AnalysisFailure.ModelUnavailable -> message
        is AnalysisFailure.Unexpected -> message
    }

    companion object {
        const val STATUS_VALID = "VALID"
        const val STATUS_FAILED = "FAILED"

        /** Never matches a real sourceRevision, so a vanished member fails the save as SourceChanged. */
        private const val MISSING_SOURCE_REVISION = "\u0000missing"

        /** SQLite/Room bind limit is 999; stay well below it. */
        private const val SQL_CHUNK = 500

        /** Rolling window for the home cleanup line (verified deletions only). */
        private const val RECENT_DELETION_WINDOW_MS = 7L * 24 * 60 * 60 * 1000

        /** Read enough scored rows to still fill the home rotation after suitability/day capping. */
        private const val HOME_SHOWCASE_SCAN_LIMIT = 64

        /** Bounded number of candidates that pay the thumbnail pixel guard on a home load. */
        private const val HOME_SHOWCASE_GUARD_LIMIT = 20

        /** D6: only these deletion batch states lock decision edits (D6_HANDOFF §3). */
        private val LOCKING_DELETION_STATES = listOf(
            app.sweepphoto.data.db.DeletionBatchState.SYSTEM_PENDING,
            app.sweepphoto.data.db.DeletionBatchState.RECONCILING
        )
    }
}

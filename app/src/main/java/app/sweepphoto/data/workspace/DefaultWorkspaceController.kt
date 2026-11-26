package app.sweepphoto.data.workspace

import android.database.sqlite.SQLiteFullException
import java.io.IOException
import android.util.Log
import app.sweepphoto.analysis.AnalysisFailure
import app.sweepphoto.analysis.AnalysisResult
import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.analysis.BlurEvidence
import app.sweepphoto.analysis.BlurState
import app.sweepphoto.analysis.DefectCheckGroup
import app.sweepphoto.analysis.DefectCheckResult
import app.sweepphoto.analysis.DefectCheckRunner
import app.sweepphoto.analysis.DefectCodec
import app.sweepphoto.analysis.DefectRules
import app.sweepphoto.analysis.DefectSelectionPolicy
import app.sweepphoto.analysis.EyeEvidence
import app.sweepphoto.analysis.EyeState
import app.sweepphoto.analysis.GroupingEngine
import app.sweepphoto.analysis.PhotoRef
import app.sweepphoto.analysis.SimilarGroup
import app.sweepphoto.data.db.AnalysisJobEntity
import app.sweepphoto.data.db.AnalysisJobState
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity
import app.sweepphoto.data.db.PhotoFeatureEntity
import app.sweepphoto.data.db.SimilarGroupEntity
import app.sweepphoto.data.db.SimilarGroupMemberEntity
import app.sweepphoto.diagnostics.DiagnosticsSink
import app.sweepphoto.media.MediaPermissionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The D4 pipeline contract as seen by the controller (injectable so tests avoid native models). */
fun interface AnalysisRunner {
    fun analyze(photos: Flow<PhotoRef>): Flow<AnalysisResult>
}

/** Read the current MediaStore permission state (re-read from the system, never a stored boolean). */
fun interface PermissionStateProvider {
    fun current(): MediaPermissionState
}

/**
 * Room-backed implementation of the frozen D5 [WorkspaceController] contract.
 *
 * Ownership split (D5_HANDOFF §3):
 * - analysis only produces features/failures; this controller writes `photo_features` / `analysis_jobs`
 *   and runs [GroupingEngine], then persists the group cache;
 * - draft decisions live in memory only and never reach Room until [save];
 * - [save] validates and writes the whole touched batch atomically (see [SavePlanner]);
 * - [undoLastSave] restores the exact pre-save rows and draft.
 *
 * Saved decisions are never overwritten by re-analysis: grouping only replaces the group cache and
 * `photo_decisions` remains the durable record of the user's choice.
 */
class DefaultWorkspaceController internal constructor(
    private val repository: WorkspaceRepository,
    private val analysisRunner: AnalysisRunner,
    private val permissionState: PermissionStateProvider,
    /**
     * ADR-0019 Phase B: silent eye check over the multi-photo groups of a run, run after grouping and
     * before the final rows/[AnalysisState.Ready]. Null keeps the pre-S3 NIMA-only behavior for unit
     * tests and any production path not yet wired. Any checker failure degrades to unknown eye states
     * (NIMA-only) and never fails the analysis; nothing about it reaches the UI.
     */
    private val defectChecker: DefectCheckRunner? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val controllerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val persistAnalysisCache: Boolean = true,
    private val diagnostics: DiagnosticsSink = DiagnosticsSink.None
) : WorkspaceController {

    private val lock = Any()
    private val lifecycleMutex = Mutex()
    private val factsMutex = Mutex()

    private val _state = MutableStateFlow(emptyWorkspaceState())
    override val state: StateFlow<WorkspaceState> = _state.asStateFlow()

    private var scope: AnalysisScope? = null
    private var groups: List<WorkspaceGroup> = emptyList()
    private var previewGroups: List<WorkspaceGroup> = emptyList()
    private var decisionsByKey: Map<String, PhotoDecisionEntity> = emptyMap()
    private var inMemoryGroups: Pair<String, WorkspaceRepository.LoadedGroups>? = null
    private var inMemoryNimaByKey: Map<String, Float> = emptyMap()
    private var draft: LinkedHashMap<String, Set<Long>> = LinkedHashMap()
    private var draftSnapshots: HashMap<String, DraftSnapshot> = HashMap()
    private var draftPermissionEpoch = -1
    private var analysisState: AnalysisState = AnalysisState.Idle
    private var lastSave: SaveResult? = null
    private var undoSnapshot: UndoSnapshot? = null
    private var analysingGroups = 0

    /** Global pending-deletion count (staged); matches [HomeSummary.pendingCount]. */
    private var pendingDeletionCount = 0

    /**
     * ADR-0016 progressive preview of the current analysis run; every field is guarded by [lock]
     * except [progressivePublishJob] (only the analysis coroutine schedules it, pause/cancel/ready
     * cancel it).
     */
    private var progressive: ProgressiveRun? = null

    @Volatile
    private var progressivePublishJob: Job? = null

    @Volatile
    private var progressivePublishAgain = false

    private var activeJob: Job? = null
    private var activeJobId: String? = null
    private var activeJobScope: AnalysisScope? = null
    private var pausedScope: AnalysisScope? = null
    private var progressProcessed = 0
    private var progressTotal = 0

    /** Terminal analysis-job state when the current coroutine is cancelled (pause vs cancel). */
    private var stopAsError = false

    init {
        if (persistAnalysisCache) {
            // A RUNNING row older than the grace window belongs to a process that died; mark it PAUSED
            // so the interrupted job/progress stays visible without restarting anything.
            controllerScope.launch {
                runCatching {
                    repository.markInterruptedJobs(
                        beforeMs = clock() - INTERRUPTED_JOB_GRACE_MS,
                        updatedAtMs = clock()
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle / analysis

    override suspend fun start(scope: AnalysisScope): String = lifecycleMutex.withLock {
        startLocked(scope)
    }

    private suspend fun startLocked(scope: AnalysisScope): String {
        val running = activeJob
        if (running?.isActive == true && activeJobScope == scope) {
            activeJobId?.let { return it }
        }
        // Models and progressive state are shared: cancellation must finish before the next run.
        stopAsError = false
        running?.cancelAndJoin()
        activeJob = null
        cancelProgressivePublishing()
        synchronized(lock) {
            if (this.scope != scope) {
                this.scope = scope
                groups = emptyList()
                previewGroups = emptyList()
                decisionsByKey = emptyMap()
                inMemoryGroups = null
                inMemoryNimaByKey = emptyMap()
                draft = LinkedHashMap()
                draftSnapshots = HashMap()
                draftPermissionEpoch = -1
                lastSave = null
                undoSnapshot = null
            }
            pausedScope = null
            analysingGroups = 0
        }
        val jobId = "job:${WorkspaceKeys.scopeKey(scope)}:${clock()}"
        activeJobId = jobId
        activeJobScope = scope
        launchAnalysis(jobId, scope)
        return jobId
    }

    override fun pause() {
        controllerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycleMutex.withLock {
                val job = activeJob ?: return@withLock
                if (!job.isActive) return@withLock
                val currentScope = scope ?: return@withLock
                pausedScope = currentScope
                stopAsError = false
                job.cancelAndJoin()
                activeJob = null
                cancelProgressivePublishing()
                analysingGroups = 0
                updateAnalysis(AnalysisState.Paused("已暂停，继续后会复用已完成的分析"))
            }
        }
    }

    override fun resume() {
        controllerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycleMutex.withLock {
                if (activeJob?.isActive == true) return@withLock
                val target = pausedScope ?: scope ?: return@withLock
                startLocked(target)
            }
        }
    }

    override fun cancel() {
        controllerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycleMutex.withLock {
                stopAsError = true
                activeJob?.cancelAndJoin()
                activeJob = null
                pausedScope = null
                cancelProgressivePublishing()
                analysingGroups = 0
                updateAnalysis(AnalysisState.Idle)
            }
        }
    }

    private fun launchAnalysis(jobId: String, scope: AnalysisScope) {
        val scopeKey = WorkspaceKeys.scopeKey(scope)
        val permissionEpoch = permissionEpoch()
        synchronized(lock) {
            analysingGroups = 0
            progressProcessed = 0
            progressTotal = 0
            analysisState = AnalysisState.Preparing(0)
            stopAsError = false
            publishLocked()
        }

        val job = controllerScope.launch {
            val startedAtMs = clock()
            try {
                upsertJobIfCached(
                    AnalysisJobEntity(
                        jobId = jobId,
                        scopeKey = scopeKey,
                        startDateKey = scope.startDateKey,
                        endDateKey = scope.endDateKey,
                        permissionEpoch = permissionEpoch,
                        algorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
                        state = AnalysisJobState.RUNNING,
                        currentDay = null,
                        processedCount = 0,
                        totalCount = 0,
                        createdAtMs = startedAtMs,
                        updatedAtMs = startedAtMs,
                        retryAfterMs = null
                    )
                )

                val photos = repository.photosInScope(scope)
                val total = photos.size
                progressTotal = total
                updateJobIfCached(jobId, AnalysisJobState.RUNNING, 0, total, null, clock())
                updateAnalysis(AnalysisState.Preparing(total))
                Log.i(PERF_TAG, "analysis start scope=$scopeKey photos=$total cacheEnabled=$persistAnalysisCache")
                diagnostics.event(
                    "analysis:start photos=$total cache=$persistAnalysisCache"
                )
                val photosByKey = photos.associateBy {
                    WorkspaceKeys.mediaKey(it.volumeName, it.mediaId)
                }

                if (total == 0) {
                    if (persistAnalysisCache) {
                        repository.replaceGroups(scopeKey, emptyList(), emptyList())
                    } else {
                        synchronized(lock) {
                            inMemoryGroups = scopeKey to WorkspaceRepository.LoadedGroups(emptyList(), emptyList())
                            inMemoryNimaByKey = emptyMap()
                        }
                    }
                    loadSavedGroups(scopeKey)
                    analysingGroups = 0
                    updateAnalysis(AnalysisState.Ready(groups.size, 0))
                    updateJobIfCached(jobId, AnalysisJobState.DONE, 0, 0, null, clock())
                    diagnostics.event("analysis:done photos=0 groups=0 multi=0 cache=empty")
                    return@launch
                }

                val cachedRows = if (persistAnalysisCache) {
                    val expectedRevisionByKey = HashMap<String, String>(photos.size)
                    for (item in photos) {
                        expectedRevisionByKey[WorkspaceKeys.mediaKey(item.volumeName, item.mediaId)] =
                            WorkspaceKeys.sourceRevision(item)
                    }
                    val matched = HashMap<String, PhotoFeatureEntity>(photos.size)
                    for (row in repository.featuresForAlgorithm(AnalysisVersions.ANALYSIS_VERSION)) {
                        val key = WorkspaceKeys.mediaKey(row.volumeName, row.mediaId)
                        if (expectedRevisionByKey[key] == row.sourceRevision) {
                            matched[key] = row
                        }
                    }
                    matched
                } else {
                    emptyMap()
                }
                val cachedScope = if (persistAnalysisCache) repository.loadGroups(scopeKey) else null
                if (cachedScope != null &&
                    AnalysisCachePolicy.canReuseScopeGroups(
                        photos = photos,
                        cachedGroups = cachedScope.groups,
                        cachedMembers = cachedScope.members,
                        cachedFeaturesByKey = cachedRows,
                        requireDefectCheck = defectChecker != null,
                        expectedGroupRevision = GROUP_REVISION,
                        expectedAlgorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
                        expectedDefectRuleVersion = DefectRules.RULE_VERSION
                    )
                ) {
                    val multiGroups = factsMutex.withLock {
                        loadSavedGroups(scopeKey)
                        analysingGroups = 0
                        previewGroups = emptyList()
                        progressProcessed = total
                        val visible = groups.filter { it.photos.size > 1 }
                        updateAnalysis(
                            AnalysisState.Ready(
                                groupCount = visible.size,
                                photoCount = visible.sumOf { it.photos.size }
                            )
                        )
                        visible
                    }
                    updateJobIfCached(jobId, AnalysisJobState.DONE, total, total, null, clock())
                    Log.i(
                        PERF_TAG,
                        "analysis ready scope=$scopeKey photos=$total groups=${cachedScope.groups.size} " +
                            "multiGroups=${multiGroups.size} defectPhotos=0 defectChecked=${defectChecker != null} " +
                            "cacheEnabled=true cacheHit=scope reusedGroups=${multiGroups.size} " +
                            "defectCheckedGroups=0 nimaFull=0 nimaFallback=0 " +
                            "postAnalysisMs=0 defectCheckMs=0 totalMs=${clock() - startedAtMs}"
                    )
                    diagnostics.event(
                        "analysis:done photos=$total groups=${cachedScope.groups.size} " +
                            "multi=${multiGroups.size} cache=hit " +
                            "totalMs=${clock() - startedAtMs}"
                    )
                    return@launch
                }

                val analysed = LinkedHashMap<String, AnalysedPhoto>()
                val toAnalyse = ArrayList<PhotoRef>()
                var processed = 0
                for (item in photos) {
                    val key = WorkspaceKeys.mediaKey(item.volumeName, item.mediaId)
                    val revision = WorkspaceKeys.sourceRevision(item)
                    val cached = cachedRows[key]
                    if (cached != null &&
                        cached.status == WorkspaceRepository.STATUS_VALID &&
                        cached.sourceRevision == revision
                    ) {
                        val embedding = FeatureCodec.decode(cached.embedding)
                        if (embedding != null) {
                            analysed[key] = AnalysedPhoto(embedding, cached.nimaMean?.toDouble())
                            processed++
                            continue
                        }
                    }
                    toAnalyse += PhotoRef(
                        volumeName = item.volumeName,
                        mediaId = item.mediaId,
                        uri = item.uri,
                        sourceRevision = revision
                    )
                }
                progressProcessed = processed
                updateAnalysis(AnalysisState.Analyzing(processed, total, STAGE_ANALYZING))
                // ADR-0016: publish the groups of the analysed prefix while the rest of the scope is
                // still being processed. Skipped when the decode tail is tiny (final grouping is
                // already near-instant, so repeated regrouping would only add overhead).
                startProgressivePreview(
                    jobId = jobId,
                    scope = scope,
                    expectedTotalCount = total,
                    startedAtMs = startedAtMs,
                    itemsByKey = photosByKey,
                    analysed = analysed,
                    photos = photos,
                    pendingAnalysis = toAnalyse.size
                )

                var nimaFullStripCount = 0
                var nimaFallbackCount = 0
                val freshlyAnalyzedKeys = HashSet<String>(toAnalyse.size)
                if (toAnalyse.isNotEmpty()) {
                    analysisRunner.analyze(toAnalyse.asFlow()).collect { result ->
                        var publishDue = false
                        when (result) {
                            is AnalysisResult.Success -> {
                                val path = result.diagnostics.decodePath
                                if (path.endsWith("nima=full-strip-srgb")) {
                                    nimaFullStripCount++
                                } else if (path.endsWith("nima=fallback-1536")) {
                                    nimaFallbackCount++
                                }
                                val feature = result.feature
                                freshlyAnalyzedKeys.add(feature.photo.mediaKey)
                                if (persistAnalysisCache) {
                                    repository.saveFeatureSuccess(feature, clock())
                                }
                                synchronized(lock) {
                                    analysed[feature.photo.mediaKey] =
                                        AnalysedPhoto(feature.embedding, feature.nimaMean)
                                    publishDue = progressive?.let { run ->
                                        run.jobId == jobId &&
                                            ProgressivePublishPolicy.isDue(
                                                analysedCount = analysed.size,
                                                nextAt = run.nextAt,
                                                disabled = run.disabled
                                            )
                                    } == true
                                }
                                processed++
                            }

                            is AnalysisResult.Failure -> {
                                if (persistAnalysisCache) {
                                    repository.saveFeatureFailure(result.photo, result.error, clock())
                                }
                                processed++
                                if (result.error == AnalysisFailure.PermissionLost) {
                                    throw PermissionLostSignal
                                }
                            }
                        }
                        progressProcessed = processed
                        updateAnalysis(AnalysisState.Analyzing(processed, total, STAGE_ANALYZING))
                        if (publishDue) requestProgressivePublish()
                        updateJobIfCached(jobId, AnalysisJobState.RUNNING, processed, total, null, clock())
                    }
                }

                val armedRun = synchronized(lock) { progressive }
                // Stop spending CPU on preview regrouping; the visible groups stay until the exact
                // final grouping replaces them (same input, so the list does not reshuffle).
                cancelProgressivePublishing()
                updateAnalysis(AnalysisState.Grouping(analysed.size))
                val groupingStartedAtNanos = System.nanoTime()
                if (analysed.isEmpty()) {
                    analysingGroups = 0
                    updateAnalysis(AnalysisState.Failed("没有可分析的照片，请检查照片权限或文件是否可访问"))
                    updateJobIfCached(jobId, AnalysisJobState.ERROR, processed, total, null, clock())
                    return@launch
                }

                val orderedKeys = analysed.keys.sorted()
                val groupRecords = GroupingEngine.group(
                    photoKeys = orderedKeys,
                    embeddings = orderedKeys.map { analysed.getValue(it).embedding },
                    threshold = scope.similarity
                )
                val itemsByKey = photos.associateBy { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) }
                // ADR-0016/ADR-0024: show the exact final membership while the eye/blur pass runs.
                // Reusing the grouping above keeps a cached-scope re-entry from paying a second full
                // regrouping just to fill the post-analysis wait.
                if (armedRun != null) {
                    publishGroupingPreview(armedRun.jobId, groupRecords, analysed, itemsByKey, armedRun.pendingKeys)
                }
                val multiGroupRecords = groupRecords.filter { it.photoKeys.size >= 2 }
                val reusableGroupsById = if (persistAnalysisCache && multiGroupRecords.isNotEmpty()) {
                    val existingGroups = repository.loadGroupsByIds(multiGroupRecords.map { it.groupId })
                    AnalysisCachePolicy.selectReusableMultiGroups(
                        groupRecords = groupRecords,
                        cachedGroupsById = existingGroups.groups.associateBy { it.groupId },
                        cachedMembersByGroupId = existingGroups.members.groupBy { it.groupId },
                        cachedFeaturesByKey = cachedRows,
                        freshlyAnalyzedKeys = freshlyAnalyzedKeys,
                        requireDefectCheck = defectChecker != null,
                        expectedGroupRevision = GROUP_REVISION,
                        expectedAlgorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
                        expectedDefectRuleVersion = DefectRules.RULE_VERSION
                    )
                } else {
                    emptyMap()
                }
                val groupsNeedingDefectCheck = multiGroupRecords.filter { it.groupId !in reusableGroupsById }
                // ADR-0019: silent Phase B eye/blur check on unchecked multi-photo groups only,
                // after grouping and before the final rows/Ready. Any failure degrades to unknown
                // defect states (NIMA-only) and never fails the analysis (silent integration).
                val defectStartedAtNanos = System.nanoTime()
                val defectPhotoCount = groupsNeedingDefectCheck.sumOf { it.photoKeys.size }
                val eyeCheck = checkEyeSignals(groupsNeedingDefectCheck, itemsByKey)
                if (persistAnalysisCache) {
                    persistEyeEvidence(eyeCheck, itemsByKey)
                }
                val defectCheckMs = elapsedMillis(defectStartedAtNanos)
                val persisted = buildWorkspaceGroupRows(
                    scopeKey = scopeKey,
                    groupRecords = groupRecords,
                    analysed = analysed,
                    itemsByKey = itemsByKey,
                    createdAtMs = clock(),
                    eyeByMediaKey = eyeCheck?.eyeByMediaKey.orEmpty(),
                    blurByMediaKey = eyeCheck?.blurByMediaKey.orEmpty(),
                    groupSummaryByGroupId = eyeCheck?.groupSummaryByGroupId.orEmpty(),
                    blurGroupSummaryByGroupId = eyeCheck?.blurGroupSummaryByGroupId.orEmpty(),
                    reusedGroupsById = reusableGroupsById,
                    defectChecked = eyeCheck != null
                )
                if (persistAnalysisCache) {
                    repository.replaceGroups(scopeKey, persisted.first, persisted.second)
                } else {
                    val nimaByKey = HashMap<String, Float>(analysed.size)
                    for ((key, value) in analysed) {
                        value.nimaMean?.let { nimaByKey[key] = it.toFloat() }
                    }
                    synchronized(lock) {
                        inMemoryGroups = scopeKey to WorkspaceRepository.LoadedGroups(persisted.first, persisted.second)
                        inMemoryNimaByKey = nimaByKey
                    }
                }
                val multiGroups = factsMutex.withLock {
                    loadSavedGroups(scopeKey)
                    analysingGroups = 0
                    previewGroups = emptyList()
                    val visible = groups.filter { it.photos.size > 1 }
                    updateAnalysis(
                        AnalysisState.Ready(
                            groupCount = visible.size,
                            photoCount = visible.sumOf { it.photos.size }
                        )
                    )
                    visible
                }
                updateJobIfCached(jobId, AnalysisJobState.DONE, processed, total, null, clock())
                val cacheHit = when {
                    !persistAnalysisCache -> "off"
                    reusableGroupsById.isNotEmpty() -> "partial"
                    else -> "miss"
                }
                val defectCheckedAll = if (groupsNeedingDefectCheck.isEmpty()) {
                    defectChecker != null &&
                        multiGroupRecords.isNotEmpty() &&
                        reusableGroupsById.size == multiGroupRecords.size
                } else {
                    eyeCheck != null
                }
                Log.i(
                    PERF_TAG,
                    "analysis ready scope=$scopeKey photos=$total groups=${groupRecords.size} " +
                        "multiGroups=${multiGroups.size} defectPhotos=$defectPhotoCount " +
                        "defectChecked=$defectCheckedAll " +
                        "cacheEnabled=$persistAnalysisCache cacheHit=$cacheHit reusedGroups=${reusableGroupsById.size} " +
                        "defectCheckedGroups=${groupsNeedingDefectCheck.size} " +
                        "nimaFull=$nimaFullStripCount nimaFallback=$nimaFallbackCount " +
                        "postAnalysisMs=${elapsedMillis(groupingStartedAtNanos)} " +
                        "defectCheckMs=$defectCheckMs totalMs=${clock() - startedAtMs}"
                )
                diagnostics.event(
                    "analysis:done photos=$total groups=${groupRecords.size} " +
                        "multi=${multiGroups.size} cache=$cacheHit defects=$defectPhotoCount " +
                        "totalMs=${clock() - startedAtMs}"
                )
            } catch (cancellation: CancellationException) {
                withContext(NonCancellable) {
                    val terminalState = if (stopAsError) AnalysisJobState.ERROR else AnalysisJobState.PAUSED
                    runCatching {
                        updateJobIfCached(
                            jobId, terminalState, progressProcessed, progressTotal,
                            currentDay = null, updatedAtMs = clock()
                        )
                    }
                }
                throw cancellation
            } catch (permissionLost: PermissionLostSignal) {
                pausedScope = scope
                analysingGroups = 0
                diagnostics.event(
                    "analysis:paused reason=permission_lost " +
                        "processed=$progressProcessed/$progressTotal"
                )
                updateAnalysis(AnalysisState.Paused("照片访问权限已变更，请重新授权后继续"))
                runCatching {
                    updateJobIfCached(
                        jobId, AnalysisJobState.PAUSED, progressProcessed, progressTotal,
                        currentDay = null, updatedAtMs = clock()
                    )
                }
            } catch (error: Exception) {
                analysingGroups = 0
                diagnostics.failure(
                    "analysis:failed stage=run storage=${isStorageError(error)} " +
                        "processed=$progressProcessed/$progressTotal",
                    error
                )
                updateAnalysis(
                    if (isStorageError(error)) {
                        AnalysisState.StorageFull("存储空间不足，请清理后重试")
                    } else {
                        AnalysisState.Failed(error.message ?: "整理失败，请重试")
                    }
                )
                runCatching {
                    updateJobIfCached(
                        jobId, AnalysisJobState.ERROR, progressProcessed, progressTotal,
                        currentDay = null, updatedAtMs = clock()
                    )
                }
            } finally {
                cancelProgressivePublishing()
                if (activeJobId == jobId) activeJob = null
            }
        }
        activeJob = job
    }

    private suspend fun upsertJobIfCached(job: AnalysisJobEntity) {
        if (persistAnalysisCache) repository.upsertJob(job)
    }

    private suspend fun updateJobIfCached(
        jobId: String,
        state: AnalysisJobState,
        processed: Int,
        total: Int,
        currentDay: String?,
        updatedAtMs: Long,
        retryAfterMs: Long? = null
    ) {
        if (persistAnalysisCache) {
            repository.updateJob(jobId, state, processed, total, currentDay, updatedAtMs, retryAfterMs)
        }
    }

    // ---------------------------------------------------------------- draft / auto pick

    override fun setDraft(groupId: String, keptMediaIds: Set<Long>) {
        synchronized(lock) {
            val group = groups.firstOrNull { it.groupId == groupId } ?: return
            if (group.photos.size < 2) return
            if (draft.isEmpty()) draftPermissionEpoch = permissionEpoch()
            val validIds = group.photos.mapTo(HashSet()) { it.mediaId }
            draft[groupId] = keptMediaIds.filterTo(LinkedHashSet()) { it in validIds }
            if (groupId !in draftSnapshots) draftSnapshots[groupId] = snapshotOfLocked(group)
            undoSnapshot = null
            publishLocked()
        }
    }

    override fun clearDraft() {
        synchronized(lock) {
            draft = LinkedHashMap()
            draftSnapshots = HashMap()
            draftPermissionEpoch = -1
            undoSnapshot = null
            publishLocked()
        }
    }

    override suspend fun autoPick(count: Int): AutoPickResult {
        val startedAtNanos = System.nanoTime()
        val selection = AutoPickSelector.select(groups, draft, analysingGroups, count)
        if (selection.groupIds.isNotEmpty()) {
            synchronized(lock) {
                if (draft.isEmpty()) draftPermissionEpoch = permissionEpoch()
                for (groupId in selection.groupIds) {
                    val group = groups.firstOrNull { it.groupId == groupId } ?: continue
                    val recommended = group.recommendedMediaId ?: continue
                    draft[groupId] = setOf(recommended)
                    if (groupId !in draftSnapshots) draftSnapshots[groupId] = snapshotOfLocked(group)
                }
                undoSnapshot = null
                publishLocked()
            }
        }
        // QA reads this for the D5 "<300ms for 100 groups, cached only" acceptance (HANDOFF §7.4).
        Log.d(
            TAG,
            "autoPick groups=${selection.groupIds.size} available=${selection.available} " +
                "ms=${elapsedMillis(startedAtNanos)}"
        )
        return AutoPickResult(
            appliedGroupIds = selection.groupIds,
            requested = count,
            available = selection.available,
            message = selection.message
        )
    }

    // ---------------------------------------------------------------- save / undo

    override suspend fun save(): SaveResult {
        val startedAtNanos = System.nanoTime()
        val currentScope = scope ?: return SaveResult(0, 0, 0, SaveError.Unexpected("尚未开始整理"))
        val context = synchronized(lock) {
            if (draft.isEmpty()) return SaveResult(0, 0, 0, SaveError.EmptyKeep(emptyList()))
            val groupsById = groups.associateBy { it.groupId }
            val requests = draft.mapNotNull { (groupId, kept) ->
                val group = groupsById[groupId] ?: return@mapNotNull null
                val snapshot = draftSnapshots[groupId] ?: snapshotOfLocked(group)
                SaveGroupRequest(
                    groupId = groupId,
                    members = snapshot.members.map { member ->
                        SaveMemberSnapshot(
                            volumeName = member.volumeName,
                            mediaId = member.mediaId,
                            sourceRevision = member.sourceRevision,
                            expectedDecisionRevision = member.expectedDecisionRevision
                        )
                    },
                    keptMediaIds = kept
                )
            }
            if (requests.isEmpty()) return SaveResult(0, 0, 0, SaveError.Unexpected("草稿组已不存在"))
            val currentPermission = permissionState.current()
            SaveContext(
                request = SaveRequest(
                    permissionUnchanged = currentPermission != MediaPermissionState.NONE &&
                        currentPermission.ordinal == draftPermissionEpoch,
                    groups = requests
                ),
                draftBefore = draft.toMap(),
                snapshotsBefore = HashMap(draftSnapshots)
            )
        }

        val plan = try {
            repository.saveDecisions(context.request, clock())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            Log.w(TAG, "save failed groups=${context.request.groups.size} ms=${elapsedMillis(startedAtNanos)}", error)
            diagnostics.failure("save:failed groups=${context.request.groups.size}", error)
            return SaveResult(0, 0, 0, SaveError.Database(error.message ?: "保存失败，请重试"))
        }

        return when (plan) {
            is SavePlan.Rejected -> {
                Log.i(
                    TAG,
                    "save rejected groups=${context.request.groups.size} reason=${plan.error::class.simpleName} " +
                        "ms=${elapsedMillis(startedAtNanos)}"
                )
                diagnostics.event(
                    "save:rejected groups=${context.request.groups.size} " +
                        "reason=${plan.error::class.simpleName}"
                )
                SaveResult(0, 0, 0, plan.error)
            }

            is SavePlan.Ready -> {
                val result = SaveResult(
                    savedGroups = context.request.groups.size,
                    keptCount = plan.keptCount,
                    pendingCount = plan.pendingCount
                )
                diagnostics.event(
                    "save:done groups=${result.savedGroups} kept=${result.keptCount} " +
                        "pending=${result.pendingCount}"
                )
                val scopeKey = WorkspaceKeys.scopeKey(currentScope)
                try {
                    loadSavedGroups(scopeKey)
                } catch (error: Exception) {
                    // The save is committed; keep an accurate in-memory view from the draft.
                    synchronized(lock) {
                        groups = groups.map { group ->
                            val kept = context.draftBefore[group.groupId] ?: return@map group
                            group.copy(state = WorkspaceGroupState.SAVED, keptMediaIds = kept)
                        }
                    }
                }
                synchronized(lock) {
                    undoSnapshot = UndoSnapshot(
                        prior = plan.prior,
                        // D6 B4: expected post-save rows, verified again inside the undo transaction.
                        savedRows = plan.writes.map { write ->
                            SavedDecisionRow(
                                volumeName = write.volumeName,
                                mediaId = write.mediaId,
                                decision = write.decision,
                                decisionRevision = write.decisionRevision
                            )
                        },
                        draftBefore = context.draftBefore,
                        snapshotsBefore = context.snapshotsBefore
                    )
                    draft = LinkedHashMap()
                    draftSnapshots = HashMap()
                    draftPermissionEpoch = -1
                    lastSave = result
                    publishLocked()
                }
                // QA reads this for the D5 "save transaction <300ms" acceptance (HANDOFF §7.4).
                Log.i(
                    TAG,
                    "save groups=${result.savedGroups} kept=${result.keptCount} pending=${result.pendingCount} " +
                        "ms=${elapsedMillis(startedAtNanos)}"
                )
                result
            }
        }
    }

    override suspend fun loadSummary(scope: AnalysisScope): HomeSummary {
        if (persistAnalysisCache) return repository.loadSummary(scope)
        val scopeKey = WorkspaceKeys.scopeKey(scope)
        val (groupsOverride, nimaOverride) = synchronized(lock) {
            val loaded = inMemoryGroups?.takeIf { it.first == scopeKey }?.second
            val scores = if (loaded != null) inMemoryNimaByKey else emptyMap()
            loaded to scores
        }
        return repository.loadSummary(
            scope = scope,
            allowAnalysisCacheReads = false,
            overrideLoadedGroups = groupsOverride,
            overrideNimaByMediaKey = nimaOverride
        )
    }

    override suspend fun refreshFacts() = factsMutex.withLock {
        val currentScope = scope ?: return@withLock
        val photos = repository.photosInScope(currentScope)
        val pending = repository.decisionsByMediaIds(photos.map { it.mediaId })
            .filterValues { it.decision == PhotoDecision.PENDING }.keys.toSet()
        val pendingCount = repository.pendingDeletionCount()
        synchronized(lock) {
            if (scope == currentScope) {
                pendingDeletionCount = pendingCount
                progressive?.pendingKeys = pending
                previewGroups = filterPending(previewGroups, pending)
                publishLocked()
            }
        }
        if (scope == currentScope && analysisState is AnalysisState.Ready) {
            loadSavedGroups(WorkspaceKeys.scopeKey(currentScope))
            synchronized(lock) { publishLocked() }
        }
    }

    override suspend fun undoLastSave(): UndoResult {
        val startedAtNanos = System.nanoTime()
        val snapshot = synchronized(lock) { undoSnapshot } ?: return UndoResult(false, "没有可撤销的保存")
        val currentScope = scope ?: return UndoResult(false, "没有可撤销的保存")
        val applied = try {
            repository.undoDecisions(snapshot.prior, snapshot.savedRows, clock())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            return UndoResult(false, "撤销失败，请重试")
        }
        if (!applied) {
            // The save facts changed (D6 restore/delete or another writer): never overwrite them.
            synchronized(lock) { undoSnapshot = null }
            return UndoResult(false, "选择已更新，无法撤销")
        }
        synchronized(lock) {
            undoSnapshot = null
            draft = LinkedHashMap(snapshot.draftBefore)
            draftSnapshots = HashMap(snapshot.snapshotsBefore)
            draftPermissionEpoch = if (draft.isEmpty()) -1 else permissionEpoch()
            lastSave = null
        }
        runCatching { loadSavedGroups(WorkspaceKeys.scopeKey(currentScope)) }
        synchronized(lock) { publishLocked() }
        Log.i(TAG, "undo photos=${snapshot.prior.size} ms=${elapsedMillis(startedAtNanos)}")
        return UndoResult(true)
    }

    override fun discardUndo() {
        synchronized(lock) { undoSnapshot = null }
    }

    // ---------------------------------------------------------------- progressive preview (ADR-0016)

    /**
     * Arms the progressive preview for [jobId]: the analysed-photo map is shared with the analysis
     * collector, and regroupings run on a background coroutine, never on the analysis pipeline.
     * Skipped when the decode tail is tiny (the exact final grouping is already near-instant).
     */
    private suspend fun startProgressivePreview(
        jobId: String,
        scope: AnalysisScope,
        expectedTotalCount: Int,
        startedAtMs: Long,
        itemsByKey: Map<String, MediaItemEntity>,
        analysed: LinkedHashMap<String, AnalysedPhoto>,
        photos: List<MediaItemEntity>,
        pendingAnalysis: Int
    ) {
        if (!ProgressivePublishPolicy.shouldArm(expectedTotalCount, analysed.size, pendingAnalysis)) return
        // ADR-0010: a staged-for-deletion photo never appears in the similar preview, even while the
        // scope is being analysed (the persisted assembly filters the same rows).
        val pendingKeys = runCatching {
            repository.decisionsByMediaIds(photos.map { it.mediaId })
        }.getOrDefault(emptyMap())
            .filterValues { it.decision == PhotoDecision.PENDING }
            .keys
            .toSet()
        synchronized(lock) {
            progressive = ProgressiveRun(
                jobId = jobId,
                scope = scope,
                itemsByKey = itemsByKey,
                expectedTotalCount = expectedTotalCount,
                startedAtMs = startedAtMs,
                analysed = analysed,
                pendingKeys = pendingKeys
            )
        }
        // No publish here: a decode tail triggers one on its first result (the cached prefix already
        // clears the first threshold) and a fully cached scope gets its exact membership published
        // from the final grouping below, so nothing is regrouped twice for the same screen.
    }

    /** Coalesces publish requests: one regroup at a time, plus at most one follow-up. */
    private fun requestProgressivePublish() {
        if (progressivePublishJob?.isActive == true) {
            progressivePublishAgain = true
            return
        }
        progressivePublishJob = controllerScope.launch {
            do {
                progressivePublishAgain = false
                publishProgressiveGroups()
            } while (progressivePublishAgain)
        }
    }

    private fun publishProgressiveGroups() {
        val snapshot = synchronized(lock) {
            val run = progressive ?: return
            ProgressiveSnapshot(
                jobId = run.jobId,
                scope = run.scope,
                itemsByKey = run.itemsByKey,
                analysed = LinkedHashMap(run.analysed),
                pendingKeys = run.pendingKeys
            )
        }
        if (snapshot.analysed.size < ProgressivePublishPolicy.FIRST_PUBLISH_AT) return
        val startedAtNanos = System.nanoTime()
        val groups = runCatching {
            ProgressivePreview.buildGroups(
                analysed = snapshot.analysed,
                itemsByKey = snapshot.itemsByKey,
                pendingKeys = snapshot.pendingKeys,
                threshold = snapshot.scope.similarity
            )
        }.getOrElse { error ->
            Log.w(TAG, "progressive preview build failed analysed=${snapshot.analysed.size}", error)
            return
        }
        val costMs = elapsedMillis(startedAtNanos)
        synchronized(lock) {
            val run = progressive ?: return
            if (run.jobId != snapshot.jobId) return
            previewGroups = filterPending(groups, run.pendingKeys)
            val analysedCount = snapshot.analysed.size
            val perPhotoMs = ((clock() - run.startedAtMs) / maxOf(1, progressProcessed)).coerceAtLeast(1)
            val expectedTotalMs = perPhotoMs * run.expectedTotalCount
            val gap = ProgressivePublishPolicy.nextGap(
                analysedCount = analysedCount,
                costMs = costMs,
                expectedTotalCount = run.expectedTotalCount,
                expectedTotalMs = expectedTotalMs
            )
            if (gap == null) {
                run.disabled = true
            } else {
                run.nextAt = analysedCount + gap
            }
            publishLocked()
            Log.i(
                TAG,
                "progressive preview groups=${groups.size} analysed=$analysedCount costMs=$costMs " +
                    "nextAt=${run.nextAt} disabled=${run.disabled}"
            )
        }
    }

    /** Publishes the already computed final grouping as the preview shown during the eye pass. */
    private fun publishGroupingPreview(
        jobId: String,
        records: List<SimilarGroup>,
        analysed: Map<String, AnalysedPhoto>,
        itemsByKey: Map<String, MediaItemEntity>,
        pendingKeys: Set<String>
    ) {
        val groups = runCatching {
            ProgressivePreview.fromRecords(records, analysed, itemsByKey, pendingKeys)
        }.getOrElse { error ->
            Log.w(TAG, "grouping preview build failed records=${records.size}", error)
            return
        }
        synchronized(lock) {
            if (activeJobId != jobId) return
            previewGroups = filterPending(groups, pendingKeys)
            publishLocked()
            Log.i(TAG, "grouping preview groups=${groups.size} photos=${analysed.size}")
        }
    }

    private fun filterPending(groups: List<WorkspaceGroup>, pending: Set<String>): List<WorkspaceGroup> =
        groups.mapNotNull { group ->
            val photos = group.photos.filter { it.mediaKey !in pending }
            if (photos.size < 2) null else group.copy(
                photos = photos,
                recommendedMediaId = group.recommendedMediaId?.takeIf { id -> photos.any { it.mediaId == id } }
            )
        }

    /** Drops the progressive preview of the current run; already visible groups stay on screen. */
    private fun cancelProgressivePublishing() {
        progressivePublishJob?.cancel()
        progressivePublishJob = null
        progressivePublishAgain = false
        synchronized(lock) { progressive = null }
    }

    // ---------------------------------------------------------------- persistence mapping

    private suspend fun loadSavedGroups(scopeKey: String) {
        val loaded = if (persistAnalysisCache) {
            repository.loadGroups(scopeKey)
        } else {
            synchronized(lock) {
                inMemoryGroups?.takeIf { it.first == scopeKey }?.second
                    ?: WorkspaceRepository.LoadedGroups(emptyList(), emptyList())
            }
        }
        val mediaIds = loaded.members.map { it.mediaId }.distinct()
        val itemsByKey = repository.photosByMediaIds(mediaIds)
            .associateBy { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) }
        decisionsByKey = repository.decisionsByMediaIds(mediaIds)
        pendingDeletionCount = runCatching { repository.pendingDeletionCount() }.getOrDefault(0)
        val built = WorkspaceAssembly.buildGroups(
            groups = loaded.groups,
            members = loaded.members,
            itemsByMediaKey = itemsByKey,
            decisionsByMediaKey = decisionsByKey
        )
        synchronized(lock) {
            groups = built
            val existing = built.mapTo(HashSet()) { it.groupId }
            draft.keys.retainAll(existing)
            draftSnapshots.keys.retainAll(draft.keys)
        }
    }

    // ---------------------------------------------------------------- defect signals (ADR-0019)

    /**
     * Runs the injected Phase B eye check over the multi-photo groups of this run. Returns null when
     * no checker is wired or the check fails for any reason: the caller then persists NIMA-only
     * recommendations with unknown eye states and never fails the analysis (silent integration).
     */
    private suspend fun checkEyeSignals(
        groupRecords: List<SimilarGroup>,
        itemsByKey: Map<String, MediaItemEntity>
    ): DefectCheckResult? {
        val checker = defectChecker ?: return null
        val groups = groupRecords.mapNotNull { record ->
            if (record.photoKeys.size < 2) return@mapNotNull null
            val photos = record.photoKeys.mapNotNull { key ->
                val item = itemsByKey[key] ?: return@mapNotNull null
                PhotoRef(
                    volumeName = item.volumeName,
                    mediaId = item.mediaId,
                    uri = item.uri,
                    sourceRevision = WorkspaceKeys.sourceRevision(item)
                )
            }
            if (photos.size < 2) return@mapNotNull null
            DefectCheckGroup(groupId = record.groupId, photos = photos)
        }
        if (groups.isEmpty()) return null
        return try {
            checker.check(groups)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            Log.w(TAG, "eye check failed groups=${groups.size}; falling back to NIMA-only", error)
            null
        }
    }

    /** Best-effort write of each checked photo's eye+blur evidence JSON into the analysis cache. */

    private suspend fun persistEyeEvidence(
        eyeCheck: DefectCheckResult?,
        itemsByKey: Map<String, MediaItemEntity>
    ) {
        if (eyeCheck == null) return
        val mediaKeys = eyeCheck.eyeByMediaKey.keys + eyeCheck.blurByMediaKey.keys
        val updates = mediaKeys.mapNotNull { mediaKey ->
            val item = itemsByKey[mediaKey] ?: return@mapNotNull null
            QualitySignalsUpdate(
                volumeName = item.volumeName,
                mediaId = item.mediaId,
                sourceRevision = WorkspaceKeys.sourceRevision(item),
                qualitySignals = DefectCodec.encodePhotoSignals(
                    eye = eyeCheck.eyeByMediaKey[mediaKey],
                    blur = eyeCheck.blurByMediaKey[mediaKey]
                )
            )
        }
        if (updates.isEmpty()) return
        try {
            repository.saveQualitySignals(updates)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            // Cache enrichment only: the in-memory evidence still produced this run's recommendation.
            Log.w(TAG, "persisting eye evidence failed photos=${updates.size}", error)
        }
    }

    // ---------------------------------------------------------------- state plumbing

    private fun isStorageError(error: Throwable): Boolean {
        if (error is SQLiteFullException) return true
        if (error is IOException) {
            val message = error.message.orEmpty()
            return message.contains("ENOSPC", ignoreCase = true) ||
                message.contains("No space left", ignoreCase = true)
        }
        return false
    }

    private fun updateAnalysis(next: AnalysisState) {
        synchronized(lock) {
            analysisState = next
            publishLocked()
        }
    }

    private fun publishLocked() {
        val draftCopy = draft.toMap()
        _state.value = WorkspaceState(
            scope = scope,
            analysis = analysisState,
            groups = groups,
            counts = WorkspaceAssembly.counts(
                groups,
                draftCopy,
                analysingGroups,
                pendingDeletionPhotos = pendingDeletionCount
            ),
            draft = draftCopy,
            lastSave = lastSave,
            previewGroups = previewGroups
        )
    }

    private fun snapshotOfLocked(group: WorkspaceGroup): DraftSnapshot = DraftSnapshot(
        groupId = group.groupId,
        members = group.photos.map { photo ->
            DraftMemberSnapshot(
                volumeName = photo.volumeName,
                mediaId = photo.mediaId,
                sourceRevision = photo.sourceRevision,
                expectedDecisionRevision = decisionsByKey[photo.mediaKey]?.decisionRevision ?: 0
            )
        }
    )

    private fun permissionEpoch(): Int = permissionState.current().ordinal

    private fun elapsedMillis(startedAtNanos: Long): Long =
        (System.nanoTime() - startedAtNanos) / 1_000_000

    private fun emptyWorkspaceState() = WorkspaceState(
        scope = null,
        analysis = AnalysisState.Idle,
        groups = emptyList(),
        counts = WorkspaceCounts(
            pendingGroups = 0,
            autoPickableGroups = 0,
            manualPendingGroups = 0,
            touchedGroups = 0,
            analyzingGroups = 0,
            savedGroups = 0,
            singleKeepGroups = 0
        ),
        draft = emptyMap(),
        lastSave = null
    )

    /** ADR-0016 working state of one analysis run's progressive preview (guarded by [lock]). */
    private class ProgressiveRun(
        val jobId: String,
        val scope: AnalysisScope,
        val itemsByKey: Map<String, MediaItemEntity>,
        val expectedTotalCount: Int,
        val startedAtMs: Long,
        /** Shared with the analysis collector: updated under [lock] for every analysed photo. */
        val analysed: LinkedHashMap<String, AnalysedPhoto>,
        var pendingKeys: Set<String>
    ) {
        var nextAt: Int = ProgressivePublishPolicy.FIRST_PUBLISH_AT
        var disabled: Boolean = false
    }

    /** Immutable copy the background publish works on, so the collector never blocks on grouping. */
    private class ProgressiveSnapshot(
        val jobId: String,
        val scope: AnalysisScope,
        val itemsByKey: Map<String, MediaItemEntity>,
        val analysed: LinkedHashMap<String, AnalysedPhoto>,
        val pendingKeys: Set<String>
    )

    private data class DraftMemberSnapshot(
        val volumeName: String,
        val mediaId: Long,
        val sourceRevision: String,
        val expectedDecisionRevision: Int
    )

    private data class DraftSnapshot(
        val groupId: String,
        val members: List<DraftMemberSnapshot>
    )

    private data class UndoSnapshot(
        val prior: List<PriorDecisionState>,
        /** D6 B4: exactly what the save wrote, re-verified before restoring [prior]. */
        val savedRows: List<SavedDecisionRow>,
        val draftBefore: Map<String, Set<Long>>,
        val snapshotsBefore: Map<String, DraftSnapshot>
    )

    private data class SaveContext(
        val request: SaveRequest,
        val draftBefore: Map<String, Set<Long>>,
        val snapshotsBefore: Map<String, DraftSnapshot>
    )

    private object PermissionLostSignal : Exception("photo permission lost during analysis")

    private companion object {
        const val TAG = "SweepPhoto"

        /** QA/perf channel (S4-2 cost gate): analysis phase boundaries and Phase B defect-check cost. */
        const val PERF_TAG = "SweepPhotoPerf"
        const val STAGE_ANALYZING = "分析中"
        const val INTERRUPTED_JOB_GRACE_MS = 60_000L
    }
}

/** Revision of the persisted group-row mapping (bump when the mapping itself changes). */
private const val GROUP_REVISION = 1

/**
 * Pure persistence mapping from one grouping run to `similar_groups` / `similar_group_members`
 * (no Room access, no Android), extracted so the ADR-0019 recommendation/persistence contract is
 * testable on the JVM.
 *
 * Recommendation goes through [DefectSelectionPolicy]: multi-photo groups recommend the highest NIMA
 * among non-closed photos (unknown/no-face/partial are never excluded), an all-closed group falls
 * back to NIMA-only, and no valid NIMA means no recommendation. Auto-pick is not part of this
 * mapping: it still selects every deletable photo except the recommendation, closed photos included.
 *
 * @param eyeByMediaKey Phase B evidence; a missing entry is treated as [EyeState.UNKNOWN]. Empty when
 *   no check ran, which reproduces the exact pre-S3 NIMA-only recommendation.
 * @param defectChecked true only when the eye check completed for this run; single-photo groups and
 *   unchecked runs persist `defectRuleVersion = 0` / `qualitySummary = null`.
 */
/** Combines the internal eye/blur summaries for one group; single-signal runs keep their old shape. */
internal fun mergeQualitySummaries(eye: String?, blur: String?): String? = when {
    eye == null -> blur
    blur == null -> eye
    else -> """{"eye":$eye,"blur":$blur}"""
}

internal fun buildWorkspaceGroupRows(
    scopeKey: String,
    groupRecords: List<SimilarGroup>,
    analysed: Map<String, AnalysedPhoto>,
    itemsByKey: Map<String, MediaItemEntity>,
    createdAtMs: Long,
    eyeByMediaKey: Map<String, EyeEvidence> = emptyMap(),
    blurByMediaKey: Map<String, BlurEvidence> = emptyMap(),
    groupSummaryByGroupId: Map<String, String> = emptyMap(),
    blurGroupSummaryByGroupId: Map<String, String> = emptyMap(),
    reusedGroupsById: Map<String, SimilarGroupEntity> = emptyMap(),
    defectChecked: Boolean = false
): Pair<List<SimilarGroupEntity>, List<SimilarGroupMemberEntity>> {
    val groups = ArrayList<SimilarGroupEntity>(groupRecords.size)
    val members = ArrayList<SimilarGroupMemberEntity>()
    for (record in groupRecords) {
        val photoItems = record.photoKeys.mapNotNull { itemsByKey[it] }
        if (photoItems.isEmpty()) continue
        val multi = photoItems.size > 1
        val reused = if (multi) reusedGroupsById[record.groupId] else null
        groups += if (reused != null) {
            reused.copy(
                scopeKey = scopeKey,
                day = photoItems.maxOf { it.dateKey }
            )
        } else {
            val recommendation = if (multi) {
                DefectSelectionPolicy.recommend(
                    record.photoKeys.mapNotNull { key ->
                        val nimaMean = analysed[key]?.nimaMean ?: return@mapNotNull null
                        val eye = eyeByMediaKey[key]
                        val blur = blurByMediaKey[key]
                        DefectSelectionPolicy.RecommendationCandidate(
                            mediaKey = key,
                            nimaMean = nimaMean,
                            eyeState = eye?.state ?: EyeState.UNKNOWN,
                            blurState = blur?.state ?: BlurState.UNKNOWN,
                            minEyeBlink = eye?.minEyeBlink,
                            faceRatio = blur?.faceRatio,
                            fullRatio = blur?.fullRatio,
                            confound = blur?.confound ?: false
                        )
                    }
                )
            } else {
                null
            }
            val recommendedItem = recommendation?.mediaKey?.let { itemsByKey[it] }
            val checked = defectChecked && multi
            SimilarGroupEntity(
                groupId = record.groupId,
                scopeKey = scopeKey,
                day = photoItems.maxOf { it.dateKey },
                revision = GROUP_REVISION,
                algorithmVersion = AnalysisVersions.ANALYSIS_VERSION,
                recommendedVolumeName = recommendedItem?.volumeName,
                recommendedMediaId = recommendedItem?.mediaId,
                confidence = recommendation?.mediaKey?.let { analysed[it]?.nimaMean?.toFloat() },
                defectRuleVersion = if (checked) DefectRules.RULE_VERSION else 0,
                qualitySummary = if (checked) {
                    mergeQualitySummaries(
                        eye = groupSummaryByGroupId[record.groupId],
                        blur = blurGroupSummaryByGroupId[record.groupId]
                    )
                } else {
                    null
                },
                createdAtMs = createdAtMs
            )
        }
        record.photoKeys.forEachIndexed { position, key ->
            val item = itemsByKey[key] ?: return@forEachIndexed
            members += SimilarGroupMemberEntity(
                groupId = record.groupId,
                volumeName = item.volumeName,
                mediaId = item.mediaId,
                position = position
            )
        }
    }
    return groups to members
}

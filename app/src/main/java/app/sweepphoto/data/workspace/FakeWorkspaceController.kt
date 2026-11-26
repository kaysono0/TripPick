package app.sweepphoto.data.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.min

/**
 * Debug/test fixture for the D5 contract: a fully in-memory [WorkspaceController] with sample
 * 18-photo groups so the workspace UI can be built and previewed before the real analysis path is
 * wired. It is **not** part of the production data path: [app.sweepphoto.AppContainer] always
 * creates the Room-backed controller. Nothing here touches Room, MediaStore or the analysis
 * pipeline.
 *
 * The sample never overwrites decisions on re-analysis and never deletes anything, mirroring the
 * real controller's observable behaviour (draft → save → saved/undo).
 */
class FakeWorkspaceController(
    initialState: WorkspaceState = SampleWorkspaceStates.ready()
) : WorkspaceController {

    private val _state = MutableStateFlow(initialState)
    override val state: StateFlow<WorkspaceState> = _state.asStateFlow()

    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var groups: List<WorkspaceGroup> = initialState.groups
    private var draft: LinkedHashMap<String, Set<Long>> = LinkedHashMap()
    private var analysis: AnalysisState = initialState.analysis
    private var lastSave: SaveResult? = initialState.lastSave
    private var permissionEpoch = FakePermissionEpoch.READY
    private var draftPermissionEpoch = -1
    private var activeJob: Job? = null
    private var jobCounter = 0
    private var undo: FakeUndo? = null

    override suspend fun start(scope: AnalysisScope): String {
        val target = _state.value
        if (target.scope != scope) {
            groups = emptyList()
            draft = LinkedHashMap()
            lastSave = null
            undo = null
        }
        activeJob?.cancel()
        val jobId = "fake-job-${++jobCounter}"
        _state.value = _state.value.copy(
            scope = scope,
            analysis = AnalysisState.Preparing(target.groups.sumOf { it.photos.size }),
            groups = groups,
            draft = draft.toMap(),
            lastSave = null
        )
        activeJob = workerScope.launch {
            try {
                val total = maxOf(groups.sumOf { it.photos.size }, SAMPLE_PHOTO_COUNT)
                publishAnalysis(AnalysisState.Preparing(total))
                delay(SIMULATED_STEP_MS)
                for (index in 1..total) {
                    publishAnalysis(AnalysisState.Analyzing(index, total, STAGE_ANALYZING))
                    delay(SIMULATED_STEP_MS)
                }
                publishAnalysis(AnalysisState.Grouping(total))
                delay(SIMULATED_STEP_MS)
                if (groups.isEmpty()) groups = SampleWorkspaceStates.sampleGroups()
                analysis = AnalysisState.Ready(groupCount = multiCount(), photoCount = multiPhotoCount())
                publish()
            } catch (cancellation: CancellationException) {
                throw cancellation
            }
        }
        return jobId
    }

    override fun pause() {
        if (activeJob?.isActive != true) return
        activeJob?.cancel()
        activeJob = null
        publishAnalysis(AnalysisState.Paused("已暂停（示范数据）"))
    }

    override fun resume() {
        if (activeJob?.isActive == true) return
        val current = _state.value
        val scope = current.scope ?: return
        val total = maxOf(groups.sumOf { it.photos.size }, SAMPLE_PHOTO_COUNT)
        activeJob = workerScope.launch {
            publishAnalysis(AnalysisState.Analyzing(min(total, 1), total, STAGE_ANALYZING))
            delay(SIMULATED_STEP_MS)
            if (groups.isEmpty()) groups = SampleWorkspaceStates.sampleGroups()
            analysis = AnalysisState.Ready(groupCount = multiCount(), photoCount = multiPhotoCount())
            publish()
        }
        publishAnalysis(AnalysisState.Analyzing(0, total, STAGE_ANALYZING))
    }

    override fun cancel() {
        activeJob?.cancel()
        activeJob = null
        analysis = AnalysisState.Idle
        publish()
    }

    override fun setDraft(groupId: String, keptMediaIds: Set<Long>) {
        val group = groups.firstOrNull { it.groupId == groupId } ?: return
        if (group.photos.size < 2) return
        if (draft.isEmpty()) draftPermissionEpoch = permissionEpoch
        val valid = group.photos.map { it.mediaId }.toSet()
        draft[groupId] = keptMediaIds.filterTo(LinkedHashSet()) { it in valid }
        undo = null
        publish()
    }

    override fun clearDraft() {
        draft = LinkedHashMap()
        draftPermissionEpoch = -1
        undo = null
        publish()
    }

    override suspend fun autoPick(count: Int): AutoPickResult {
        val selection = AutoPickSelector.select(groups, draft, analyzingGroups = 0, requested = count)
        if (selection.groupIds.isNotEmpty()) {
            if (draft.isEmpty()) draftPermissionEpoch = permissionEpoch
            for (groupId in selection.groupIds) {
                val group = groups.firstOrNull { it.groupId == groupId } ?: continue
                val recommended = group.recommendedMediaId ?: continue
                draft[groupId] = setOf(recommended)
            }
            undo = null
            publish()
        }
        return AutoPickResult(
            appliedGroupIds = selection.groupIds,
            requested = count,
            available = selection.available,
            message = selection.message
        )
    }

    override suspend fun save(): SaveResult {
        if (draft.isEmpty()) return SaveResult(0, 0, 0, SaveError.EmptyKeep(emptyList()))
        val emptyGroups = draft.filterValues { it.isEmpty() }.keys.toList()
        if (emptyGroups.isNotEmpty()) return SaveResult(0, 0, 0, SaveError.EmptyKeep(emptyGroups))
        if (draftPermissionEpoch != permissionEpoch) {
            return SaveResult(0, 0, 0, SaveError.PermissionChanged)
        }
        val prior = groups
        val draftBefore = draft.toMap()
        var keptCount = 0
        var pendingCount = 0
        val saved = groups.map { group ->
            val kept = draft[group.groupId] ?: return@map group
            keptCount += kept.size
            pendingCount += (group.photos.size - kept.size)
            group.copy(state = WorkspaceGroupState.SAVED, keptMediaIds = kept)
        }
        groups = saved
        undo = FakeUndo(prior, draftBefore)
        draft = LinkedHashMap()
        lastSave = SaveResult(draftBefore.size, keptCount, pendingCount)
        analysis = AnalysisState.Ready(groupCount = multiCount(), photoCount = multiPhotoCount())
        publish()
        return lastSave ?: SaveResult(0, 0, 0)
    }

    override suspend fun undoLastSave(): UndoResult {
        val snapshot = undo ?: return UndoResult(false, "没有可撤销的保存")
        undo = null
        groups = snapshot.groupsBefore
        draft = LinkedHashMap(snapshot.draftBefore)
        lastSave = null
        publish()
        return UndoResult(true)
    }

    override fun discardUndo() {
        undo = null
    }

    override suspend fun refreshFacts() {
        // In-memory fixture: nothing cached to reload; republish so collectors see a fresh value.
        publish()
    }

    private fun publishAnalysis(next: AnalysisState) {
        analysis = next
        publish()
    }

    private fun publish() {
        _state.value = WorkspaceState(
            scope = _state.value.scope,
            analysis = analysis,
            groups = groups,
            counts = WorkspaceAssembly.counts(groups, draft, analyzingGroups = 0),
            draft = draft.toMap(),
            lastSave = lastSave
        )
    }

    private data class FakeUndo(
        val groupsBefore: List<WorkspaceGroup>,
        val draftBefore: Map<String, Set<Long>>
    )

    private object FakePermissionEpoch {
        const val READY = 2
    }

    override suspend fun loadSummary(scope: AnalysisScope): HomeSummary {
        val multi = groups.filter { it.photos.size > 1 }
        val photos = multi.sumOf { it.photos.size }
        return HomeSummary(
            groupCount = multi.size,
            photoCount = photos,
            totalBytes = photos * 4_200_000L,
            pendingCount = 0,
            pendingBytes = 0,
            coverUris = multi.flatMap { group -> group.photos.map { it.uri } }.take(3)
        )
    }

    private fun multiCount(): Int = groups.count { it.photos.size > 1 }

    private fun multiPhotoCount(): Int = groups.filter { it.photos.size > 1 }.sumOf { it.photos.size }

    private companion object {
        const val SAMPLE_PHOTO_COUNT = 18
        const val SIMULATED_STEP_MS = 15L
        const val STAGE_ANALYZING = "分析中"
    }
}

/** Sample 18-photo / 5-multi-group workspace used by UI previews and the fake controller. */
object SampleWorkspaceStates {

    fun ready(): WorkspaceState {
        val groups = sampleGroups()
        val multi = groups.filter { it.photos.size > 1 }
        return WorkspaceState(
            scope = AnalysisScope("2026-10-21", "2026-10-22"),
            analysis = AnalysisState.Ready(
                groupCount = multi.size,
                photoCount = multi.sumOf { it.photos.size }
            ),
            groups = groups,
            counts = WorkspaceAssembly.counts(groups, emptyMap(), analyzingGroups = 0),
            draft = emptyMap(),
            lastSave = null
        )
    }

    fun idle(): WorkspaceState = WorkspaceState(
        scope = null,
        analysis = AnalysisState.Idle,
        groups = emptyList(),
        counts = WorkspaceAssembly.counts(emptyList(), emptyMap(), analyzingGroups = 0),
        draft = emptyMap(),
        lastSave = null
    )

    fun sampleGroups(): List<WorkspaceGroup> = listOf(
        group("g:2026-10-22:a", "2026-10-22", "external_primary", 101L, 4, recommendedIndex = 1, confidence = 6.4f),
        group("g:2026-10-22:b", "2026-10-22", "external_primary", 201L, 3, recommendedIndex = 0, confidence = 5.9f),
        single("g:2026-10-22:c", "2026-10-22", "external_primary", 301L),
        group("g:2026-10-21:d", "2026-10-21", "external_primary", 401L, 5, recommendedIndex = 2, confidence = 6.8f),
        group("g:2026-10-21:e", "2026-10-21", "external_primary", 501L, 3, recommendedIndex = 1, confidence = 5.4f),
        group("g:2026-10-21:f", "2026-10-21", "external_primary", 601L, 2, recommendedIndex = 0, confidence = 4.7f)
    )

    private fun group(
        groupId: String,
        day: String,
        volumeName: String,
        firstMediaId: Long,
        photoCount: Int,
        recommendedIndex: Int,
        confidence: Float
    ): WorkspaceGroup {
        val photos = (0 until photoCount).map { offset ->
            val mediaId = firstMediaId + offset
            WorkspacePhoto(
                volumeName = volumeName,
                mediaId = mediaId,
                uri = "content://media/$volumeName/images/media/$mediaId",
                sourceRevision = "fake-$mediaId",
                dateKey = day
            )
        }
        return WorkspaceGroup(
            groupId = groupId,
            day = day,
            photos = photos,
            recommendedMediaId = photos[recommendedIndex].mediaId,
            confidence = confidence,
            state = WorkspaceGroupState.PENDING
        )
    }

    private fun single(groupId: String, day: String, volumeName: String, mediaId: Long): WorkspaceGroup =
        WorkspaceGroup(
            groupId = groupId,
            day = day,
            photos = listOf(
                WorkspacePhoto(
                    volumeName = volumeName,
                    mediaId = mediaId,
                    uri = "content://media/$volumeName/images/media/$mediaId",
                    sourceRevision = "fake-$mediaId",
                    dateKey = day
                )
            ),
            recommendedMediaId = null,
            confidence = null,
            state = WorkspaceGroupState.SINGLE_KEEP
        )
}

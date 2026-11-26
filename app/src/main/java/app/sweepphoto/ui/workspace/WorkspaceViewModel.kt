package app.sweepphoto.ui.workspace

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.sweepphoto.SweepPhotoApplication
import app.sweepphoto.data.db.DaySummary
import app.sweepphoto.data.deletion.DeletionController
import app.sweepphoto.data.deletion.ActiveDeletionBatch
import app.sweepphoto.data.deletion.DeleteSelectionPolicy
import app.sweepphoto.data.deletion.DeletionError
import app.sweepphoto.data.deletion.MediaKey
import app.sweepphoto.data.deletion.SelectionGroupFacts
import app.sweepphoto.data.deletion.SelectionPhotoFacts
import app.sweepphoto.data.workspace.AnalysisScope
import app.sweepphoto.data.workspace.AnalysisState
import app.sweepphoto.data.workspace.SimilarityLevel
import app.sweepphoto.data.workspace.WorkspaceController
import app.sweepphoto.data.workspace.WorkspaceGroup
import app.sweepphoto.data.workspace.WorkspacePhoto
import app.sweepphoto.data.workspace.WorkspaceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** ADR-0009 per-photo facts used for tile locks, auto-select and the selected-size readout. */
data class PhotoDeleteFacts(
    val deletable: Boolean,
    val protectionReason: String?,
    val sizeBytes: Long
)

/** Light snackbar result for the group header "自动挑选". */
data class GroupAutoSelectResult(
    /** False when the group has no recommended-keep photo: nothing is selected and nothing changes. */
    val applied: Boolean,
    /** Deletable, non-recommended photos selected in this group by the action. */
    val selectedCount: Int
)

/** Light snackbar result for the bottom-bar global "自动挑选". */
data class AutoSelectResult(
    val selectedCount: Int,
    val appliedGroups: Int,
    /** Groups skipped because they have no recommended-keep photo. */
    val skippedGroups: Int
)

/** Result of moving the current selection into the pending-delete staging area (ADR-0010). */
sealed interface StageOutcome {
    data class Staged(val count: Int, val refreshFailed: Boolean = false) : StageOutcome

    /** [error] is null for an unexpected failure; the UI shows a generic one-line message. */
    data class Failed(val error: DeletionError?) : StageOutcome
}

/**
 * Delete-first workspace state holder (ADR-0009). It owns the analysis scope and the **transient**
 * delete selection; it delegates to the data-layer [WorkspaceController] / D6 DeletionController and
 * never writes Room or decodes photos here.
 *
 * The selection itself lives in the UI-only `AppContainer.reviewSelection` store; [guardFacts] only
 * feeds the UI (locks, auto-select, size). 「删除 N 张」 stages the selection via
 * `DeletionController.stageSelection` and the persistent S15 pending page + the system dialog remain
 * the only deletion path (ADR-0010).
 */
class WorkspaceViewModel internal constructor(
    application: Application,
    val controller: WorkspaceController,
    private val days: StateFlow<List<DaySummary>>,
    private val homeScope: MutableStateFlow<AnalysisScope?>,
    private val deletionController: DeletionController,
    private val selectionStore: MutableStateFlow<List<MediaKey>>
) : AndroidViewModel(application) {
    constructor(application: Application) : this(
        application = application,
        controller = (application as SweepPhotoApplication).container.workspaceController,
        days = application.container.mediaIndexRepository.days,
        homeScope = application.container.homeScope,
        deletionController = application.container.deletionController,
        selectionStore = application.container.reviewSelection
    )

    val state: StateFlow<WorkspaceState> = controller.state
    val deletionRevision = deletionController.deletionRevision
    val activeBatch: StateFlow<ActiveDeletionBatch?> = deletionController.activeBatch

    /** mediaKey of the current delete candidates; backed by the shared UI-only selection store. */
    val selection: StateFlow<Set<String>> = selectionStore
        .map { keys -> keys.mapTo(LinkedHashSet()) { it.mediaKey } }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            selectionStore.value.mapTo(LinkedHashSet()) { it.mediaKey }
        )

    private val selectedPhotoSnapshots = MutableStateFlow<Map<String, WorkspacePhoto>>(emptyMap())

    val selectedPhotos: StateFlow<List<Pair<MediaKey, WorkspacePhoto?>>> = combine(
        selectionStore, selectedPhotoSnapshots, state
    ) { keys, snapshots, workspace ->
        val visible = workspace.reviewGroups.flatMap { it.photos }.associateBy { it.mediaKey }
        keys.map { key -> key to (visible[key.mediaKey] ?: snapshots[key.mediaKey]) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, selectionStore.value.map { it to null })

    private val _guardFacts = MutableStateFlow<Map<String, PhotoDeleteFacts>>(emptyMap())

    /** Valid-for-current-groups `reviewSelection` facts; empty while the one-shot inspection runs. */
    val guardFacts: StateFlow<Map<String, PhotoDeleteFacts>> = _guardFacts.asStateFlow()

    private val _checkingGuards = MutableStateFlow(false)

    /** True while the bounded file inspection for the displayed photos is running. */
    val checkingGuards: StateFlow<Boolean> = _checkingGuards.asStateFlow()

    /** Cache keyed by mediaKey + sourceRevision (Lead guard rail); survives re-analysis refresh. */
    private val guardCache = mutableMapOf<String, CachedGuard>()
    private val guardMutex = Mutex()

    private var started = false
    private var lastSeenDeletionRevision: Long? = null

    init {
        // The home screen may already have indexed; otherwise start when the day index is ready.
        // D5 defaults to the newest 30 days so the first run never analyzes the whole library;
        // the workspace range picker can change it (M1 range entry, partial).
        viewModelScope.launch {
            days.collect { days ->
                if (!started && days.isNotEmpty()) {
                    val selected = homeScope.value
                    if (selected != null) {
                        startOrReuse(selected)
                    } else {
                        startOrReuse(
                            AnalysisScope(
                                startDateKey = days.take(DEFAULT_SCOPE_DAYS).last().dateKey,
                                endDateKey = days.first().dateKey
                            )
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            selectionStore.collectLatest { keys ->
                val current = currentPhotos().associateBy { it.mediaKey }
                val selectedKeys = keys.mapTo(HashSet()) { it.mediaKey }
                selectedPhotoSnapshots.value += current.filterKeys { it in selectedKeys }
                val known = selectedPhotoSnapshots.value
                val missing = keys.filter { it.mediaKey !in known }
                if (missing.isNotEmpty()) {
                    try {
                        val items = deletionController.reviewSelection(missing).items
                        selectedPhotoSnapshots.value += items.associate { item ->
                            item.mediaKey to WorkspacePhoto(item.volumeName, item.mediaId, item.uri,
                                item.sourceRevision, item.dateKey)
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Exception) {
                        // The key remains visible and removable if metadata cannot be read.
                    }
                }
            }
        }
        // One bounded inspection per displayed photo set, never per tile/recomposition.
        viewModelScope.launch {
            controller.state
                .map { it.reviewGroups.flatMap { group -> group.photos } }
                .distinctUntilChanged()
                .collectLatest { photos -> refreshGuardFacts(photos) }
        }
    }

    fun retry() {
        val current = state.value.scope ?: homeScope.value
        if (current != null) {
            start(current)
            return
        }
        val days = days.value
        if (days.isNotEmpty()) {
            start(AnalysisScope(days.take(DEFAULT_SCOPE_DAYS).last().dateKey, days.first().dateKey))
        }
    }

    /** M1/S6 range entry: changing range starts a new analysis scope and stores it for home. */
    fun startScope(startDateKey: String, endDateKey: String, similarity: Float = 0.60f) {
        clearSelection()
        val scope = AnalysisScope(startDateKey, endDateKey, similarity)
        homeScope.value = scope
        start(scope)
    }

    /** Figma S0 similarity segments; thresholds are UI placeholders until calibration. */
    fun setSimilarity(level: SimilarityLevel) {
        val current = state.value.scope ?: return
        if (current.similarity == level.threshold) return
        clearSelection()
        val scope = current.copy(similarity = level.threshold)
        homeScope.value = scope
        start(scope)
    }

    /**
     * ADR-0010 M2: reload cached groups/decisions/counts after staging/restore/deletion without
     * re-running analysis or flashing progress. Data-side `refreshFacts` no-ops unless the workspace
     * is already Ready, so range changes/retries stay on [start] via their own entry points.
     */
    fun refreshAfterDeletionIfNeeded(revision: Long) {
        val previous = lastSeenDeletionRevision
        lastSeenDeletionRevision = revision
        if (previous == null || previous == revision) return
        viewModelScope.launch {
            try {
                controller.refreshFacts()
            } catch (c: CancellationException) {
                throw c
            } catch (error: Exception) {
                Log.w("WorkspaceViewModel", "Workspace refresh failed", error)
            }
        }
    }

    fun pause() = controller.pause()

    fun resume() = controller.resume()

    // ---------------------------------------------------------------- delete selection

    /** Tap a tile: select it as a delete candidate, or unselect it. Protected tiles are no-ops. */
    fun toggleSelection(photo: WorkspacePhoto) {
        val analysis = state.value.analysis
        if (analysis !is AnalysisState.Ready && analysis !is AnalysisState.Analyzing &&
            analysis !is AnalysisState.Grouping) return
        if (activeBatch.value != null) return
        val facts = _guardFacts.value[photo.mediaKey]
        if (facts?.deletable == false) return
        val current = currentSelectionKeys()
        if (photo.mediaKey in current) {
            writeSelection(current - photo.mediaKey)
        } else {
            selectedPhotoSnapshots.value += photo.mediaKey to photo
            selectionStore.value = selectionStore.value + MediaKey(photo.volumeName, photo.mediaId)
        }
    }

    fun removeSelectedPhoto(key: MediaKey) {
        selectionStore.value = selectionStore.value.filterNot { it == key }
    }

    /** Group header 保留所有: clear only this group's delete selection. */
    fun keepAllInGroup(groupId: String) {
        val group = currentGroups().firstOrNull { it.groupId == groupId } ?: return
        val groupKeys = group.photos.mapTo(HashSet()) { it.mediaKey }
        writeSelection(currentSelectionKeys() - groupKeys)
    }

    /** Bottom bar 取消选择: clear every group's delete selection. */
    fun clearSelection() {
        if (selectionStore.value.isNotEmpty()) selectionStore.value = emptyList()
    }

    /**
     * ADR-0010 删除 N 张: move the current selection into the pending-delete staging area
     * (`photo_decisions.PENDING`). No original is deleted, no system dialog is shown, and the screen
     * stays on the similar page; the workspace reload triggered by `deletionRevision` removes the
     * staged photos from the preview. The transient selection is cleared on success.
     */
    suspend fun stageSelection(): StageOutcome {
        val keys = selectionStore.value
        if (keys.isEmpty()) return StageOutcome.Failed(DeletionError.NoSelection)
        val result = try {
            deletionController.stageSelection(keys)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            return StageOutcome.Failed(null)
        }
        return if (result.error != null) {
            StageOutcome.Failed(result.error)
        } else {
            selectionStore.value = emptyList()
            val refreshFailed = try {
                controller.refreshFacts()
                false
            } catch (c: CancellationException) {
                throw c
            } catch (error: Exception) {
                Log.w("WorkspaceViewModel", "Staging succeeded but workspace refresh failed", error)
                true
            }
            StageOutcome.Staged(result.staged, refreshFailed)
        }
    }

    /** Group header 自动挑选: deletable non-recommended photos; no recommendation -> untouched. */
    suspend fun autoSelectGroup(groupId: String): GroupAutoSelectResult {
        if (state.value.analysis !is AnalysisState.Ready) return GroupAutoSelectResult(false, 0)
        ensureGuardFacts()
        if (state.value.analysis !is AnalysisState.Ready) return GroupAutoSelectResult(false, 0)
        val group = currentGroups().firstOrNull { it.groupId == groupId }
            ?: return GroupAutoSelectResult(applied = false, selectedCount = 0)
        val facts = group.toSelectionGroupFacts()
        if (facts.recommendedMediaKey == null) {
            return GroupAutoSelectResult(applied = false, selectedCount = 0)
        }
        val picked = DeleteSelectionPolicy.autoSelect(facts)
        val groupKeys = group.photos.mapTo(HashSet()) { it.mediaKey }
        writeSelection(currentSelectionKeys() - groupKeys + picked)
        return GroupAutoSelectResult(applied = true, selectedCount = picked.size)
    }

    /** Bottom bar 自动挑选: recompute the whole selection from every group's auto pick. */
    suspend fun autoSelectAll(): AutoSelectResult {
        if (state.value.analysis !is AnalysisState.Ready) return AutoSelectResult(0, 0, 0)
        ensureGuardFacts()
        if (state.value.analysis !is AnalysisState.Ready) return AutoSelectResult(0, 0, 0)
        val groups = currentGroups()
        val groupFacts = groups.map { it.toSelectionGroupFacts() }
        val picked = DeleteSelectionPolicy.autoSelectAll(groupFacts)
        writeSelection(picked)
        return AutoSelectResult(
            selectedCount = picked.size,
            appliedGroups = groupFacts.count { it.recommendedMediaKey != null },
            skippedGroups = groupFacts.count { it.recommendedMediaKey == null }
        )
    }

    // ---------------------------------------------------------------- guard facts

    private suspend fun refreshGuardFacts(photos: List<WorkspacePhoto>) {
        if (photos.isEmpty()) return
        publishGuardFacts(photos)
        val missing = photos.filter { photo ->
            guardCache[photo.mediaKey]?.sourceRevision != photo.sourceRevision
        }
        if (missing.isEmpty()) {
            pruneSelection()
            return
        }
        loadGuardFacts(missing)
        publishGuardFacts(currentPhotos())
        pruneSelection()
    }

    /** Ensure every displayed photo has current guard facts (used before auto-select). */
    private suspend fun ensureGuardFacts() {
        val photos = currentPhotos()
        if (photos.isEmpty()) return
        val missing = photos.filter { photo ->
            _guardFacts.value[photo.mediaKey] == null &&
                guardCache[photo.mediaKey]?.sourceRevision != photo.sourceRevision
        }
        if (missing.isEmpty()) return
        loadGuardFacts(missing)
        publishGuardFacts(currentPhotos())
        pruneSelection()
    }

    private suspend fun loadGuardFacts(photos: List<WorkspacePhoto>) = guardMutex.withLock {
        val pending = photos.filter { photo ->
            guardCache[photo.mediaKey]?.sourceRevision != photo.sourceRevision
        }
        if (pending.isEmpty()) return@withLock
        _checkingGuards.value = true
        try {
            val review = deletionController.reviewSelection(
                pending.map { MediaKey(it.volumeName, it.mediaId) }
            )
            review.items.forEach { item ->
                guardCache[item.mediaKey] = CachedGuard(
                    // The DB revision from the inspection, not the requested snapshot: a photo
                    // changed mid-analysis invalidates the cached lock instead of keeping it.
                    sourceRevision = item.sourceRevision,
                    facts = PhotoDeleteFacts(
                        deletable = item.deletable,
                        protectionReason = item.protectionReason,
                        sizeBytes = item.sizeBytes
                    )
                )
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            // Guard facts are a UI convenience only: locks/auto-select degrade to "not selectable",
            // and S15 `prepareSelection` re-validates every target before the system request.
        } finally {
            _checkingGuards.value = false
        }
    }

    private fun publishGuardFacts(photos: List<WorkspacePhoto>) {
        val facts = _guardFacts.value.toMutableMap()
        photos.forEach { photo ->
            val cached = guardCache[photo.mediaKey]
            if (cached != null && cached.sourceRevision == photo.sourceRevision) {
                facts[photo.mediaKey] = cached.facts
            } else {
                facts.remove(photo.mediaKey)
            }
        }
        _guardFacts.value = facts
    }

    /** Drop selected keys that became protected/gone; unknown facts stay selected until inspected. */
    private fun pruneSelection() {
        val facts = _guardFacts.value
        if (facts.isEmpty()) return
        val current = currentSelectionKeys()
        val kept = current.filter { key -> facts[key]?.deletable != false }
        if (kept.size != current.size) writeSelection(kept.toSet())
    }

    /** Read straight from the store (not the derived StateFlow) so rapid taps cannot race. */
    private fun currentSelectionKeys(): Set<String> =
        selectionStore.value.mapTo(LinkedHashSet()) { it.mediaKey }

    private fun writeSelection(selectedKeys: Set<String>) {
        val existing = selectionStore.value.filter { it.mediaKey in selectedKeys }
        val known = existing.mapTo(HashSet()) { it.mediaKey }
        val addedPhotos = currentPhotos().filter { it.mediaKey in selectedKeys && it.mediaKey !in known }
        selectedPhotoSnapshots.value += addedPhotos.associateBy { it.mediaKey }
        val added = addedPhotos.map { MediaKey(it.volumeName, it.mediaId) }
        val ordered = existing + added
        if (selectionStore.value != ordered) selectionStore.value = ordered
    }

    private fun currentGroups(): List<WorkspaceGroup> = state.value.reviewGroups

    private fun currentPhotos(): List<WorkspacePhoto> =
        currentGroups().flatMap { it.photos }

    private fun WorkspaceGroup.toSelectionGroupFacts(): SelectionGroupFacts {
        val facts = _guardFacts.value
        return SelectionGroupFacts(
            groupId = groupId,
            photos = photos.map { photo ->
                SelectionPhotoFacts(
                    mediaKey = photo.mediaKey,
                    // Unknown (not yet inspected) photos are never auto-selected: protection is
                    // fail-closed, manual taps stay available until the inspection answers.
                    deletable = facts[photo.mediaKey]?.deletable == true
                )
            },
            recommendedMediaKey = recommendedMediaId?.let { id ->
                photos.firstOrNull { it.mediaId == id }?.mediaKey
            }
        )
    }

    private fun startOrReuse(scope: AnalysisScope) {
        started = true
        val current = controller.state.value
        // Home prewarm may already have finished (or be running) this exact scope; don't restart
        // a ready analysis and throw away its groups.
        if (current.scope == scope && current.analysis !is AnalysisState.Idle) return
        viewModelScope.launch { controller.start(scope) }
    }

    private fun start(scope: AnalysisScope) {
        started = true
        viewModelScope.launch { controller.start(scope) }
    }

    private data class CachedGuard(val sourceRevision: String, val facts: PhotoDeleteFacts)
}

private const val DEFAULT_SCOPE_DAYS = 7

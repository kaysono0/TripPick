package app.sweepphoto.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.sweepphoto.SweepPhotoApplication
import app.sweepphoto.data.IndexState
import app.sweepphoto.data.db.DaySummary
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.workspace.AnalysisScope
import app.sweepphoto.data.workspace.AnalysisState
import app.sweepphoto.data.workspace.HomeShowcasePolicy
import app.sweepphoto.data.workspace.HomeSummary
import app.sweepphoto.data.deletion.DeletionController
import app.sweepphoto.data.workspace.WorkspaceController
import app.sweepphoto.data.workspace.WorkspaceKeys
import app.sweepphoto.media.MediaPermissionState
import app.sweepphoto.media.MediaPermissions
import coil3.SingletonImageLoader
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import java.time.LocalDate
import kotlinx.coroutines.launch

/** Activity-scoped state for the current permission/index session. */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as SweepPhotoApplication
    private val repository = app.container.mediaIndexRepository

    val workspaceController: WorkspaceController = app.container.workspaceController
    val workspaceState = workspaceController.state
    val deletionController: DeletionController = app.container.deletionController
    val deletionRevision = deletionController.deletionRevision
    val homeScope = app.container.homeScope

    init {
        cleanupUnavailableStaged()
    }

    suspend fun loadHomeSummary(scope: AnalysisScope): HomeSummary {
        val summary = app.container.workspaceController.loadSummary(scope)
        // SWP-001-20261026-30: keep the cover order stable within one day; rotate the starting
        // photo on a new day so the home does not reshuffle on every refresh but still feels fresh.
        return summary.copy(
            showcaseUris = HomeShowcasePolicy.rotateForDay(
                picks = summary.showcaseUris,
                dayKey = LocalDate.now().toString(),
                scopeKey = WorkspaceKeys.scopeKey(scope)
            )
        )
    }

    /** Ephemeral photo list for the home-cover showcase viewer (tapping the cover). */
    private val _showcasePhotos = MutableStateFlow<List<String>>(emptyList())
    val showcasePhotos: StateFlow<List<String>> = _showcasePhotos.asStateFlow()

    fun openShowcase(uris: List<String>) {
        _showcasePhotos.value = uris
    }

    private var lastPrewarmScope: AnalysisScope? = null
    private var prewarmJob: Job? = null
    private var visibilityRevision = (repository.indexState.value as? IndexState.Done)?.visibilityRevision ?: 0L
    private var permissionWorkspaceInvalidated = false
    private var allowPermissionPrewarm = true

    /**
     * Warm the current home scope in the background once media metadata is indexed. The home
     * screen can then open the similar page with groups already available (or nearly so) instead
     * of forcing the user to wait after tapping 开始整理.
     */
    fun prewarmWorkspace(scope: AnalysisScope) {
        if (_permissionState.value == MediaPermissionState.NONE) return
        val indexed = repository.indexState.value as? IndexState.Done ?: return
        reconcileVisibility(indexed)
        if (permissionWorkspaceInvalidated && !allowPermissionPrewarm &&
            workspaceState.value.analysis is AnalysisState.Paused) return
        if (lastPrewarmScope == scope) return
        val current = workspaceController.state.value
        if (!permissionWorkspaceInvalidated && current.scope == scope && current.analysis !is AnalysisState.Idle) {
            return
        }
        lastPrewarmScope = scope
        permissionWorkspaceInvalidated = false
        prewarmJob = viewModelScope.launch {
            runCatching { workspaceController.start(scope) }
        }
    }

    fun setHomeScope(scope: AnalysisScope) {
        if (app.container.homeScope.value != scope) app.container.reviewSelection.value = emptyList()
        app.container.homeScope.value = scope
    }

    private val _permissionState = MutableStateFlow(MediaPermissions.current(application))
    val permissionState: StateFlow<MediaPermissionState> = _permissionState.asStateFlow()

    val indexState: StateFlow<IndexState> = repository.indexState

    val days: StateFlow<List<DaySummary>> = repository.days

    init {
        viewModelScope.launch {
            repository.indexState.collect { indexed ->
                if (indexed is IndexState.Done) {
                    reconcileVisibility(indexed)
                    cleanupUnavailableStaged()
                }
            }
        }
    }

    private fun reconcileVisibility(indexed: IndexState.Done) {
        if (indexed.visibilityRevision == visibilityRevision) return
        visibilityRevision = indexed.visibilityRevision
        invalidatePermissionWorkspace()
    }

    private fun invalidatePermissionWorkspace() {
        if (!permissionWorkspaceInvalidated) {
            allowPermissionPrewarm = workspaceState.value.analysis !is AnalysisState.Paused
        }
        permissionWorkspaceInvalidated = true
        lastPrewarmScope = null
        prewarmJob?.cancel()
        workspaceController.pause()
        _showcasePhotos.value = emptyList()
        clearPreviewCaches()
    }

    fun observeDayPhotos(dateKey: String): Flow<List<MediaItemEntity>> =
        repository.photosForDay(dateKey)

    /** Re-reads the system permission state on first entry, callback and every onResume. */
    fun refreshPermission() {
        val current = MediaPermissions.current(getApplication())
        val previous = _permissionState.value
        _permissionState.value = current
        if (current == MediaPermissionState.NONE) {
            repository.cancel()
            invalidatePermissionWorkspace()
            viewModelScope.launch {
                runCatching {
                    if (repository.invalidateRevokedAccess()) {
                        deletionController.cleanupUnavailablePending()
                    }
                }
            }
            return
        }
        if (previous != current) {
            invalidatePermissionWorkspace()
        }
        repository.refresh()
        cleanupUnavailableStaged()
    }

    fun refreshIndex() {
        if (_permissionState.value != MediaPermissionState.NONE) {
            repository.refresh()
            cleanupUnavailableStaged()
        }
    }

    /** ADR-0010: settle unavailable staged rows in the background, not only when S15 opens. */
    private fun cleanupUnavailableStaged() {
        viewModelScope.launch {
            runCatching { deletionController.cleanupUnavailablePending() }
        }
    }

    private fun clearPreviewCaches() {
        SingletonImageLoader.get(getApplication()).memoryCache?.clear()
    }
}

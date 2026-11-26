package app.sweepphoto.data

import android.content.Context
import android.util.Log
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DaySummary
import app.sweepphoto.data.db.MediaItemDao
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.diagnostics.DiagnosticsSink
import app.sweepphoto.media.MediaStoreIndexer
import app.sweepphoto.media.MediaPermissions
import app.sweepphoto.media.MediaPermissionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface IndexState {
    data object Idle : IndexState
    data class Running(val scanned: Int, val changed: Int) : IndexState
    data class Done(
        val scanned: Int,
        val changed: Int,
        val missing: Int,
        val durationMs: Long,
        val visibilityRevision: Long
    ) : IndexState
    data class Failed(val reason: String) : IndexState
}

/**
 * Owns the lightweight metadata index task. One scan at a time; permission changes cancel it.
 * Analysis is a different task (D4) and must not start from here.
 */
class MediaIndexRepository(
    context: Context,
    private val dao: MediaItemDao,
    private val diagnostics: DiagnosticsSink = DiagnosticsSink.None
) {

    private val appContext = context.applicationContext
    private val indexer = MediaStoreIndexer(appContext, dao)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _indexState = MutableStateFlow<IndexState>(IndexState.Idle)
    val indexState: StateFlow<IndexState> = _indexState.asStateFlow()

    private var indexJob: Job? = null
    private val scanMutex = Mutex()
    private var visibilityRevision = 0L
    private var visibleMediaKeys: Set<String>? = null

    private val _days = MutableStateFlow<List<DaySummary>>(emptyList())

    /** Date index for the home screen; loaded eagerly at process start. */
    val days: StateFlow<List<DaySummary>> = _days.asStateFlow()

    init {
        scope.launch {
            try {
                // A direct query skips the Room flow registration that waits for the main thread,
                // so the first home frame does not wait for a cold observer registration.
                _days.value = dao.daySummaries(Availability.AVAILABLE)
                dao.observeDaySummaries(Availability.AVAILABLE).collect { _days.value = it }
                Log.i(TAG, "day index loaded: ${_days.value.size} days")
            } catch (e: Exception) {
                Log.w(TAG, "failed to observe day index", e)
            }
        }
    }

    fun photosForDay(dateKey: String): Flow<List<MediaItemEntity>> = flow {
        emit(dao.photosForDay(dateKey, Availability.AVAILABLE))
        emitAll(dao.observePhotosForDay(dateKey, Availability.AVAILABLE))
    }

    /** Called after permission is (re)read; no-op while running or after a successful scan. */
    fun ensureIndexed() {
        if (indexJob?.isActive == true) return
        if (_indexState.value is IndexState.Done) return
        start()
    }

    /** Re-read the visible selection even when a scan is done or an older scan is still running. */
    fun refresh() {
        indexJob?.cancel()
        start()
    }

    fun cancel() {
        indexJob?.cancel()
        indexJob = null
        _indexState.value = IndexState.Idle
    }

    /** After cancellation, wait for the scan to exit before invalidating its available rows. */
    suspend fun invalidateRevokedAccess(): Boolean = withContext(Dispatchers.IO) {
        scanMutex.withLock {
            if (MediaPermissions.current(appContext) != MediaPermissionState.NONE) return@withLock false
            dao.markAvailableInaccessible(System.currentTimeMillis())
            visibleMediaKeys = emptySet()
            true
        }
    }

    private fun start() {
        // Close the prewarm gate immediately, before the IO coroutine is dispatched.
        _indexState.value = IndexState.Running(scanned = 0, changed = 0)
        indexJob = scope.launch {
            // A cancelled scan must leave Room before its replacement can publish results.
            scanMutex.withLock {
                currentCoroutineContext().ensureActive()
                _indexState.value = IndexState.Running(scanned = 0, changed = 0)
                try {
                    val result = indexer.scan { scanned, changed ->
                        currentCoroutineContext().ensureActive()
                        _indexState.value = IndexState.Running(scanned, changed)
                    }
                    currentCoroutineContext().ensureActive()
                    if (result.visibleMediaKeys != visibleMediaKeys) visibilityRevision++
                    visibleMediaKeys = result.visibleMediaKeys
                    _indexState.value = IndexState.Done(
                        scanned = result.scanned,
                        changed = result.changed,
                        missing = result.missing,
                        durationMs = result.durationMs,
                        visibilityRevision = visibilityRevision
                    )
                    Log.i(
                        TAG,
                        "media index done: scanned=${result.scanned} changed=${result.changed} " +
                            "missing=${result.missing} in ${result.durationMs}ms"
                    )
                    diagnostics.event(
                        "media:index result=ok scanned=${result.scanned} " +
                            "changed=${result.changed} missing=${result.missing} " +
                            "durationMs=${result.durationMs}"
                    )
                } catch (e: CancellationException) {
                    Log.i(TAG, "media index cancelled")
                    diagnostics.event("media:index result=cancelled")
                    throw e
                } catch (e: SecurityException) {
                    currentCoroutineContext().ensureActive()
                    _indexState.value = IndexState.Failed("照片访问权限已变更")
                    Log.w(TAG, "media index failed: permission changed", e)
                    diagnostics.event("media:index result=permission_changed")
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    _indexState.value = IndexState.Failed("无法读取媒体库")
                    Log.w(TAG, "media index failed", e)
                    diagnostics.failure("media:index result=failed", e)
                }
            }
        }
    }

    private companion object {
        const val TAG = "SweepPhoto"
    }
}

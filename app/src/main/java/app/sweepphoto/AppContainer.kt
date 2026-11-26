package app.sweepphoto

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import app.sweepphoto.analysis.AnalysisPipeline
import app.sweepphoto.analysis.MediaPipeDefectPipeline
import app.sweepphoto.data.MediaIndexRepository
import app.sweepphoto.data.db.SweepPhotoDatabase
import app.sweepphoto.data.deletion.AndroidMediaPresenceChecker
import app.sweepphoto.data.deletion.DefaultDeletionController
import app.sweepphoto.data.deletion.DeletionController
import app.sweepphoto.data.deletion.DeletionRepository
import app.sweepphoto.data.deletion.FormatInspectionSource
import app.sweepphoto.data.deletion.MediaKey
import app.sweepphoto.data.workspace.AnalysisRunner
import app.sweepphoto.data.workspace.DefaultWorkspaceController
import app.sweepphoto.data.workspace.PermissionStateProvider
import app.sweepphoto.data.workspace.WorkspaceController
import app.sweepphoto.data.workspace.WorkspaceRepository
import app.sweepphoto.data.workspace.AnalysisScope
import app.sweepphoto.diagnostics.DiagnosticsSink
import app.sweepphoto.media.FormatInspector
import app.sweepphoto.media.HomeCoverQualityGuard
import app.sweepphoto.media.LivePhotoCaptureClock
import app.sweepphoto.media.LivePhotoImageInfo
import app.sweepphoto.media.LivePhotoPairGuard
import app.sweepphoto.media.LivePhotoVideoInfo
import app.sweepphoto.media.MediaPermissions
import app.sweepphoto.media.guardedFormatInspection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

/**
 * Manual dependency container for the single-module app (ADR-0004). Keep it this small until a
 * real lifecycle/reuse need appears.
 */
class AppContainer(
    context: Context,
    private val diagnostics: DiagnosticsSink = DiagnosticsSink.None
) {

    private val appContext = context.applicationContext

    val database: SweepPhotoDatabase by lazy { SweepPhotoDatabase.build(appContext) }

    val mediaIndexRepository: MediaIndexRepository by lazy {
        MediaIndexRepository(appContext, database.mediaItemDao(), diagnostics)
    }

    /**
     * D5 workspace controller. The heavy D4 pipeline (models + native) is only constructed on the
     * first analysis, never at process start, and lives for the process lifetime (one model
     * initialisation, ADR-0002/0006).
     */
    val workspaceController: WorkspaceController by lazy {
        DefaultWorkspaceController(
            repository = WorkspaceRepository(
                database = database,
                coverQualityGuard = HomeCoverQualityGuard(appContext.contentResolver)
            ),
            analysisRunner = AnalysisRunner { photos -> analysisPipeline.analyze(photos) },
            permissionState = PermissionStateProvider { MediaPermissions.current(appContext) },
            // S4-2d (ADR-0022, user decision 2026-11-11): the combined eye+blur runner is the
            // product path in both debug and release. It shares one 1024 decode + one Face
            // Landmarker detection between the eye and blur measurements; Phase B is the ADR-0021
            // P3 rule (reliable-face portrait path can be HARD, landscape never excludes).
            defectChecker = MediaPipeDefectPipeline(appContext).runner,
            clock = System::currentTimeMillis,
            controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            persistAnalysisCache = BuildConfig.PERSIST_ANALYSIS_CACHE,
            diagnostics = diagnostics
        )
    }

    /**
     * D6 deletion coordinator (ADR-0008): pending list, restore, prepared batches and
     * system-result reconciliation. The system delete request itself stays in the UI/Activity
     * Result layer; this controller never deletes by file path.
     */
    val deletionController: DeletionController by lazy {
        DefaultDeletionController(
            repository = DeletionRepository(
                database = database,
                permissionState = PermissionStateProvider { MediaPermissions.current(appContext) },
                formatInspector = FormatInspectionSource { uri ->
                    // Bounded head+tail read; any failure returns UNKNOWN (protected). HarmonyOS
                    // live photos are a cover JPEG + separate lv_*.mp4 companion; the cover stays
                    // protected so deleting it cannot orphan the motion video.
                    guardedFormatInspection(
                        inspection = FormatInspector.inspect(appContext, Uri.parse(uri)),
                        uri = uri,
                        isLivePhotoCover = livePhotoPairGuard::isLivePhotoCover
                    )
                },
                presenceChecker = AndroidMediaPresenceChecker(appContext)
            ),
            diagnostics = diagnostics
        )
    }

    /**
     * Detects Huawei/HarmonyOS live-photo covers (`IMG_*.jpg` with a matching `lv_*.mp4` next to
     * it). Video media is only readable where the platform grants video access (Android 12 and
     * below via READ_EXTERNAL_STORAGE); elsewhere the query degrades to "no companions" and normal
     * camera photos stay deletable.
     */
    private val livePhotoPairGuard: LivePhotoPairGuard by lazy {
        LivePhotoPairGuard(
            imageInfo = ::queryLivePhotoImageInfo,
            liveVideoInfos = ::queryLivePhotoVideos
        )
    }

    private suspend fun queryLivePhotoImageInfo(uri: String): LivePhotoImageInfo? =
        withContext(Dispatchers.IO) {
            try {
                appContext.contentResolver.query(
                    Uri.parse(uri),
                    arrayOf(
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        MediaStore.Images.Media.DATE_TAKEN
                    ),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val displayName = cursor.getString(0)
                    val dateTakenMs = cursor.getLong(2)
                    LivePhotoImageInfo(
                        displayName = displayName,
                        relativePath = cursor.getString(1),
                        capturedAtSeconds = LivePhotoCaptureClock.imageCapturedAtSeconds(displayName)
                            ?: dateTakenMs.takeIf { it > 0 }?.div(1000)
                    )
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                null
            }
        }

    /**
     * Live-photo companion videos, or null when the query failed (the guard retries later instead
     * of caching a negative result). Missing video permission is a platform limitation, not a
     * transient failure: it degrades to "no companions" so normal photos stay deletable.
     */
    private suspend fun queryLivePhotoVideos(): List<LivePhotoVideoInfo>? {
        if (!MediaPermissions.canReadVideos(appContext)) return emptyList()
        return withContext(Dispatchers.IO) {
            try {
                appContext.contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        MediaStore.MediaColumns.RELATIVE_PATH
                    ),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) {
                            val displayName = cursor.getString(0)
                            val capturedAt = LivePhotoCaptureClock.videoCapturedAtSeconds(displayName)
                                ?: continue
                            add(LivePhotoVideoInfo(cursor.getString(1), capturedAt))
                        }
                    }
                } ?: emptyList()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: SecurityException) {
                // Android 13+ without READ_MEDIA_VIDEO: degrade instead of permanently failing.
                emptyList()
            } catch (_: Throwable) {
                null
            }
        }
    }

    /**
     * ADR-0009: the workspace writes its transient delete selection here before navigating to the
     * S15 review; S15 reads it via reviewSelection(...) and the workspace restores it on back.
     * UI state only — never persisted and never a decision/PENDING write.
     */
    val reviewSelection: MutableStateFlow<List<MediaKey>> = MutableStateFlow(emptyList())

    /** Scope selected on the S12 home / S6 range sheet; the workspace consumes it on open. */
    val homeScope: MutableStateFlow<AnalysisScope?> = MutableStateFlow(null)

    private val analysisPipeline: AnalysisPipeline by lazy { AnalysisPipeline(appContext) }
}

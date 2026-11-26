package app.sweepphoto.ui.workspace

import android.app.Application
import android.database.sqlite.SQLiteFullException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sweepphoto.analysis.AnalysisDiagnostics
import app.sweepphoto.analysis.AnalysisResult
import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.analysis.PhotoFeature
import app.sweepphoto.analysis.PhotoRef
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.SweepPhotoDatabase
import app.sweepphoto.data.deletion.*
import app.sweepphoto.data.workspace.*
import app.sweepphoto.media.MediaPermissionState
import app.sweepphoto.ui.theme.SweepPhotoTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Real controller and screen; only analysis and deletion-boundary responses are controlled. */
@RunWith(AndroidJUnit4::class)
class WorkspaceFailureIntegrationTest {
    @get:Rule val compose = createComposeRule()
    private val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val db = Room.inMemoryDatabaseBuilder(application, SweepPhotoDatabase::class.java).build()
    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val failure = AtomicReference<Exception?>(null)
    private val writeProbe = AtomicBoolean(false)
    private val writeAttempted = AtomicBoolean(false)
    private var originalMaxPages: Long? = null
    private val scope = AnalysisScope("2026-10-22", "2026-10-22")
    private val controller = DefaultWorkspaceController(
        repository = WorkspaceRepository(db),
        analysisRunner = AnalysisRunner { photos ->
            photos.map { photo ->
                if (writeProbe.get()) {
                    writeAttempted.set(true)
                    db.openHelper.writableDatabase.execSQL("INSERT INTO full_probe VALUES (zeroblob(1048576))")
                }
                failure.get()?.let { throw it }
                success(photo)
            }
        },
        permissionState = PermissionStateProvider { MediaPermissionState.FULL },
        controllerScope = controllerScope
    )

    @After fun tearDown() {
        controllerScope.cancel()
        originalMaxPages?.let { maxPages ->
            db.openHelper.writableDatabase.query("PRAGMA max_page_count = $maxPages").use { cursor ->
                cursor.moveToFirst()
                cursor.getLong(0)
            }
        }
        db.close()
    }

    @Test fun failureLaterKeepsPublishedGroups() = exerciseFailure(
        IllegalStateException("测试整理失败"), "整理失败", "测试整理失败", retry = false
    )

    @Test fun failureRetryKeepsPublishedGroups() = exerciseFailure(
        IllegalStateException("测试整理失败"), "整理失败", "测试整理失败", retry = true
    )

    @Test fun storageFailureLaterKeepsPublishedGroups() = exerciseFailure(
        SQLiteFullException("injected write failure"), "存储空间不足", "存储空间不足，请清理后重试", retry = false
    )

    @Test fun storageFailureRetryKeepsPublishedGroups() = exerciseFailure(
        SQLiteFullException("injected write failure"), "存储空间不足", "存储空间不足，请清理后重试", retry = true
    )

    @Test fun constrainedDatabaseWriteShowsStorageFailureAndKeepsGroups() {
        runBlocking { seedPhotos() }
        val viewModel = WorkspaceViewModel(
            application, controller, MutableStateFlow(emptyList()), MutableStateFlow(scope),
            ReadOnlyDeletionController(), MutableStateFlow(emptyList())
        )
        compose.setContent { SweepPhotoTheme { WorkspaceScreen(viewModel, onBack = {}, onOpenPending = {}) } }
        runBlocking { controller.start(scope) }
        compose.waitUntil(10_000) { controller.state.value.analysis is AnalysisState.Ready }
        compose.onNodeWithText("1 组 · 8 张", substring = true).assertIsDisplayed()

        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL("DELETE FROM photo_features")
        sqlite.execSQL("CREATE TABLE full_probe (data BLOB)")
        originalMaxPages = sqlite.query("PRAGMA max_page_count").use { cursor -> cursor.moveToFirst(); cursor.getLong(0) }
        val pages = sqlite.query("PRAGMA page_count").use { cursor -> cursor.moveToFirst(); cursor.getLong(0) }
        val cappedPages = sqlite.query("PRAGMA max_page_count = $pages").use { cursor ->
            cursor.moveToFirst()
            cursor.getLong(0)
        }
        assertEquals(pages, cappedPages)
        writeProbe.set(true)
        runBlocking { controller.start(scope) }
        compose.waitUntil(10_000) { controller.state.value.analysis is AnalysisState.StorageFull }
        assertTrue("The constrained probe write must be attempted", writeAttempted.get())
        compose.onNodeWithText("存储空间不足").assertIsDisplayed()
        compose.onNodeWithText("存储空间不足，请清理后重试").assertIsDisplayed()
        compose.onNodeWithText("稍后").performClick()
        compose.onNodeWithText("1 组 · 8 张", substring = true).assertIsDisplayed()
    }

    // SQLiteFullException is fault-injected; these tests do not exhaust device storage.
    private fun exerciseFailure(error: Exception, title: String, body: String, retry: Boolean) {
        runBlocking { seedPhotos() }
        val viewModel = WorkspaceViewModel(
            application, controller, MutableStateFlow(emptyList()), MutableStateFlow(scope),
            ReadOnlyDeletionController(), MutableStateFlow(emptyList())
        )
        compose.setContent { SweepPhotoTheme { WorkspaceScreen(viewModel, onBack = {}, onOpenPending = {}) } }
        runBlocking { controller.start(scope) }
        compose.waitUntil(10_000) { controller.state.value.analysis is AnalysisState.Ready }
        compose.onNodeWithText("1 组 · 8 张", substring = true).assertIsDisplayed()
        db.openHelper.writableDatabase.execSQL("DELETE FROM photo_features")
        failure.set(error)
        runBlocking { controller.start(scope) }
        compose.waitUntil(10_000) { isExpectedFailure(error) }
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithText(body).assertIsDisplayed()
        val holdFailureMs = InstrumentationRegistry.getArguments()
            .getString("holdFailureMs")?.toLongOrNull()?.coerceIn(0L, 15_000L) ?: 0L
        if (holdFailureMs > 0) Thread.sleep(holdFailureMs)
        if (retry) {
            failure.set(null)
            compose.onNodeWithText("重试").performClick()
            compose.waitUntil(10_000) { controller.state.value.analysis is AnalysisState.Ready }
        } else {
            compose.onNodeWithText("稍后").performClick()
        }
        compose.onNodeWithText("1 组 · 8 张", substring = true).assertIsDisplayed()
    }

    private fun isExpectedFailure(error: Exception) = when (error) {
        is SQLiteFullException -> controller.state.value.analysis is AnalysisState.StorageFull
        else -> controller.state.value.analysis is AnalysisState.Failed
    }

    private suspend fun seedPhotos() {
        db.mediaItemDao().upsertAll((1L..8L).map { id ->
            MediaItemEntity(
                volumeName = "external_primary", mediaId = id,
                uri = "content://media/external_primary/images/media/$id", providerVersion = "prov",
                generationModified = "gen-$id", sizeBytes = 1024, mimeType = "image/jpeg",
                width = 100, height = 100, takenAtMs = 1_700_000_000_000 + id,
                dateKey = "2026-10-22", dateSource = DateSource.TAKEN, utcOffsetSeconds = null,
                bucketId = null, bucketName = null, formatSafety = FormatSafety.STATIC_VERIFIED,
                availability = Availability.AVAILABLE, indexedAtMs = 1L
            )
        })
    }

    private fun success(photo: PhotoRef) = AnalysisResult.Success(
        feature = PhotoFeature(
            photo = photo, largeWidth = 100, largeHeight = 100,
            embedding = floatArrayOf(1f, 0f, 0f), nimaDistribution = FloatArray(10) { 0.1f },
            nimaMean = 6.0, modelVersion = AnalysisVersions.MODEL_VERSION,
            analysisVersion = AnalysisVersions.ANALYSIS_VERSION,
            decodeMs = 0.0, preprocessMs = 0.0, embedMs = 0.0, nimaMs = 0.0
        ),
        diagnostics = AnalysisDiagnostics(
            sourceOrientation = 1, sourceWidth = 100, sourceHeight = 100,
            decodedWidth = 100, decodedHeight = 100, sourceColorSpace = "sRGB IEC61966-2.1",
            sourceIccSha256 = null, decodePath = "test", largeInputSha256 = "test", nimaInputSha256 = "test"
        )
    )

    private class ReadOnlyDeletionController : DeletionController {
        override val activeBatch = MutableStateFlow<ActiveDeletionBatch?>(null)
        override val deletionRevision = MutableStateFlow(0L)
        override suspend fun loadPending(): PendingDeletionPage = error("Unexpected load")
        override suspend fun recoverInterrupted(): ReconcileResult? = null
        override suspend fun cleanupUnavailablePending() = CleanupResult(0)
        override suspend fun restore(mediaKeys: List<MediaKey>): RestoreResult = error("Unexpected restore")
        override suspend fun prepare(mediaKeys: List<MediaKey>): DeletionPlan = error("Unexpected delete")
        override suspend fun markSystemPending(batchId: String): MarkPendingResult = error("Unexpected delete")
        override suspend fun reconcile(batchId: String, approved: Boolean): ReconcileResult = error("Unexpected delete")
        override suspend fun cancelPrepared(batchId: String): Unit = error("Unexpected delete")
        override suspend fun stageSelection(mediaKeys: List<MediaKey>): StageResult = error("Unexpected stage")
        override suspend fun reviewSelection(mediaKeys: List<MediaKey>): SelectionReview = error("No media access in fixture")
        override suspend fun prepareSelection(mediaKeys: List<MediaKey>, expectedSourceRevisions: Map<MediaKey, String>): DeletionPlan = error("Unexpected delete")
    }
}

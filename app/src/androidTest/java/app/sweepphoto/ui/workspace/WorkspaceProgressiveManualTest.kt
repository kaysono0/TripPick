package app.sweepphoto.ui.workspace

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import java.io.File
import app.sweepphoto.SweepPhotoApplication
import app.sweepphoto.ui.MainViewModel
import androidx.lifecycle.viewModelScope
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sweepphoto.analysis.*
import app.sweepphoto.data.db.*
import app.sweepphoto.data.deletion.*
import app.sweepphoto.data.workspace.*
import app.sweepphoto.media.*
import app.sweepphoto.ui.theme.SweepPhotoTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class WorkspaceProgressiveManualTest {
    @get:Rule val compose = createComposeRule()
    private val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val db = Room.inMemoryDatabaseBuilder(application, SweepPhotoDatabase::class.java).build()
    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val gate = CompletableDeferred<Unit>()
    private val calls = AtomicInteger()
    private val scope = AnalysisScope("2026-10-22", "2026-10-22")
    private val controller = DefaultWorkspaceController(
        repository = WorkspaceRepository(db),
        analysisRunner = AnalysisRunner { photos ->
            calls.incrementAndGet()
            var count = 0
            photos.map { photo ->
                if (++count == 4) gate.await()
                success(photo)
            }
        },
        permissionState = PermissionStateProvider { MediaPermissionState.FULL },
        controllerScope = controllerScope
    )
    private val deletion = DefaultDeletionController(DeletionRepository(
        database = db,
        permissionState = PermissionStateProvider { MediaPermissionState.FULL },
        formatInspector = FormatInspectionSource { FormatInspection(DetectedImageFormat.STATIC_JPEG) },
        presenceChecker = MediaPresenceChecker { MediaPresence.PRESENT }
    ))
    private val selection = MutableStateFlow<List<MediaKey>>(emptyList())
    private val viewModels = mutableListOf<WorkspaceViewModel>()

    @After fun tearDown() = runBlocking {
        gate.complete(Unit)
        viewModels.forEach { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        controllerScope.coroutineContext[Job]?.cancelAndJoin()
        db.close()
    }

    @Test fun manualSelectionAndStagingWorkBeforeReadyWithoutRestartingAnalysis() {
        runBlocking { seedPhotos() }
        val viewModel = WorkspaceViewModel(application, controller, MutableStateFlow(emptyList()),
            MutableStateFlow(scope), deletion, selection).also { viewModels.add(it) }
        compose.setContent { SweepPhotoTheme { WorkspaceScreen(viewModel, onBack = {}, onOpenPending = {}) } }
        runBlocking { controller.start(scope) }
        compose.waitUntil(10_000) { controller.state.value.previewGroups.isNotEmpty() }
        compose.waitUntil(10_000) { viewModel.guardFacts.value.isNotEmpty() }
        compose.onAllNodes(clickLabel("标记为待删除"))[0].performClick()
        compose.waitUntil(5_000) { selection.value.size == 1 }
        val selected = selection.value.single()
        runBlocking {
            assertFalse(viewModel.autoSelectGroup(controller.state.value.previewGroups.first().groupId).applied)
            assertEquals(0, viewModel.autoSelectAll().appliedGroups)
        }
        assertEquals(listOf(selected), selection.value)
        compose.onNodeWithText("删除 1 张").assertIsEnabled().performClick()
        compose.waitUntil(10_000) { selection.value.isEmpty() }
        compose.waitUntil(10_000) { controller.state.value.previewGroups.flatMap { it.photos }.none { it.mediaKey == selected.mediaKey } }
        assertEquals(1, calls.get())
        assertEquals(PhotoDecision.PENDING, runBlocking { db.photoDecisionDao().find(selected.volumeName, selected.mediaId)?.decision })
        gate.complete(Unit)
        compose.waitUntil(10_000) { controller.state.value.analysis is AnalysisState.Ready }
        assertTrue(controller.state.value.groups.flatMap { it.photos }.none { it.mediaKey == selected.mediaKey })
        assertEquals(1, calls.get())
    }

    @Test fun selectionAndComparisonStayOnSnapshotWhenGroupsGrow() {
        runBlocking { seedPhotos() }
        val viewModel = WorkspaceViewModel(application, controller, MutableStateFlow(emptyList()),
            MutableStateFlow(scope), deletion, selection).also { viewModels.add(it) }
        compose.setContent { SweepPhotoTheme { WorkspaceScreen(viewModel, onBack = {}, onOpenPending = {}) } }
        runBlocking { controller.start(scope) }
        compose.waitUntil(10_000) { controller.state.value.previewGroups.isNotEmpty() }
        compose.waitUntil(10_000) { viewModel.guardFacts.value.isNotEmpty() }
        compose.onAllNodes(clickLabel("标记为待删除"))[0].performClick()
        compose.waitUntil(5_000) { selection.value.size == 1 }
        val selected = selection.value.single()
        val snapshotSize = controller.state.value.previewGroups.first().photos.size
        compose.onNode(clickLabel("放大查看第 1 张")).performClick()
        compose.onNodeWithText("第 1 / 共 $snapshotSize 张", substring = true).assertIsDisplayed()
        gate.complete(Unit)
        compose.waitUntil(10_000) { controller.state.value.analysis is AnalysisState.Ready }
        compose.onNodeWithText("第 1 / 共 $snapshotSize 张", substring = true).assertIsDisplayed()
        assertEquals(listOf(selected), selection.value)
    }

    @Test fun emptyAndRekeyedPreviewsKeepSelectionUntilScopeChanges() {
        runBlocking { seedPhotos(); controller.start(scope) }
        runBlocking { withTimeout(10_000) { controller.state.first { it.previewGroups.isNotEmpty() } } }
        val published = controller.state.value
        val states = MutableStateFlow(published)
        val source = object : WorkspaceController by controller { override val state = states }
        val viewModel = WorkspaceViewModel(application, source, MutableStateFlow(emptyList()),
            MutableStateFlow(scope), deletion, selection).also { viewModels.add(it) }
        compose.setContent { SweepPhotoTheme { WorkspaceScreen(viewModel, onBack = {}, onOpenPending = {}) } }
        compose.waitUntil(10_000) { viewModel.guardFacts.value.isNotEmpty() }
        compose.onAllNodes(clickLabel("标记为待删除"))[0].performClick()
        compose.waitUntil(5_000) { selection.value.size == 1 }
        val selected = selection.value.single()
        compose.runOnIdle { states.value = published.copy(previewGroups = emptyList()) }
        compose.waitForIdle()
        assertEquals(listOf(selected), selection.value)
        val regrouped = published.previewGroups.map { it.copy(groupId = "new-" + it.groupId) }
        compose.runOnIdle { states.value = published.copy(previewGroups = regrouped) }
        compose.waitForIdle()
        assertEquals(listOf(selected), selection.value)
        compose.runOnIdle { states.value = published.copy(
            analysis = AnalysisState.Ready(regrouped.size, regrouped.sumOf { it.photos.size }),
            groups = regrouped, previewGroups = emptyList()
        ) }
        compose.waitForIdle()
        assertEquals(listOf(selected), selection.value)
        compose.runOnIdle { viewModel.startScope("2026-10-21", "2026-10-22") }
        assertTrue(selection.value.isEmpty())
    }

    @Test fun missingSelectedPhotoRemainsVisibleAndCanBeCancelledIndividually() {
        runBlocking { seedPhotos(); controller.start(scope) }
        runBlocking { withTimeout(10_000) { controller.state.first { it.previewGroups.isNotEmpty() } } }
        val published = controller.state.value
        val states = MutableStateFlow(published)
        val source = object : WorkspaceController by controller { override val state = states }
        val viewModel = WorkspaceViewModel(application, source, MutableStateFlow(emptyList()),
            MutableStateFlow(scope), deletion, selection).also { viewModels.add(it) }
        compose.setContent { SweepPhotoTheme { WorkspaceScreen(viewModel, onBack = {}, onOpenPending = {}) } }
        compose.waitUntil(10_000) { viewModel.guardFacts.value.isNotEmpty() }
        compose.onAllNodes(clickLabel("标记为待删除"))[0].performClick()
        compose.waitUntil(5_000) { selection.value.size == 1 }
        val selected = selection.value.single()
        compose.onAllNodes(clickLabel("标记为待删除"))[0].performClick()
        compose.waitUntil(5_000) { selection.value.size == 2 }
        val retained = selection.value.last()
        compose.runOnIdle { states.value = published.copy(previewGroups = emptyList()) }
        compose.onNodeWithText("已选照片").assertIsDisplayed()
        compose.onNodeWithContentDescription("取消选择照片 ${selected.mediaKey}").assertIsDisplayed()
        val holdMs = InstrumentationRegistry.getArguments().getString("holdProgressiveMs")
            ?.toLongOrNull()?.coerceIn(0L, 15_000L) ?: 0L
        if (holdMs > 0) {
            val output = File(application.filesDir, "progressive-manual-proof").apply { mkdirs() }
            File(output, "screen.png").outputStream().use {
                compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            val bounds = org.json.JSONObject()
            mapOf(
                "title" to compose.onNodeWithText("已选照片"),
                "cancelA" to compose.onNodeWithContentDescription("取消选择照片 ${selected.mediaKey}"),
                "cancelB" to compose.onNodeWithContentDescription("取消选择照片 ${retained.mediaKey}")
            ).forEach { (name, node) ->
                val r = node.fetchSemanticsNode().boundsInRoot
                bounds.put(name, org.json.JSONArray(listOf(r.left, r.top, r.right, r.bottom)))
            }
            File(output, "bounds.json").writeText(bounds.toString())
            Thread.sleep(holdMs)
        }
        compose.runOnIdle { states.value = published.copy(analysis = AnalysisState.Ready(0, 0), groups = emptyList(), previewGroups = emptyList()) }
        compose.onNodeWithContentDescription("取消选择照片 ${selected.mediaKey}").assertIsDisplayed().performClick()
        assertEquals(listOf(retained), selection.value)
        assertTrue(runBlocking { viewModel.stageSelection() } is StageOutcome.Staged)
        assertNull(runBlocking { db.photoDecisionDao().find(selected.volumeName, selected.mediaId) })
        assertEquals(PhotoDecision.PENDING, runBlocking {
            db.photoDecisionDao().find(retained.volumeName, retained.mediaId)?.decision
        })
    }

    @Test fun committedStageSucceedsWhenRefreshFails() {
        runBlocking { seedPhotos(); controller.start(scope) }
        runBlocking { withTimeout(10_000) { controller.state.first { it.previewGroups.isNotEmpty() } } }
        val source = object : WorkspaceController by controller {
            override suspend fun refreshFacts() { throw IllegalStateException("refresh failed") }
        }
        val viewModel = WorkspaceViewModel(application, source, MutableStateFlow(emptyList()),
            MutableStateFlow(scope), deletion, selection).also { viewModels.add(it) }
        val photo = controller.state.value.previewGroups.first().photos.first()
        compose.runOnIdle { viewModel.toggleSelection(photo) }
        val result = runBlocking { viewModel.stageSelection() }
        assertTrue(result is StageOutcome.Staged)
        assertTrue((result as StageOutcome.Staged).refreshFailed)
        assertEquals(PhotoDecision.PENDING, runBlocking { db.photoDecisionDao().find(photo.volumeName, photo.mediaId)?.decision })
    }

    @Test fun changingHomeScopeClearsSelectionButRepeatingScopeKeepsIt() {
        val app = application as SweepPhotoApplication
        val oldScope = app.container.homeScope.value
        val oldSelection = app.container.reviewSelection.value
        val main = MainViewModel(app)
        try {
            val key = MediaKey("external_primary", 123L)
            app.container.homeScope.value = scope
            app.container.reviewSelection.value = listOf(key)
            main.setHomeScope(scope)
            assertEquals(listOf(key), app.container.reviewSelection.value)
            main.setHomeScope(scope.copy(startDateKey = "2026-10-21"))
            assertTrue(app.container.reviewSelection.value.isEmpty())
        } finally {
            app.container.homeScope.value = oldScope
            app.container.reviewSelection.value = oldSelection
            main.viewModelScope.cancel()
        }
    }

    private fun clickLabel(label: String) = SemanticsMatcher("click label $label") {
        it.config.getOrNull(SemanticsActions.OnClick)?.label == label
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

}

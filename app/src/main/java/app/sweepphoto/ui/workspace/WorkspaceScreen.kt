package app.sweepphoto.ui.workspace

import android.content.Context
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.sweepphoto.BuildConfig
import app.sweepphoto.R
import app.sweepphoto.data.deletion.DeletionError
import app.sweepphoto.data.deletion.MediaKey
import app.sweepphoto.data.workspace.AnalysisState
import app.sweepphoto.data.workspace.SimilarityLevel
import app.sweepphoto.data.workspace.WorkspaceGroup
import app.sweepphoto.data.workspace.WorkspaceGroupState
import app.sweepphoto.data.workspace.WorkspacePhoto
import app.sweepphoto.data.workspace.WorkspaceState
import app.sweepphoto.media.ThumbnailRequest
import app.sweepphoto.ui.common.PendingEntryChip
import app.sweepphoto.ui.common.PreviewThumbnail
import app.sweepphoto.ui.theme.SweepTheme
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.launch

/** ADR-0010 hard cap: staging a single batch above this is refused by the data layer. */
private const val MAX_DELETE_COUNT = 50

/**
 * Delete-first similar-photo workspace (ADR-0009/ADR-0010). The screen renders [WorkspaceState] plus
 * the transient delete selection and the one-shot `reviewSelection` guard facts. "删除 N 张" stages
 * the selection into the pending-delete area (`photo_decisions.PENDING`, no original deleted, no
 * system dialog) and stays here; the staged photos leave the preview after the reload triggered by
 * `deletionRevision`. The only place that asks the system to delete is the S15 pending page, reached
 * through the top-right 「待删除 N」 entry.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceScreen(
    viewModel: WorkspaceViewModel,
    onBack: () -> Unit,
    onOpenPending: () -> Unit
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val deletionRevision by viewModel.deletionRevision.collectAsStateWithLifecycle()
    val selection by viewModel.selection.collectAsStateWithLifecycle()
    val selectedPhotos by viewModel.selectedPhotos.collectAsStateWithLifecycle()
    val guardFacts by viewModel.guardFacts.collectAsStateWithLifecycle()
    val activeBatch by viewModel.activeBatch.collectAsStateWithLifecycle()
    val snackbarHost = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val colors = SweepTheme.colors
    val reduceMotion = remember(context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) == 0f
    }
    val thumbnailSizePx = with(LocalDensity.current) { 104.dp.roundToPx() }
    val listState = rememberLazyListState()
    var autoSelecting by remember { mutableStateOf(false) }
    var staging by remember { mutableStateOf(false) }
    var lastReadyGroups by remember { mutableStateOf<List<WorkspaceGroup>>(emptyList()) }
    var compareTarget by rememberSaveable(
        stateSaver = listSaver<CompareTarget?, String>(
            save = { target ->
                target?.let {
                    val group = it.group
                    listOf(
                        it.mediaKey,
                        group.groupId,
                        group.day,
                        group.recommendedMediaId?.toString().orEmpty(),
                        group.confidence?.toString().orEmpty(),
                        group.state.name,
                        group.keptMediaIds.joinToString(",")
                    ) + group.photos.flatMap { photo ->
                        listOf(
                            photo.volumeName,
                            photo.mediaId.toString(),
                            photo.uri,
                            photo.sourceRevision,
                            photo.dateKey
                        )
                    }
                }.orEmpty()
            },
            restore = { saved ->
                if (saved.isEmpty()) null else CompareTarget(
                    group = WorkspaceGroup(
                        groupId = saved[1],
                        day = saved[2],
                        recommendedMediaId = saved[3].toLongOrNull(),
                        confidence = saved[4].toFloatOrNull(),
                        state = WorkspaceGroupState.valueOf(saved[5]),
                        keptMediaIds = saved[6].split(",").mapNotNull { it.toLongOrNull() }.toSet(),
                        photos = saved.drop(7).chunked(5).map { photo ->
                            WorkspacePhoto(photo[0], photo[1].toLong(), photo[2], photo[3], photo[4])
                        }
                    ),
                    mediaKey = saved[0]
                )
            }
        )
    ) { mutableStateOf<CompareTarget?>(null) }
    var switchingSimilarity by remember { mutableStateOf(false) }
    var dismissedIssueKey by remember { mutableStateOf<String?>(null) }
    val contentAlpha = remember { Animatable(1f) }

    LaunchedEffect(switchingSimilarity) {
        if (switchingSimilarity) {
            contentAlpha.snapTo(0f)
        } else {
            contentAlpha.animateTo(1f, tween(300, easing = FastOutSlowInEasing))
        }
    }
    val similarLevels = SimilarityLevel.entries
    val selectedLevelIndex = similarLevels.indexOfFirst {
        abs((state.scope?.similarity ?: SimilarityLevel.BALANCED.threshold) - it.threshold) < 0.001f
    }
    val onSelectLevel: (SimilarityLevel) -> Unit = { level ->
        if (selectedLevelIndex < 0 || level.threshold != similarLevels[selectedLevelIndex].threshold) {
            switchingSimilarity = true
            viewModel.setSimilarity(level)
        }
    }

    LaunchedEffect(state.analysis, state.groups) {
        if (state.analysis is AnalysisState.Ready) {
            lastReadyGroups = state.groups.filter { it.photos.size > 1 }
            switchingSimilarity = false
        } else if (
            state.analysis is AnalysisState.Failed ||
            state.analysis is AnalysisState.StorageFull ||
            state.analysis is AnalysisState.Paused
        ) {
            switchingSimilarity = false
        }
    }

    LaunchedEffect(deletionRevision) {
        viewModel.refreshAfterDeletionIfNeeded(deletionRevision)
    }

    val requestBack: () -> Unit = {
        if (!staging) {
            viewModel.clearSelection()
            onBack()
        }
    }
    BackHandler { requestBack() }

    fun showMessage(text: String) {
        scope.launch { snackbarHost.showSnackbar(text) }
    }

    fun runGlobalAutoSelect() {
        if (autoSelecting || staging) return
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        scope.launch {
            autoSelecting = true
            try {
                val result = viewModel.autoSelectAll()
                val message = when {
                    result.appliedGroups == 0 && result.skippedGroups > 0 ->
                        context.getString(R.string.workspace_auto_none_skipped, result.skippedGroups)

                    result.selectedCount == 0 ->
                        context.getString(R.string.workspace_auto_none)

                    else -> null
                }
                message?.let(::showMessage)
            } finally {
                autoSelecting = false
            }
        }
    }

    fun runGroupAutoSelect(groupId: String) {
        if (staging) return
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        scope.launch {
            val result = viewModel.autoSelectGroup(groupId)
            val message = when {
                !result.applied -> context.getString(R.string.workspace_group_no_recommendation)
                result.selectedCount == 0 -> context.getString(R.string.workspace_group_auto_none)
                else -> null
            }
            message?.let(::showMessage)
        }
    }

    fun stageCurrentSelection() {
        if (staging || autoSelecting || activeBatch != null) return
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        scope.launch {
            staging = true
            val outcome = try {
                viewModel.stageSelection()
            } finally {
                staging = false
            }
            when (outcome) {
                is StageOutcome.Staged -> {
                    val action = snackbarHost.showSnackbar(
                        message = context.getString(
                            if (outcome.refreshFailed) R.string.workspace_staged_refresh_failed
                            else R.string.workspace_staged_toast,
                            outcome.count
                        ),
                        actionLabel = context.getString(R.string.workspace_view_pending),
                        duration = SnackbarDuration.Short
                    )
                    if (action == SnackbarResult.ActionPerformed) onOpenPending()
                }

                is StageOutcome.Failed -> snackbarHost.showSnackbar(
                    stageErrorMessage(context, outcome.error)
                )
            }
        }
    }

    val ready = state.analysis is AnalysisState.Ready
    val groups = state.groups.filter { it.photos.size > 1 }
    val selectedCount = selection.size
    val overLimit = selectedCount > MAX_DELETE_COUNT
    val locked = activeBatch != null
    val pendingCount = state.counts.pendingDeletionPhotos
    val busy = autoSelecting || staging
    val analysisInProgress = state.analysis is AnalysisState.Idle ||
        state.analysis is AnalysisState.Preparing ||
        state.analysis is AnalysisState.Analyzing ||
        state.analysis is AnalysisState.Grouping
    val displayGroups = when {
        state.analysis is AnalysisState.Ready -> groups
        state.analysis is AnalysisState.Failed || state.analysis is AnalysisState.StorageFull ->
            state.previewGroups.ifEmpty { groups }
        switchingSimilarity && lastReadyGroups.isNotEmpty() -> lastReadyGroups
        else -> state.previewGroups
    }
    val visibleKeys = displayGroups.flatMap { it.photos }.mapTo(HashSet()) { it.mediaKey }
    val hiddenSelectedPhotos = selectedPhotos.filter { it.first.mediaKey !in visibleKeys }
    val displayPhotoCount = displayGroups.sumOf { it.photos.size }
    val analysisProcessed = when (val analysis = state.analysis) {
        is AnalysisState.Preparing -> 0
        is AnalysisState.Analyzing -> analysis.processed
        is AnalysisState.Grouping -> analysis.total
        else -> 0
    }
    val analysisTotalProcessed = when (val analysis = state.analysis) {
        is AnalysisState.Preparing -> analysis.total
        is AnalysisState.Analyzing -> analysis.total
        is AnalysisState.Grouping -> analysis.total
        else -> 0
    }
    val analysisFraction = when (val analysis = state.analysis) {
        is AnalysisState.Preparing -> 0f
        is AnalysisState.Analyzing ->
            if (analysis.total > 0) analysis.processed.toFloat() / analysis.total else 0f

        is AnalysisState.Grouping -> 1f
        else -> null
    }
    val statsMeta = state.scope?.let {
        stringResource(R.string.workspace_top_meta_suffix, displayGroups.size, displayPhotoCount)
    }

    val compare = compareTarget
    if (compare != null) {
        ComparePageScreen(
            group = compare.group,
            startPhotoKey = compare.mediaKey,
            selectedKeys = selection,
            guardFacts = guardFacts,
            onToggleSelection = { photo -> viewModel.toggleSelection(photo) },
            onBack = { compareTarget = null }
        )
        return
    }

    Scaffold(
        modifier = if (BuildConfig.SHOW_SIMILARITY_SWITCHER) Modifier.similaritySwipe(
            selectedIndex = selectedLevelIndex,
            levels = similarLevels,
            onSelect = onSelectLevel,
            activation = 64.dp
        ) else Modifier,
        topBar = {
            if (LocalDensity.current.fontScale >= 1.3f) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .heightIn(min = 112.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = requestBack, enabled = !staging) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_left),
                            contentDescription = stringResource(R.string.back),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.workspace_similar_title),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (statsMeta != null) {
                            Text(
                                text = statsMeta,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
                    Box(modifier = Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                        if (analysisInProgress) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = colors.accent,
                                trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
                            )
                        }
                    }
                    if (pendingCount > 0) {
                        PendingEntryChip(
                            count = pendingCount,
                            onClick = onOpenPending,
                            modifier = Modifier.padding(end = 10.dp)
                        )
                    }
                }
            } else {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = stringResource(R.string.workspace_similar_title),
                                style = MaterialTheme.typography.headlineSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (statsMeta != null) {
                                Text(
                                    text = statsMeta,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = requestBack, enabled = !staging) {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_left),
                                contentDescription = stringResource(R.string.back),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    },
                    actions = {
                        Box(
                            modifier = Modifier.size(36.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            if (analysisInProgress) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = colors.accent,
                                    trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
                                )
                            }
                        }
                        if (pendingCount > 0) {
                            PendingEntryChip(
                                count = pendingCount,
                                onClick = onOpenPending,
                                modifier = Modifier.padding(end = 10.dp)
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background
                    )
                )
            }
        },
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHost,
                modifier = Modifier.padding(bottom = 104.dp)
            ) { data ->
                Surface(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.inverseSurface,
                    shadowElevation = 6.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = data.visuals.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.inverseOnSurface
                        )
                        data.visuals.actionLabel?.let { label ->
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelLarge,
                                color = colors.starTint,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable { data.performAction() }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (BuildConfig.SHOW_SIMILARITY_SWITCHER && state.scope != null) {
                    SimilarityRow(
                        selected = state.scope?.similarity ?: SimilarityLevel.BALANCED.threshold,
                        onSelect = onSelectLevel
                    )
                }
                AnalysisProgressLine(fraction = analysisFraction)
                if (hiddenSelectedPhotos.isNotEmpty()) {
                    HiddenSelectedPhotos(
                        hiddenSelectedPhotos,
                        thumbnailSizePx,
                        viewModel::removeSelectedPhoto
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .alpha(contentAlpha.value)
                ) {
                    when (val analysis = state.analysis) {
                        AnalysisState.Idle,
                        is AnalysisState.Preparing,
                        is AnalysisState.Analyzing,
                        is AnalysisState.Grouping -> AnalysisPreviewContent(
                            groups = displayGroups,
                            listState = listState,
                            processed = analysisProcessed,
                            total = analysisTotalProcessed,
                            interactive = analysis is AnalysisState.Analyzing || analysis is AnalysisState.Grouping,
                            selectedKeys = selection,
                            guardFacts = guardFacts,
                            thumbnailSizePx = thumbnailSizePx,
                            reduceMotion = reduceMotion,
                            onKeepAll = { groupId ->
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                viewModel.keepAllInGroup(groupId)
                            },
                            onToggle = { photo ->
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                viewModel.toggleSelection(photo)
                            },
                            onOpenCompare = { group, photo ->
                                compareTarget = CompareTarget(group, photo.mediaKey)
                            }
                        )

                        is AnalysisState.Paused -> StatusCard(
                            title = stringResource(R.string.workspace_paused),
                            body = analysis.reason,
                            actionLabel = stringResource(R.string.workspace_resume),
                            onAction = { viewModel.resume() }
                        )

                        is AnalysisState.Failed,
                        is AnalysisState.StorageFull -> AnalysisPreviewContent(
                            groups = displayGroups,
                            listState = listState,
                            processed = analysisProcessed,
                            total = analysisTotalProcessed,
                            reduceMotion = reduceMotion
                        )

                        is AnalysisState.Ready -> {
                            if (groups.isEmpty()) {
                                StatusCard(title = stringResource(R.string.workspace_empty))
                            } else {
                                val rows = remember(groups) { groupRows(groups) }
                                LazyColumn(
                                    modifier = Modifier.fillMaxSize(),
                                    state = listState,
                                    contentPadding = PaddingValues(
                                        start = 16.dp,
                                        end = 16.dp,
                                        top = 6.dp,
                                        bottom = 112.dp
                                    ),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    items(rows, key = { it.key }) { row ->
                                        when (row) {
                                            is GroupRow.Header -> WorkspaceGroupHeader(
                                                group = row.group,
                                                onKeepAll = {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    viewModel.keepAllInGroup(row.group.groupId)
                                                },
                                                onAutoSelect = { runGroupAutoSelect(row.group.groupId) }
                                            )

                                            is GroupRow.Photos -> WorkspacePhotoRow(
                                                group = row.group,
                                                startIndex = row.startIndex,
                                                selectedKeys = selection,
                                                guardFacts = guardFacts,
                                                thumbnailSizePx = thumbnailSizePx,
                                                reduceMotion = reduceMotion,
                                                onToggle = { photo ->
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    viewModel.toggleSelection(photo)
                                                },
                                                onOpenCompare = { photo ->
                                                    compareTarget = CompareTarget(row.group, photo.mediaKey)
                                                }
                                            )

                                            is GroupRow.End -> Spacer(Modifier.height(12.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (state.scope != null) {
                SelectionBottomBar(
                    modifier = Modifier.align(Alignment.BottomCenter),
                    selectedCount = selectedCount,
                    overLimit = overLimit,
                    locked = locked,
                    analysisReady = ready,
                    manualEnabled = ready || state.analysis is AnalysisState.Analyzing || state.analysis is AnalysisState.Grouping,
                    autoSelecting = autoSelecting,
                    staging = staging,
                    onAutoSelect = { runGlobalAutoSelect() },
                    onClearSelection = { viewModel.clearSelection() },
                    onDelete = { stageCurrentSelection() }
                )
            }

            val scanIssue = when (val analysis = state.analysis) {
                is AnalysisState.Failed -> ScanIssue(
                    key = "failed:${analysis.message}",
                    title = context.getString(R.string.workspace_scan_failed_title),
                    body = analysis.message
                )
                is AnalysisState.StorageFull -> ScanIssue(
                    key = "storage:${analysis.message}",
                    title = context.getString(R.string.workspace_scan_storage_title),
                    body = analysis.message
                )
                else -> null
            }
            if (scanIssue != null && dismissedIssueKey != scanIssue.key) {
                ScanIssueDialog(
                    title = scanIssue.title,
                    body = scanIssue.body,
                    onRetry = {
                        dismissedIssueKey = null
                        viewModel.retry()
                    },
                    onLater = { dismissedIssueKey = scanIssue.key }
                )
            }
        }
    }
}

private data class CompareTarget(val group: WorkspaceGroup, val mediaKey: String)

private data class ScanIssue(val key: String, val title: String, val body: String)

@Composable
internal fun ScanIssueDialog(
    title: String,
    body: String,
    onRetry: () -> Unit,
    onLater: () -> Unit
) {
    val colors = SweepTheme.colors
    AlertDialog(
        onDismissRequest = onLater,
        containerColor = colors.card,
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            TextButton(onClick = onRetry) {
                Text(stringResource(R.string.workspace_scan_retry), color = colors.accent)
            }
        },
        dismissButton = {
            TextButton(onClick = onLater) {
                Text(
                    stringResource(R.string.workspace_scan_later),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    )
}

/**
 * M5 memory fix: a group is rendered as a sequence of lazy items (header row + photo rows) instead
 * of one composable that composes every tile of the group.
 */
private sealed interface GroupRow {
    val key: String

    data class Header(val group: WorkspaceGroup) : GroupRow {
        override val key: String get() = "h:${group.groupId}"
    }

    data class Photos(val group: WorkspaceGroup, val startIndex: Int) : GroupRow {
        override val key: String get() = "p:${group.groupId}:$startIndex"
    }

    data class End(val group: WorkspaceGroup) : GroupRow {
        override val key: String get() = "e:${group.groupId}"
    }
}

private fun groupColumns(group: WorkspaceGroup): Int = if (group.photos.size == 2) 2 else 3

private fun groupRows(groups: List<WorkspaceGroup>): List<GroupRow> = buildList {
    groups.forEach { group ->
        add(GroupRow.Header(group))
        val columns = groupColumns(group)
        var start = 0
        while (start < group.photos.size) {
            add(GroupRow.Photos(group, start))
            start += columns
        }
        add(GroupRow.End(group))
    }
}

@Composable
private fun AnalysisProgressLine(fraction: Float?) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(2.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
    ) {
        if (fraction != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .background(SweepTheme.colors.accent)
            )
        }
    }
}

@Composable
private fun HiddenSelectedPhotos(
    photos: List<Pair<MediaKey, WorkspacePhoto?>>,
    thumbnailSizePx: Int,
    onRemove: (MediaKey) -> Unit
) {
    val colors = SweepTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Text(
            text = stringResource(R.string.workspace_selected_photos),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(4.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(photos, key = { it.first.mediaKey }) { (key, photo) ->
                Box(Modifier.size(64.dp)) {
                    if (photo != null) {
                        PreviewThumbnail(
                            request = ThumbnailRequest(uri = Uri.parse(photo.uri), sizePx = thumbnailSizePx),
                            contentDescription = key.mediaKey,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(10.dp))
                        )
                    } else {
                        Text(key.mediaKey, maxLines = 2, style = MaterialTheme.typography.labelSmall)
                    }
                    IconButton(
                        onClick = { onRemove(key) },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(48.dp)
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_close),
                            contentDescription = stringResource(R.string.workspace_remove_selected_photo, key.mediaKey),
                            tint = colors.danger
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AnalysisPreviewContent(
    groups: List<WorkspaceGroup>,
    listState: LazyListState,
    processed: Int,
    total: Int,
    interactive: Boolean = false,
    selectedKeys: Set<String> = emptySet(),
    guardFacts: Map<String, PhotoDeleteFacts> = emptyMap(),
    thumbnailSizePx: Int = 0,
    reduceMotion: Boolean = false,
    onKeepAll: (String) -> Unit = {},
    onToggle: (WorkspacePhoto) -> Unit = {},
    onOpenCompare: (WorkspaceGroup, WorkspacePhoto) -> Unit = { _, _ -> }
) {
    Column(modifier = Modifier.fillMaxSize()) {
        if (groups.isEmpty()) {
            SkeletonLoadingGrid(processed = processed, total = total, reduceMotion = reduceMotion)
        } else {
            val rows = remember(groups) { groupRows(groups) }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 112.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                items(rows, key = { it.key }) { row ->
                    when (row) {
                        is GroupRow.Header -> if (interactive) WorkspaceGroupHeader(
                            group = row.group,
                            onKeepAll = { onKeepAll(row.group.groupId) },
                            onAutoSelect = {},
                            autoEnabled = false
                        ) else PreviewGroupHeader(group = row.group)
                        is GroupRow.Photos -> if (interactive) WorkspacePhotoRow(
                            group = row.group,
                            startIndex = row.startIndex,
                            selectedKeys = selectedKeys,
                            guardFacts = guardFacts,
                            thumbnailSizePx = thumbnailSizePx,
                            reduceMotion = reduceMotion,
                            onToggle = onToggle,
                            onOpenCompare = { onOpenCompare(row.group, it) }
                        ) else PreviewPhotoRow(group = row.group, startIndex = row.startIndex)
                        is GroupRow.End -> Spacer(Modifier.height(12.dp))
                    }
                }
                item { LoadingMoreRow(processed = processed, total = total) }
            }
        }
    }
}

@Composable
private fun SkeletonLoadingGrid(processed: Int, total: Int, reduceMotion: Boolean) {
    val pulseAlpha = if (reduceMotion) {
        0.7f
    } else {
        val infinite = rememberInfiniteTransition(label = "skeletonPulse")
        val value by infinite.animateFloat(
            initialValue = 0.45f,
            targetValue = 0.95f,
            animationSpec = infiniteRepeatable(
                animation = tween(900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "skeletonAlpha"
        )
        value
    }
    val placeholderColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = pulseAlpha)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Box(
            modifier = Modifier
                .width(120.dp)
                .height(22.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(placeholderColor)
        )
        Spacer(Modifier.height(12.dp))
        repeat(2) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                repeat(3) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(placeholderColor)
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        Spacer(Modifier.height(18.dp))
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, SweepTheme.colors.hairline)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = SweepTheme.colors.accent
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (total > 0) {
                            stringResource(R.string.workspace_analyzing, processed, total)
                        } else {
                            stringResource(R.string.workspace_loading)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun PreviewGroupHeader(group: WorkspaceGroup) {
    WorkspaceGroupHeader(
        group = group,
        onKeepAll = {},
        onAutoSelect = {},
        interactive = false,
        autoEnabled = false
    )
}

@Composable
private fun PreviewPhotoRow(group: WorkspaceGroup, startIndex: Int) {
    val columns = groupColumns(group)
    val row = group.photos.subList(startIndex, minOf(startIndex + columns, group.photos.size))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        row.forEach { photo ->
            Box(modifier = Modifier.weight(1f)) {
                PreviewGroupTile(
                    photo = photo,
                    index = startIndex + row.indexOf(photo) + 1,
                    photoCount = group.photos.size,
                    recommended = photo.mediaId == group.recommendedMediaId
                )
            }
        }
        repeat(columns - row.size) {
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun PreviewGroupTile(
    photo: WorkspacePhoto,
    index: Int,
    photoCount: Int,
    recommended: Boolean
) {
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(14.dp))
    ) {
        PreviewThumbnail(
            request = ThumbnailRequest(uri = Uri.parse(photo.uri), sizePx = 320),
            contentDescription = stringResource(
                R.string.photo_content_description,
                index,
                photoCount
            ),
            modifier = Modifier.fillMaxSize()
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(40.dp)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color.Black.copy(alpha = 0.34f))
                    )
                )
        )
        if (recommended) {
            RecommendedBadge(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
            )
        }
    }
}

@Composable
private fun LoadingMoreRow(processed: Int, total: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 18.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
            color = SweepTheme.colors.accent
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (total > 0) {
                stringResource(R.string.workspace_analyzing, processed, total)
            } else {
                stringResource(R.string.workspace_loading)
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun WorkspaceGroupHeader(
    group: WorkspaceGroup,
    onKeepAll: () -> Unit,
    onAutoSelect: () -> Unit,
    interactive: Boolean = true,
    autoEnabled: Boolean = true
) {
    val colors = SweepTheme.colors
    val largeText = LocalDensity.current.fontScale >= 1.3f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = formatGroupDate(group.day),
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Spacer(Modifier.width(8.dp))
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainer
            ) {
                Text(
                    text = stringResource(R.string.workspace_group_meta, group.photos.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }
        Spacer(Modifier.width(6.dp))
        if (largeText) {
            CircleAction(
                icon = R.drawable.ic_keep_all,
                contentDescription = stringResource(R.string.workspace_keep_all_action),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                background = colors.card,
                interactive = interactive,
                onClick = onKeepAll
            )
            Spacer(Modifier.width(4.dp))
            CircleAction(
                icon = R.drawable.ic_auto_select,
                contentDescription = stringResource(R.string.workspace_auto_select),
                tint = colors.spark,
                background = colors.sparkSoft,
                interactive = interactive && autoEnabled,
                onClick = onAutoSelect
            )
        } else {
            GroupActionPill(
                icon = R.drawable.ic_keep_all,
                label = stringResource(R.string.workspace_keep_all_short),
                contentDescription = stringResource(R.string.workspace_keep_all_action),
                containerColor = colors.card,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                border = BorderStroke(1.dp, colors.hairline),
                enabled = interactive,
                onClick = onKeepAll
            )
            Spacer(Modifier.width(6.dp))
            GroupActionPill(
                icon = R.drawable.ic_auto_select,
                label = stringResource(R.string.workspace_auto_select_short),
                contentDescription = stringResource(R.string.workspace_auto_select),
                containerColor = colors.sparkSoft,
                contentColor = colors.spark,
                border = null,
                enabled = interactive && autoEnabled,
                onClick = onAutoSelect
            )
        }
    }
}

@Composable
private fun GroupActionPill(
    icon: Int,
    label: String,
    contentDescription: String,
    containerColor: Color,
    contentColor: Color,
    border: BorderStroke?,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { this.contentDescription = contentDescription }
            .alpha(if (enabled) 1f else 0.42f),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = CircleShape,
            color = containerColor,
            border = border
        ) {
            Row(
                modifier = Modifier
                    .height(34.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = contentColor,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun WorkspacePhotoRow(
    group: WorkspaceGroup,
    startIndex: Int,
    selectedKeys: Set<String>,
    guardFacts: Map<String, PhotoDeleteFacts>,
    thumbnailSizePx: Int,
    reduceMotion: Boolean,
    onToggle: (WorkspacePhoto) -> Unit,
    onOpenCompare: (WorkspacePhoto) -> Unit
) {
    val columns = groupColumns(group)
    val row = group.photos.subList(startIndex, minOf(startIndex + columns, group.photos.size))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        row.forEach { photo ->
            Box(modifier = Modifier.weight(1f)) {
                DeleteCandidateTile(
                    photo = photo,
                    index = startIndex + row.indexOf(photo) + 1,
                    photoCount = group.photos.size,
                    selected = photo.mediaKey in selectedKeys,
                    recommended = photo.mediaId == group.recommendedMediaId,
                    facts = guardFacts[photo.mediaKey],
                    thumbnailSizePx = thumbnailSizePx,
                    reduceMotion = reduceMotion,
                    onClick = { onOpenCompare(photo) },
                    onToggleSelection = { onToggle(photo) }
                )
            }
        }
        repeat(columns - row.size) {
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun DeleteCandidateTile(
    photo: WorkspacePhoto,
    index: Int,
    photoCount: Int,
    selected: Boolean,
    recommended: Boolean,
    facts: PhotoDeleteFacts?,
    thumbnailSizePx: Int,
    reduceMotion: Boolean,
    onClick: () -> Unit,
    onToggleSelection: () -> Unit
) {
    val colors = SweepTheme.colors
    val shape = RoundedCornerShape(14.dp)
    val protected = facts?.deletable == false
    val openLabel = stringResource(R.string.workspace_compare_open, index)
    val toggleLabel = stringResource(
        if (selected) R.string.workspace_toggle_mark_keep else R.string.workspace_toggle_mark_delete
    )
    val marked = !protected && selected
    val tileScale by animateFloatAsState(
        targetValue = if (marked && !reduceMotion) 0.93f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "tileScale"
    )
    // Option 1 (2026-11-20 approved preview): the recommended shot keeps its full size and a gold
    // hero frame; delete candidates recede with a soft dark scrim and a slight scale-down instead
    // of the old danger-red wash. The photo itself is not desaturated.
    val hero = recommended && !marked
    val borderWidth = if (hero) 2.5.dp else 1.dp
    val borderColor = when {
        hero -> colors.gold
        marked -> Color.White.copy(alpha = 0.08f)
        else -> colors.hairline
    }
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(shape)
            .clickable(onClickLabel = openLabel, onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = tileScale
                    scaleY = tileScale
                }
                .shadow(
                    elevation = if (hero) 6.dp else 0.dp,
                    shape = shape,
                    clip = false,
                    ambientColor = if (hero) colors.gold else Color.Black,
                    spotColor = if (hero) colors.gold else Color.Black
                )
                .clip(shape)
        ) {
            PreviewThumbnail(
                request = ThumbnailRequest(uri = Uri.parse(photo.uri), sizePx = thumbnailSizePx),
                contentDescription = stringResource(
                    R.string.photo_content_description,
                    index,
                    photoCount
                ),
                modifier = Modifier.fillMaxSize()
            )
            if (marked) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(Color.Black.copy(alpha = 0.38f))
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(40.dp)
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color.Black.copy(alpha = 0.34f))
                        )
                    )
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .border(borderWidth, borderColor, shape)
            )
            if (recommended) {
                RecommendedBadge(
                    style = if (marked) RecommendedBadgeStyle.Muted else RecommendedBadgeStyle.Hero,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                )
            }
            if (protected) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(6.dp)
                        .size(24.dp),
                    shape = CircleShape,
                    color = colors.glassPill,
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.2f))
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_lock),
                            contentDescription = stringResource(R.string.workspace_tile_protected),
                            tint = Color.White,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }
            }
        }
        if (!protected) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(48.dp)
                    .clickable(onClickLabel = toggleLabel, onClick = onToggleSelection),
                contentAlignment = Alignment.BottomEnd
            ) {
                Box(
                    modifier = Modifier
                        .padding(6.dp)
                        .size(24.dp)
                        .clip(CircleShape)
                        .then(
                            if (selected) {
                                Modifier.background(colors.danger)
                            } else {
                                Modifier
                                    .background(Color.Black.copy(alpha = 0.28f))
                                    .border(1.5.dp, Color.White.copy(alpha = 0.92f), CircleShape)
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (selected) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        }
    }
}

private enum class RecommendedBadgeStyle { Glass, Hero, Muted }

@Composable
private fun RecommendedBadge(
    modifier: Modifier = Modifier,
    style: RecommendedBadgeStyle = RecommendedBadgeStyle.Glass
) {
    val colors = SweepTheme.colors
    if (style == RecommendedBadgeStyle.Muted) {
        Surface(
            modifier = modifier.size(24.dp),
            shape = CircleShape,
            color = Color.Black.copy(alpha = 0.45f)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painter = painterResource(R.drawable.ic_star),
                    contentDescription = stringResource(R.string.workspace_recommended_badge),
                    tint = Color.White.copy(alpha = 0.65f),
                    modifier = Modifier.size(11.dp)
                )
            }
        }
        return
    }
    val hero = style == RecommendedBadgeStyle.Hero
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = if (hero) colors.gold else colors.glassPill,
        contentColor = if (hero) colors.onGold else Color.White,
        border = if (hero) null else BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
        shadowElevation = if (hero) 3.dp else 0.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_star),
                contentDescription = null,
                tint = if (hero) colors.onGold else colors.starTint,
                modifier = Modifier.size(11.dp)
            )
            Spacer(Modifier.width(3.dp))
            Text(
                text = stringResource(R.string.workspace_recommended_badge),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 10.sp,
                    fontWeight = if (hero) FontWeight.Bold else FontWeight.SemiBold
                ),
                color = if (hero) colors.onGold else Color.White
            )
        }
    }
}

@Composable
private fun SelectionBottomBar(
    selectedCount: Int,
    overLimit: Boolean,
    locked: Boolean,
    analysisReady: Boolean,
    manualEnabled: Boolean,
    autoSelecting: Boolean,
    staging: Boolean,
    onAutoSelect: () -> Unit,
    onClearSelection: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = SweepTheme.colors
    val busy = autoSelecting || staging || !manualEnabled
    val deleteEnabled = selectedCount in 1..MAX_DELETE_COUNT && !locked && !busy
    val largeText = LocalDensity.current.fontScale >= 1.3f
    Box(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Transparent,
                        0.45f to colors.scrimFade.copy(alpha = 0.85f),
                        1.0f to colors.scrimFade
                    )
                )
        )
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            shape = RoundedCornerShape(if (largeText) 24.dp else 30.dp),
            color = colors.dockSurface,
            border = BorderStroke(1.dp, colors.dockBorder),
            shadowElevation = if (colors.isDark) 0.dp else 10.dp
        ) {
            if (largeText) {
                Column(modifier = Modifier.padding(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AutoSelectPill(
                            enabled = !busy && analysisReady,
                            loading = autoSelecting,
                            onClick = onAutoSelect
                        )
                        Spacer(Modifier.width(6.dp))
                        ClearSelectionButton(
                            enabled = selectedCount > 0 && !busy,
                            onClick = onClearSelection
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (overLimit) {
                            Text(
                                text = stringResource(R.string.pending_max_note),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.danger,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        DeleteSelectionButton(deleteEnabled, selectedCount, onDelete)
                    }
                }
            } else {
                Row(
                    modifier = Modifier.padding(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AutoSelectPill(
                        enabled = !busy && analysisReady,
                        loading = autoSelecting,
                        onClick = onAutoSelect
                    )
                    Spacer(Modifier.width(4.dp))
                    ClearSelectionButton(
                        enabled = selectedCount > 0 && !busy,
                        onClick = onClearSelection
                    )
                    Spacer(Modifier.weight(1f))
                    DeleteSelectionButton(deleteEnabled, selectedCount, onDelete)
                }
            }
        }
    }
}

@Composable
private fun DeleteSelectionButton(
    deleteEnabled: Boolean,
    selectedCount: Int,
    onDelete: () -> Unit
) {
    val colors = SweepTheme.colors
    val container by animateColorAsState(
        targetValue = if (deleteEnabled) colors.danger else MaterialTheme.colorScheme.surfaceContainerHigh,
        label = "deleteCtaContainer"
    )
    val content by animateColorAsState(
        targetValue = if (deleteEnabled) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
        label = "deleteCtaContent"
    )
    Button(
        onClick = onDelete,
        enabled = deleteEnabled,
        shape = CircleShape,
        modifier = Modifier.height(48.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        ),
        elevation = ButtonDefaults.buttonElevation(
            defaultElevation = 0.dp,
            pressedElevation = 0.dp,
            disabledElevation = 0.dp
        )
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_delete),
            contentDescription = null,
            modifier = Modifier.size(17.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.workspace_delete_n, selectedCount),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1
        )
    }
}

/** Icon + label pill for the secondary global auto-select action. */
@Composable
private fun AutoSelectPill(enabled: Boolean, loading: Boolean, onClick: () -> Unit) {
    val colors = SweepTheme.colors
    Surface(
        shape = CircleShape,
        color = colors.sparkSoft,
        modifier = Modifier
            .height(48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else 0.45f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxHeight()
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = colors.spark
                )
            } else {
                Icon(
                    painter = painterResource(R.drawable.ic_auto_select),
                    contentDescription = null,
                    tint = colors.spark,
                    modifier = Modifier.size(17.dp)
                )
            }
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.workspace_auto_select),
                style = MaterialTheme.typography.labelLarge,
                color = colors.spark,
                maxLines = 1
            )
        }
    }
}

/** Neutral secondary action (取消选择) inside the unified bottom dock. */
@Composable
private fun ClearSelectionButton(enabled: Boolean, onClick: () -> Unit) {
    val colors = SweepTheme.colors
    val tint = if (enabled) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
    }
    val container by animateColorAsState(
        targetValue = if (enabled) {
            MaterialTheme.colorScheme.surfaceContainerHigh
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f)
        },
        label = "clearSelectionContainer"
    )
    Surface(
        shape = CircleShape,
        color = container,
        border = BorderStroke(1.dp, colors.hairline),
        modifier = Modifier
            .height(48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxHeight()
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_close),
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(15.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.workspace_cancel_selection),
                style = MaterialTheme.typography.labelMedium,
                color = tint,
                maxLines = 1
            )
        }
    }
}

/** Figma group action: 48dp hit target with a 32dp circle; label lives in contentDescription. */
@Composable
private fun CircleAction(
    icon: Int,
    contentDescription: String,
    tint: Color,
    background: Color,
    interactive: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .requiredSize(48.dp)
            .clip(CircleShape)
            .clickable(enabled = interactive, onClick = onClick)
            .alpha(if (interactive) 1f else 0.42f),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(background),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(icon),
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun StatusCard(
    title: String,
    body: String? = null,
    loading: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    val colors = SweepTheme.colors
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        shape = MaterialTheme.shapes.large,
        color = colors.card,
        border = BorderStroke(1.dp, colors.hairline)
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 2.dp,
                    color = colors.accent
                )
                Spacer(Modifier.height(16.dp))
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            if (body != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
            if (actionLabel != null && onAction != null) {
                Spacer(Modifier.height(16.dp))
                Button(onClick = onAction, shape = CircleShape) {
                    Text(actionLabel)
                }
            }
        }
    }
}

/** Swipe left -> stricter (next level); swipe right -> looser (previous level). One commit/gesture. */
private fun Modifier.similaritySwipe(
    selectedIndex: Int,
    levels: List<SimilarityLevel>,
    onSelect: (SimilarityLevel) -> Unit,
    activation: Dp
): Modifier = pointerInput(selectedIndex, levels) {
    var accumulated = 0f
    detectHorizontalDragGestures(
        onDragStart = { accumulated = 0f },
        onDragCancel = { accumulated = 0f },
        onDragEnd = {
            val activationPx = activation.toPx()
            if (abs(accumulated) >= activationPx && selectedIndex >= 0) {
                val target = if (accumulated < 0f) selectedIndex + 1 else selectedIndex - 1
                levels.getOrNull(target)?.let(onSelect)
            }
            accumulated = 0f
        },
        onHorizontalDrag = { change, dragAmount ->
            accumulated += dragAmount
            change.consume()
        }
    )
}

@Composable
private fun SimilarityRow(selected: Float, onSelect: (SimilarityLevel) -> Unit) {
    val colors = SweepTheme.colors
    val levels = SimilarityLevel.entries
    val selectedIndex = levels.indexOfFirst { abs(selected - it.threshold) < 0.001f }
    val labels = listOf(
        stringResource(R.string.workspace_seg_loose),
        stringResource(R.string.workspace_seg_similar),
        stringResource(R.string.workspace_seg_strict)
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            modifier = Modifier.weight(1f),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Row(modifier = Modifier.padding(4.dp)) {
                levels.forEachIndexed { index, level ->
                    val active = index == selectedIndex
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(18.dp))
                            .background(if (active) colors.card else Color.Transparent)
                            .clickable { onSelect(level) }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = labels[index],
                            style = MaterialTheme.typography.labelMedium,
                            color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

private fun stageErrorMessage(context: Context, error: DeletionError?): String = when (error) {
    null -> context.getString(R.string.workspace_stage_failed)
    DeletionError.NoSelection -> context.getString(R.string.workspace_no_selection)
    DeletionError.PermissionLost -> context.getString(R.string.workspace_stage_permission)
    is DeletionError.Protected -> context.getString(R.string.workspace_stage_protected)
    is DeletionError.SourceChanged -> context.getString(R.string.workspace_stage_source)
    DeletionError.AlreadyInProgress -> context.getString(R.string.pending_error_already)
    is DeletionError.TooMany -> context.getString(R.string.pending_error_too_many)
    is DeletionError.Unsupported -> context.getString(R.string.pending_error_unsupported)
    is DeletionError.Unexpected -> context.getString(R.string.workspace_stage_failed)
}

internal fun formatGroupDate(dateKey: String): String {
    val date = runCatching { LocalDate.parse(dateKey) }.getOrElse { return dateKey }
    return "${date.monthValue}月${date.dayOfMonth}日"
}

internal fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 MB"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 100) {
        String.format(Locale.ROOT, "%.0f MB", mb)
    } else {
        String.format(Locale.ROOT, "%.1f MB", mb)
    }
}

package app.sweepphoto.ui.pending

import android.net.Uri
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.sweepphoto.R
import app.sweepphoto.data.deletion.ActiveDeletionBatch
import app.sweepphoto.data.deletion.DeletionController
import app.sweepphoto.data.deletion.DeletionError
import app.sweepphoto.data.deletion.MediaKey
import app.sweepphoto.data.deletion.PendingDeletionItem
import app.sweepphoto.data.deletion.PendingDeletionPage
import app.sweepphoto.data.deletion.PendingRestorePolicy
import app.sweepphoto.data.deletion.ReconcileResult
import app.sweepphoto.media.ThumbnailRequest
import app.sweepphoto.ui.MainViewModel
import app.sweepphoto.ui.common.PreviewThumbnail
import app.sweepphoto.ui.theme.SweepTheme
import app.sweepphoto.ui.workspace.ZoomablePhoto
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** ADR-0010: a staged-delete batch is capped at 50 targets; the page must not offer more. */
private const val MAX_DELETE_COUNT = 50

/**
 * S15 待删除 (ADR-0010). Shows the accumulated staged photos (`photo_decisions.PENDING`, produced by
 * the similar page's 「删除 N 张」), **defaults to all deletable items selected**, and is the only
 * screen that asks the system to delete: `prepareSelection` -> `markSystemPending` ->
 * `MediaStore.createDeleteRequest` (the system dialog is the single confirmation) -> `reconcile`.
 */
@Composable
fun PendingDeletionScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit
) = PendingDeletionScreen(
    controller = viewModel.deletionController,
    discardUndo = { viewModel.workspaceController.discardUndo() },
    onBack = onBack
)

@Composable
internal fun PendingDeletionScreen(
    controller: DeletionController,
    discardUndo: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val activeBatch by controller.activeBatch.collectAsStateWithLifecycle()
    val colors = SweepTheme.colors

    var page by remember { mutableStateOf<PendingDeletionPage?>(null) }
    var selected by rememberSaveable(
        stateSaver = listSaver<Set<String>, String>(
            save = { it.toList() },
            restore = { it.toSet() }
        )
    ) { mutableStateOf<Set<String>>(emptySet()) }
    var selectionInitialized by rememberSaveable { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageRetry by remember { mutableStateOf(false) }
    var previewKey by rememberSaveable { mutableStateOf<String?>(null) }
    val gridState = rememberLazyGridState()
    var pendingBatchId by rememberSaveable { mutableStateOf<String?>(null) }

    fun setMessage(text: String, retry: Boolean = false) {
        message = text
        messageRetry = retry
    }

    suspend fun loadPage() {
        message = null
        messageRetry = false
        if (pendingBatchId == null) {
            try {
                val recovered = controller.recoverInterrupted()
                if (recovered != null && recovered.unverified > 0) {
                    setMessage(
                        context.getString(
                            R.string.pending_recovery_unverified,
                            recovered.unverified
                        )
                    )
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // Recovery is best effort; deletion re-validates the batch on prepare/mark.
            }
            try {
                val cleanup = controller.cleanupUnavailablePending()
                if (cleanup.cleared > 0) {
                    setMessage(
                        context.getString(R.string.pending_cleaned_unavailable, cleanup.cleared)
                    )
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // Cleanup is best effort; the list below hides non-restorable rows defensively.
            }
        }
        val next = try {
            controller.loadPending()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            setMessage(context.getString(R.string.pending_load_failed), retry = true)
            return
        }
        page = next
        val deletableKeys = next.items.filter { it.deletable }.map { it.mediaKey }.toSet()
        selected = if (!selectionInitialized) {
            deletableKeys
        } else {
            val deletableByKey = next.items.filter { it.deletable }.associateBy { it.mediaKey }
            selected.filter { key -> deletableByKey.containsKey(key) }.toSet()
        }
        selectionInitialized = true
    }

    val deleteLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val batchId = pendingBatchId ?: return@rememberLauncherForActivityResult
        pendingBatchId = null
        scope.launch {
            busy = true
            try {
                val outcome = controller.reconcile(
                    batchId,
                    result.resultCode == android.app.Activity.RESULT_OK
                )
                discardUndo()
                setMessage(deletionOutcomeLine(context, outcome))
                loadPage()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                setMessage(context.getString(R.string.pending_error_unexpected, t.message ?: ""))
            } finally {
                busy = false
            }
        }
    }

    fun deleteSelected(current: PendingDeletionPage, targets: List<PendingDeletionItem>) {
        scope.launch {
            busy = true
            try {
                val keys = targets.map { MediaKey(it.volumeName, it.mediaId) }
                val expected = current.items.associate {
                    MediaKey(it.volumeName, it.mediaId) to it.sourceRevision
                }
                val plan = controller.prepareSelection(keys, expected)
                if (plan.error != null) {
                    if (plan.error is DeletionError.SourceChanged) {
                        setMessage(context.getString(R.string.pending_stale_refreshed), retry = true)
                        loadPage()
                    } else {
                        setMessage(deletionErrorLine(context, plan.error))
                    }
                    return@launch
                }
                val pending = controller.markSystemPending(plan.batchId)
                if (!pending.ok) {
                    setMessage(
                        pending.error?.let { deletionErrorLine(context, it) }
                            ?: context.getString(R.string.pending_error_already)
                    )
                    loadPage()
                    return@launch
                }
                pendingBatchId = plan.batchId
                try {
                    val intent = MediaStore.createDeleteRequest(
                        context.contentResolver,
                        plan.items.map { Uri.parse(it.uri) }
                    )
                    deleteLauncher.launch(
                        IntentSenderRequest.Builder(intent.intentSender).build()
                    )
                } catch (t: Throwable) {
                    controller.reconcile(plan.batchId, approved = false)
                    pendingBatchId = null
                    setMessage(context.getString(R.string.pending_launch_failed))
                    loadPage()
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                setMessage(context.getString(R.string.pending_error_unexpected, t.message ?: ""))
            } finally {
                busy = false
            }
        }
    }

    fun restoreItems(items: List<PendingDeletionItem>) {
        scope.launch {
            busy = true
            try {
                val keys = items.map { MediaKey(it.volumeName, it.mediaId) }
                val result = controller.restore(keys)
                setMessage(
                    if (result.error != null) {
                        deletionErrorLine(context, result.error)
                    } else {
                        context.getString(R.string.pending_restored_n, result.restored)
                    }
                )
                discardUndo()
                loadPage()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                setMessage(context.getString(R.string.pending_error_unexpected, t.message ?: ""))
            } finally {
                busy = false
            }
        }
    }

    fun refreshPage() {
        if (busy) return
        scope.launch {
            busy = true
            try {
                loadPage()
            } finally {
                busy = false
            }
        }
    }

    fun verifyLocked() {
        if (busy) return
        scope.launch {
            busy = true
            try {
                pendingBatchId = null
                val recovered = controller.recoverInterrupted()
                if (recovered != null && recovered.unverified > 0) {
                    setMessage(
                        context.getString(
                            R.string.pending_recovery_unverified,
                            recovered.unverified
                        )
                    )
                }
                loadPage()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                setMessage(context.getString(R.string.pending_error_unexpected, t.message ?: ""))
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            message = text,
            actionLabel = if (messageRetry) context.getString(R.string.pending_retry) else null,
            withDismissAction = true
        )
        message = null
        messageRetry = false
        if (result == SnackbarResult.ActionPerformed) refreshPage()
    }

    BackHandler(enabled = busy) { }

    LaunchedEffect(Unit) {
        discardUndo()
        loading = true
        loadPage()
        loading = false
    }

    val items = page?.items.orEmpty().filter { it.restorable || it.deletable }
    val selectedItems = items.filter { it.mediaKey in selected }
    val deletableSelected = selectedItems.filter { it.deletable }
    val restoreTargets = PendingRestorePolicy.targets(items, selected)
    val staleSelected = selectedItems.count { !it.deletable && it.restorable }
    val staleCount = items.count { !it.deletable && it.restorable }
    val selectedBytes = selectedItems.sumOf { it.sizeBytes }
    val locked: ActiveDeletionBatch? = activeBatch
    val overLimit = deletableSelected.size > MAX_DELETE_COUNT
    val canDelete = deletableSelected.isNotEmpty() &&
        deletableSelected.size == selectedItems.size &&
        !overLimit &&
        locked == null &&
        !busy
    val canRestore = restoreTargets.isNotEmpty() && locked == null && !busy

    val previewIndex = items.indexOfFirst { it.mediaKey == previewKey }
    BackHandler(enabled = previewIndex >= 0 && !busy) { previewKey = null }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (previewIndex >= 0) {
                PendingPreview(items, previewIndex, onBack = { previewKey = null })
            } else {
                val navIconTint = if (busy) {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack, enabled = !busy) {
                        Icon(
                            painterResource(R.drawable.ic_arrow_left),
                            stringResource(R.string.back),
                            tint = navIconTint
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.pending_title),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { refreshPage() }, enabled = !busy) {
                        Icon(
                            painterResource(R.drawable.ic_refresh),
                            stringResource(R.string.pending_refresh),
                            tint = navIconTint
                        )
                    }
                }
                if (items.isNotEmpty() && !loading) {
                    Text(
                        text = stringResource(R.string.pending_photo_count, items.size),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 24.dp, top = 12.dp, bottom = 10.dp)
                    )
                }

                Box(modifier = Modifier.weight(1f)) {
                    when {
                        loading -> Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = colors.accent)
                        }

                        items.isEmpty() -> EmptyPendingState()

                        else -> LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            state = gridState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = 0.dp,
                                bottom = 16.dp
                            ),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(items, key = { it.mediaKey }) { item ->
                                PendingTile(
                                    item = item,
                                    index = items.indexOf(item) + 1,
                                    count = items.size,
                                    selected = item.mediaKey in selected,
                                    onOpen = { previewKey = item.mediaKey },
                                    onToggle = {
                                        selected = if (item.mediaKey in selected) {
                                            selected - item.mediaKey
                                        } else {
                                            selected + item.mediaKey
                                        }
                                    }
                                )
                            }
                        }
                    }
                }

                if (items.isNotEmpty() && !loading) {
                    PendingBottomBar(
                        selectedCount = selectedItems.size,
                        selectedBytes = selectedBytes,
                        deleteTargetCount = deletableSelected.size,
                        restoreTargetCount = restoreTargets.size,
                        staleCount = staleCount,
                        staleSelected = staleSelected,
                        overLimit = overLimit,
                        locked = locked,
                        busy = busy,
                        canRestore = canRestore,
                        canDelete = canDelete,
                        onRestore = { restoreItems(restoreTargets) },
                        onDelete = { page?.let { deleteSelected(it, deletableSelected) } },
                        onVerify = { verifyLocked() }
                    )
                }
            }
        }
    }
}

@Composable
private fun PendingPreview(items: List<PendingDeletionItem>, initialIndex: Int, onBack: () -> Unit) {
    val pager = rememberPagerState(initialPage = initialIndex, pageCount = { items.size })
    val scope = rememberCoroutineScope()
    var zoomed by remember { mutableStateOf(false) }
    val colors = SweepTheme.colors
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    painterResource(R.drawable.ic_arrow_left),
                    stringResource(R.string.back),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.pending_preview_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = stringResource(R.string.pending_preview_index, pager.currentPage + 1, items.size),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(end = 16.dp)
            )
        }
        HorizontalPager(state = pager, userScrollEnabled = !zoomed, modifier = Modifier.weight(1f)) { index ->
            ZoomablePhoto(
                uri = items[index].uri,
                sizePx = 2048,
                contentDescription = stringResource(R.string.photo_content_description, index + 1, items.size),
                resetKey = pager.currentPage,
                onZoomChanged = { if (index == pager.currentPage) zoomed = it },
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp)
            )
        }
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            contentPadding = PaddingValues(horizontal = 16.dp)
        ) {
            items(items.size) { index ->
                val shape = RoundedCornerShape(10.dp)
                Box(
                    Modifier
                        .size(64.dp)
                        .clip(shape)
                        .testTag("pending_preview_thumbnail_${index + 1}")
                        .clickable {
                            scope.launch { pager.scrollToPage(index) }
                        }
                ) {
                    PreviewThumbnail(
                        ThumbnailRequest(Uri.parse(items[index].uri), 240),
                        stringResource(R.string.photo_content_description, index + 1, items.size),
                        Modifier.fillMaxSize()
                    )
                    if (index == pager.currentPage) {
                        Box(Modifier.matchParentSize().border(2.dp, colors.accent, shape))
                    }
                }
            }
        }
    }
}

@Composable
internal fun PendingTile(
    item: PendingDeletionItem,
    index: Int,
    count: Int,
    selected: Boolean,
    onOpen: () -> Unit,
    onToggle: () -> Unit
) {
    val colors = SweepTheme.colors
    val shape = RoundedCornerShape(14.dp)
    val accent = if (item.deletable) colors.danger else colors.spark
    val selectionDescription = stringResource(
        if (selected) R.string.pending_deselect_photo else R.string.pending_select_photo,
        index
    )
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(shape)
            .testTag("pending_photo_body_$index")
            .clickable(onClick = onOpen)
    ) {
        PreviewThumbnail(
            request = ThumbnailRequest(Uri.parse(item.uri), 240),
            contentDescription = stringResource(R.string.photo_content_description, index, count),
            modifier = Modifier.fillMaxSize()
        )
        if (!item.deletable) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(
                        Color.Black.copy(alpha = if (item.restorable) 0.45f else 0.65f)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_info),
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.9f),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        if (selected) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .border(2.5.dp, accent, shape)
            )
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .size(48.dp)
                .semantics { contentDescription = selectionDescription }
                .testTag("pending_photo_selection_$index")
                .clickable(enabled = item.restorable, onClick = onToggle),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .then(
                        if (selected) {
                            Modifier.background(accent)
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

@Composable
private fun EmptyPendingState() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = stringResource(R.string.pending_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.pending_empty_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 32.dp)
        )
    }
}

@Composable
private fun PendingBottomBar(
    selectedCount: Int,
    selectedBytes: Long,
    deleteTargetCount: Int,
    restoreTargetCount: Int,
    staleCount: Int,
    staleSelected: Int,
    overLimit: Boolean,
    locked: ActiveDeletionBatch?,
    busy: Boolean,
    canRestore: Boolean,
    canDelete: Boolean,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
    onVerify: () -> Unit
) {
    val colors = SweepTheme.colors
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
        color = colors.card
    ) {
        Column {
            HorizontalDivider(color = colors.hairline, thickness = 1.dp)
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(
                            R.string.pending_selected_meta,
                            selectedCount,
                            formatBytes(selectedBytes)
                        ),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                        maxLines = 1
                    )
                    if (locked != null) {
                        Text(
                            text = stringResource(R.string.pending_locked),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.danger
                        )
                    }
                }
                if (staleCount > 0) {
                    Text(
                        text = stringResource(R.string.pending_stale_note, staleCount),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (staleSelected > 0) colors.spark else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                if (overLimit) {
                    Text(
                        text = stringResource(R.string.pending_max_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.danger,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Text(
                    text = stringResource(R.string.pending_warning),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (locked != null) {
                        SecondaryActionButton(
                            icon = R.drawable.ic_refresh,
                            label = stringResource(R.string.pending_verify),
                            enabled = !busy,
                            onClick = onVerify,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        )
                    } else {
                        SecondaryActionButton(
                            icon = R.drawable.ic_restore,
                            label = stringResource(R.string.pending_restore_n, restoreTargetCount),
                            enabled = canRestore,
                            onClick = onRestore,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        )
                    }
                    Button(
                        onClick = onDelete,
                        enabled = canDelete,
                        shape = CircleShape,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.danger,
                            contentColor = Color.White,
                            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                        )
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.pending_delete_n, deleteTargetCount),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

/** Icon + label neutral secondary action; 48dp minimum hit height (ADR-0010 §2). */
@Composable
private fun SecondaryActionButton(
    icon: Int,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = SweepTheme.colors
    Surface(
        shape = CircleShape,
        color = colors.card,
        border = BorderStroke(1.dp, colors.hairline),
        modifier = modifier
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    tint = if (enabled) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                    },
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (enabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                    },
                    maxLines = 1
                )
            }
        }
    }
}

private fun deletionOutcomeLine(
    context: android.content.Context,
    outcome: ReconcileResult
): String = when {
    outcome.cancelled -> context.getString(R.string.pending_cancelled)
    outcome.deleted > 0 && outcome.remained == 0 && outcome.unverified == 0 ->
        context.getString(R.string.pending_deleted_n, outcome.deleted)

    else -> outcome.message ?: context.getString(R.string.pending_delete_unverified)
}

private fun deletionErrorLine(
    context: android.content.Context,
    error: DeletionError
): String = when (error) {
    DeletionError.NoSelection -> context.getString(R.string.pending_error_source)
    DeletionError.PermissionLost -> context.getString(R.string.pending_error_permission)
    is DeletionError.Protected -> context.getString(R.string.pending_error_protected)
    is DeletionError.SourceChanged -> context.getString(R.string.pending_stale_refreshed)
    DeletionError.AlreadyInProgress -> context.getString(R.string.pending_error_already)
    is DeletionError.TooMany -> context.getString(R.string.pending_error_too_many)
    is DeletionError.Unsupported -> context.getString(R.string.pending_error_unsupported)
    is DeletionError.Unexpected -> context.getString(R.string.pending_delete_failed)
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 MB"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 100) {
        String.format(Locale.ROOT, "%.0f MB", mb)
    } else {
        String.format(Locale.ROOT, "%.1f MB", mb)
    }
}

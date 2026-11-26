package app.sweepphoto.ui.workspace

import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.sweepphoto.R
import app.sweepphoto.data.workspace.WorkspaceGroup
import app.sweepphoto.data.workspace.WorkspacePhoto
import app.sweepphoto.media.ThumbnailRequest
import app.sweepphoto.ui.theme.SweepTheme
import coil3.compose.AsyncImage
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * S16 放大比较页（ADR-0012 / ADR-0014 / ADR-0015）：支持单图最大化缩放、上滑展开三列网格、
 * 轻量翻页动效以及 A/B 双图并排同步对比。
 */
@Composable
internal fun ComparePageScreen(
    group: WorkspaceGroup,
    startPhotoKey: String,
    selectedKeys: Set<String>,
    guardFacts: Map<String, PhotoDeleteFacts>,
    onToggleSelection: (WorkspacePhoto) -> Unit,
    onBack: () -> Unit
) {
    if (group.photos.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val photos = group.photos
    val startIndex = photos.indexOfFirst { it.mediaKey == startPhotoKey }.coerceAtLeast(0)
    val pagerState = rememberPagerState(initialPage = startIndex, pageCount = { photos.size })
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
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
    val prefs = remember(context) {
        context.getSharedPreferences(COMPARE_UI_PREFS, Context.MODE_PRIVATE)
    }
    var expandHintSeen by remember { mutableStateOf(prefs.getBoolean(KEY_EXPAND_HINT_SEEN, false)) }
    var expanded by rememberSaveable(group.groupId) { mutableStateOf(false) }
    var compareMode by rememberSaveable(group.groupId) { mutableStateOf(false) }
    var comparePhotoKey by rememberSaveable(group.groupId) { mutableStateOf<String?>(null) }
    val compareIndex = photos.indexOfFirst { it.mediaKey == comparePhotoKey }.coerceAtLeast(0)
    var stageZoomed by remember { mutableStateOf(false) }
    val compareZoom = remember { CompareZoomState() }

    fun setExpanded(value: Boolean) {
        expanded = value
        if (value && !expandHintSeen) {
            expandHintSeen = true
            prefs.edit().putBoolean(KEY_EXPAND_HINT_SEEN, true).apply()
        }
    }

    val stageSizePx = remember(configuration, density) {
        with(density) { (configuration.screenWidthDp.dp.toPx() * 1.6f).roundToInt() }
    }
    val stripSizePx = remember(density) { with(density) { 60.dp.roundToPx() } }
    val gridSizePx = remember(configuration, density) {
        with(density) { (((configuration.screenWidthDp - 48) / 3f).dp.toPx()).roundToInt() }
    }

    BackHandler {
        if (compareMode) {
            compareMode = false
        } else {
            onBack()
        }
    }

    val currentPage = pagerState.currentPage.coerceIn(0, photos.lastIndex)
    val currentPhoto = photos[currentPage]
    val currentMarked = currentPhoto.mediaKey in selectedKeys
    val currentProtected = guardFacts[currentPhoto.mediaKey]?.deletable == false
    val recommended = currentPhoto.mediaId == group.recommendedMediaId

    val groupKeys = remember(group.groupId) { group.photos.mapTo(LinkedHashSet()) { it.mediaKey } }
    val markedKeys = selectedKeys.filter { it in groupKeys }
    val markedCount = markedKeys.size
    val markedBytesKnown = markedCount > 0 && markedKeys.all { guardFacts.containsKey(it) }
    val markedBytes = if (markedBytesKnown) {
        markedKeys.sumOf { guardFacts[it]?.sizeBytes ?: 0L }
    } else {
        0L
    }
    val chipText = when {
        markedCount == 0 -> stringResource(R.string.compare_marked_chip_count, 0)
        markedBytesKnown -> stringResource(
            R.string.compare_marked_chip,
            markedCount,
            formatBytes(markedBytes)
        )

        else -> stringResource(R.string.compare_marked_chip_count, markedCount)
    }

    val enterCompare: () -> Unit = {
        if (photos.size >= 2) {
            comparePhotoKey = photos[(currentPage + 1) % photos.size].mediaKey
            compareMode = true
        }
    }
    LaunchedEffect(compareMode, compareIndex) {
        if (compareMode) compareZoom.reset()
    }

    LaunchedEffect(currentPage) {
        listState.animateScrollToItem(currentPage)
    }

    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val showExpandHint = !expanded && !expandHintSeen
    val largeText = density.fontScale >= 1.3f
    val hintHeight = if (largeText) with(density) { 22.sp.toDp() } else EXPAND_HINT_HEIGHT
    val collapsedHeight = COLLAPSED_PANEL_HEIGHT + bottomInset +
        if (showExpandHint) hintHeight else 0.dp
    val expandedHeight = (configuration.screenHeightDp * 0.58f).dp + bottomInset
    val comparePanelHeight = COMPARE_PANEL_HEIGHT + bottomInset
    val targetPanelHeight = when {
        compareMode -> comparePanelHeight
        expanded -> expandedHeight
        else -> collapsedHeight
    }
    val panelHeight by animateDpAsState(
        targetValue = targetPanelHeight,
        animationSpec = if (reduceMotion) snap() else tween(PANEL_ANIMATION_MS),
        label = "comparePanelHeight"
    )
    val dragThresholdPx = with(density) { 36.dp.toPx() }
    var dragAccumulator by remember { mutableFloatStateOf(0f) }
    val expandLabel = stringResource(R.string.compare_expand_description, photos.size)
    val collapseLabel = stringResource(R.string.compare_collapse_description, photos.size)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))
    ) {
        if (compareMode) {
            CompareDualTopBar(
                aPosition = currentPage + 1,
                bPosition = compareIndex.coerceIn(0, photos.lastIndex) + 1,
                groupDay = group.day,
                onExit = { compareMode = false }
            )
        } else {
            CompareTopBar(
                position = currentPage + 1,
                total = photos.size,
                groupDay = group.day,
                chipText = chipText,
                onBack = onBack,
                onCompare = if (photos.size >= 2) enterCompare else null
            )
        }
        if (compareMode) {
            CompareDualStage(
                photos = photos,
                aIndex = currentPage,
                bIndex = compareIndex.coerceIn(0, photos.lastIndex),
                sizePx = stageSizePx,
                sharedZoom = compareZoom,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp)
            )
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(colors.card)
                    .border(1.dp, colors.hairline, RoundedCornerShape(20.dp))
            ) {
                HorizontalPager(
                    state = pagerState,
                    beyondViewportPageCount = 1,
                    userScrollEnabled = !stageZoomed,
                    modifier = Modifier.fillMaxSize()
                ) { page ->
                    val pageOffset =
                        ((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction)
                    val distance = abs(pageOffset).coerceIn(0f, 1f)
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                if (reduceMotion) {
                                    alpha = 1f - distance * 0.5f
                                } else {
                                    rotationY = (-pageOffset.coerceIn(-1f, 1f)) * FLIP_ROTATION_DEG
                                    scaleX = 1f - distance * 0.05f
                                    scaleY = 1f - distance * 0.05f
                                    alpha = 1f - distance * 0.45f
                                    cameraDistance = 12f * density.density
                                }
                            }
                    ) {
                        ZoomablePhoto(
                            uri = photos[page].uri,
                            sizePx = stageSizePx,
                            contentDescription = stringResource(
                                R.string.photo_content_description,
                                page + 1,
                                photos.size
                            ),
                            resetKey = currentPage,
                            onZoomChanged = { zoomed ->
                                if (page == pagerState.currentPage) stageZoomed = zoomed
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(2.dp)
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CompareStatusPill(
                        text = when {
                            currentProtected -> stringResource(R.string.compare_status_protected)
                            currentMarked -> stringResource(R.string.compare_status_delete)
                            else -> stringResource(R.string.compare_status_keep)
                        },
                        dotColor = when {
                            currentProtected -> MaterialTheme.colorScheme.onSurfaceVariant
                            currentMarked -> colors.danger
                            else -> colors.accent
                        },
                        lock = currentProtected
                    )
                    if (recommended) {
                        Surface(
                            shape = CircleShape,
                            color = colors.glassPill,
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
                            modifier = Modifier.size(30.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_star),
                                    contentDescription = stringResource(R.string.compare_status_recommended),
                                    tint = colors.starTint,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
        if (compareMode) {
            CompareDualPanel(
                photos = photos,
                aIndex = currentPage,
                bIndex = compareIndex.coerceIn(0, photos.lastIndex),
                selectedKeys = selectedKeys,
                guardFacts = guardFacts,
                stripSizePx = stripSizePx,
                onSelectB = { index -> if (index != currentPage) comparePhotoKey = photos[index].mediaKey },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(panelHeight)
                    .padding(bottom = bottomInset)
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(panelHeight)
                    .padding(bottom = bottomInset)
                    .background(MaterialTheme.colorScheme.background)
            ) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Spacer(Modifier.height(6.dp))
                        Box(
                            modifier = Modifier
                                .width(36.dp)
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.28f))
                        )
                        Spacer(Modifier.height(6.dp))
                        if (showExpandHint) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(hintHeight)
                                    .padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.compare_expand_hint, photos.size),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    painter = painterResource(R.drawable.ic_chevron_up),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        if (expanded) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(30.dp)
                                    .padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.compare_expand_header, photos.size),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = stringResource(R.string.compare_collapse_hint),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.width(2.dp))
                                Icon(
                                    painter = painterResource(R.drawable.ic_chevron_down),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .clickable { setExpanded(!expanded) }
                            .draggable(
                                orientation = Orientation.Vertical,
                                state = rememberDraggableState { delta ->
                                    dragAccumulator += delta
                                },
                                onDragStarted = { dragAccumulator = 0f },
                                onDragStopped = {
                                    if (!expanded && dragAccumulator < -dragThresholdPx) {
                                        setExpanded(true)
                                    } else if (expanded && dragAccumulator > dragThresholdPx) {
                                        setExpanded(false)
                                    }
                                    dragAccumulator = 0f
                                }
                            )
                            .semantics {
                                contentDescription = if (expanded) collapseLabel else expandLabel
                                role = Role.Button
                                onClick(label = if (expanded) collapseLabel else expandLabel) {
                                    setExpanded(!expanded)
                                    true
                                }
                            }
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CompareActionButton(
                        label = stringResource(R.string.compare_keep_action),
                        description = stringResource(R.string.compare_keep_description),
                        icon = R.drawable.ic_check,
                        active = !currentMarked && !currentProtected,
                        activeContainer = colors.accentSoft,
                        activeContent = colors.accent,
                        enabled = !currentProtected,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (currentMarked) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleSelection(currentPhoto)
                            }
                        }
                    )
                    CompareActionButton(
                        label = stringResource(R.string.compare_mark_delete_action),
                        description = stringResource(R.string.compare_mark_delete_description),
                        icon = R.drawable.ic_close,
                        active = currentMarked,
                        activeContainer = colors.danger,
                        activeContent = Color.White,
                        enabled = !currentProtected,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (!currentMarked) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleSelection(currentPhoto)
                            }
                        }
                    )
                }
                if (expanded) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(top = 4.dp, bottom = 12.dp)
                    ) {
                        gridItemsIndexed(photos, key = { _, photo -> photo.mediaKey }) { index, photo ->
                            CompareGridThumb(
                                photo = photo,
                                index = index + 1,
                                total = photos.size,
                                marked = photo.mediaKey in selectedKeys,
                                protected = guardFacts[photo.mediaKey]?.deletable == false,
                                current = index == currentPage,
                                sizePx = gridSizePx,
                                onClick = {
                                    scope.launch { pagerState.animateScrollToPage(index) }
                                }
                            )
                        }
                    }
                } else {
                    LazyRow(
                        state = listState,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp)
                    ) {
                        itemsIndexed(photos, key = { _, photo -> photo.mediaKey }) { index, photo ->
                            CompareStripThumb(
                                photo = photo,
                                index = index + 1,
                                total = photos.size,
                                marked = photo.mediaKey in selectedKeys,
                                protected = guardFacts[photo.mediaKey]?.deletable == false,
                                current = index == currentPage,
                                sizePx = stripSizePx,
                                onClick = {
                                    scope.launch { pagerState.animateScrollToPage(index) }
                                }
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}

private const val COMPARE_UI_PREFS = "compare_ui"
private const val KEY_EXPAND_HINT_SEEN = "expand_hint_seen"
private const val PANEL_ANIMATION_MS = 240
private const val FLIP_ROTATION_DEG = 8f
private val COLLAPSED_PANEL_HEIGHT = 196.dp
private val EXPAND_HINT_HEIGHT = 22.dp
private val COMPARE_PANEL_HEIGHT = 104.dp

@Composable
private fun CompareTopBar(
    position: Int,
    total: Int,
    groupDay: String,
    chipText: String,
    onCompare: (() -> Unit)?,
    onBack: () -> Unit
) {
    val colors = SweepTheme.colors
    val largeText = LocalDensity.current.fontScale >= 1.3f
    val actions: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onCompare != null) {
                IconButton(onClick = onCompare) {
                    Icon(
                        painter = painterResource(R.drawable.ic_compare),
                        contentDescription = stringResource(R.string.compare_mode_open),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
            Surface(shape = CircleShape, color = colors.sparkSoft) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = null,
                        tint = colors.spark,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = chipText,
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.spark,
                        maxLines = 1
                    )
                }
            }
        }
    }
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    painter = painterResource(R.drawable.ic_arrow_left),
                    contentDescription = stringResource(R.string.back),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.workspace_similar_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(
                        R.string.compare_position_meta,
                        position,
                        total,
                        formatGroupDate(groupDay)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
            Spacer(Modifier.width(8.dp))
            if (!largeText) actions()
        }
        if (largeText) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 12.dp),
                horizontalArrangement = Arrangement.End
            ) {
                actions()
            }
        }
    }
}

@Composable
private fun CompareStatusPill(
    text: String,
    dotColor: Color,
    lock: Boolean
) {
    val colors = SweepTheme.colors
    Surface(
        shape = CircleShape,
        color = colors.glassPill,
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (lock) {
                Icon(
                    painter = painterResource(R.drawable.ic_lock),
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(12.dp)
                )
                Spacer(Modifier.width(5.dp))
            } else {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = Color.White,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun CompareActionButton(
    label: String,
    description: String,
    icon: Int,
    active: Boolean,
    activeContainer: Color,
    activeContent: Color,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = SweepTheme.colors
    val targetContainer = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerLow
        active -> activeContainer
        else -> colors.card
    }
    val targetContent = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        active -> activeContent
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val container by animateColorAsState(targetContainer, label = "compareActionBg")
    val content by animateColorAsState(targetContent, label = "compareActionFg")
    Surface(
        modifier = modifier
            .height(50.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description },
        shape = CircleShape,
        color = container,
        border = if (active && enabled) null else BorderStroke(1.dp, colors.hairline)
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(17.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = content,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun CompareStripThumb(
    photo: WorkspacePhoto,
    index: Int,
    total: Int,
    marked: Boolean,
    protected: Boolean,
    current: Boolean,
    compared: Boolean = false,
    sizePx: Int,
    onClick: () -> Unit
) {
    val colors = SweepTheme.colors
    val shape = RoundedCornerShape(10.dp)
    val stateText = when {
        protected -> stringResource(R.string.compare_status_protected)
        marked -> stringResource(R.string.compare_state_marked)
        else -> stringResource(R.string.compare_state_kept)
    }
    Box(
        modifier = Modifier
            .size(60.dp)
            .clip(shape)
            .clickable(onClick = onClick)
    ) {
        AsyncImage(
            model = ThumbnailRequest(Uri.parse(photo.uri), sizePx),
            contentDescription = stringResource(
                R.string.compare_thumb_description,
                index,
                total,
                stateText
            ),
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        Text(
            text = index.toString().padStart(2, '0'),
            style = MaterialTheme.typography.labelSmall.copy(
                shadow = Shadow(
                    color = Color.Black.copy(alpha = 0.65f),
                    offset = Offset(0f, 1f),
                    blurRadius = 4f
                )
            ),
            color = Color.White,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(3.dp)
        )
        if (marked && !protected) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(3.dp)
                    .size(18.dp),
                shape = CircleShape,
                color = colors.danger
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
        }
        if (protected) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(3.dp)
                    .size(18.dp),
                shape = CircleShape,
                color = colors.glassPill
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.ic_lock),
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
        }
        if (current || compared) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .border(
                        width = 2.dp,
                        color = when {
                            current && marked -> colors.danger
                            current -> colors.accent
                            else -> colors.spark
                        },
                        shape = shape
                    )
            )
        }
    }
}

@Composable
private fun CompareGridThumb(
    photo: WorkspacePhoto,
    index: Int,
    total: Int,
    marked: Boolean,
    protected: Boolean,
    current: Boolean,
    sizePx: Int,
    onClick: () -> Unit
) {
    val colors = SweepTheme.colors
    val shape = RoundedCornerShape(10.dp)
    val stateText = when {
        protected -> stringResource(R.string.compare_status_protected)
        marked -> stringResource(R.string.compare_state_marked)
        else -> stringResource(R.string.compare_state_kept)
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(shape)
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.compare_expand_grid_open_label, index)
            ) { onClick() }
    ) {
        AsyncImage(
            model = ThumbnailRequest(Uri.parse(photo.uri), sizePx),
            contentDescription = stringResource(
                R.string.compare_thumb_description,
                index,
                total,
                stateText
            ),
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        if (marked && !protected) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(20.dp),
                shape = CircleShape,
                color = colors.danger
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
        }
        if (protected) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(20.dp),
                shape = CircleShape,
                color = colors.glassPill
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.ic_lock),
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
        }
        if (current) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .border(
                        width = 2.dp,
                        color = if (marked) colors.danger else colors.accent,
                        shape = shape
                    )
            )
        }
    }
}

@Composable
private fun CompareDualTopBar(
    aPosition: Int,
    bPosition: Int,
    groupDay: String,
    onExit: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onExit) {
            Icon(
                painter = painterResource(R.drawable.ic_close),
                contentDescription = stringResource(R.string.compare_mode_exit),
                tint = MaterialTheme.colorScheme.onSurface
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.compare_mode_title),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = stringResource(
                    R.string.compare_mode_meta,
                    aPosition,
                    bPosition,
                    formatGroupDate(groupDay)
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (LocalDensity.current.fontScale >= 1.3f) Int.MAX_VALUE else 1
            )
        }
    }
}

@Composable
private fun CompareDualStage(
    photos: List<WorkspacePhoto>,
    aIndex: Int,
    bIndex: Int,
    sizePx: Int,
    sharedZoom: CompareZoomState,
    modifier: Modifier = Modifier
) {
    val a = photos[aIndex.coerceIn(0, photos.lastIndex)]
    val b = photos[bIndex.coerceIn(0, photos.lastIndex)]
    val aLabel = stringResource(R.string.compare_slot_a, aIndex + 1)
    val bLabel = stringResource(R.string.compare_slot_b, bIndex + 1)
    val landscape =
        LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    if (landscape) {
        Row(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CompareDualPane(
                photo = a,
                label = aLabel,
                sizePx = sizePx,
                sharedZoom = sharedZoom,
                modifier = Modifier.weight(1f)
            )
            CompareDualPane(
                photo = b,
                label = bLabel,
                sizePx = sizePx,
                sharedZoom = sharedZoom,
                modifier = Modifier.weight(1f)
            )
        }
    } else {
        Column(
            modifier = modifier.fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CompareDualPane(
                photo = a,
                label = aLabel,
                sizePx = sizePx,
                sharedZoom = sharedZoom,
                modifier = Modifier.weight(1f)
            )
            CompareDualPane(
                photo = b,
                label = bLabel,
                sizePx = sizePx,
                sharedZoom = sharedZoom,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun CompareDualPane(
    photo: WorkspacePhoto,
    label: String,
    sizePx: Int,
    sharedZoom: CompareZoomState,
    modifier: Modifier = Modifier
) {
    val colors = SweepTheme.colors
    val shape = RoundedCornerShape(18.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(colors.card)
            .border(1.dp, colors.hairline, shape)
    ) {
        ZoomablePhoto(
            uri = photo.uri,
            sizePx = sizePx,
            contentDescription = label,
            resetKey = photo.mediaKey,
            onZoomChanged = {},
            sharedZoom = sharedZoom,
            modifier = Modifier
                .fillMaxSize()
                .padding(4.dp)
        )
        Surface(
            shape = CircleShape,
            color = colors.glassPill,
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(10.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = Color.White,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun CompareDualPanel(
    photos: List<WorkspacePhoto>,
    aIndex: Int,
    bIndex: Int,
    selectedKeys: Set<String>,
    guardFacts: Map<String, PhotoDeleteFacts>,
    stripSizePx: Int,
    onSelectB: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Spacer(Modifier.height(8.dp))
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp)
        ) {
            itemsIndexed(photos, key = { _, photo -> photo.mediaKey }) { index, photo ->
                CompareStripThumb(
                    photo = photo,
                    index = index + 1,
                    total = photos.size,
                    marked = photo.mediaKey in selectedKeys,
                    protected = guardFacts[photo.mediaKey]?.deletable == false,
                    current = index == aIndex,
                    compared = index == bIndex && index != aIndex,
                    sizePx = stripSizePx,
                    onClick = { onSelectB(index) }
                )
            }
        }
    }
}

internal class CompareZoomState {
    var scale by mutableFloatStateOf(1f)
    var offset by mutableStateOf(Offset.Zero)

    fun reset() {
        scale = 1f
        offset = Offset.Zero
    }
}

@Composable
internal fun ZoomablePhoto(
    uri: String,
    sizePx: Int,
    contentDescription: String,
    resetKey: Any?,
    onZoomChanged: (Boolean) -> Unit,
    sharedZoom: CompareZoomState? = null,
    modifier: Modifier = Modifier
) {
    var localScale by remember { mutableFloatStateOf(1f) }
    var localOffset by remember { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var contentSize by remember { mutableStateOf(Size.Zero) }
    val latestOnZoomChanged by rememberUpdatedState(onZoomChanged)
    val maxScale = 4f

    fun currentScale(): Float = sharedZoom?.scale ?: localScale
    fun currentOffset(): Offset = sharedZoom?.offset ?: localOffset

    fun fittedSize(): Size {
        if (containerSize.width <= 0 || containerSize.height <= 0) return Size.Zero
        if (contentSize.width <= 0f || contentSize.height <= 0f) {
            return Size(containerSize.width.toFloat(), containerSize.height.toFloat())
        }
        val fit = min(
            containerSize.width / contentSize.width,
            containerSize.height / contentSize.height
        )
        return Size(contentSize.width * fit, contentSize.height * fit)
    }

    fun clampOffset(candidate: Offset, currentScale: Float): Offset {
        val fitted = fittedSize()
        val maxX = ((fitted.width * currentScale - containerSize.width) / 2f).coerceAtLeast(0f)
        val maxY = ((fitted.height * currentScale - containerSize.height) / 2f).coerceAtLeast(0f)
        return Offset(
            candidate.x.coerceIn(-maxX, maxX),
            candidate.y.coerceIn(-maxY, maxY)
        )
    }

    fun applyTransform(newScale: Float, newOffset: Offset) {
        if (sharedZoom != null) {
            sharedZoom.scale = newScale
            sharedZoom.offset = newOffset
        } else {
            localScale = newScale
            localOffset = newOffset
        }
    }

    fun setScaleAround(newScale: Float, focus: Offset) {
        val clamped = newScale.coerceIn(1f, maxScale)
        val scaleNow = currentScale()
        val offsetNow = currentOffset()
        val center = Offset(containerSize.width / 2f, containerSize.height / 2f)
        val ratio = clamped / scaleNow
        applyTransform(
            clamped,
            clampOffset(focus - center - (focus - center - offsetNow) * ratio, clamped)
        )
        latestOnZoomChanged(clamped > 1.01f)
    }

    fun resetZoom() {
        applyTransform(1f, Offset.Zero)
        latestOnZoomChanged(false)
    }

    LaunchedEffect(resetKey) { resetZoom() }

    val renderScale = sharedZoom?.scale ?: localScale
    val renderOffset = clampOffset(sharedZoom?.offset ?: localOffset, renderScale)

    Box(
        modifier = modifier
            .onSizeChanged { containerSize = it }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { position ->
                        if (currentScale() > 1.01f) {
                            resetZoom()
                        } else {
                            setScaleAround(2.5f, position)
                        }
                    }
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        val zoom = event.calculateZoom()
                        val pan = event.calculatePan()
                        if (pressed.size >= 2) {
                            if (zoom != 1f || pan != Offset.Zero) {
                                val centroid = event.calculateCentroid(useCurrent = false)
                                val scaleNow = currentScale()
                                val offsetNow = currentOffset()
                                if (zoom != 1f) {
                                    val newScale = (scaleNow * zoom).coerceIn(1f, maxScale)
                                    val center = Offset(
                                        containerSize.width / 2f,
                                        containerSize.height / 2f
                                    )
                                    val ratio = newScale / scaleNow
                                    applyTransform(
                                        newScale,
                                        clampOffset(
                                            centroid - center -
                                                (centroid - center - offsetNow) * ratio + pan,
                                            newScale
                                        )
                                    )
                                    latestOnZoomChanged(newScale > 1.01f)
                                } else {
                                    applyTransform(scaleNow, clampOffset(offsetNow + pan, scaleNow))
                                }
                                event.changes.forEach { change ->
                                    if (change.pressed) change.consume()
                                }
                            }
                        } else if (currentScale() > 1.01f && pan != Offset.Zero) {
                            val scaleNow = currentScale()
                            applyTransform(scaleNow, clampOffset(currentOffset() + pan, scaleNow))
                            event.changes.forEach { change ->
                                if (change.pressed) change.consume()
                            }
                        }
                    }
                }
            }
    ) {
        AsyncImage(
            model = ThumbnailRequest(Uri.parse(uri), sizePx),
            contentDescription = contentDescription,
            contentScale = ContentScale.Fit,
            onSuccess = { state ->
                contentSize = Size(
                    state.result.image.width.toFloat(),
                    state.result.image.height.toFloat()
                )
            },
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = renderScale
                    scaleY = renderScale
                    translationX = renderOffset.x
                    translationY = renderOffset.y
                }
        )
    }
}

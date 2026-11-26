package app.sweepphoto.ui.home

import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.sweepphoto.R
import app.sweepphoto.data.IndexState
import app.sweepphoto.data.db.DaySummary
import app.sweepphoto.data.workspace.AnalysisScope
import app.sweepphoto.data.workspace.AnalysisState
import app.sweepphoto.data.workspace.HomeSummary
import app.sweepphoto.media.ThumbnailRequest
import app.sweepphoto.ui.MainViewModel
import app.sweepphoto.ui.common.IconBadge
import app.sweepphoto.ui.common.PendingEntryChip
import app.sweepphoto.ui.common.PreviewThumbnail
import app.sweepphoto.ui.common.scopeRangeAnnotated
import app.sweepphoto.ui.common.scopeRangePlain
import app.sweepphoto.ui.settings.FeedbackDialog
import app.sweepphoto.ui.settings.RatingDialog
import app.sweepphoto.ui.theme.SweepTheme
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.min
import kotlinx.coroutines.delay

private const val HOME_SCOPE_DAYS = 7

/** Home cover rotation: how long one photo stays on screen and how long the swap crossfade lasts. */
private const val SHOWCASE_HOLD_MS = 4_600L
private const val SHOWCASE_FADE_MS = 750
private const val SHOWCASE_ZOOM = 1.045f

/** Live cover upgrade while the scope analysis runs: refresh every N analysed photos (debounced). */
private const val SHOWCASE_LIVE_REFRESH_EVERY = 8
private const val SHOWCASE_LIVE_REFRESH_DELAY_MS = 700L

/** Leading cover thumbnails pre-warmed so the first rotation never shows a blank card. */
private const val SHOWCASE_PREFETCH = 4

private enum class QuickRangeKind { RECENT, MONTH, BY_MONTH, CUSTOM }

/**
 * Modern S12 home: brand wordmark + unified pending entry, interactive date range pill with quick
 * chips, full-bleed showcase hero card, and quiet local-processing summary strip.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: MainViewModel,
    partialAccess: Boolean,
    onRequestMoreAccess: () -> Unit,
    onStartOrganizing: () -> Unit,
    onOpenPending: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenShowcase: (List<String>) -> Unit
) {
    val days by viewModel.days.collectAsStateWithLifecycle()
    val indexState by viewModel.indexState.collectAsStateWithLifecycle()
    val selectedScope by viewModel.homeScope.collectAsStateWithLifecycle()
    val deletionRevision by viewModel.deletionRevision.collectAsStateWithLifecycle()
    val workspaceState by viewModel.workspaceState.collectAsStateWithLifecycle()
    val analysisReady = workspaceState.analysis is AnalysisState.Ready
    val defaultScope = remember(days) { defaultScope(days) }
    val scope = selectedScope ?: defaultScope
    val colors = SweepTheme.colors

    var summary by remember { mutableStateOf<HomeSummary?>(null) }
    var rangeSheetOpen by remember { mutableStateOf(false) }
    var dayPickerOpen by remember { mutableStateOf(false) }
    var monthPickerOpen by remember { mutableStateOf(false) }
    var customPickerOpen by remember { mutableStateOf(false) }
    var settingsMenuOpen by remember { mutableStateOf(false) }
    var ratingOpen by remember { mutableStateOf(false) }
    var feedbackOpen by remember { mutableStateOf(false) }

    // Live cover upgrade: while the scope analysis is still running, cached NIMA scores appear
    // photo by photo, so reload the summary every few analysed photos (debounced) instead of
    // waiting for the whole scope to finish.
    val analysisProgress = when (val analysis = workspaceState.analysis) {
        is AnalysisState.Analyzing -> analysis.processed / SHOWCASE_LIVE_REFRESH_EVERY
        is AnalysisState.Preparing -> 0
        else -> -1
    }
    LaunchedEffect(scope, deletionRevision, analysisReady, analysisProgress) {
        if (analysisProgress > 0) delay(SHOWCASE_LIVE_REFRESH_DELAY_MS)
        summary = scope?.let { runCatching { viewModel.loadHomeSummary(it) }.getOrNull() }
    }

    // Start the current scope before the user taps 开始整理. Wait for the metadata index so the
    // analysis sees the complete scope, and keep this off the permission screen.
    LaunchedEffect(scope, indexState, days.isNotEmpty()) {
        val current = scope ?: return@LaunchedEffect
        if (days.isNotEmpty() && indexState !is IndexState.Running) {
            viewModel.prewarmWorkspace(current)
        }
    }

    val connectorColor = MaterialTheme.colorScheme.onSurfaceVariant
    val rangeLabel = scope?.let { scopeRangeAnnotated(it, connectorColor = connectorColor) }
        ?: androidx.compose.ui.text.AnnotatedString("全部照片")
    val thumbnailSizePx = with(LocalDensity.current) { 360.dp.roundToPx() }
    val context = LocalContext.current
    val coverUris = summary?.showcaseUris.orEmpty().ifEmpty { summary?.coverUris.orEmpty() }
    val imageLoader = remember(context) { SingletonImageLoader.get(context) }
    LaunchedEffect(summary?.showcaseUris, thumbnailSizePx) {
        coverUris.take(SHOWCASE_PREFETCH).forEach { uri ->
            imageLoader.enqueue(
                ImageRequest.Builder(context)
                    .data(ThumbnailRequest(Uri.parse(uri), thumbnailSizePx))
                    .build()
            )
        }
    }

    val today = LocalDate.now()
    val monthScope = remember(today) {
        AnalysisScope(today.withDayOfMonth(1).toString(), today.toString())
    }
    val activeQuickKind = remember(scope, defaultScope, monthScope) {
        when {
            scope == null -> null
            scope == defaultScope -> QuickRangeKind.RECENT
            scope == monthScope -> QuickRangeKind.MONTH
            isFullCalendarMonth(scope, today) -> QuickRangeKind.BY_MONTH
            else -> QuickRangeKind.CUSTOM
        }
    }

    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
        ) {
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.4).sp
                    ),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.weight(1f))
                // ADR-0010 unified pending entry; appears once photos have been staged.
                val pendingCount = summary?.pendingCount ?: 0
                if (pendingCount > 0) {
                    PendingEntryChip(count = pendingCount, onClick = onOpenPending)
                    Spacer(Modifier.width(6.dp))
                }
                Box {
                    Surface(
                        shape = CircleShape,
                        color = colors.card,
                        border = BorderStroke(1.dp, colors.hairline),
                        modifier = Modifier.size(40.dp)
                    ) {
                        IconButton(onClick = { settingsMenuOpen = true }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_more_vertical),
                                contentDescription = stringResource(R.string.home_more),
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    DropdownMenu(
                        expanded = settingsMenuOpen,
                        onDismissRequest = { settingsMenuOpen = false },
                        modifier = Modifier.width(160.dp),
                        shape = RoundedCornerShape(14.dp),
                        containerColor = colors.card,
                        tonalElevation = 0.dp,
                        shadowElevation = 8.dp
                    ) {
                        MoreMenuItem(
                            label = stringResource(R.string.home_settings),
                            icon = R.drawable.ic_settings,
                            onClick = {
                                settingsMenuOpen = false
                                onOpenSettings()
                            }
                        )
                        MoreMenuItem(
                            label = stringResource(R.string.home_rate),
                            icon = R.drawable.ic_star,
                            onClick = {
                                settingsMenuOpen = false
                                ratingOpen = true
                            }
                        )
                        MoreMenuItem(
                            label = stringResource(R.string.home_feedback),
                            icon = R.drawable.ic_feedback,
                            onClick = {
                                settingsMenuOpen = false
                                feedbackOpen = true
                            }
                        )
                        MoreMenuItem(
                            label = stringResource(R.string.about_title),
                            icon = R.drawable.ic_info,
                            onClick = {
                                settingsMenuOpen = false
                                onOpenAbout()
                            }
                        )
                    }
                }
            }
            if (partialAccess) {
                PartialAccessLine(onRequestMoreAccess)
            }
            Spacer(Modifier.height(20.dp))

            // Interactive date pill
            Surface(
                shape = CircleShape,
                color = colors.card,
                border = BorderStroke(1.dp, colors.hairline),
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(enabled = days.isNotEmpty()) { rangeSheetOpen = true }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_calendar),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = rangeLabel,
                        style = MaterialTheme.typography.titleSmall.copy(fontSize = 14.sp),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_down),
                        contentDescription = stringResource(R.string.home_range_change),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
            Spacer(Modifier.height(10.dp))

            // Quick scope chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                QuickRangeChip(
                    label = stringResource(R.string.home_quick_recent),
                    active = activeQuickKind == QuickRangeKind.RECENT,
                    enabled = days.isNotEmpty(),
                    onClick = { defaultScope?.let(viewModel::setHomeScope) }
                )
                QuickRangeChip(
                    label = stringResource(R.string.home_quick_month),
                    active = activeQuickKind == QuickRangeKind.MONTH,
                    enabled = days.isNotEmpty(),
                    onClick = { viewModel.setHomeScope(monthScope) }
                )
                QuickRangeChip(
                    label = stringResource(R.string.home_quick_pick_month),
                    active = activeQuickKind == QuickRangeKind.BY_MONTH,
                    enabled = days.isNotEmpty(),
                    onClick = { monthPickerOpen = true }
                )
                QuickRangeChip(
                    label = stringResource(R.string.home_quick_custom),
                    active = activeQuickKind == QuickRangeKind.CUSTOM,
                    enabled = days.isNotEmpty(),
                    onClick = { customPickerOpen = true }
                )
            }
            Spacer(Modifier.height(16.dp))

            if (indexState is IndexState.Running) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .clip(CircleShape),
                    color = colors.accent,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
                )
                Spacer(Modifier.height(12.dp))
            }

            when {
                days.isEmpty() && indexState is IndexState.Running -> HomeStatusCard(
                    title = stringResource(R.string.home_indexing, 0),
                    loading = true
                )
                days.isEmpty() && indexState is IndexState.Failed -> HomeStatusCard(
                    title = stringResource(
                        R.string.home_index_failed,
                        (indexState as IndexState.Failed).reason
                    ),
                    actionLabel = stringResource(R.string.home_retry),
                    onAction = { viewModel.refreshIndex() }
                )
                days.isEmpty() -> HomeStatusCard(
                    title = stringResource(R.string.home_empty_title),
                    body = stringResource(R.string.home_empty_body),
                    actionLabel = stringResource(R.string.home_refresh),
                    onAction = { viewModel.refreshIndex() }
                )
                else -> {
                    SimilarPhotosCard(
                        summary = summary,
                        coverUris = coverUris,
                        enabled = scope != null,
                        thumbnailSizePx = thumbnailSizePx,
                        onOpenCover = { if (coverUris.isNotEmpty()) onOpenShowcase(coverUris) },
                        onStart = {
                            scope?.let {
                                viewModel.setHomeScope(it)
                                onStartOrganizing()
                            }
                        }
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            QuietOfflineStrip(
                recentDeletedCount = summary?.recentDeletedCount ?: 0,
                recentDeletedBytes = summary?.recentDeletedBytes ?: 0
            )
            Spacer(Modifier.height(28.dp))
        }
    }

    if (rangeSheetOpen) {
        RangeSheet(
            scope = scope,
            onDismiss = { rangeSheetOpen = false },
            onApply = { next ->
                viewModel.setHomeScope(next)
                rangeSheetOpen = false
            },
            onPickDay = {
                rangeSheetOpen = false
                dayPickerOpen = true
            },
            onPickMonth = {
                rangeSheetOpen = false
                monthPickerOpen = true
            },
            onCustom = {
                rangeSheetOpen = false
                customPickerOpen = true
            }
        )
    }

    if (dayPickerOpen) {
        SingleDayPicker(
            initial = scope?.endDateKey?.let(::parseDate) ?: LocalDate.now(),
            onDismiss = { dayPickerOpen = false },
            onPick = { date ->
                viewModel.setHomeScope(AnalysisScope(date.toString(), date.toString()))
                dayPickerOpen = false
            }
        )
    }

    if (monthPickerOpen) {
        MonthPickerSheet(
            days = days,
            currentScope = scope,
            onDismiss = { monthPickerOpen = false },
            onPick = { monthKey ->
                // DESIGN §5.1: a picked month is the whole calendar month (current month: up to
                // today), not the span between the first and last photo day inside it.
                calendarMonthScope(monthKey)?.let { viewModel.setHomeScope(it) }
                monthPickerOpen = false
            }
        )
    }

    if (customPickerOpen) {
        CustomRangeSheet(
            scope = scope,
            onDismiss = { customPickerOpen = false },
            onApply = { next ->
                viewModel.setHomeScope(next)
                customPickerOpen = false
            }
        )
    }

    if (ratingOpen) {
        RatingDialog(onDismiss = { ratingOpen = false })
    }

    if (feedbackOpen) {
        FeedbackDialog(onDismiss = { feedbackOpen = false })
    }
}

@Composable
private fun MoreMenuItem(label: String, icon: Int, onClick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Text(label, color = MaterialTheme.colorScheme.onSurface)
        },
        leadingIcon = {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        },
        onClick = onClick
    )
}

@Composable
private fun QuickRangeChip(
    label: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = SweepTheme.colors
    Surface(
        shape = CircleShape,
        color = if (active) MaterialTheme.colorScheme.onSurface else colors.card,
        border = if (active) null else BorderStroke(1.dp, colors.hairline),
        modifier = Modifier
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
            ),
            color = if (active) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
        )
    }
}

@Composable
private fun SimilarPhotosCard(
    summary: HomeSummary?,
    coverUris: List<String>,
    enabled: Boolean,
    thumbnailSizePx: Int,
    onOpenCover: () -> Unit,
    onStart: () -> Unit
) {
    val colors = SweepTheme.colors
    val shape = RoundedCornerShape(28.dp)
    if (coverUris.isEmpty()) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = shape,
            color = colors.card,
            border = BorderStroke(1.dp, colors.hairline),
            shadowElevation = if (colors.isDark) 0.dp else 4.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                IconBadge(
                    iconRes = R.drawable.ic_album,
                    contentDescription = null,
                    size = 64.dp,
                    iconSize = 28.dp,
                    containerColor = colors.accentSoft,
                    contentColor = colors.accent
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    text = stringResource(R.string.home_similar_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                val stats = summary
                if (stats != null && stats.groupCount > 0) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            R.string.home_summary,
                            stats.groupCount,
                            stats.photoCount,
                            formatBytes(stats.totalBytes)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(20.dp))
                Button(
                    onClick = onStart,
                    enabled = enabled,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                ) {
                    Text(stringResource(R.string.home_start_organizing))
                }
            }
        }
        return
    }

    val picks = remember(coverUris) { coverUris.distinct() }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow
        .collectAsStateWithLifecycle()
    val motionEnabled = remember(context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) > 0f
    }
    val imageLoader = remember(context) { SingletonImageLoader.get(context) }
    val count = picks.size
    var index by remember(picks) { mutableIntStateOf(0) }
    val rotating = motionEnabled && count > 1 && lifecycleState == Lifecycle.State.RESUMED
    LaunchedEffect(picks, rotating) {
        if (!rotating) return@LaunchedEffect
        while (true) {
            delay(SHOWCASE_HOLD_MS)
            index = (index + 1) % count
        }
    }
    LaunchedEffect(picks, index, rotating) {
        if (!rotating) return@LaunchedEffect
        for (step in 1..min(2, count - 1)) {
            imageLoader.enqueue(
                ImageRequest.Builder(context)
                    .data(
                        ThumbnailRequest(
                            Uri.parse(picks[(index + step) % count]),
                            thumbnailSizePx
                        )
                    )
                    .build()
            )
        }
    }
    val zoom = remember { Animatable(1f) }
    LaunchedEffect(index, rotating) {
        if (!rotating) {
            zoom.snapTo(1f)
            return@LaunchedEffect
        }
        zoom.snapTo(1f)
        zoom.animateTo(
            SHOWCASE_ZOOM,
            tween(SHOWCASE_HOLD_MS.toInt(), easing = LinearEasing)
        )
    }

    // Landscape / short windows: a 396dp hero would push the primary CTA below the fold.
    val compactHero = LocalConfiguration.current.screenHeightDp < 600
    val openShowcaseLabel = stringResource(R.string.home_showcase_open)
    val currentUri = picks[index % count]
    val dotCount = min(4, count)
    val activeDot = index % dotCount

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = colors.card,
        border = BorderStroke(1.dp, colors.hairline),
        shadowElevation = if (colors.isDark) 0.dp else 6.dp
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (compactHero) 200.dp else 396.dp)
                .clip(shape)
        ) {
            // Full-bleed showcase photo + scrim (tapping anywhere outside the CTA opens showcase)
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable(onClick = onOpenCover)
                    .semantics { contentDescription = openShowcaseLabel }
            ) {
                Crossfade(
                    targetState = currentUri,
                    animationSpec = tween(SHOWCASE_FADE_MS),
                    label = "heroShowcase",
                    modifier = Modifier.fillMaxSize()
                ) { uri ->
                    PreviewThumbnail(
                        request = ThumbnailRequest(Uri.parse(uri), thumbnailSizePx),
                        contentDescription = "",
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = zoom.value
                                scaleY = zoom.value
                            }
                    )
                }
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Black.copy(alpha = 0.24f),
                                0.32f to Color.Transparent,
                                0.56f to Color.Black.copy(alpha = 0.30f),
                                1.0f to Color.Black.copy(alpha = 0.84f)
                            )
                        )
                )
            }

            // Top frosted badge + slide dots
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .align(Alignment.TopStart),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(
                    shape = CircleShape,
                    color = colors.glassPill,
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_star),
                            contentDescription = null,
                            tint = colors.starTint,
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = stringResource(R.string.home_showcase_badge),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = Color.White
                        )
                    }
                }
                if (dotCount > 1) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (dotIndex in 0 until dotCount) {
                            Box(
                                modifier = Modifier
                                    .height(5.dp)
                                    .width(if (dotIndex == activeDot) 16.dp else 5.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (dotIndex == activeDot) Color.White
                                        else Color.White.copy(alpha = 0.45f)
                                    )
                            )
                        }
                    }
                }
            }

            // Bottom editorial stats + primary CTA
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(20.dp)
            ) {
                Text(
                    text = stringResource(R.string.home_similar_title),
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    color = Color.White
                )
                val stats = summary
                if (stats != null && stats.groupCount > 0) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            R.string.home_summary,
                            stats.groupCount,
                            stats.photoCount,
                            formatBytes(stats.totalBytes)
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.86f)
                    )
                }
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = onStart,
                    enabled = enabled,
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.heroCtaContainer,
                        contentColor = colors.heroCtaContent
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                ) {
                    Text(
                        text = stringResource(R.string.home_start_organizing),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                    )
                }
            }
        }
    }
}

@Composable
private fun QuietOfflineStrip(recentDeletedCount: Int, recentDeletedBytes: Long) {
    val colors = SweepTheme.colors
    val body = when {
        recentDeletedCount <= 0 -> stringResource(R.string.home_offline_body)
        recentDeletedBytes > 0 -> stringResource(
            R.string.home_cleanup_recent,
            recentDeletedCount,
            formatBytes(recentDeletedBytes)
        )
        else -> stringResource(R.string.home_cleanup_recent_no_size, recentDeletedCount)
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = colors.card,
        border = BorderStroke(1.dp, colors.hairline)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconBadge(
                iconRes = R.drawable.ic_lock,
                contentDescription = null,
                size = 36.dp,
                iconSize = 17.dp,
                containerColor = colors.accentSoft,
                contentColor = colors.accent
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    text = stringResource(R.string.home_offline_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun PartialAccessLine(onRequestMoreAccess: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.permission_partial_banner),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = stringResource(R.string.permission_expand_scope),
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
            color = SweepTheme.colors.accent,
            modifier = Modifier
                .clickable(onClick = onRequestMoreAccess)
                .padding(horizontal = 6.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun HomeStatusCard(
    title: String,
    body: String? = null,
    loading: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    val colors = SweepTheme.colors
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = colors.card,
        border = BorderStroke(1.dp, colors.hairline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(26.dp),
                    strokeWidth = 2.dp,
                    color = colors.accent
                )
                Spacer(Modifier.height(14.dp))
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            if (body != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
            if (actionLabel != null && onAction != null) {
                Spacer(Modifier.height(16.dp))
                TextButton(onClick = onAction) {
                    Text(actionLabel, color = colors.accent)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RangeSheet(
    scope: AnalysisScope?,
    onDismiss: () -> Unit,
    onApply: (AnalysisScope) -> Unit,
    onPickDay: () -> Unit,
    onPickMonth: () -> Unit,
    onCustom: () -> Unit
) {
    val colors = SweepTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.card
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 8.dp)
        ) {
            Text(
                text = stringResource(R.string.home_range_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(
                    R.string.home_range_current,
                    scope?.let(::scopeRangePlain) ?: "全部照片"
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                QuickSheetCard(
                    title = stringResource(R.string.home_range_week),
                    subtitle = stringResource(R.string.home_range_to_today),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val today = LocalDate.now()
                        onApply(AnalysisScope(today.with(DayOfWeek.MONDAY).toString(), today.toString()))
                    }
                )
                QuickSheetCard(
                    title = stringResource(R.string.home_range_month),
                    subtitle = stringResource(R.string.home_range_month_to_today),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val today = LocalDate.now()
                        onApply(AnalysisScope(today.withDayOfMonth(1).toString(), today.toString()))
                    }
                )
            }
            Spacer(Modifier.height(10.dp))
            RangeChevronRow(title = stringResource(R.string.home_range_day), onClick = onPickDay)
            RangeChevronRow(title = stringResource(R.string.home_range_month_pick), onClick = onPickMonth)
            RangeChevronRow(title = stringResource(R.string.home_range_custom), onClick = onCustom)
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(
                    stringResource(R.string.home_range_cancel),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun QuickSheetCard(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = SweepTheme.colors
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.hairline),
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun RangeChevronRow(title: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.weight(1f))
        Icon(
            painter = painterResource(R.drawable.ic_chevron_down),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp).rotate(-90f)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SingleDayPicker(
    initial: LocalDate,
    onDismiss: () -> Unit,
    onPick: (LocalDate) -> Unit
) {
    // Use the official DatePickerDialog instead of an AlertDialog-wrapped DatePicker: the picker
    // needs its 360dp container, and AlertDialog's narrower text slot clipped the headline date
    // ("May 31," without the year) and the last calendar column on the P60.
    val state = rememberDatePickerState(initialSelectedDateMillis = initial.toUtcMillis())
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    state.selectedDateMillis?.let { millis -> onPick(millis.millisToDate()) }
                },
                enabled = state.selectedDateMillis != null
            ) {
                Text(stringResource(R.string.home_range_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.home_range_cancel))
            }
        }
    ) {
        // Keep the default (now Chinese) DatePicker title: it adds Material's 16dp top padding and
        // the small "选择日期" label, so the headline date no longer sits against the dialog edge.
        DatePicker(state = state)
    }
}

private data class MonthOption(
    val monthKey: String,
    val year: Int,
    val monthValue: Int,
    val photoCount: Int
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MonthPickerSheet(
    days: List<DaySummary>,
    currentScope: AnalysisScope?,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit
) {
    val colors = SweepTheme.colors
    val months = remember(days) {
        days.groupBy { it.dateKey.take(7) }
            .entries
            .mapNotNull { (monthKey, items) ->
                val parsed = runCatching { YearMonth.parse(monthKey) }.getOrNull() ?: return@mapNotNull null
                MonthOption(
                    monthKey = monthKey,
                    year = parsed.year,
                    monthValue = parsed.monthValue,
                    photoCount = items.sumOf { it.photoCount }
                )
            }
            .sortedByDescending { it.monthKey }
            .take(24)
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.card
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 8.dp)
        ) {
            Text(
                text = stringResource(R.string.home_range_month_pick),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(14.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                months.chunked(2).forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        rowItems.forEach { option ->
                            val expectedScope = calendarMonthScope(option.monthKey)
                            val active = currentScope != null && expectedScope == currentScope
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = if (active) colors.accentSoft else MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(
                                    width = if (active) 1.5.dp else 1.dp,
                                    color = if (active) colors.accent else colors.hairline
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable { onPick(option.monthKey) }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = stringResource(
                                                R.string.home_month_label,
                                                option.year,
                                                option.monthValue
                                            ),
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = stringResource(
                                                R.string.home_month_photo_count,
                                                option.photoCount
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Icon(
                                        painter = painterResource(
                                            if (active) R.drawable.ic_check else R.drawable.ic_chevron_down
                                        ),
                                        contentDescription = null,
                                        tint = if (active) colors.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .size(16.dp)
                                            .then(if (active) Modifier else Modifier.rotate(-90f))
                                    )
                                }
                            }
                        }
                        if (rowItems.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(
                    stringResource(R.string.home_range_cancel),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun CustomRangeHeadline(startMillis: Long?, endMillis: Long?) {
    val start = startMillis?.millisToDate()
    val end = endMillis?.millisToDate()
    val connectorColor = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (start != null && end != null) {
            Text(
                text = scopeRangeAnnotated(
                    AnalysisScope(start.toString(), end.toString()),
                    connectorColor = connectorColor
                ),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        } else {
            Text(
                text = if (start == null) "选择开始日期" else "选择结束日期",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CustomRangeSheet(
    scope: AnalysisScope?,
    onDismiss: () -> Unit,
    onApply: (AnalysisScope) -> Unit
) {
    val pickerState = rememberDateRangePickerState(
        initialSelectedStartDateMillis = scope?.startDateKey?.let(::parseDate)?.toUtcMillis(),
        initialSelectedEndDateMillis = scope?.endDateKey?.let(::parseDate)?.toUtcMillis()
    )
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SweepTheme.colors.card
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            // DateRangePicker needs a bounded height for its vertical month list (its 360dp min
            // width also sits at the bottom sheet's full width); weight keeps the calendar
            // scrollable and the confirm buttons on screen.
            DateRangePicker(
                state = pickerState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                title = null,
                headline = {
                    CustomRangeHeadline(
                        startMillis = pickerState.selectedStartDateMillis,
                        endMillis = pickerState.selectedEndDateMillis
                    )
                },
                showModeToggle = true
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.home_range_cancel))
                }
                Button(
                    onClick = {
                        val start = pickerState.selectedStartDateMillis?.millisToDate()
                        val end = pickerState.selectedEndDateMillis?.millisToDate()
                        if (start != null && end != null) {
                            onApply(AnalysisScope(start.toString(), end.toString()))
                        }
                    },
                    enabled = pickerState.selectedStartDateMillis != null &&
                        pickerState.selectedEndDateMillis != null
                ) {
                    Text(stringResource(R.string.home_range_confirm))
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

private fun defaultScope(days: List<DaySummary>): AnalysisScope? {
    if (days.isEmpty()) return null
    return AnalysisScope(
        startDateKey = days.take(HOME_SCOPE_DAYS).last().dateKey,
        endDateKey = days.first().dateKey
    )
}

private fun isFullCalendarMonth(scope: AnalysisScope, today: LocalDate): Boolean {
    val monthKey = scope.startDateKey.take(7)
    return scope == calendarMonthScope(monthKey, today)
}

private fun parseDate(value: String): LocalDate =
    runCatching { LocalDate.parse(value) }.getOrElse { LocalDate.now() }

private fun formatBytes(bytes: Long): String =
    String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))

private fun LocalDate.toUtcMillis(): Long =
    atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

private fun Long.millisToDate(): LocalDate =
    Instant.ofEpochMilli(this).atZone(ZoneOffset.UTC).toLocalDate()

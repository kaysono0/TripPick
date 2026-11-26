package app.sweepphoto.ui.gallery

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.sweepphoto.R
import app.sweepphoto.media.ThumbnailRequest
import app.sweepphoto.ui.MainViewModel
import app.sweepphoto.ui.common.DayLabel
import app.sweepphoto.ui.common.PreviewThumbnail
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import kotlinx.coroutines.flow.collectLatest

private const val PREFETCH_DISTANCE = 10
private const val PREFETCH_SETTLE_MS = 120L
private const val PERF_TAG = "SweepPhotoPerf"

/**
 * Full day grid: three-column system-thumbnail grid with a bounded prefetch window (N±10) around
 * the visible rows (ADR-0003). Tapping a tile opens the pager at that index.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DayGridScreen(
    viewModel: MainViewModel,
    dateKey: String,
    onBack: () -> Unit,
    onOpenPager: (Int) -> Unit
) {
    val photos by viewModel.observeDayPhotos(dateKey)
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val entryAt = remember { SystemClock.elapsedRealtime() }
    var firstThumbnailLogged by remember { mutableStateOf(false) }
    val onFirstThumbnail: () -> Unit = {
        if (!firstThumbnailLogged) {
            firstThumbnailLogged = true
            Log.i(
                PERF_TAG,
                "day grid first thumbnail shown in ${SystemClock.elapsedRealtime() - entryAt}ms"
            )
        }
    }
    val context = LocalContext.current
    val imageLoader = remember(context) { SingletonImageLoader.get(context) }
    val gridState = rememberLazyGridState()
    val thumbnailSizePx = with(LocalDensity.current) { 120.dp.roundToPx() }

    LaunchedEffect(photos) {
        if (photos.isEmpty()) return@LaunchedEffect
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.map { it.index } }
            .collectLatest { visible ->
                // Wait for the fling to settle; otherwise every scroll frame enqueues ~20 requests
                // and the bitmap churn raises native memory without improving visible frames.
                kotlinx.coroutines.delay(PREFETCH_SETTLE_MS)
                if (visible.isEmpty()) return@collectLatest
                val start = (visible.first() - PREFETCH_DISTANCE).coerceAtLeast(0)
                val end = (visible.last() + PREFETCH_DISTANCE).coerceAtMost(photos.lastIndex)
                for (index in start..end) {
                    imageLoader.enqueue(
                        ImageRequest.Builder(context)
                            .data(ThumbnailRequest(Uri.parse(photos[index].uri), thumbnailSizePx))
                            .build()
                    )
                }
            }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = DayLabel.format(dateKey),
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = stringResource(R.string.photo_count, photos.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_left),
                            contentDescription = stringResource(R.string.back)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        if (photos.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(modifier = Modifier.padding(12.dp), strokeWidth = 2.dp)
                    Text(
                        text = stringResource(R.string.preview_loading),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                // 3 columns in portrait, more when landscape/tablet leaves spare width.
                columns = GridCells.Adaptive(minSize = 112.dp),
                state = gridState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(
                    items = photos,
                    key = { _, photo -> "${photo.volumeName}:${photo.mediaId}" }
                ) { index, photo ->
                    PreviewThumbnail(
                        request = ThumbnailRequest(Uri.parse(photo.uri), thumbnailSizePx),
                        contentDescription = stringResource(
                            R.string.photo_content_description,
                            index + 1,
                            photos.size
                        ),
                        modifier = Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { onOpenPager(index) },
                        onFirstSuccess = onFirstThumbnail
                    )
                }
            }
        }
    }
}

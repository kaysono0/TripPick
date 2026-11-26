package app.sweepphoto.ui.preview

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.sweepphoto.R
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.ui.MainViewModel
import app.sweepphoto.ui.theme.DarkSystemBars
import coil3.compose.AsyncImage

/**
 * Full-screen pager: only the current page and N±1 are composed; each page decodes at screen
 * size through Coil. No 1536 software analysis decode is used for display (ADR-0003).
 */
@Composable
fun PhotoPagerScreen(
    viewModel: MainViewModel,
    dateKey: String,
    startIndex: Int,
    onBack: () -> Unit
) {
    val photos by viewModel.observeDayPhotos(dateKey)
        .collectAsStateWithLifecycle(initialValue = emptyList())
    if (photos.isEmpty()) {
        LoadingPager(onBack = onBack)
    } else {
        PagerContent(photos = photos, startIndex = startIndex, onBack = onBack)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PagerContent(
    photos: List<MediaItemEntity>,
    startIndex: Int,
    onBack: () -> Unit
) {
    DarkSystemBars()
    val pagerState = rememberPagerState(
        initialPage = startIndex.coerceIn(0, photos.lastIndex),
        pageCount = { photos.size }
    )
    Scaffold(
        containerColor = Color.Black,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(
                            R.string.preview_position,
                            pagerState.currentPage + 1,
                            photos.size
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_left),
                            contentDescription = stringResource(R.string.back),
                            tint = Color.White
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black)
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(Color.Black)
        ) {
            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 1,
                modifier = Modifier.fillMaxSize(),
                key = { page -> "${photos[page].volumeName}:${photos[page].mediaId}" }
            ) { page ->
                FullPhoto(
                    uri = Uri.parse(photos[page].uri),
                    contentDescription = stringResource(
                        R.string.photo_content_description,
                        page + 1,
                        photos.size
                    )
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LoadingPager(onBack: () -> Unit) {
    DarkSystemBars()
    Scaffold(
        containerColor = Color.Black,
        topBar = {
            TopAppBar(
                title = { Text(text = "", color = Color.White) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_left),
                            contentDescription = stringResource(R.string.back),
                            tint = Color.White
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black)
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentAlignment = Alignment.Center
        ) {
            Text(text = stringResource(R.string.preview_loading), color = Color.White)
        }
    }
}

@Composable
private fun FullPhoto(uri: Uri, contentDescription: String) {
    var failed by remember(uri) { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        if (failed) {
            Text(
                text = stringResource(R.string.preview_missing),
                color = Color.White
            )
        } else {
            AsyncImage(
                model = uri,
                contentDescription = contentDescription,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
                onError = { failed = true }
            )
        }
    }
}

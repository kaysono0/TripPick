package app.sweepphoto.ui.home

import android.net.Uri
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.sweepphoto.R
import app.sweepphoto.media.ThumbnailRequest
import app.sweepphoto.ui.theme.DarkSystemBars
import coil3.compose.AsyncImage

/**
 * Full-screen 精选 viewer opened from the home cover (SWP-001-20261026-30): swipes through the same
 * cached photo list that rotates on the home card. Showcase thumbnails at screen size only — no
 * original or 1536 analysis decode (ADR-0003); the cover selection already filtered out
 * screenshots/blank frames.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShowcaseViewerScreen(photos: List<String>, onBack: () -> Unit) {
    if (photos.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    DarkSystemBars()
    val pagerState = rememberPagerState(pageCount = { photos.size })
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val requestSizePx = with(density) {
        maxOf(configuration.screenWidthDp.dp.roundToPx(), configuration.screenHeightDp.dp.roundToPx())
    }
    Scaffold(
        containerColor = Color.Black,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(
                            R.string.home_showcase_position,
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
        HorizontalPager(
            state = pagerState,
            beyondViewportPageCount = 1,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) { page ->
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AsyncImage(
                    model = ThumbnailRequest(Uri.parse(photos[page]), requestSizePx),
                    contentDescription = stringResource(
                        R.string.photo_content_description,
                        page + 1,
                        photos.size
                    ),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

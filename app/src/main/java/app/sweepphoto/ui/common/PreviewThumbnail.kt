package app.sweepphoto.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.sweepphoto.R
import app.sweepphoto.media.ThumbnailRequest
import coil3.compose.AsyncImage

/**
 * List/card thumbnail (ADR-0003): system thumbnail, sized request, Coil memory cache only.
 * Failures keep a placeholder instead of blocking the grid.
 */
@Composable
fun PreviewThumbnail(
    request: ThumbnailRequest,
    contentDescription: String,
    modifier: Modifier = Modifier,
    onFirstSuccess: (() -> Unit)? = null
) {
    var failed by remember(request) { mutableStateOf(false) }
    Box(
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        if (failed) {
            Text(
                text = stringResource(R.string.preview_unreadable),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(4.dp)
            )
        } else {
            AsyncImage(
                model = request,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                onSuccess = { onFirstSuccess?.invoke() },
                onError = { failed = true }
            )
        }
    }
}

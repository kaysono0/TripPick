package app.sweepphoto.ui.settings

import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.sweepphoto.BuildConfig
import app.sweepphoto.R
import app.sweepphoto.feedback.RatingAspect
import app.sweepphoto.feedback.RatingFeedback
import app.sweepphoto.feedback.RatingFeedbackClient
import app.sweepphoto.ui.theme.SweepTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings rating dialog: one 1–5 star row per aspect, a single POST after 发送, and no network
 * activity before that tap. A failed send keeps every score so the user can retry.
 */
@Composable
fun RatingDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = SweepTheme.colors
    var scores by rememberSaveable { mutableStateOf(List(RatingAspect.entries.size) { 0 }) }
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    val labels = mapOf(
        RatingAspect.UI to stringResource(R.string.rating_aspect_ui),
        RatingAspect.FEATURES to stringResource(R.string.rating_aspect_features),
        RatingAspect.SELECTION to stringResource(R.string.rating_aspect_selection),
        RatingAspect.SPEED to stringResource(R.string.rating_aspect_speed),
        RatingAspect.STABILITY to stringResource(R.string.rating_aspect_stability)
    )
    val configured = RatingFeedbackClient.isConfigured()
    val complete = scores.all { it in RatingFeedback.MIN_SCORE..RatingFeedback.MAX_SCORE }

    fun send() {
        if (!configured || !complete || sending) return
        val feedback = RatingFeedback(
            scores = RatingAspect.entries.indices.associate { RatingAspect.entries[it] to scores[it] },
            version = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            device = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            android = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        )
        sending = true
        failed = false
        scope.launch {
            val delivered = try {
                withContext(Dispatchers.IO) {
                    RatingFeedbackClient.submit(
                        feedback = feedback,
                        labels = labels,
                        userAgent = "TripPick/${BuildConfig.VERSION_NAME}"
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            sending = false
            if (delivered) {
                Toast.makeText(context, R.string.rating_thanks, Toast.LENGTH_SHORT).show()
                onDismiss()
            } else {
                failed = true
            }
        }
    }

    Dialog(
        onDismissRequest = { if (!sending) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 400.dp)
                .heightIn(max = 620.dp),
            shape = RoundedCornerShape(24.dp),
            color = colors.card
        ) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 18.dp)) {
                Text(
                    text = stringResource(R.string.rating_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.rating_intro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                ) {
                    RatingAspect.entries.forEach { aspect ->
                        AspectStars(
                            label = labels.getValue(aspect),
                            score = scores[aspect.ordinal],
                            enabled = !sending,
                            onScore = { star ->
                                scores = scores.toMutableList().also { it[aspect.ordinal] = star }
                                failed = false
                            }
                        )
                    }
                }

                if (!configured) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.rating_not_configured),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (failed) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.rating_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.danger
                    )
                }

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onDismiss,
                        enabled = !sending,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.rating_cancel),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    Button(
                        onClick = ::send,
                        enabled = configured && complete,
                        modifier = Modifier.heightIn(min = 48.dp),
                        shape = RoundedCornerShape(24.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) {
                        if (sending) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.rating_sending))
                        } else {
                            Text(stringResource(R.string.rating_send))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AspectStars(
    label: String,
    score: Int,
    enabled: Boolean,
    onScore: (Int) -> Unit
) {
    val colors = SweepTheme.colors
    Column(Modifier.padding(bottom = 4.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center
        ) {
            for (star in RatingFeedback.MIN_SCORE..RatingFeedback.MAX_SCORE) {
                val selected = star <= score
                val description = stringResource(R.string.rating_star_description, label, star)
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(
                            enabled = enabled,
                            role = Role.Button,
                            onClick = { onScore(star) }
                        )
                        .semantics { contentDescription = description },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(
                            if (selected) R.drawable.ic_star else R.drawable.ic_star_outline
                        ),
                        contentDescription = null,
                        tint = if (selected) colors.starTint else MaterialTheme.colorScheme.outline,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
        }
    }
}

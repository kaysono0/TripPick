package app.sweepphoto.ui.settings

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.sweepphoto.BuildConfig
import app.sweepphoto.R
import app.sweepphoto.feedback.FeedbackComposer
import app.sweepphoto.feedback.FeedbackDraft
import app.sweepphoto.feedback.FeedbackEditor
import app.sweepphoto.feedback.FeedbackFactsCollector
import app.sweepphoto.ui.theme.SweepTheme

/**
 * Settings "意见反馈" dialog: shows the destination address and a one-line summary of the
 * environment facts attached to the mail, collects a 1..5 star rating, and hands the composed
 * mail to the device's mail app.
 * Picking fewer than five stars reveals reason chips; each selected chip writes its text into the
 * free-text editor so the user can keep editing the feedback in one place. The app itself never
 * sends the feedback and never reports it as delivered.
 */
@Composable
fun FeedbackDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val colors = SweepTheme.colors
    val address = BuildConfig.FEEDBACK_EMAIL
    var stars by rememberSaveable { mutableStateOf(0) }
    var reasons by rememberSaveable { mutableStateOf(listOf<String>()) }
    var message by rememberSaveable { mutableStateOf("") }

    val reasonOptions = if (stars in 1..4) {
        stringArrayResource(R.array.feedback_reasons_bad).toList()
    } else {
        emptyList()
    }
    val version = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
    val facts = remember(context) { FeedbackFactsCollector.collect(context) }
    val canSend = FeedbackComposer.canSend(stars, message, address)

    val onStarsSelected: (Int) -> Unit = { value ->
        stars = value
        if (value == 0 || value == 5) {
            reasons.forEach { message = FeedbackEditor.withoutReason(message, it) }
            reasons = emptyList()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.card,
        title = {
            Column {
                Text(
                    stringResource(R.string.feedback_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(
                        if (address.isBlank()) R.string.feedback_not_configured else R.string.feedback_privacy_note
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .imePadding()
            ) {
                Text(
                    stringResource(R.string.feedback_to_label),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = address.ifBlank { stringResource(R.string.feedback_email_unset) },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (address.isBlank()) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        colors.accent
                    }
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    stringResource(R.string.feedback_meta_note),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(Modifier.height(16.dp))
                Text(
                    stringResource(R.string.feedback_rating_label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    for (index in 1..5) {
                        StarButton(
                            filled = index <= stars,
                            label = stringResource(R.string.feedback_star_label, index),
                            onClick = { onStarsSelected(index) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                if (reasonOptions.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        stringResource(R.string.feedback_reasons_label),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(8.dp))
                }
                reasonOptions.chunked(2).forEach { pair ->
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { reason ->
                            ReasonChip(
                                text = reason,
                                selected = reason in reasons,
                                onClick = {
                                    if (reason in reasons) {
                                        reasons = reasons - reason
                                        message = FeedbackEditor.withoutReason(message, reason)
                                    } else {
                                        reasons = reasons + reason
                                        message = FeedbackEditor.withReason(message, reason)
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }

                Spacer(Modifier.height(16.dp))
                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                    placeholder = {
                        Text(
                            stringResource(R.string.feedback_hint),
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.accent,
                        unfocusedBorderColor = colors.hairline,
                        focusedContainerColor = colors.card,
                        unfocusedContainerColor = colors.card,
                        focusedTextColor = MaterialTheme.colorScheme.onSurface,
                        unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                        cursorColor = colors.accent
                    )
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val draft = FeedbackDraft(
                        stars = stars,
                        message = message,
                        to = address,
                        facts = facts.lines()
                    )
                    val subject = context.getString(R.string.feedback_subject, version)
                    val body = FeedbackComposer.body(draft)
                    val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
                        putExtra(Intent.EXTRA_EMAIL, arrayOf(address))
                        putExtra(Intent.EXTRA_SUBJECT, subject)
                        putExtra(Intent.EXTRA_TEXT, body)
                    }
                    try {
                        context.startActivity(intent)
                        Toast.makeText(context, R.string.feedback_open_mail, Toast.LENGTH_SHORT).show()
                        onDismiss()
                    } catch (_: ActivityNotFoundException) {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText(subject, "$subject\n\n$body"))
                        Toast.makeText(context, R.string.feedback_no_mail_app, Toast.LENGTH_SHORT).show()
                    }
                },
                enabled = canSend,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(
                    stringResource(R.string.feedback_send),
                    color = if (canSend) colors.accent else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(
                    stringResource(R.string.feedback_cancel),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    )
}

@Composable
private fun StarButton(
    filled: Boolean,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = SweepTheme.colors
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = if (filled) "★" else "☆",
            fontSize = 30.sp,
            color = if (filled) colors.starTint else MaterialTheme.colorScheme.outline
        )
    }
}

@Composable
private fun ReasonChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = SweepTheme.colors
    Surface(
        modifier = modifier.heightIn(min = 48.dp).clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = if (selected) colors.accent else colors.card,
        border = BorderStroke(1.dp, if (selected) colors.accent else colors.hairline)
    ) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text,
                fontSize = 13.sp,
                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

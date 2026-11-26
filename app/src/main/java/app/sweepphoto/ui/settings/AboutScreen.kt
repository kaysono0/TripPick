package app.sweepphoto.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.sweepphoto.BuildConfig
import app.sweepphoto.R
import app.sweepphoto.ui.theme.SweepTheme

/** About page: privacy notice, open-source licenses, uninstall notes and the version footer. */
@Composable
fun AboutScreen(onBack: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(AboutPage.ABOUT) }
    var showUninstall by remember { mutableStateOf(false) }
    val colors = SweepTheme.colors
    BackHandler(enabled = page != AboutPage.ABOUT) { page = AboutPage.ABOUT }

    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            SettingsHeader(
                title = stringResource(
                    when (page) {
                        AboutPage.ABOUT -> R.string.about_title
                        AboutPage.PRIVACY -> R.string.settings_privacy_notice
                        AboutPage.LICENSES -> R.string.settings_licenses
                    }
                ),
                onBack = { if (page == AboutPage.ABOUT) onBack() else page = AboutPage.ABOUT }
            )
            if (page == AboutPage.ABOUT) {
                AboutHome(
                    onOpenPrivacy = { page = AboutPage.PRIVACY },
                    onOpenLicenses = { page = AboutPage.LICENSES },
                    onOpenUninstall = { showUninstall = true }
                )
            } else {
                DocumentPage(page)
            }
        }
    }

    if (showUninstall) {
        AlertDialog(
            onDismissRequest = { showUninstall = false },
            title = {
                Text(
                    text = stringResource(R.string.settings_uninstall),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.settings_uninstall_dialog),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(onClick = { showUninstall = false }) {
                    Text(stringResource(R.string.settings_close), color = colors.accent)
                }
            },
            containerColor = colors.card
        )
    }
}

@Composable
private fun AboutHome(
    onOpenPrivacy: () -> Unit,
    onOpenLicenses: () -> Unit,
    onOpenUninstall: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp)
    ) {
        Spacer(Modifier.height(20.dp))
        SettingsCard {
            SettingsRow(
                title = stringResource(R.string.settings_privacy_notice),
                onClick = onOpenPrivacy
            )
            HorizontalLine()
            SettingsRow(
                title = stringResource(R.string.settings_licenses),
                onClick = onOpenLicenses
            )
            HorizontalLine()
            SettingsRow(
                title = stringResource(R.string.settings_uninstall),
                onClick = onOpenUninstall
            )
        }

        Spacer(Modifier.height(24.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun DocumentPage(page: AboutPage) {
    val sections = if (page == AboutPage.PRIVACY) listOf(
        R.string.settings_privacy_photos_title to R.string.settings_privacy_photos_body,
        R.string.settings_privacy_crash_title to R.string.settings_privacy_crash_body,
        R.string.settings_privacy_permission_title to R.string.settings_privacy_permission_body,
        R.string.settings_privacy_data_title to R.string.settings_privacy_data_body,
        R.string.settings_privacy_export_title to R.string.settings_privacy_export_body,
        R.string.settings_privacy_rating_title to R.string.settings_privacy_rating_body,
        R.string.settings_privacy_feedback_title to R.string.settings_privacy_feedback_body
    ) else listOf(
        R.string.settings_license_dependencies_title to R.string.settings_license_dependencies_body,
        R.string.settings_license_icons_title to R.string.settings_license_icons_body,
        R.string.settings_license_diagnostics_title to R.string.settings_license_diagnostics_body,
        R.string.settings_license_assets_title to R.string.settings_license_assets_body
    )
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp)
    ) {
        Spacer(Modifier.height(24.dp))
        sections.forEach { (heading, body) ->
            Text(
                text = stringResource(heading),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

private enum class AboutPage { ABOUT, PRIVACY, LICENSES }

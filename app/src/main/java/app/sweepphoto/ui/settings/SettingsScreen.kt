package app.sweepphoto.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.sweepphoto.R
import app.sweepphoto.ui.theme.SweepTheme
import app.sweepphoto.ui.theme.ThemeMode

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    photoAccessLabel: String,
    crashUploadEnabled: Boolean,
    onToggleCrashUpload: (Boolean) -> Unit,
    onOpenSystemSettings: () -> Unit,
    onExportDiagnostics: () -> Unit,
    onBack: () -> Unit,
    themeMode: ThemeMode = ThemeMode.WARM_MODERN,
    onSelectThemeMode: (ThemeMode) -> Unit = {}
) {
    var showThemeSheet by remember { mutableStateOf(false) }
    val settingsScroll = rememberScrollState()

    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            SettingsHeader(
                title = stringResource(R.string.settings_title),
                onBack = onBack
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(settingsScroll)
                    .padding(horizontal = 24.dp)
            ) {
                Spacer(Modifier.height(20.dp))
                SectionLabel(stringResource(R.string.settings_section_photos))
                SettingsCard {
                    SettingsRow(
                        title = stringResource(R.string.settings_photo_access),
                        trailing = photoAccessLabel,
                        onClick = onOpenSystemSettings
                    )
                }
                Text(
                    text = stringResource(R.string.settings_photo_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp)
                )

                Spacer(Modifier.height(22.dp))
                SectionLabel(stringResource(R.string.settings_section_appearance))
                SettingsCard {
                    SettingsRow(
                        title = stringResource(R.string.settings_theme),
                        trailing = stringResource(themeMode.labelRes()),
                        onClick = { showThemeSheet = true }
                    )
                }

                Spacer(Modifier.height(22.dp))
                SectionLabel(stringResource(R.string.settings_section_diagnostics))
                SettingsCard {
                    SwitchRow(
                        title = stringResource(R.string.settings_crash_upload),
                        checked = crashUploadEnabled,
                        onCheckedChange = onToggleCrashUpload
                    )
                    HorizontalLine()
                    SettingsRow(
                        title = stringResource(R.string.settings_export_diagnostics),
                        onClick = onExportDiagnostics
                    )
                }
                Column(Modifier.heightIn(min = 48.dp).padding(top = 10.dp)) {
                    if (!crashUploadEnabled) {
                        Text(
                            text = stringResource(R.string.settings_crash_off_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (showThemeSheet) {
        ThemePickerSheet(
            selectedMode = themeMode,
            onDismiss = { showThemeSheet = false },
            onSelect = { mode ->
                onSelectThemeMode(mode)
                showThemeSheet = false
            }
        )
    }
}

private fun ThemeMode.labelRes(): Int = when (this) {
    ThemeMode.WARM_MODERN -> R.string.settings_theme_warm_modern
    ThemeMode.SYSTEM -> R.string.settings_theme_system
    ThemeMode.GALLERY_LIGHT -> R.string.settings_theme_gallery_light
    ThemeMode.GALLERY_DARK -> R.string.settings_theme_gallery_dark
}

private fun ThemeMode.descRes(): Int = when (this) {
    ThemeMode.WARM_MODERN -> R.string.settings_theme_warm_modern_desc
    ThemeMode.SYSTEM -> R.string.settings_theme_system_desc
    ThemeMode.GALLERY_LIGHT -> R.string.settings_theme_gallery_light_desc
    ThemeMode.GALLERY_DARK -> R.string.settings_theme_gallery_dark_desc
}

private fun ThemeMode.previewSwatches(): Pair<Color, Color> = when (this) {
    ThemeMode.WARM_MODERN -> Color(0xFFFAF9F6) to Color(0xFF0A665C)
    ThemeMode.SYSTEM -> Color(0xFFF6F7F9) to Color(0xFF09090B)
    ThemeMode.GALLERY_LIGHT -> Color(0xFFF6F7F9) to Color(0xFF111114)
    ThemeMode.GALLERY_DARK -> Color(0xFF09090B) to Color(0xFF2DD4BF)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemePickerSheet(
    selectedMode: ThemeMode,
    onDismiss: () -> Unit,
    onSelect: (ThemeMode) -> Unit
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
                .padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_theme_sheet_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(2.dp))
            ThemeMode.entries.forEach { mode ->
                val active = mode == selectedMode
                val (swatchA, swatchB) = mode.previewSwatches()
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = if (active) colors.accentSoft else MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(
                        width = if (active) 1.5.dp else 1.dp,
                        color = if (active) colors.accent else colors.hairline
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .clickable { onSelect(mode) }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 60.dp)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.width(38.dp).height(24.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(swatchA)
                                    .border(1.dp, colors.hairline, CircleShape)
                            )
                            Box(
                                modifier = Modifier
                                    .offset(x = 14.dp)
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(swatchB)
                                    .border(1.5.dp, colors.card, CircleShape)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(mode.labelRes()),
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(mode.descRes()),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (active) {
                            Spacer(Modifier.width(8.dp))
                            Icon(
                                painter = painterResource(R.drawable.ic_check),
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
internal fun SettingsHeader(title: String, onBack: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_left),
                contentDescription = stringResource(R.string.back),
                tint = MaterialTheme.colorScheme.onSurface
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
internal fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp)
    )
}

@Composable
internal fun SettingsCard(content: @Composable () -> Unit) {
    val colors = SweepTheme.colors
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colors.card,
        border = BorderStroke(1.dp, colors.hairline)
    ) {
        Column { content() }
    }
}

@Composable
internal fun SettingsRow(
    title: String,
    trailing: String? = null,
    onClick: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        if (trailing != null) {
            Text(
                text = trailing,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End
            )
            Spacer(Modifier.width(6.dp))
        }
        if (onClick != null) {
            Icon(
                painter = painterResource(R.drawable.ic_chevron_down),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp).rotate(-90f)
            )
        }
    }
}

@Composable
private fun SwitchRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val colors = SweepTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = colors.accent,
                uncheckedThumbColor = colors.card,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                uncheckedBorderColor = colors.hairline
            )
        )
    }
}

@Composable
internal fun HorizontalLine() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = SweepTheme.colors.hairline,
        thickness = 1.dp
    )
}

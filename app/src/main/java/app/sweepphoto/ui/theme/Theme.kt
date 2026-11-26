package app.sweepphoto.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp

val LocalSweepColors = staticCompositionLocalOf { WarmModernExtendedColors }

object SweepTheme {
    val colors: SweepExtendedColors
        @Composable
        @ReadOnlyComposable
        get() = LocalSweepColors.current
}

private val ModernShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp)
)

/**
 * Multi-theme root supporting Warm Modern (default), Gallery Light, and Gallery Dark (directly or
 * via [ThemeMode.SYSTEM]). All surfaces read semantic tokens from [MaterialTheme.colorScheme] and
 * [SweepTheme.colors].
 */
@Composable
fun SweepPhotoTheme(
    themeMode: ThemeMode = ThemeMode.WARM_MODERN,
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val resolved = themeMode.resolve(darkTheme)
    val colorScheme = when (resolved) {
        ResolvedTheme.WARM_MODERN -> WarmModernColorScheme
        ResolvedTheme.GALLERY_LIGHT -> GalleryLightColorScheme
        ResolvedTheme.GALLERY_DARK -> GalleryDarkColorScheme
    }
    val extended = when (resolved) {
        ResolvedTheme.WARM_MODERN -> WarmModernExtendedColors
        ResolvedTheme.GALLERY_LIGHT -> GalleryLightExtendedColors
        ResolvedTheme.GALLERY_DARK -> GalleryDarkExtendedColors
    }
    CompositionLocalProvider(LocalSweepColors provides extended) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = SweepPhotoTypography,
            shapes = ModernShapes,
            content = content
        )
    }
}

package app.sweepphoto.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

// Default fallback connector color for ScopeRangeTest outside a Composable theme.
val Ink2 = Color(0xFF6D685E)

@Immutable
data class SweepExtendedColors(
    val resolved: ResolvedTheme,
    val isDark: Boolean,
    val card: Color,
    val hairline: Color,
    val dockSurface: Color,
    val dockBorder: Color,
    val glassPill: Color,
    val glassPillContent: Color,
    val spark: Color,
    val sparkSoft: Color,
    val danger: Color,
    val dangerSoft: Color,
    val accent: Color,
    val accentSoft: Color,
    val heroCtaContainer: Color,
    val heroCtaContent: Color,
    val starTint: Color,
    val gold: Color,
    val onGold: Color,
    val scrimFade: Color
)

// 1. Warm Modern (default)
internal val WarmModernColorScheme = lightColorScheme(
    primary = Color(0xFF0A665C),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0F0EC),
    onPrimaryContainer = Color(0xFF083D37),
    secondary = Color(0xFFC25E00),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFBEBD7),
    onSecondaryContainer = Color(0xFF7A3A00),
    background = Color(0xFFFAF9F6),
    onBackground = Color(0xFF1A1916),
    surface = Color(0xFFFAF9F6),
    onSurface = Color(0xFF1A1916),
    surfaceVariant = Color(0xFFF0EDE5),
    onSurfaceVariant = Color(0xFF6D685E),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF5F3EE),
    surfaceContainer = Color(0xFFF0EDE5),
    surfaceContainerHigh = Color(0xFFE9E5DB),
    surfaceContainerHighest = Color(0xFFE2DDD1),
    outline = Color(0xFF8B857A),
    outlineVariant = Color(0xFFE7E2D7),
    inverseSurface = Color(0xFF1A1916),
    inverseOnSurface = Color(0xFFFAF9F6),
    error = Color(0xFFD92D20),
    onError = Color.White,
    errorContainer = Color(0xFFFEE4E2),
    onErrorContainer = Color(0xFF7A1811)
)

internal val WarmModernExtendedColors = SweepExtendedColors(
    resolved = ResolvedTheme.WARM_MODERN,
    isDark = false,
    card = Color.White,
    hairline = Color(0x141A1916),
    dockSurface = Color(0xEBFFFFFF),
    dockBorder = Color(0x141A1916),
    glassPill = Color(0x941A1916),
    glassPillContent = Color.White,
    spark = Color(0xFFC25E00),
    sparkSoft = Color(0xFFFBEBD7),
    danger = Color(0xFFD92D20),
    dangerSoft = Color(0xFFFEE4E2),
    accent = Color(0xFF0A665C),
    accentSoft = Color(0xFFE0F0EC),
    heroCtaContainer = Color(0xFF0A665C),
    heroCtaContent = Color.White,
    starTint = Color(0xFFFBBF24),
    gold = Color(0xFFD97706),
    onGold = Color.White,
    scrimFade = Color(0xFFFAF9F6)
)

// 2. Gallery Light (system light)
internal val GalleryLightColorScheme = lightColorScheme(
    primary = Color(0xFF111114),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE6F4F1),
    onPrimaryContainer = Color(0xFF0B4F4A),
    secondary = Color(0xFFD97706),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFEF3C7),
    onSecondaryContainer = Color(0xFF78350F),
    background = Color(0xFFF6F7F9),
    onBackground = Color(0xFF111114),
    surface = Color(0xFFF6F7F9),
    onSurface = Color(0xFF111114),
    surfaceVariant = Color(0xFFECEEF2),
    onSurfaceVariant = Color(0xFF636773),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF1F3F6),
    surfaceContainer = Color(0xFFECEEF2),
    surfaceContainerHigh = Color(0xFFE4E7EC),
    surfaceContainerHighest = Color(0xFFDCE0E7),
    outline = Color(0xFF8E93A0),
    outlineVariant = Color(0xFFE2E5EC),
    inverseSurface = Color(0xFF111114),
    inverseOnSurface = Color(0xFFF6F7F9),
    error = Color(0xFFE11D48),
    onError = Color.White,
    errorContainer = Color(0xFFFFE4E6),
    onErrorContainer = Color(0xFF881337)
)

internal val GalleryLightExtendedColors = SweepExtendedColors(
    resolved = ResolvedTheme.GALLERY_LIGHT,
    isDark = false,
    card = Color.White,
    hairline = Color(0x14111114),
    dockSurface = Color(0xEBFFFFFF),
    dockBorder = Color(0x14111114),
    glassPill = Color(0x94111114),
    glassPillContent = Color.White,
    spark = Color(0xFFD97706),
    sparkSoft = Color(0xFFFEF3C7),
    danger = Color(0xFFE11D48),
    dangerSoft = Color(0xFFFFE4E6),
    accent = Color(0xFF0F766E),
    accentSoft = Color(0xFFE6F4F1),
    heroCtaContainer = Color.White,
    heroCtaContent = Color(0xFF111114),
    starTint = Color(0xFFFBBF24),
    gold = Color(0xFFD97706),
    onGold = Color.White,
    scrimFade = Color(0xFFF6F7F9)
)

// 3. Gallery Dark (system dark / darkroom)
internal val GalleryDarkColorScheme = darkColorScheme(
    primary = Color(0xFFF4F4F5),
    onPrimary = Color(0xFF09090B),
    primaryContainer = Color(0x292DD4BF),
    onPrimaryContainer = Color(0xFF5EEAD4),
    secondary = Color(0xFFFBBF24),
    onSecondary = Color(0xFF09090B),
    secondaryContainer = Color(0x29FBBF24),
    onSecondaryContainer = Color(0xFFFDE68A),
    background = Color(0xFF09090B),
    onBackground = Color(0xFFF4F4F5),
    surface = Color(0xFF09090B),
    onSurface = Color(0xFFF4F4F5),
    surfaceVariant = Color(0xFF1F1F24),
    onSurfaceVariant = Color(0xFF9CA3AF),
    surfaceContainerLowest = Color(0xFF151518),
    surfaceContainerLow = Color(0xFF18181C),
    surfaceContainer = Color(0xFF1F1F24),
    surfaceContainerHigh = Color(0xFF27272D),
    surfaceContainerHighest = Color(0xFF303038),
    outline = Color(0xFF6B7280),
    outlineVariant = Color(0x1FFFFFFF),
    inverseSurface = Color(0xFFF4F4F5),
    inverseOnSurface = Color(0xFF09090B),
    error = Color(0xFFF43F5E),
    onError = Color.White,
    errorContainer = Color(0x33F43F5E),
    onErrorContainer = Color(0xFFFDA4AF)
)

internal val GalleryDarkExtendedColors = SweepExtendedColors(
    resolved = ResolvedTheme.GALLERY_DARK,
    isDark = true,
    card = Color(0xFF151518),
    hairline = Color(0x1AFFFFFF),
    dockSurface = Color(0xE618181C),
    dockBorder = Color(0x1FFFFFFF),
    glassPill = Color(0xA609090B),
    glassPillContent = Color.White,
    spark = Color(0xFFFBBF24),
    sparkSoft = Color(0x29FBBF24),
    danger = Color(0xFFF43F5E),
    dangerSoft = Color(0x33F43F5E),
    accent = Color(0xFF2DD4BF),
    accentSoft = Color(0x292DD4BF),
    heroCtaContainer = Color(0xFFF4F4F5),
    heroCtaContent = Color(0xFF09090B),
    starTint = Color(0xFFFBBF24),
    gold = Color(0xFFFBBF24),
    onGold = Color(0xFF09090B),
    scrimFade = Color(0xFF09090B)
)

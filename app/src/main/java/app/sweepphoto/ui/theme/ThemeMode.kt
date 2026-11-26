package app.sweepphoto.ui.theme

/**
 * User-selectable appearance modes. [WARM_MODERN] is the default brand look; [SYSTEM] follows the
 * OS light/dark setting using [GALLERY_LIGHT] and [GALLERY_DARK].
 */
enum class ThemeMode {
    WARM_MODERN,
    SYSTEM,
    GALLERY_LIGHT,
    GALLERY_DARK
}

enum class ResolvedTheme {
    WARM_MODERN,
    GALLERY_LIGHT,
    GALLERY_DARK
}

fun ThemeMode.resolve(systemDark: Boolean): ResolvedTheme = when (this) {
    ThemeMode.WARM_MODERN -> ResolvedTheme.WARM_MODERN
    ThemeMode.SYSTEM -> if (systemDark) ResolvedTheme.GALLERY_DARK else ResolvedTheme.GALLERY_LIGHT
    ThemeMode.GALLERY_LIGHT -> ResolvedTheme.GALLERY_LIGHT
    ThemeMode.GALLERY_DARK -> ResolvedTheme.GALLERY_DARK
}

val ResolvedTheme.isDark: Boolean
    get() = this == ResolvedTheme.GALLERY_DARK

internal fun parseThemeMode(raw: String?): ThemeMode =
    if (raw.isNullOrBlank()) {
        ThemeMode.WARM_MODERN
    } else {
        runCatching { ThemeMode.valueOf(raw) }.getOrDefault(ThemeMode.WARM_MODERN)
    }

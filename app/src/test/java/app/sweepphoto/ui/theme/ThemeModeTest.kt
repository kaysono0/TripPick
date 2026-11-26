package app.sweepphoto.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeModeTest {

    @Test
    fun warmModernAlwaysResolvesToWarmModern() {
        assertEquals(ResolvedTheme.WARM_MODERN, ThemeMode.WARM_MODERN.resolve(systemDark = false))
        assertEquals(ResolvedTheme.WARM_MODERN, ThemeMode.WARM_MODERN.resolve(systemDark = true))
        assertFalse(ResolvedTheme.WARM_MODERN.isDark)
    }

    @Test
    fun systemFollowsSystemDarkModeWithGalleryThemes() {
        val light = ThemeMode.SYSTEM.resolve(systemDark = false)
        val dark = ThemeMode.SYSTEM.resolve(systemDark = true)

        assertEquals(ResolvedTheme.GALLERY_LIGHT, light)
        assertFalse(light.isDark)
        assertEquals(ResolvedTheme.GALLERY_DARK, dark)
        assertTrue(dark.isDark)
    }

    @Test
    fun explicitGalleryThemesIgnoreSystemSetting() {
        assertEquals(ResolvedTheme.GALLERY_LIGHT, ThemeMode.GALLERY_LIGHT.resolve(systemDark = true))
        assertEquals(ResolvedTheme.GALLERY_DARK, ThemeMode.GALLERY_DARK.resolve(systemDark = false))
    }

    @Test
    fun parseThemeModeFallsBackToWarmModern() {
        assertEquals(ThemeMode.WARM_MODERN, parseThemeMode(null))
        assertEquals(ThemeMode.WARM_MODERN, parseThemeMode(""))
        assertEquals(ThemeMode.WARM_MODERN, parseThemeMode("   "))
        assertEquals(ThemeMode.WARM_MODERN, parseThemeMode("UNKNOWN_MODE"))
        assertEquals(ThemeMode.SYSTEM, parseThemeMode("SYSTEM"))
        assertEquals(ThemeMode.GALLERY_LIGHT, parseThemeMode("GALLERY_LIGHT"))
        assertEquals(ThemeMode.GALLERY_DARK, parseThemeMode("GALLERY_DARK"))
    }
}

package ai.okou.android.preferences

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.resolvePalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeMappingTest {
    @Test
    fun userPreferencesThemeMapsOneToOneToOkouThemeMode() {
        val mapped = UserPreferencesTheme.entries.map { it.toUiThemeMode() }
        assertEquals(OkouThemeMode.entries.size, UserPreferencesTheme.entries.size)
        assertEquals(OkouThemeMode.entries.toSet(), mapped.toSet())
        assertEquals(UserPreferencesTheme.entries.map { it.name }, mapped.map { it.name })

        assertFalse(UserPreferencesTheme.LIGHT.toUiThemeMode().resolveDark(systemDark = true))
        assertFalse(UserPreferencesTheme.LIGHT.toUiThemeMode().resolveDark(systemDark = false))
        assertTrue(UserPreferencesTheme.DARK.toUiThemeMode().resolveDark(systemDark = true))
        assertTrue(UserPreferencesTheme.DARK.toUiThemeMode().resolveDark(systemDark = false))
        assertTrue(UserPreferencesTheme.SYSTEM.toUiThemeMode().resolveDark(systemDark = true))
        assertFalse(UserPreferencesTheme.SYSTEM.toUiThemeMode().resolveDark(systemDark = false))
    }

    @Test
    fun userPreferencesColorThemeMapsOneToOneToOkouColorPalette() {
        val mapped = UserPreferencesColorTheme.entries.map { it.toUiColorPalette() }
        assertEquals(OkouColorPalette.entries.size, UserPreferencesColorTheme.entries.size)
        assertEquals(OkouColorPalette.entries.toSet(), mapped.toSet())
        assertEquals(UserPreferencesColorTheme.entries.map { it.name }, mapped.map { it.name })

        for (palette in mapped) {
            resolvePalette(palette, dark = false)
            resolvePalette(palette, dark = true)
        }
    }
}

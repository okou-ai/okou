package ai.okou.android.preferences

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesTheme
import org.junit.Assert.assertEquals
import org.junit.Test

class ThemeMappingTest {
    @Test
    fun preferencesEnumsMapOneToOneToUiEnums() {
        val themes = UserPreferencesTheme.entries.map { it.toUiThemeMode() }
        assertEquals(OkouThemeMode.entries.size, UserPreferencesTheme.entries.size)
        assertEquals(OkouThemeMode.entries.toSet(), themes.toSet())
        assertEquals(UserPreferencesTheme.entries.map { it.name }, themes.map { it.name })

        val colors = UserPreferencesColorTheme.entries.map { it.toUiColorPalette() }
        assertEquals(OkouColorPalette.entries.size, UserPreferencesColorTheme.entries.size)
        assertEquals(OkouColorPalette.entries.toSet(), colors.toSet())
        assertEquals(UserPreferencesColorTheme.entries.map { it.name }, colors.map { it.name })
    }
}

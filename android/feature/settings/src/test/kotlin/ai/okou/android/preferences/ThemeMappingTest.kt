package ai.okou.android.preferences

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode
import org.junit.Assert.assertEquals
import org.junit.Test

class ThemeMappingTest {
    @Test
    fun preferencesEnumsMapOneToOneToUiEnums() {
        val themes = MemberTheme.entries.map { it.toUiThemeMode() }
        assertEquals(OkouThemeMode.entries.size, MemberTheme.entries.size)
        assertEquals(OkouThemeMode.entries.toSet(), themes.toSet())
        assertEquals(MemberTheme.entries.map { it.name }, themes.map { it.name })

        val colors = MemberColorTheme.entries.map { it.toUiColorPalette() }
        assertEquals(OkouColorPalette.entries.size, MemberColorTheme.entries.size)
        assertEquals(OkouColorPalette.entries.toSet(), colors.toSet())
        assertEquals(MemberColorTheme.entries.map { it.name }, colors.map { it.name })
    }
}

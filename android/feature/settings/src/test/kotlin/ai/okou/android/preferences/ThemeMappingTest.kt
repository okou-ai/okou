package ai.okou.android.preferences

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode
import ai.okou.android.resolvePalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeMappingTest {
    @Test
    fun memberThemeMapsOneToOneToOkouThemeMode() {
        val mapped = MemberTheme.entries.map { it.toUiThemeMode() }
        assertEquals(OkouThemeMode.entries.size, MemberTheme.entries.size)
        assertEquals(OkouThemeMode.entries.toSet(), mapped.toSet())
        assertEquals(MemberTheme.entries.map { it.name }, mapped.map { it.name })

        assertFalse(MemberTheme.LIGHT.toUiThemeMode().resolveDark(systemDark = true))
        assertFalse(MemberTheme.LIGHT.toUiThemeMode().resolveDark(systemDark = false))
        assertTrue(MemberTheme.DARK.toUiThemeMode().resolveDark(systemDark = true))
        assertTrue(MemberTheme.DARK.toUiThemeMode().resolveDark(systemDark = false))
        assertTrue(MemberTheme.SYSTEM.toUiThemeMode().resolveDark(systemDark = true))
        assertFalse(MemberTheme.SYSTEM.toUiThemeMode().resolveDark(systemDark = false))
    }

    @Test
    fun memberColorThemeMapsOneToOneToOkouColorPalette() {
        val mapped = MemberColorTheme.entries.map { it.toUiColorPalette() }
        assertEquals(OkouColorPalette.entries.size, MemberColorTheme.entries.size)
        assertEquals(OkouColorPalette.entries.toSet(), mapped.toSet())
        assertEquals(MemberColorTheme.entries.map { it.name }, mapped.map { it.name })

        for (palette in mapped) {
            resolvePalette(palette, dark = false)
            resolvePalette(palette, dark = true)
        }
    }
}

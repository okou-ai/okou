package ai.okou.android

import ai.okou.android.designsystem.foundations.okouColors
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PaletteColorsTest {
    @Test
    fun allEightPalettesResolveInBothModesWithReadableTextAndControls() {
        for (dark in listOf(false, true)) {
            val primaries =
                OkouColorPalette.entries.map { palette ->
                    val colors = resolvePalette(palette, dark)
                    fun check(role: String, foreground: Color, background: Color, minimum: Float) {
                        val ratio = contrastRatio(foreground, background)
                        assertTrue("$palette/$dark $role contrast $ratio", ratio >= minimum)
                    }

                    for (surface in
                        listOf(
                            colors.surface,
                            colors.surfaceContainerLow,
                            colors.surfaceContainerHigh,
                        )) {
                        check("text", colors.onSurface, surface, 4.5f)
                        check("supporting text", colors.onSurfaceVariant, surface, 4.5f)
                        check("action and focused field", colors.primary, surface, 4.5f)
                        check("field outline", colors.outline, surface, 3f)
                        check("error", colors.error, surface, 4.5f)
                    }
                    check("primary action text", colors.onPrimary, colors.primary, 4.5f)
                    check("error container", colors.onErrorContainer, colors.errorContainer, 4.5f)
                    check("Snackbar text", colors.inverseOnSurface, colors.inverseSurface, 4.5f)
                    check("Snackbar action", colors.inversePrimary, colors.inverseSurface, 4.5f)
                    for (candidate in OkouColorPalette.entries) {
                        val background =
                            if (candidate == palette) colors.secondaryContainer
                            else colors.surfaceContainerLow
                        check(
                            "palette swatch $candidate",
                            resolvePalette(candidate, dark).primary,
                            background,
                            3f,
                        )
                    }
                    check("refresh indicator", colors.primary, colors.secondaryContainer, 3f)
                    check("unchecked switch", colors.outline, colors.surfaceContainerHighest, 3f)
                    check("checked switch", colors.primary, colors.surfaceContainerLow, 3f)
                    assertNotEquals(colors.outline, colors.outlineVariant)

                    // A pressed row adds a ripple over the background and the text.
                    val ripple = colors.onSurface.copy(alpha = 0.10f)
                    for ((background, text) in
                        listOf(
                            colors.surface to colors.onSurface,
                            colors.secondaryContainer to colors.onSecondaryContainer,
                        )) {
                        for (layer in listOf(Color.Transparent, ripple)) {
                            val displayed = layer.compositeOver(background)
                            check("row title", layer.compositeOver(text), displayed, 4.5f)
                            check(
                                "row icon",
                                layer.compositeOver(colors.onSurfaceVariant),
                                displayed,
                                3f,
                            )
                            check("row status", layer.compositeOver(colors.primary), displayed, 3f)
                            check(
                                "row breathing status",
                                layer.compositeOver(
                                    colors.primary.copy(alpha = 0.88f).compositeOver(background),
                                ),
                                displayed,
                                3f,
                            )
                        }
                    }
                    // A pressed primary action row composites a primary ripple over surface.
                    val primaryRipple = colors.primary.copy(alpha = 0.10f)
                    check(
                        "primary action row",
                        colors.primary,
                        primaryRipple.compositeOver(colors.surface),
                        4.5f,
                    )
                    assertEquals(dark, colors.surface.luminance() < 0.5f)
                    colors.primary
                }
            assertEquals(8, primaries.toSet().size)
        }
    }

    @Test
    fun categoricalPaletteAndDisabledFocusContainersMeetWcagContrastFloorsAcrossAllPalettes() {
        for (dark in listOf(false, true)) {
            for (palette in OkouColorPalette.entries) {
                val colors = resolvePalette(palette, dark)
                for (surface in
                    listOf(
                        colors.surface,
                        colors.surfaceContainerLow,
                        colors.surfaceContainerHigh,
                    )) {
                    val disabledContainer =
                        colors.onSurface.copy(alpha = 0.12f).compositeOver(surface)
                    assertTrue(
                        "$palette/$dark onSurface vs disabled container",
                        contrastRatio(colors.onSurface, disabledContainer) >= 4.5f,
                    )
                }
                val foreground = OkouCategoricalPalette.foregroundColor(dark, colors)
                for (index in 0 until OkouCategoricalPalette.size) {
                    val container = OkouCategoricalPalette.colorForIndex(index, dark)
                    val textRatio = contrastRatio(foreground, container)
                    assertTrue(
                        "$palette/$dark categorical[$index] text contrast $textRatio",
                        textRatio >= 4.5f,
                    )
                    for (surface in
                        listOf(
                            colors.surface,
                            colors.surfaceContainerLow,
                            colors.surfaceContainer,
                            colors.surfaceVariant,
                            colors.secondaryContainer,
                        )) {
                        val containerRatio = contrastRatio(container, surface)
                        assertTrue(
                            "$palette/$dark categorical[$index] container contrast $containerRatio",
                            containerRatio >= 3.0f,
                        )
                    }
                }
            }
        }
    }

    /**
     * A flat control has no shadow to lift it, so its edge must read on every ground a page can
     * give it and against its own surface, and that surface must never match the inbox's ground.
     */
    @Test
    fun floatingControlsKeepAVisibleShapeOnEveryGroundInEveryPalette() {
        for (dark in listOf(false, true)) {
            val okou = okouColors(dark)
            for (palette in OkouColorPalette.entries) {
                val colors = resolvePalette(palette, dark)
                val grounds =
                    mapOf(
                        "page" to colors.background,
                        "surface" to colors.surface,
                        "sidebar" to okou.tokens.sidebar,
                        "grouped" to okou.groupedBackground,
                        "control" to okou.floatingControl,
                    )
                for ((name, ground) in grounds) {
                    val ratio = contrastRatio(okou.floatingControlEdge, ground)
                    assertTrue("$palette/$dark edge on $name $ratio", ratio >= 1.35f)
                }
                assertTrue(
                    "$palette/$dark pressed glyph",
                    contrastRatio(colors.onSurface, okou.floatingControlPressed) >= 4.5f,
                )
            }
            assertNotEquals(okou.tokens.sidebar, okou.floatingControl)
        }
    }

    private fun contrastRatio(foreground: Color, background: Color): Float {
        val brighter = maxOf(foreground.luminance(), background.luminance())
        val darker = minOf(foreground.luminance(), background.luminance())
        return (brighter + 0.05f) / (darker + 0.05f)
    }
}

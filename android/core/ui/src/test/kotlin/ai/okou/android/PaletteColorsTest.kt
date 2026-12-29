package ai.okou.android

import ai.okou.android.designsystem.foundations.okouColors
import androidx.compose.ui.graphics.*
import org.junit.Assert.*
import org.junit.Test

class PaletteColorsTest {
    @Test
    fun allPalettesResolveInBothModesWithReadableTextAndControls() {
        for (dark in listOf(false, true)) {
            val actionFills =
                OkouColorPalette.entries.map { palette ->
                    val okou = okouColors(dark, palette)
                    val colors = okou.scheme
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
                        check(
                            "focus border against field",
                            colors.primary,
                            okou.fieldFill.compositeOver(surface),
                            3f,
                        )
                        check("field outline", colors.outline, surface, 3f)
                        check("error", colors.error, surface, 4.5f)
                    }
                    check("Material primary text", colors.onPrimary, colors.primary, 4.5f)
                    check("Send glyph", okou.onPrimaryAction, okou.primaryAction, 3f)
                    val actionRipple = okou.primaryActionRipple.copy(alpha = 0.10f)
                    check(
                        "pressed Send glyph",
                        actionRipple.compositeOver(okou.onPrimaryAction),
                        actionRipple.compositeOver(okou.primaryAction),
                        3f,
                    )
                    // A quick tap can show the ripple before the pressed fill animates in.
                    for (fill in listOf(okou.primaryAction, okou.primaryActionPressed)) {
                        for (layer in listOf(Color.Transparent, actionRipple)) {
                            check(
                                "action label on $fill under $layer",
                                layer.compositeOver(okou.primaryActionLabel),
                                layer.compositeOver(fill),
                                4.5f,
                            )
                        }
                    }
                    // Clerk uses one accent for links and filled buttons with reversed colors.
                    for (tint in
                        listOf(
                            Color.Transparent,
                            colors.onSurfaceVariant,
                            colors.background,
                            colors.onSurface,
                        )) {
                        val layer = tint.copy(alpha = tint.alpha * 0.10f)
                        check(
                            "Clerk action under $tint",
                            layer.compositeOver(okou.tokens.brandText),
                            layer.compositeOver(colors.background),
                            4.5f,
                        )
                    }
                    check("sidebar title", colors.onSurface, okou.tokens.sidebar, 4.5f)
                    check("error container", colors.onErrorContainer, colors.errorContainer, 4.5f)
                    check("Snackbar text", colors.inverseOnSurface, colors.inverseSurface, 4.5f)
                    check("Snackbar action", colors.inversePrimary, colors.inverseSurface, 4.5f)
                    check("palette swatch edge", colors.outline, okou.groupedRow, 3f)
                    check("refresh indicator", colors.primary, colors.secondaryContainer, 3f)
                    check("unchecked switch", colors.outline, colors.surfaceContainerHighest, 3f)
                    check("checked checkbox", colors.primary, colors.surfaceContainerLow, 3f)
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
                    for (layer in listOf(Color.Transparent, ripple)) {
                        check(
                            "menu action under $layer",
                            layer.compositeOver(okou.menuAction),
                            layer.compositeOver(colors.surfaceContainer),
                            4.5f,
                        )
                    }
                    val textRipple = okou.textAction.copy(alpha = 0.10f)
                    for (ground in listOf(colors.surface, colors.surfaceContainer, okou.cardFill)) {
                        check("text action on $ground", okou.textAction, ground, 4.5f)
                        check(
                            "pressed text action on $ground",
                            okou.textAction,
                            textRipple.compositeOver(ground),
                            4.5f,
                        )
                    }
                    assertEquals(dark, colors.surface.luminance() < 0.5f)
                    okou.primaryAction
                }
            assertEquals(OkouColorPalette.entries.size, actionFills.toSet().size)
        }
    }

    private fun contrastRatio(foreground: Color, background: Color): Float {
        val brighter = maxOf(foreground.luminance(), background.luminance())
        val darker = minOf(foreground.luminance(), background.luminance())
        return (brighter + 0.05f) / (darker + 0.05f)
    }
}

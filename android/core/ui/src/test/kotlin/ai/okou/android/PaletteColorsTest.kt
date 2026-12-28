package ai.okou.android

import ai.okou.android.designsystem.foundations.okouColors
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import kotlin.math.pow
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class PaletteColorsTest {
    @Test
    fun blueHorizonUsesTheWebSidebarAndSelectionLayersInBothModes() {
        val light = okouColors(false, OkouColorPalette.BLUE_HORIZON)
        val dark = okouColors(true, OkouColorPalette.BLUE_HORIZON)
        assertEquals(Color(0xFFFAFAFC), light.tokens.sidebar)
        assertEquals(Color(0xFF1E1F22), dark.tokens.sidebar)
        assertEquals(
            Color(0x16667FB6).compositeOver(light.tokens.background),
            light.scheme.secondaryContainer,
        )
        assertEquals(
            Color(0x1FC1CBE1).compositeOver(dark.tokens.background),
            dark.scheme.secondaryContainer,
        )
        assertEquals(Color.White, dark.onPrimaryAction)
        assertEquals(Color.Black, dark.primaryActionLabel)
    }

    @Test
    fun allEightPalettesResolveInBothModesWithReadableTextAndControls() {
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
                    assertEquals(okou.tokens.background, colors.surface)
                    assertEquals(okou.tokens.foreground, colors.onSurface)
                    assertEquals(okou.tokens.brandText, colors.primary)
                    assertEquals(okou.tokens.background, colors.onPrimary)
                    assertEquals(okou.tokens.brandSubtle, colors.primaryContainer)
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

    @Test
    fun selectionKeepsRichTextReadableAndStandsOutOnShadedSurfaces() {
        for (dark in listOf(false, true)) {
            for (palette in OkouColorPalette.entries) {
                val okou = okouColors(dark, palette)
                val colors = okou.scheme
                val highlight = okou.textSelection.backgroundColor
                val label = "$palette dark=$dark"
                fun readable(text: Color, ground: Color) {
                    val ratio = contrastRatio(text, ground)
                    assertTrue("$label $text on $ground contrast $ratio", ratio >= 4.5f)
                }

                assertEquals("$label handle", colors.primary, okou.textSelection.handleColor)
                assertEquals("$label opaque fill", 1f, highlight.alpha, 0f)
                for (text in
                    listOf(
                        colors.onSurface,
                        colors.onSurfaceVariant,
                        colors.tertiary,
                        colors.onPrimaryContainer,
                    )) {
                    readable(text, highlight)
                }
                for (text in
                    listOf(
                        okou.approvalValue,
                        okou.approvalSuccess,
                        okou.approvalWarning,
                        okou.approvalDestructive,
                    )) {
                    readable(text, okou.groupedRow)
                    readable(text, highlight)
                }

                val surfaces =
                    listOf(
                        colors.surface,
                        colors.surfaceContainerLow,
                        colors.surfaceContainerHigh,
                        colors.surfaceContainer,
                        okou.groupedBackground,
                        okou.groupedRow,
                    )
                val grounds =
                    surfaces +
                        surfaces.map { okou.fieldFill.compositeOver(it) } +
                        listOf(
                            okou.fillSelected,
                            okou.fillHover,
                            okou.cardFill,
                            okou.floatingControl,
                            okou.composerFill,
                            colors.primaryContainer,
                        )
                // Check perceptual distance since two similar luminances can have distinct hues.
                val fill = highlight.convert(ColorSpaces.Oklab)
                for (ground in grounds) {
                    val base = ground.convert(ColorSpaces.Oklab)
                    val distance =
                        sqrt(
                            (base.red - fill.red).pow(2) +
                                (base.green - fill.green).pow(2) +
                                (base.blue - fill.blue).pow(2),
                        )
                    assertTrue("$label highlight on $ground distance $distance", distance >= 0.04f)
                }
            }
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
                    val message = "$palette/$dark onSurface vs disabled container"
                    assertTrue(message, contrastRatio(colors.onSurface, disabledContainer) >= 4.5f)
                }
                val foreground = OkouCategoricalPalette.foregroundColor(dark, colors)
                for (index in 0 until OkouCategoricalPalette.size) {
                    val container = OkouCategoricalPalette.colorForIndex(index, dark)
                    val textRatio = contrastRatio(foreground, container)
                    val diagnostic = "$palette/$dark categorical[$index] text contrast $textRatio"
                    assertTrue(diagnostic, textRatio >= 4.5f)
                    for (surface in
                        listOf(
                            colors.surface,
                            colors.surfaceContainerLow,
                            colors.surfaceContainer,
                            colors.surfaceVariant,
                            colors.secondaryContainer,
                        )) {
                        val containerRatio = contrastRatio(container, surface)
                        val reason =
                            "$palette/$dark categorical[$index] container contrast $containerRatio"
                        assertTrue(reason, containerRatio >= 3.0f)
                    }
                }
            }
        }
    }

    /**
     * A flat control has neither a shadow nor an outline, so its fill alone must read on every
     * ground a page can give it.
     */
    @Test
    fun floatingControlsKeepAVisibleShapeOnEveryGroundInEveryPalette() {
        for (dark in listOf(false, true)) {
            for (palette in OkouColorPalette.entries) {
                val okou = okouColors(dark, palette)
                val colors = okou.scheme
                val grounds =
                    mapOf(
                        "page" to colors.background,
                        "surface" to colors.surface,
                        "sidebar" to okou.tokens.sidebar,
                        "grouped" to okou.groupedBackground,
                    )
                for ((name, ground) in grounds) {
                    val ratio = contrastRatio(okou.floatingControl, ground)
                    assertTrue("$palette/$dark fill on $name $ratio", ratio >= 1.09f)
                }
                assertTrue(
                    "$palette/$dark pressed glyph",
                    contrastRatio(colors.onSurface, okou.floatingControlPressed) >= 4.5f,
                )
                assertNotEquals(okou.tokens.sidebar, okou.floatingControl)
            }
        }
    }

    private fun contrastRatio(foreground: Color, background: Color): Float {
        val brighter = maxOf(foreground.luminance(), background.luminance())
        val darker = minOf(foreground.luminance(), background.luminance())
        return (brighter + 0.05f) / (darker + 0.05f)
    }
}

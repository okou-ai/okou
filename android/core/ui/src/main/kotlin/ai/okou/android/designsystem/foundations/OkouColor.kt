package ai.okou.android.designsystem.foundations

import ai.okou.android.OkouColorPalette
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

/**
 * Okou's semantic colors for one appearance: the Web roles ([tokens]) plus the few native roles iOS
 * adds in `OkouPlatformColor`. Components read roles here, never palette stops.
 */
@Immutable
class OkouColors(val tokens: OkouColorTokens, val dark: Boolean) {
    /** Placeholder text and the hint glyph beside it: gray-600, lighter than supporting text. */
    val placeholder: Color = tokens.gray600

    /** A row's current value at its trailing edge: gray-700, a step lighter than its label. */
    val trailingValue: Color = tokens.gray700

    /** A chat row's quiet marks (status glyph, draft pencil, fold chevron): gray-500. */
    val quietMark: Color = tokens.gray500

    /** The Web fill and glyph for Send, selection marks and other filled primary actions. */
    val primaryAction: Color = tokens.primary
    val onPrimaryAction: Color = tokens.primaryForeground

    /** A Web white glyph can clear 3:1 while the same fill needs black for 4.5:1 text. */
    val primaryActionLabel: Color =
        if (onPrimaryAction.contrastAgainst(primaryAction) >= 4.5f) onPrimaryAction else Color.Black

    /**
     * Keep the Web foreground for Material's 10% ripple unless it washes out the Send glyph. Always
     * using the label would darken Berry Blush too far on a quick tap.
     */
    val primaryActionRipple: Color = run {
        val pressed = onPrimaryAction.copy(alpha = 0.10f).compositeOver(primaryAction)
        if (onPrimaryAction.contrastAgainst(pressed) >= 3f) onPrimaryAction else primaryActionLabel
    }

    /** Golden Hour's darkened press falls below 4.5:1 against black. Keep the native ripple. */
    val primaryActionPressed: Color =
        if (primaryActionLabel.contrastAgainst(tokens.primaryPressed) >= 4.5f) tokens.primaryPressed
        else primaryAction

    /** Web's checked switch track is a shade deeper than the action fill on Default. */
    val checkedSwitchTrack: Color = tokens.primary400

    /** Web `RunningIndicator`'s sky-600, in both appearances; also the unread dot. */
    val running: Color = Color(0xFF0084D1)

    /**
     * Status green and orange; text and icons must also name the state. Green is iOS `systemGreen`
     * as Increase Contrast draws it in both appearances (`OkouStatusColor.success`), orange is
     * `systemOrange` as iOS 26 draws it.
     */
    val success: Color = if (dark) Color(0xFF30DB5B) else Color(0xFF248A3D)
    val warning: Color = if (dark) Color(0xFFFF9230) else Color(0xFFFF8D28)

    /** The played part of a voice clip: iOS `voiceProgress`, `systemPurple` as iOS 26 draws it. */
    val voiceProgress: Color = if (dark) Color(0xFFDB34F2) else Color(0xFFCB30E0)

    /** Web state layers over the page for tiles, placeholders and tracks. */
    val fillHover: Color = tokens.stateHover.compositeOver(tokens.background)
    val fillSelected: Color = tokens.stateSelected.compositeOver(tokens.background)
    val fillPressed: Color = tokens.statePressed.compositeOver(tokens.background)

    /**
     * The ground behind grouped rows (Settings, every grouped sheet, the catalog index), and the
     * rows on it: iOS `systemGroupedBackground` (#F2F2F7 light, black dark), a cool grey because
     * the warm product ramp reads pink behind white rows, and `secondarySystemGroupedBackground`
     * rows (white light, #1C1C1E dark).
     */
    val groupedBackground: Color = if (dark) Color(0xFF000000) else Color(0xFFF2F2F7)
    val groupedRow: Color = if (dark) Color(0xFF1C1C1E) else Color.White

    /**
     * A chosen control standing on [groupedBackground] between white ones: the selected layer one
     * step past the darker of the two by day and past the lighter one at night, so it never reads
     * as the ground itself.
     */
    val groupedSelected: Color =
        tokens.stateSelected.compositeOver(if (dark) groupedRow else groupedBackground)

    /**
     * Flat controls need to read against the grouped ground, the darkest light-mode background.
     * Lighter ramps such as Citrus Spark need the full gray-300 stop to keep the shape visible.
     */
    val floatingControl: Color =
        if (dark) tokens.gray300
        else {
            val fill = lerp(tokens.gray200, tokens.gray300, 0.35f)
            if (fill.contrastAgainst(groupedBackground) >= 1.09f) fill else tokens.gray300
        }
    val floatingControlPressed: Color =
        if (dark) tokens.gray400 else tokens.statePressed.compositeOver(floatingControl)

    /** The composer: a larger area than a button, so a step lighter than [floatingControl]. */
    val composerFill: Color = tokens.gray200

    /** A card on the page canvas; its own controls ([tonalFill]) still read a step darker on it. */
    val cardFill: Color = tokens.gray200.copy(alpha = 0.6f).compositeOver(tokens.background)

    /**
     * A secondary button, a field and a track inside content. A state layer rather than a colour,
     * so one recipe reads on the page, a card, a sheet and a grouped row.
     */
    val tonalFill: Color = tokens.statePressed
    val fieldFill: Color = tokens.stateSelectedHover

    /** Swipe-action fills carry a white glyph in both appearances; delete is iOS 26 `systemRed`. */
    val swipeNeutral: Color = tokens.brandDarkGray
    val swipeReadState: Color = running
    val swipeDestructive: Color = if (dark) Color(0xFFFF4245) else Color(0xFFFF383C)

    /** Media controls over arbitrary imagery. */
    val mediaForeground: Color = Color.White
    val mediaScrim: Color = Color.Black

    /** The Material 3 scheme every stock component reads, mapped from the same roles. */
    val scheme: ColorScheme = materialScheme(tokens, dark, this)

    // An opaque highlight keeps the same contrast on a page, a shaded table row and a bubble.
    // The first Oklab component is lightness. Keep the workspace accent's other two components.
    val textSelection =
        TextSelectionColors(
            handleColor = scheme.primary,
            backgroundColor =
                scheme.primary
                    .convert(ColorSpaces.Oklab)
                    .copy(red = if (dark) 0.33f else 0.92f)
                    .convert(ColorSpaces.Srgb),
        )

    /** Approval labels need a single shade that works on the grouped row and the selection fill. */
    val approvalValue: Color = approvalText(trailingValue)
    val approvalSuccess: Color = approvalText(success)
    val approvalWarning: Color = approvalText(warning)
    val approvalDestructive: Color = approvalText(tokens.destructive)

    private fun approvalText(color: Color): Color {
        if (dark) return color
        val lightness = color.convert(ColorSpaces.Oklab).red
        // Compose lerp interpolates in Oklab. Cap lightness without changing the hue.
        return if (lightness > 0.45f) lerp(Color.Black, color, 0.45f / lightness) else color
    }

    /** Text buttons tint their own ripple. Menu actions share the whole row's neutral ripple. */
    val textAction: Color = actionTextColor(scheme.primary)
    val menuAction: Color = actionTextColor(scheme.onSurface)

    private fun actionTextColor(rippleColor: Color): Color {
        val layer = rippleColor.copy(alpha = 0.10f)
        val label = layer.compositeOver(scheme.primary)
        val ground = layer.compositeOver(scheme.surfaceContainer)
        return if (label.contrastAgainst(ground) >= 4.5f) scheme.primary else tokens.brandTextHover
    }
}

val OkouLightColors: OkouColors
    get() = OkouColorPalette.DEFAULT.lightColors

val OkouDarkColors: OkouColors
    get() = OkouColorPalette.DEFAULT.darkColors

fun okouColors(dark: Boolean, palette: OkouColorPalette = OkouColorPalette.DEFAULT): OkouColors =
    if (dark) palette.darkColors else palette.lightColors

val LocalOkouColors = staticCompositionLocalOf { OkouLightColors }

private fun Color.contrastAgainst(background: Color): Float {
    val a = luminance()
    val b = background.luminance()
    return (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
}

/**
 * Web's accent text has enough contrast for Material text, field focus and form controls. Filled
 * actions use [OkouColors.primaryAction] because their brighter colors can disappear on the page.
 */
private fun materialScheme(t: OkouColorTokens, dark: Boolean, okou: OkouColors): ColorScheme {
    val errorContainer = t.destructive.copy(alpha = 0.12f).compositeOver(t.background)
    val tertiaryContainer = t.link.copy(alpha = 0.12f).compositeOver(t.background)
    return if (dark) {
        darkColorScheme(
            primary = t.brandText,
            onPrimary = t.background,
            primaryContainer = t.brandSubtle,
            onPrimaryContainer = t.foreground,
            inversePrimary = t.primary700,
            secondary = t.foreground,
            onSecondary = t.background,
            secondaryContainer = okou.fillSelected,
            onSecondaryContainer = t.foreground,
            tertiary = t.link,
            onTertiary = t.background,
            tertiaryContainer = tertiaryContainer,
            onTertiaryContainer = t.link,
            background = t.background,
            onBackground = t.foreground,
            surface = t.background,
            onSurface = t.foreground,
            surfaceVariant = okou.fillHover,
            onSurfaceVariant = t.mutedForeground,
            surfaceTint = t.background,
            inverseSurface = t.foreground,
            inverseOnSurface = t.background,
            error = t.destructive,
            onError = t.destructiveForeground,
            errorContainer = errorContainer,
            onErrorContainer = t.destructive,
            outline = t.gray600,
            outlineVariant = t.border,
            scrim = Color.Black,
            surfaceBright = t.popover,
            surfaceDim = t.gray0,
            surfaceContainerLowest = t.gray0,
            surfaceContainerLow = t.card,
            // Menus: a step above the page and the list, since a shadow does not show at night.
            surfaceContainer = t.gray200,
            surfaceContainerHigh = t.popover,
            surfaceContainerHighest = t.gray200,
            primaryFixed = t.primary100,
            primaryFixedDim = t.primary200,
            onPrimaryFixed = OkouLightColorTokens.primaryForeground,
            onPrimaryFixedVariant = t.primary800,
            secondaryFixed = t.gray200,
            secondaryFixedDim = t.gray300,
            onSecondaryFixed = t.foreground,
            onSecondaryFixedVariant = t.mutedForeground,
            tertiaryFixed = tertiaryContainer,
            tertiaryFixedDim = tertiaryContainer,
            onTertiaryFixed = t.link,
            onTertiaryFixedVariant = t.link,
        )
    } else {
        lightColorScheme(
            primary = t.brandText,
            onPrimary = t.background,
            primaryContainer = t.brandSubtle,
            onPrimaryContainer = t.foreground,
            inversePrimary = t.primary200,
            secondary = t.foreground,
            onSecondary = t.background,
            secondaryContainer = okou.fillSelected,
            onSecondaryContainer = t.foreground,
            tertiary = t.link,
            onTertiary = t.background,
            tertiaryContainer = tertiaryContainer,
            onTertiaryContainer = t.link,
            background = t.background,
            onBackground = t.foreground,
            surface = t.background,
            onSurface = t.foreground,
            surfaceVariant = okou.fillHover,
            onSurfaceVariant = t.mutedForeground,
            surfaceTint = t.background,
            inverseSurface = t.foreground,
            inverseOnSurface = t.background,
            error = t.destructive,
            onError = t.destructiveForeground,
            errorContainer = errorContainer,
            onErrorContainer = t.destructive,
            outline = t.gray600,
            outlineVariant = t.border,
            scrim = Color.Black,
            surfaceBright = t.background,
            surfaceDim = okou.fillSelected,
            surfaceContainerLowest = t.background,
            surfaceContainerLow = t.background,
            surfaceContainer = t.background,
            surfaceContainerHigh = okou.fillHover,
            surfaceContainerHighest = okou.fillSelected,
            primaryFixed = t.primary100,
            primaryFixedDim = t.primary200,
            onPrimaryFixed = OkouLightColorTokens.primaryForeground,
            onPrimaryFixedVariant = t.primary800,
            secondaryFixed = okou.fillSelected,
            secondaryFixedDim = okou.fillPressed,
            onSecondaryFixed = t.foreground,
            onSecondaryFixedVariant = t.mutedForeground,
            tertiaryFixed = tertiaryContainer,
            tertiaryFixedDim = tertiaryContainer,
            onTertiaryFixed = t.link,
            onTertiaryFixedVariant = t.link,
        )
    }
}

/**
 * The action fill for brand surfaces that draw from Material's primary role, including voice
 * controls and the running wave.
 */
@Composable
@ReadOnlyComposable
fun okouBrandColorScheme(): ColorScheme {
    val okou = LocalOkouColors.current
    return MaterialTheme.colorScheme.copy(
        primary = okou.primaryAction,
        onPrimary = okou.onPrimaryAction,
    )
}

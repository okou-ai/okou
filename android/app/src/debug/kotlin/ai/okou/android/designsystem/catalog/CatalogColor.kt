package ai.okou.android.designsystem.catalog

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouColorTokens
import ai.okou.android.designsystem.foundations.OkouDarkColors
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp

/**
 * iOS `OkouCatalogColorPage` section for section (Surfaces, Text, Action & brand, Status), in the
 * appearance the bar's toggle picks; then the roles only native apps add. The full token list has
 * its own page ([CatalogColorTokens]).
 */
@Composable
internal fun CatalogColor() {
    val okou = LocalOkouColors.current
    val t = okou.tokens
    val open = LocalCatalogOpen.current
    OkouCatalogPage(CatalogPage.Color) {
        OkouCatalogSection("Surfaces") {
            Swatches(
                "Background" to t.background,
                "Card" to t.card,
                "Sidebar" to t.sidebar,
                "State hover" to t.stateHover,
                "Border" to t.border,
            )
        }
        OkouCatalogSection("Text") {
            Swatches(
                "Foreground" to t.foreground,
                "Muted foreground" to t.mutedForeground,
                "Trailing value" to okou.trailingValue,
                "Placeholder" to okou.placeholder,
            )
        }
        OkouCatalogSection("Action & brand") {
            Swatches(
                "Primary" to t.primary,
                "Brand text" to t.brandText,
                "Link" to t.link,
                "Interrupt" to t.interrupt,
                "Destructive" to t.destructive,
            )
        }
        OkouCatalogSection("Status") {
            Swatches(
                "Running" to okou.running,
                "Success" to okou.success,
                "Warning" to okou.warning,
            )
        }
        OkouCatalogSection("Native roles", source = "Only the apps have these") {
            Swatches(
                "Primary action" to okou.primaryAction,
                "Text action" to okou.textAction,
                "Text selection" to okou.textSelection.backgroundColor,
                "Checked switch" to okou.checkedSwitchTrack,
                "On primary action" to okou.onPrimaryAction,
                "Primary pressed" to okou.primaryActionPressed,
                "Quiet mark" to okou.quietMark,
                "Grouped ground" to okou.groupedBackground,
                "Grouped row" to okou.groupedRow,
                "Grouped selected" to okou.groupedSelected,
                "Floating control" to okou.floatingControl,
                "Floating control pressed" to okou.floatingControlPressed,
                "Composer" to okou.composerFill,
                "Card" to okou.cardFill,
                "Tonal button" to okou.tonalFill,
                "Field" to okou.fieldFill,
                "Fill hover" to okou.fillHover,
                "Fill selected" to okou.fillSelected,
                "Fill pressed" to okou.fillPressed,
                "Swipe neutral" to okou.swipeNeutral,
                "Swipe read state" to okou.swipeReadState,
                "Swipe destructive" to okou.swipeDestructive,
            )
        }
        CatalogPageLink(CatalogPage.ColorTokens) { open(CatalogPage.ColorTokens) }
    }
}

/**
 * The reference behind the Color page: Material 3's scheme as `OkouTheme` fills it, each role named
 * by the job it does in Okou, then every Web token by family with its light and dark value.
 */
@Composable
internal fun CatalogColorTokens() {
    OkouCatalogPage(CatalogPage.ColorTokens) {
        OkouCatalogSection("Material roles", source = "Material 3 · ColorScheme") {
            MaterialSwatches(MaterialTheme.colorScheme)
        }
        for ((family, tokens) in WebTokenFamilies) {
            OkouCatalogSection(family) { WebTokenRows(tokens) }
        }
        Text(
            "Translucent tokens are shown over their appearance's background.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/**
 * iOS `OkouCatalogSwatches`: named swatches in an adaptive grid (120 dp minimum columns, 12 dp
 * between rows), each an 8 dp rounded 48 dp tile outlined in `border` so white reads on white, over
 * its name in Caption. A translucent role is shown over the page, as it is used.
 */
@Composable
private fun Swatches(vararg swatches: Pair<String, Color>) {
    CatalogAdaptiveGrid(swatches.toList(), minColumn = 120.dp, rowSpacing = OkouSpace.md) {
        (name, color) ->
        Swatch(name, color)
    }
}

/** One named swatch; [role] is the code name under it where the two differ. */
@Composable
private fun Swatch(name: String, color: Color, role: String? = null) {
    Column(
        Modifier.fillMaxWidth().clearAndSetSemantics {
            contentDescription = listOfNotNull(name, role).joinToString()
        },
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        SwatchTile(
            color.compositeOver(MaterialTheme.colorScheme.background),
            Modifier.fillMaxWidth().height(48.dp),
        )
        Column {
            Text(name, style = MaterialTheme.typography.labelMedium)
            if (role != null) {
                Text(
                    // Lets a long role break at its capitals instead of inside a word.
                    role.replace(Regex("(?=[A-Z])"), "\u200B"),
                    color = LocalOkouColors.current.trailingValue,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

@Composable
private fun SwatchTile(color: Color, modifier: Modifier) {
    val shape = RoundedCornerShape(OkouRadius.small)
    Box(
        modifier
            .background(color, shape)
            .border(1.dp, LocalOkouColors.current.tokens.border, shape),
    )
}

@Composable
private fun MaterialSwatches(scheme: ColorScheme) {
    val roles =
        listOf(
            Triple("Accent control", "primary", scheme.primary),
            Triple("On an accent control", "onPrimary", scheme.onPrimary),
            Triple("Tonal control", "secondaryContainer", scheme.secondaryContainer),
            Triple("Link", "tertiary", scheme.tertiary),
            Triple("Page", "surface", scheme.surface),
            Triple("Text", "onSurface", scheme.onSurface),
            Triple("Quiet text", "onSurfaceVariant", scheme.onSurfaceVariant),
            Triple("Quiet fill", "surfaceVariant", scheme.surfaceVariant),
            Triple("Lowest container", "surfaceContainerLowest", scheme.surfaceContainerLowest),
            Triple("Sheet", "surfaceContainerLow", scheme.surfaceContainerLow),
            Triple("Menu", "surfaceContainer", scheme.surfaceContainer),
            Triple("Dialog", "surfaceContainerHigh", scheme.surfaceContainerHigh),
            Triple("Filled field", "surfaceContainerHighest", scheme.surfaceContainerHighest),
            Triple("Control edge", "outline", scheme.outline),
            Triple("Divider", "outlineVariant", scheme.outlineVariant),
            Triple("Snackbar", "inverseSurface", scheme.inverseSurface),
            Triple("Snackbar action", "inversePrimary", scheme.inversePrimary),
            Triple("Destructive", "error", scheme.error),
            Triple("Destructive fill", "errorContainer", scheme.errorContainer),
            Triple("Behind a dialog", "scrim", scheme.scrim),
        )
    CatalogAdaptiveGrid(roles, minColumn = 120.dp, rowSpacing = OkouSpace.md) { (job, role, color)
        ->
        Swatch(job, color, role)
    }
}

/** Web tokens under their "Light" and "Dark" columns: each value as a small tile with its hex. */
@Composable
private fun WebTokenRows(tokens: List<WebToken>) {
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
        Row(
            Modifier.fillMaxWidth().clearAndSetSemantics {},
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            Spacer(Modifier.weight(1f))
            CatalogSampleLabel("Light", Modifier.width(TokenColumnWidth))
            CatalogSampleLabel("Dark", Modifier.width(TokenColumnWidth))
        }
        for ((name, value) in tokens) {
            val light = value(OkouLightColors.tokens)
            val dark = value(OkouDarkColors.tokens)
            Row(
                Modifier.fillMaxWidth().clearAndSetSemantics {
                    contentDescription = "$name, light ${light.hex()}, dark ${dark.hex()}"
                },
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    name.replace("-", "-\u200B"),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                )
                TokenValue(light.compositeOver(OkouLightColors.tokens.background), light)
                TokenValue(dark.compositeOver(OkouDarkColors.tokens.background), dark)
            }
        }
    }
}

@Composable
private fun TokenValue(shown: Color, value: Color) {
    Row(
        Modifier.width(TokenColumnWidth),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SwatchTile(shown, Modifier.size(24.dp))
        Text(
            value.hex(),
            maxLines = 1,
            color = LocalOkouColors.current.trailingValue,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

private val TokenColumnWidth = 92.dp

/** `#RRGGBB`, or `#RRGGBBAA` for a translucent token. */
private fun Color.hex(): String {
    val argb = toArgb()
    val rgb = "%06X".format(argb and 0xFFFFFF)
    val alpha = (argb ushr 24) and 0xFF
    return if (alpha == 0xFF) "#$rgb" else "#$rgb" + "%02X".format(alpha)
}

private typealias WebToken = Pair<String, (OkouColorTokens) -> Color>

private fun token(name: String, value: (OkouColorTokens) -> Color): WebToken = name to value

/**
 * The Web tokens by what they color, the two scales first and in number order. A token belongs to
 * the first family that names it; a new one nobody names lands in the last.
 */
private val WebTokenFamilies: List<Pair<String, List<WebToken>>> by lazy {
    val families =
        listOf(
            "Gray scale" to Regex("gray-\\d+"),
            "Amber scale" to Regex("primary-\\d+"),
            "Brand" to Regex("brand-.*|white|black"),
            "Actions" to Regex("(primary|secondary|destructive|interrupt|accent)(-.*)?"),
            "Text" to Regex("(foreground|muted|link)(-.*)?|(on|selected|semantic)-.*"),
            "Controls & states" to Regex("(control|segment|state|surface|input|ring)(-.*)?"),
            "Surfaces" to Regex(".*"),
        )
    WebTokens.groupBy { (name) -> families.first { it.second.matches(name) }.first }
        .let { found ->
            families.mapNotNull { (family) ->
                found[family]?.let { tokens ->
                    family to
                        tokens.sortedBy { (name) ->
                            name.substringAfterLast('-').toIntOrNull() ?: 0
                        }
                }
            }
        }
}

/** Every Web `--color-*` role in globals.css, by its Web name (97). */
private val WebTokens: List<WebToken> =
    listOf(
        token("accent") { it.accent },
        token("accent-foreground") { it.accentForeground },
        token("background") { it.background },
        token("background-50") { it.background50 },
        token("background-hover") { it.backgroundHover },
        token("black") { it.black },
        token("border") { it.border },
        token("border-on-fill") { it.borderOnFill },
        token("brand-charcoal") { it.brandCharcoal },
        token("brand-dark-gray") { it.brandDarkGray },
        token("brand-gray") { it.brandGray },
        token("brand-light-gray") { it.brandLightGray },
        token("brand-off-white") { it.brandOffWhite },
        token("brand-silver") { it.brandSilver },
        token("brand-subtle") { it.brandSubtle },
        token("brand-text") { it.brandText },
        token("brand-text-hover") { it.brandTextHover },
        token("card") { it.card },
        token("card-foreground") { it.cardForeground },
        token("card-hover") { it.cardHover },
        token("control-border") { it.controlBorder },
        token("control-surface") { it.controlSurface },
        token("destructive") { it.destructive },
        token("destructive-foreground") { it.destructiveForeground },
        token("destructive-hover") { it.destructiveHover },
        token("destructive-pressed") { it.destructivePressed },
        token("divider") { it.divider },
        token("foreground") { it.foreground },
        token("foreground-hover") { it.foregroundHover },
        token("foreground-pressed") { it.foregroundPressed },
        token("gray-0") { it.gray0 },
        token("gray-100") { it.gray100 },
        token("gray-200") { it.gray200 },
        token("gray-300") { it.gray300 },
        token("gray-400") { it.gray400 },
        token("gray-50") { it.gray50 },
        token("gray-500") { it.gray500 },
        token("gray-600") { it.gray600 },
        token("gray-700") { it.gray700 },
        token("gray-800") { it.gray800 },
        token("gray-900") { it.gray900 },
        token("gray-950") { it.gray950 },
        token("input") { it.input },
        token("input-hover") { it.inputHover },
        token("interrupt") { it.interrupt },
        token("interrupt-foreground") { it.interruptForeground },
        token("interrupt-hover") { it.interruptHover },
        token("interrupt-pressed") { it.interruptPressed },
        token("link") { it.link },
        token("link-hover") { it.linkHover },
        token("muted") { it.muted },
        token("muted-foreground") { it.mutedForeground },
        token("nested-fill") { it.nestedFill },
        token("on-filled") { it.onFilled },
        token("overlay") { it.overlay },
        token("popover") { it.popover },
        token("popover-foreground") { it.popoverForeground },
        token("primary") { it.primary },
        token("primary-0") { it.primary0 },
        token("primary-100") { it.primary100 },
        token("primary-200") { it.primary200 },
        token("primary-300") { it.primary300 },
        token("primary-400") { it.primary400 },
        token("primary-50") { it.primary50 },
        token("primary-500") { it.primary500 },
        token("primary-600") { it.primary600 },
        token("primary-700") { it.primary700 },
        token("primary-800") { it.primary800 },
        token("primary-900") { it.primary900 },
        token("primary-950") { it.primary950 },
        token("primary-foreground") { it.primaryForeground },
        token("primary-hover") { it.primaryHover },
        token("primary-pressed") { it.primaryPressed },
        token("ring") { it.ring },
        token("secondary") { it.secondary },
        token("secondary-foreground") { it.secondaryForeground },
        token("secondary-hover") { it.secondaryHover },
        token("secondary-pressed") { it.secondaryPressed },
        token("segment-selected") { it.segmentSelected },
        token("segment-track") { it.segmentTrack },
        token("selected-foreground") { it.selectedForeground },
        token("semantic-foreground") { it.semanticForeground },
        token("sidebar") { it.sidebar },
        token("sidebar-border") { it.sidebarBorder },
        token("sidebar-foreground") { it.sidebarForeground },
        token("sidebar-primary") { it.sidebarPrimary },
        token("sidebar-primary-foreground") { it.sidebarPrimaryForeground },
        token("sidebar-rail") { it.sidebarRail },
        token("skeleton") { it.skeleton },
        token("state-hover") { it.stateHover },
        token("state-layer") { it.stateLayer },
        token("state-pressed") { it.statePressed },
        token("state-selected") { it.stateSelected },
        token("state-selected-hover") { it.stateSelectedHover },
        token("surface-border") { it.surfaceBorder },
        token("surface-focus") { it.surfaceFocus },
        token("white") { it.white },
    )

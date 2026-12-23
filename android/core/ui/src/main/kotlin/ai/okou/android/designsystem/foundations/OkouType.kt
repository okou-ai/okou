package ai.okou.android.designsystem.foundations

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Geist's own line height: (hhea ascender 1005 − descender −295) / 1000 units. iOS draws every
 * `Font.okou(_:)` style at the face's natural line height, so a role's line height is its size ×
 * this.
 */
const val OkouLineHeightRatio = 1.3f

/**
 * Okou's type roles on Material's scale. Material's slots stay the API every stock component reads;
 * each slot that plays an iOS role takes that role's iOS default Dynamic Type size and weight
 * (`OkouTypography.swift`), at Geist's 1.3 line height and with no tracking:
 * - Title 28 → headlineMedium, Title 2 22 → titleLarge (headings semibold, as iOS uses them),
 * - Headline 17 semibold → titleMedium, Body 17 → bodyLarge (a ListItem's headline),
 * - Subheadline 15 → bodyMedium (a ListItem's supporting text, a Snackbar's message),
 * - Subheadline medium 15 → titleSmall (a section header, `okouSectionHeader`) and labelLarge (a
 *   control's label: chips, segments, text buttons),
 * - Footnote 13 → bodySmall, Caption 12 → labelMedium, Caption 2 11 → labelSmall (regular, as iOS).
 *
 * Display, headlineLarge and headlineSmall play no iOS role and keep Material's values. Roles with
 * no Material slot are extras: [okouLargeTitle], [okouTitle3] and [okouCallout].
 */
fun okouTypography(family: FontFamily): Typography {
    fun material(size: Int, line: Int, weight: FontWeight) =
        TextStyle(
            fontFamily = family,
            fontWeight = weight,
            fontSize = size.sp,
            lineHeight = line.sp,
            letterSpacing = 0.sp,
        )
    return Typography(
        displayLarge = material(57, 64, FontWeight.SemiBold),
        displayMedium = material(45, 52, FontWeight.SemiBold),
        displaySmall = material(36, 44, FontWeight.SemiBold),
        headlineLarge = material(32, 40, FontWeight.SemiBold),
        headlineMedium = okouStyle(family, 28, FontWeight.SemiBold),
        headlineSmall = material(24, 32, FontWeight.SemiBold),
        titleLarge = okouStyle(family, 22, FontWeight.SemiBold),
        titleMedium = okouStyle(family, 17, FontWeight.SemiBold),
        titleSmall = okouStyle(family, 15, FontWeight.Medium),
        bodyLarge = okouStyle(family, 17, FontWeight.Normal),
        bodyMedium = okouStyle(family, 15, FontWeight.Normal),
        bodySmall = okouStyle(family, 13, FontWeight.Normal),
        labelLarge = okouStyle(family, 15, FontWeight.Medium),
        labelMedium = okouStyle(family, 12, FontWeight.Normal),
        labelSmall = okouStyle(family, 11, FontWeight.Normal),
    )
}

/** An iOS text style: Geist at [size] sp, Geist's natural line height and no tracking. */
fun okouStyle(family: FontFamily, size: Int, weight: FontWeight = FontWeight.Normal) =
    TextStyle(
        fontFamily = family,
        fontWeight = weight,
        fontSize = size.sp,
        lineHeight = (size * OkouLineHeightRatio).sp,
        letterSpacing = 0.sp,
    )

/** iOS Large title 34 (a screen's own title where no bar names it); Material has no 34 sp slot. */
fun okouLargeTitle(family: FontFamily) = okouStyle(family, 34, FontWeight.SemiBold)

/** iOS Title 3 (a card or panel that is the page's subject); Material has no 20 sp slot. */
fun okouTitle3(family: FontFamily) =
    TextStyle(
        fontFamily = family,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = 0.sp,
    )

/** iOS Callout 16 (a step quieter than Body: composer controls, chat cards). */
fun okouCallout(family: FontFamily) = okouStyle(family, 16)

/**
 * Code in Markdown and code blocks, as iOS `OkouMarkdownStyle` and the Web draw it: Body's mono
 * face at 85 % (14.45 sp) on a 1.45 line height.
 */
fun okouCode(family: FontFamily) =
    TextStyle(
        fontFamily = family,
        fontWeight = FontWeight.Normal,
        fontSize = OkouCodeSize.sp,
        lineHeight = (OkouCodeSize * OkouCodeLineHeightRatio).sp,
        letterSpacing = 0.sp,
    )

/** Body 17 × 0.85, the size of code beside reading text. */
const val OkouCodeSize = 17f * 0.85f
/**
 * The Web's and iOS's code line height (`.lineSpacing(.fontScaled(0.15))` over Geist Mono's 1.3).
 */
const val OkouCodeLineHeightRatio = 1.45f

/**
 * Corners from iOS `OkouRadius`, for the Material components that read each slot:
 * - extraSmall = control 14: text fields (iOS `OkouTextFieldStyle`), menus, snackbars, tooltips;
 * - small = small 8: chips' default and the app's small boxes (Okou chips pass a capsule);
 * - medium = chat 16: cards in a list or transcript;
 * - large = card 20: large cards; extraLarge = sheet 28: sheets and dialogs.
 *
 * Buttons, FABs, switches and segments keep Material's full capsule.
 */
val OkouShapes =
    Shapes(
        extraSmall = RoundedCornerShape(OkouRadius.control),
        small = RoundedCornerShape(OkouRadius.small),
        medium = RoundedCornerShape(OkouRadius.chat),
        large = RoundedCornerShape(OkouRadius.card),
        extraLarge = RoundedCornerShape(OkouRadius.sheet),
    )

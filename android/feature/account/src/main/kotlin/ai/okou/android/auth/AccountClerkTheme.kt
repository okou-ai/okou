package ai.okou.android.auth

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouRadius
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import com.clerk.api.ui.ClerkColors
import com.clerk.api.ui.ClerkDesign
import com.clerk.api.ui.ClerkTheme
import com.clerk.api.ui.ClerkTypography

@Composable
internal fun accountClerkTheme(muted: Color, border: Color): ClerkTheme {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val okou = LocalOkouColors.current
    return ClerkTheme(
        colors =
            ClerkColors(
                // Clerk shares primary between text actions and filled buttons.
                primary = okou.tokens.brandText,
                primaryForeground = colors.background,
                background = colors.background,
                foreground = colors.onBackground,
                input = okou.fieldFill.compositeOver(colors.background),
                inputForeground = colors.onSurface,
                muted = muted,
                mutedForeground = colors.onSurfaceVariant,
                border = border,
                ring = colors.onSurface,
                danger = colors.error,
                secondaryButtonBackground = okou.tonalFill.compositeOver(colors.background),
                secondaryButtonForeground = colors.onSurface,
                shadow = Color.Transparent,
            ),
        design = ClerkDesign(borderRadius = OkouRadius.control),
        typography =
            ClerkTypography(
                displaySmall = type.displaySmall,
                headlineLarge = type.headlineLarge,
                headlineMedium = type.headlineMedium,
                headlineSmall = type.headlineSmall,
                titleMedium = type.titleMedium,
                titleSmall = type.titleSmall,
                bodyLarge = type.bodyLarge,
                bodyMedium = type.bodyMedium,
                bodySmall = type.bodySmall,
                labelMedium = type.labelMedium,
                labelSmall = type.labelSmall,
            ),
    )
}

package ai.okou.android.designsystem.components.actions

import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight

/**
 * iOS `OkouProviderButtonStyle` on Material's OutlinedButton: a full-width sign-in provider action,
 * 52 dp tall, `card` fill with the `control-border` hairline on a 14 dp corner, Body medium (17 sp)
 * ink label, 16 dp sideways and 12 dp vertical padding.
 */
@Composable
fun OkouProviderButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val tokens = LocalOkouColors.current.tokens
    val label = tokens.foreground
    val alpha = OkouButtonDefaults.DisabledAlpha
    val style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)
    WithButtonFocusOutline(MaterialTheme.colorScheme.onSurface) {
        OutlinedButton(
            onClick = onClick,
            modifier = modifier.fillMaxWidth().heightIn(min = OkouControl.largeHeight),
            enabled = enabled,
            shape = RoundedCornerShape(OkouRadius.control),
            colors =
                ButtonColors(
                    containerColor = tokens.card,
                    contentColor = label,
                    disabledContainerColor = tokens.card,
                    disabledContentColor = label.copy(alpha = alpha),
                ),
            border =
                BorderStroke(
                    OkouSpace.hairline,
                    if (enabled) tokens.controlBorder else tokens.controlBorder.copy(alpha = alpha),
                ),
            contentPadding = PaddingValues(horizontal = OkouSpace.lg, vertical = OkouSpace.md),
        ) {
            val row = this
            CompositionLocalProvider(LocalTextStyle provides style) { row.content() }
        }
    }
}

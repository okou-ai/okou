package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** `OkouBanner`'s tone: a problem only lifts the text from supporting grey to the text color. */
enum class OkouBannerTone {
    Status,
    Problem,
}

/**
 * iOS `OkouBanner`: a status line in a screen's flow (sync delayed, a draft that could not be
 * saved, a stop that did not confirm). A `tonalFill` card at the chat radius (16), a 16 dp glyph,
 * one 13 sp footnote sentence, at most a couple of footnote-semibold ink text actions
 * ([OkouBannerAction]) and an optional ✕. It is never red and never a coloured fill. Material has
 * no in-flow banner of this weight, so it is ported.
 */
@Composable
fun OkouBanner(
    message: String,
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    tone: OkouBannerTone = OkouBannerTone.Status,
    onDismiss: (() -> Unit)? = null,
    textModifier: Modifier = Modifier,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    val tokens = LocalOkouColors.current.tokens
    val textColor =
        if (tone == OkouBannerTone.Problem) tokens.foreground else tokens.mutedForeground
    val footnote = OkouStatusType.footnote
    // One footnote line, so the glyph and the ✕ centre on the message's first line.
    val line = with(LocalDensity.current) { footnote.lineHeight.toDp() }
    val shape = RoundedCornerShape(OkouRadius.chat)
    Row(
        modifier
            .fillMaxWidth()
            .background(LocalOkouColors.current.tonalFill, shape)
            .padding(start = OkouSpace.md, end = if (onDismiss == null) OkouSpace.md else 0.dp)
            .padding(vertical = OkouSpace.ten),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.height(line), contentAlignment = Alignment.Center) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.inline),
                tint = textColor,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(OkouSpace.six)) {
            Text(message, textModifier, color = textColor, style = footnote)
            if (actions != null) {
                CompositionLocalProvider(
                    LocalContentColor provides tokens.foreground,
                    LocalTextStyle provides footnote.copy(fontWeight = FontWeight.SemiBold),
                ) {
                    // Leave room for Compose's expanded touch targets between wrapped actions.
                    val rowGap = maxOf(OkouSpace.sm, OkouControl.minimumTarget - line)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(OkouSpace.lg),
                        verticalArrangement = Arrangement.spacedBy(rowGap),
                        content = actions,
                    )
                }
            }
        }
        if (onDismiss != null) {
            val label = stringResource(R.string.chat_feedback_dismiss)
            // A full-width target one line tall; Compose extends its touch bounds to 48 dp.
            Box(
                Modifier.width(OkouControl.minimumTarget)
                    .height(line)
                    .clickable(role = Role.Button, onClick = onDismiss)
                    .semantics { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(R.drawable.okou_ic_close),
                    contentDescription = null,
                    modifier = Modifier.size(OkouIconSize.inline),
                    tint = tokens.mutedForeground,
                )
            }
        }
    }
}

/**
 * One of [OkouBanner]'s actions: plain footnote-semibold ink text, as iOS's plain buttons there.
 * The weight, not a brand color, marks the action.
 */
@Composable
fun OkouBannerAction(label: String, onClick: () -> Unit, enabled: Boolean = true) {
    val color = LocalContentColor.current
    Text(
        label,
        Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        color = if (enabled) color else color.copy(alpha = DisabledAlpha),
        style = LocalTextStyle.current,
    )
}

internal const val DisabledAlpha = 0.38f

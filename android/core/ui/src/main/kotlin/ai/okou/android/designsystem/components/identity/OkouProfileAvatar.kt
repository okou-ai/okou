package ai.okou.android.designsystem.components.identity

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp

/**
 * iOS `OkouProfileAvatar`: the signed-in person's photo in a circle with a hairline edge, so a
 * white photo still reads on a white surface. Without a photo ([image] null) it shows the web's
 * `UserAvatar` fallback: the name's initial in medium supporting text, about a third of the circle
 * (36 %), on the `muted` fill. Until the account has a name the circle stays empty, so no stand-in
 * letter shows and changes. Decorative: the button around it names the action.
 */
@Composable
fun OkouProfileAvatar(
    initial: String?,
    size: Dp,
    modifier: Modifier = Modifier,
    image: (@Composable BoxScope.() -> Unit)? = null,
) {
    val okou = LocalOkouColors.current
    val fontSize = with(LocalDensity.current) { (size * ProfileInitialRatio).toSp() }
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(if (image != null) okou.fillHover else okou.tokens.brandSubtle)
            // Only a photo needs an edge: a white one would melt into the page.
            .then(
                if (image == null) Modifier
                else Modifier.border(OkouSpace.hairline, okou.tokens.border, CircleShape),
            )
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        if (image != null) {
            image()
        } else if (initial != null) {
            Text(
                initial,
                color = okou.tokens.brandText,
                style =
                    MaterialTheme.typography.labelLarge.copy(
                        fontSize = fontSize,
                        lineHeight = fontSize,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.sp,
                    ),
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

private const val ProfileInitialRatio = 0.36f

/** The account initial: the first letter of the name, else of the email. */
fun okouAccountInitial(name: String?, email: String?): String? =
    (name?.trim()?.firstOrNull() ?: email?.trim()?.firstOrNull())?.uppercaseChar()?.toString()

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
 * Displays the signed-in user's avatar in a circle. The [image] slot takes precedence over the
 * supplied [initial]. If both are null, the circle is empty. [okouAccountInitial] uses the account
 * name for the initial and falls back to the email address when the name is missing or blank.
 *
 * A hairline border keeps white photos visible on white surfaces. The initial uses medium
 * `brandText` at 36% of the circle's diameter on `brandSubtle` with no border. The avatar is
 * decorative. The surrounding button provides the accessible label.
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

/** The account initial: the first grapheme of the name, else of the email. */
fun okouAccountInitial(name: String?, email: String?): String? =
    okouAvatarInitial(name) ?: okouAvatarInitial(email)

package ai.okou.android.designsystem.components.navigationandsearch

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.actions.OkouFloatingControlDefaults
import ai.okou.android.designsystem.components.actions.okouFloatingContainer
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * iOS `OkouSearchBar` on Material's search bar pieces: the input field's capsule
 * ([SearchBarDefaults.inputFieldShape]) at the 48 dp target (iOS 44 pt), on the floating controls'
 * surface and edge, since iOS draws it as one of its glass controls. As on iOS, the Lucide `search`
 * glyph (20 dp) and the prompt read in the `placeholder` grey, 16 dp in from the capsule's ends
 * with 8 dp between glyph and text, in the body role.
 */
object OkouSearchBarDefaults {
    val Height: Dp = 48.dp
    val IconSize: Dp = OkouIconSize.standard
    val HorizontalPadding: Dp = OkouSpace.lg
    val IconSpacing: Dp = OkouSpace.sm

    @OptIn(ExperimentalMaterial3Api::class)
    val shape: Shape
        @Composable get() = SearchBarDefaults.inputFieldShape

    val containerColor: Color
        @Composable get() = OkouFloatingControlDefaults.containerColor

    /** The glyph and prompt colour: iOS `OkouColor.placeholder`. */
    val placeholderColor: Color
        @Composable get() = LocalOkouColors.current.placeholder

    /** Lucide `search` at 20 dp in the placeholder grey. */
    @Composable
    fun SearchIcon(modifier: Modifier = Modifier) {
        Icon(
            painterResource(R.drawable.okou_ic_search),
            contentDescription = null,
            modifier = modifier.size(IconSize),
            tint = placeholderColor,
        )
    }
}

/**
 * The search capsule. [content] is the field (or a static prompt); [leading] replaces the search
 * glyph (an in-field Back, for example). With [onClick] the whole capsule is one button.
 */
@Composable
fun OkouSearchBar(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    height: Dp = OkouSearchBarDefaults.Height,
    shape: Shape = OkouSearchBarDefaults.shape,
    startPadding: Dp = OkouSearchBarDefaults.HorizontalPadding,
    endPadding: Dp = OkouSearchBarDefaults.HorizontalPadding,
    iconSpacing: Dp = OkouSearchBarDefaults.IconSpacing,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.spacedBy(iconSpacing),
    leading: (@Composable () -> Unit)? = { OkouSearchBarDefaults.SearchIcon() },
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier
            .height(height)
            .clip(shape)
            .okouFloatingContainer(shape)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = null,
                        indication = ripple(focusRingShape = shape),
                        role = Role.Button,
                        onClick = onClick,
                    )
                } else Modifier,
            )
            .padding(start = startPadding, end = endPadding),
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.invoke()
        content()
    }
}

/** iOS `OkouSearchBar(prompt:)`: the capsule as a button whose label is the prompt alone. */
@Composable
fun OkouSearchBar(prompt: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    OkouSearchBar(modifier = modifier, onClick = onClick) {
        Text(
            prompt,
            Modifier.weight(1f),
            color = OkouSearchBarDefaults.placeholderColor,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

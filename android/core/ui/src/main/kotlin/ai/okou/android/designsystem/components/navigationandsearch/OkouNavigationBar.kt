package ai.okou.android.designsystem.components.navigationandsearch

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.foundations.OkouIconSize
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow

/**
 * iOS `OkouNavigationBar` on Android: Material's small (or centre-aligned) [TopAppBar], themed as
 * the iOS inline bar. The bar is the page's own colour with no divider, as iOS draws it; the title
 * is the iOS inline title's role (Headline, Material `titleMedium`); bar buttons are plain Material
 * [IconButton]s with 20 dp Lucide glyphs in `onSurface`, so Back matches the actions beside it.
 * Back stays Android's `arrow-left`, auto-mirrored, on system Back's target.
 */
object OkouTopAppBarDefaults {
    /** The iOS inline navigation title (Headline): Material `titleMedium`, semibold. */
    val titleStyle: TextStyle
        @Composable get() = MaterialTheme.typography.titleMedium

    /** A bar glyph: the Lucide 20 dp set inside Material's 48 dp icon button. */
    val iconSize = OkouIconSize.toolbar

    /** The page's colour at rest and under scrolled content: iOS bars carry no tint or edge. */
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun colors(containerColor: Color = MaterialTheme.colorScheme.background): TopAppBarColors {
        val content = MaterialTheme.colorScheme.onSurface
        return TopAppBarDefaults.topAppBarColors(
            containerColor = containerColor,
            scrolledContainerColor = containerColor,
            navigationIconContentColor = content,
            titleContentColor = content,
            actionIconContentColor = content,
        )
    }
}

/**
 * Material's top app bar with Okou's theme: [title] in the iOS inline title role, one line. Pass
 * [centered] for the iOS layout where the title sits between the bar's buttons. [titleModifier] is
 * for the title text itself, such as a focus target on opening.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OkouTopAppBar(
    title: String,
    modifier: Modifier = Modifier,
    titleModifier: Modifier = Modifier,
    centered: Boolean = false,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    containerColor: Color = MaterialTheme.colorScheme.background,
    windowInsets: WindowInsets = TopAppBarDefaults.windowInsets,
) {
    val heading: @Composable () -> Unit = {
        Text(
            title,
            titleModifier.semantics { heading() },
            style = OkouTopAppBarDefaults.titleStyle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    val colors = OkouTopAppBarDefaults.colors(containerColor)
    if (centered) {
        CenterAlignedTopAppBar(
            title = heading,
            modifier = modifier,
            navigationIcon = navigationIcon,
            actions = actions,
            windowInsets = windowInsets,
            colors = colors,
        )
    } else {
        TopAppBar(
            title = heading,
            modifier = modifier,
            navigationIcon = navigationIcon,
            actions = actions,
            windowInsets = windowInsets,
            colors = colors,
        )
    }
}

/** A bar button: Material's 48 dp [IconButton] with a 20 dp Lucide glyph in `onSurface`. */
@Composable
fun OkouTopAppBarIconButton(
    @DrawableRes icon: Int,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    IconButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        colors =
            IconButtonDefaults.iconButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
    ) {
        Icon(
            painterResource(icon),
            contentDescription,
            modifier = Modifier.size(OkouTopAppBarDefaults.iconSize),
        )
    }
}

/** Back in a bar: Lucide `arrow-left` (Android's Back glyph, auto-mirrored). */
@Composable
fun OkouNavigationBackButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String = stringResource(R.string.okou_back),
) {
    OkouTopAppBarIconButton(
        R.drawable.okou_ic_arrow_back,
        contentDescription,
        onClick,
        modifier,
        enabled,
    )
}

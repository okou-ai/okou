package ai.okou.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.onConsumedWindowInsetsChanged
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * A full-screen page's ground. [color] fills the window from edge to edge, under the system bars,
 * and only the content is inset: below the status bar, inside a cutout, and above the keyboard.
 *
 * The gesture bar is left to the content, which either scrolls under it ([pageBottomInset] after
 * `verticalScroll`, or [rememberPageBottomInset] for a lazy list) or stops above it
 * ([pageBottomInset] on content that does not scroll).
 */
@Composable fun Modifier.pageGround(color: Color): Modifier = background(color).pageInsets()

/** [pageGround]'s insets alone, for a page whose ground its container paints. */
@Composable fun Modifier.pageInsets(): Modifier = windowInsetsPadding(PageBarInsets).imePadding()

/** The insets of a bar pinned at a page's top, whose own color continues through the status bar. */
val PageBarInsets: WindowInsets
    @Composable
    get() = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)

/** Keeps content above the gesture bar, wherever a parent has not already done so. */
@Composable
fun Modifier.pageBottomInset(): Modifier =
    windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))

/** What the gesture bar still covers at the end of a page that scrolls under it. */
@Stable
class PageBottomInset internal constructor(insets: WindowInsets, density: Density) {
    private var consumed by mutableStateOf(WindowInsets(0, 0, 0, 0))

    /** Goes on the scrolling content, or a parent of it, to leave out what is already inset. */
    val modifier: Modifier = Modifier.onConsumedWindowInsetsChanged { consumed = it }

    val height: Dp by derivedStateOf {
        with(density) { insets.exclude(consumed).getBottom(this).toDp() }
    }

    fun contentPadding(
        top: Dp = 0.dp,
        bottom: Dp = 0.dp,
        horizontal: Dp = 0.dp,
    ): PaddingValues = PageContentPadding(this, top, bottom, horizontal)
}

@Composable
fun rememberPageBottomInset(): PageBottomInset {
    val insets = WindowInsets.safeDrawing
    val density = LocalDensity.current
    return remember(insets, density) { PageBottomInset(insets, density) }
}

// Read while the list is measured, so a moving inset does not recompose it.
private data class PageContentPadding(
    private val inset: PageBottomInset,
    private val top: Dp,
    private val bottom: Dp,
    private val horizontal: Dp,
) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp = horizontal

    override fun calculateTopPadding(): Dp = top

    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp = horizontal

    override fun calculateBottomPadding(): Dp = bottom + inset.height
}

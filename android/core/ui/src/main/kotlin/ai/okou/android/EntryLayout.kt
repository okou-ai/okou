package ai.okou.android

import ai.okou.android.designsystem.components.identity.OkouWordmark
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** iOS `SignInPage`'s page inset (`OkouControl.pageInset`, 24 pt). */
val EntryPageInset = OkouSpace.xxl

/** iOS `SignInPage`'s gap between the brand, its flexible room and the content (`hero`). */
private val EntryHero = 48.dp

/** The page's insets; a short window moves the brand up. */
fun entryPagePadding(shortWindow: Boolean): PaddingValues {
    val vertical = if (shortWindow) OkouSpace.md else EntryPageInset
    return PaddingValues(horizontal = EntryPageInset, vertical = vertical)
}

/**
 * iOS `SignInPage`'s stack, `VStack(spacing: hero) { brand; Spacer(min: xl); content; Spacer }`:
 * the brand at the top and the content in the middle of the room left under it, never closer to the
 * brand than `hero + xl + hero`. A short window keeps one small gap instead, and content for
 * [reading] starts one gap under the brand, so that what arrives at its end never moves it.
 */
private class EntryPageArrangement(shortWindow: Boolean, private val reading: Boolean) :
    Arrangement.Vertical {
    private val above: Dp =
        when {
            shortWindow -> OkouSpace.lg
            reading -> EntryHero
            else -> EntryHero * 2
        }
    private val below: Dp = if (shortWindow || reading) 0.dp else EntryHero
    private val room: Dp = if (shortWindow || reading) 0.dp else OkouSpace.xl

    override val spacing = above + below + room * 2

    override fun Density.arrange(totalSize: Int, sizes: IntArray, outPositions: IntArray) {
        val brand = sizes.getOrElse(0) { 0 }
        val content = sizes.getOrElse(1) { 0 }
        val free =
            if (reading) 0
            else (totalSize - brand - content - above.roundToPx() - below.roundToPx()) / 2
        if (sizes.isNotEmpty()) outPositions[0] = 0
        if (sizes.size > 1)
            outPositions[1] = brand + above.roundToPx() + maxOf(room.roundToPx(), free)
    }
}

/**
 * Every page before the app itself, as iOS `SignInPage`: the brand at the top leading edge, so it
 * never moves from one page to the next, and the page's content below it, leading-aligned at the
 * readable width and standing in the middle of the room the brand leaves. With a [footer], which
 * stays pinned, the content is there to be read: it starts under the brand and scrolls by keyboard.
 */
@Composable
fun EntryPage(
    footer: (@Composable () -> Unit)? = null,
    scroll: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val shortWindow = isShortWindowHeight(currentWindowSizeDp().height)
    val width =
        Modifier.widthIn(max = OkouControl.readableWidth + EntryPageInset * 2).fillMaxWidth()
    Column(
        Modifier.fillMaxSize().pageGround(MaterialTheme.colorScheme.background),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BoxWithConstraints(
            Modifier.weight(1f).fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            val scrollable =
                if (footer == null) Modifier.verticalScroll(scroll)
                else Modifier.keyboardReadingScroll(scroll)
            Column(
                scrollable
                    .then(width)
                    .heightIn(min = maxHeight)
                    .then(if (footer == null) Modifier.pageBottomInset() else Modifier)
                    .padding(entryPagePadding(shortWindow)),
                verticalArrangement = EntryPageArrangement(shortWindow, reading = footer != null),
            ) {
                EntryBrand()
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.xl),
                    content = content,
                )
            }
        }
        if (footer != null) {
            Box(
                width
                    .pageBottomInset()
                    .padding(horizontal = EntryPageInset, vertical = OkouSpace.md),
            ) {
                footer()
            }
        }
    }
}

/** The brand line of an [EntryPage]: the wordmark in a touch target's height. */
@Composable
fun EntryBrand(modifier: Modifier = Modifier) {
    Box(
        modifier.heightIn(min = OkouControl.minimumTarget),
        contentAlignment = Alignment.CenterStart,
    ) {
        OkouWordmark()
    }
}

/**
 * An [EntryPage]'s title and what it means, as iOS workspace sign-in: Title 2 semibold over
 * Subheadline in the muted grey. [trailing] follows the title without moving it.
 */
@Composable
fun EntryHeading(title: String, detail: String?, trailing: (@Composable () -> Unit)? = null) {
    val typography = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.xl)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
        ) {
            Text(
                title,
                Modifier.weight(1f, fill = false).semantics {
                    heading()
                    liveRegion = LiveRegionMode.Polite
                },
                color = colors.onSurface,
                style = typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
            )
            trailing?.invoke()
        }
        if (detail != null)
            Text(detail, style = typography.bodyMedium, color = colors.onSurfaceVariant)
    }
}

package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.statusandfeedback.OkouEmptyStateDefaults
import ai.okou.android.designsystem.components.statusandfeedback.OkouEmptyStateMark
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified

val workspaceSearchEmptyBottomPadding = 24.dp
val workspaceHubListBottomPadding = 20.dp

/** The glyph a failed read shows by default: Lucide `circle-alert`. */
@DrawableRes val ContentReadFailureIcon: Int = R.drawable.okou_ic_circle_alert

/** The glyph a search without results shows, as on iOS. A list with nothing in it names its own. */
@DrawableRes val ContentEmptyIcon: Int = R.drawable.okou_ic_search

@Composable
fun ContentReadFeedback(@StringRes message: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(message),
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

enum class ContentIllustrationLayout {
    Viewport,
    Section,
    Panel,
}

/**
 * A failed read in a screen or panel, drawn as iOS `OkouEmptyState`: the glyph on its 52 dp
 * `state-hover` circle, a 17 sp medium title and the Try again [action] 16 dp below. Never red.
 */
@Composable
fun ContentReadFailure(
    @StringRes message: Int,
    modifier: Modifier = Modifier,
    failureLayout: ContentIllustrationLayout = ContentIllustrationLayout.Viewport,
    @DrawableRes icon: Int = ContentReadFailureIcon,
    action: (@Composable () -> Unit)? = null,
) {
    ContentIllustration(
        icon,
        "content-read-failure-illustration",
        message,
        modifier,
        failureLayout,
        action = action,
    )
}

/**
 * An empty list or page, drawn as iOS `OkouEmptyState`: the glyph on its 52 dp `state-hover`
 * circle, a 17 sp medium title, an optional 15 sp muted [supportingText] and an [action], centred
 * in the viewport. Where the viewport has no room for the glyph, the text stands alone at the
 * leading edge, as iOS's empty list rows.
 */
@Composable
fun ContentEmpty(
    @StringRes message: Int,
    viewportHeight: Dp,
    modifier: Modifier = Modifier,
    illustrationLayout: ContentIllustrationLayout = ContentIllustrationLayout.Viewport,
    @StringRes supportingText: Int? = null,
    horizontalInset: Dp = 0.dp,
    leadingContent: (@Composable () -> Unit)? = null,
    @DrawableRes icon: Int = ContentEmptyIcon,
    picture: (@Composable () -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
) {
    ContentIllustration(
        icon,
        "content-empty-illustration",
        message,
        modifier,
        illustrationLayout,
        viewportHeight,
        leadingContent,
        supportingText,
        action,
        textOnlyIfNeeded = true,
        horizontalInset = horizontalInset,
        picture = picture,
    )
}

private enum class IllustrationSlot {
    Leading,
    Label,
    Action,
    Art,
    Picture,
}

@Composable
private fun ContentIllustration(
    @DrawableRes icon: Int,
    tag: String,
    @StringRes message: Int,
    modifier: Modifier,
    illustrationLayout: ContentIllustrationLayout,
    viewportHeight: Dp = Dp.Unspecified,
    leadingContent: (@Composable () -> Unit)? = null,
    @StringRes supportingText: Int? = null,
    action: (@Composable () -> Unit)? = null,
    textOnlyIfNeeded: Boolean = false,
    horizontalInset: Dp = 0.dp,
    picture: (@Composable () -> Unit)? = null,
) {
    val fillsViewport = illustrationLayout == ContentIllustrationLayout.Viewport
    val panel = illustrationLayout == ContentIllustrationLayout.Panel
    val title = stringResource(message)
    val summary = supportingText?.let { stringResource(it) }
    val titleStyle = OkouEmptyStateDefaults.titleStyle
    val supportingStyle = OkouEmptyStateDefaults.descriptionStyle
    val colors = MaterialTheme.colorScheme
    val textMeasurer = if (textOnlyIfNeeded) rememberTextMeasurer(cacheSize = 2) else null
    SubcomposeLayout(modifier) { constraints ->
        // A scrollable caller can pass its visible height independently of its scroll extent.
        val viewport =
            when {
                viewportHeight.isSpecified -> viewportHeight.roundToPx()
                constraints.hasBoundedHeight -> constraints.maxHeight
                else -> constraints.minHeight
            }
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val leading = leadingContent?.let {
            subcompose(IllustrationSlot.Leading) { Box { it() } }.single().measure(loose)
        }
        val leadingHeight = leading?.height ?: 0
        val inset = if (panel && textOnlyIfNeeded) 0 else OkouSpace.lg.roundToPx()
        val sideInset = horizontalInset.roundToPx().coerceAtMost(loose.maxWidth / 2)
        val contentBounds = loose.copy(maxWidth = loose.maxWidth - 2 * sideInset)
        // iOS keeps the title and description within 300 dp.
        val readable = OkouControl.emptyStateWidth.roundToPx().coerceAtMost(contentBounds.maxWidth)
        val centredBounds = contentBounds.copy(maxWidth = readable)
        val labelBounds =
            if (constraints.hasBoundedHeight) {
                centredBounds.copy(
                    maxHeight =
                        (centredBounds.maxHeight - leadingHeight - 2 * inset).coerceAtLeast(0),
                )
            } else centredBounds
        val descriptionGap = OkouSpace.xs.roundToPx()
        fun measureLabel(plain: Boolean) =
            subcompose(IllustrationSlot.Label) {
                    Column(
                        horizontalAlignment =
                            if (plain) Alignment.Start else Alignment.CenterHorizontally,
                    ) {
                        Text(
                            title,
                            Modifier.semantics {
                                if (textOnlyIfNeeded) heading()
                                liveRegion = LiveRegionMode.Polite
                            },
                            color = colors.onSurface,
                            style =
                                if (plain) titleStyle.copy(textAlign = TextAlign.Start)
                                else titleStyle,
                        )
                        if (summary != null) {
                            Spacer(Modifier.height(OkouSpace.xs))
                            Text(
                                summary,
                                color = colors.onSurfaceVariant,
                                style =
                                    if (plain) supportingStyle.copy(textAlign = TextAlign.Start)
                                    else supportingStyle,
                            )
                        }
                    }
                }
                .single()
                .measure(if (plain) contentBounds else labelBounds)

        val button = action?.let {
            subcompose(IllustrationSlot.Action) { Box { it() } }.single().measure(contentBounds)
        }
        // iOS spaces the glyph, the text and the actions 16 dp apart.
        val gap = OkouSpace.lg.roundToPx()
        val buttonSpace = if (button == null) 0 else gap + button.height
        val failureLabel = if (textOnlyIfNeeded) null else measureLabel(plain = false)
        // Reserve the centered text before deciding whether the glyph fits. The displayed label
        // and action each have a single composition, including when the layout is text only.
        val labelHeight =
            if (textMeasurer == null) checkNotNull(failureLabel).height
            else {
                val titleHeight =
                    textMeasurer.measure(title, titleStyle, constraints = labelBounds).size.height
                val summaryHeight =
                    summary?.let {
                        descriptionGap +
                            textMeasurer
                                .measure(it, supportingStyle, constraints = labelBounds)
                                .size
                                .height
                    } ?: 0
                titleHeight + summaryHeight
            }
        val artRoom = viewport - leadingHeight - labelHeight - buttonSpace - 2 * inset
        val mark = OkouControl.emptyStateMark.roundToPx()
        fun fits(height: Int) =
            if (textOnlyIfNeeded) height + gap <= artRoom
            else (!fillsViewport && !constraints.hasBoundedHeight) || height + gap <= artRoom
        // A picture gives way to the glyph, and the glyph to the text alone, as the room shrinks.
        val drawn = picture?.let {
            subcompose(IllustrationSlot.Picture) { Box(Modifier.testTag(tag)) { it() } }
                .single()
                .measure(centredBounds)
                .takeIf { placeable -> fits(placeable.height) }
        }
        val art =
            drawn
                ?: if (fits(mark)) {
                    subcompose(IllustrationSlot.Art) {
                            OkouEmptyStateMark(icon, Modifier.testTag(tag))
                        }
                        .single()
                        .measure(Constraints.fixed(mark, mark))
                } else null
        val plain = art == null && textOnlyIfNeeded
        val text = failureLabel ?: measureLabel(plain)
        val topInset = if (plain && !panel) OkouSpace.xxl.roundToPx() else inset
        val textOffset = if (art == null) 0 else art.height + gap
        val needed = leadingHeight + topInset + inset + textOffset + text.height + buttonSpace
        val height =
            constraints.constrainHeight(if (fillsViewport) maxOf(viewport, needed) else needed)
        val spare =
            if (fillsViewport || !textOnlyIfNeeded) (height - needed).coerceAtLeast(0) else 0
        // Centred in the space, as iOS `OkouEmptyState`.
        val top = leadingHeight + topInset + if (plain) 0 else spare / 2
        layout(constraints.maxWidth, height) {
            leading?.placeRelative(0, 0)
            art?.placeRelative((constraints.maxWidth - art.width) / 2, top)
            val textStart = if (plain) sideInset else (constraints.maxWidth - text.width) / 2
            text.placeRelative(textStart, top + textOffset)
            if (button != null) {
                val buttonStart =
                    if (plain) sideInset else (constraints.maxWidth - button.width) / 2
                button.placeRelative(buttonStart, top + textOffset + text.height + gap)
            }
        }
    }
}

/** A failed read's glyph on its soft circle, for layouts that place the parts themselves. */
@Composable
fun ReadFailureIllustration(modifier: Modifier = Modifier) {
    OkouEmptyStateMark(ContentReadFailureIcon, modifier)
}

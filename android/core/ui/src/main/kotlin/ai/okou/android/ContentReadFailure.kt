package ai.okou.android

import ai.okou.android.core.ui.R
import android.graphics.BlurMaskFilter
import android.graphics.Paint
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.core.graphics.scale
import kotlin.math.roundToInt

val workspaceSearchEmptyBottomPadding = 24.dp
val workspaceHubListBottomPadding = 20.dp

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

@Composable
fun ContentReadFailure(
    @StringRes message: Int,
    modifier: Modifier = Modifier,
    failureLayout: ContentIllustrationLayout = ContentIllustrationLayout.Viewport,
    action: (@Composable () -> Unit)? = null,
) {
    ContentIllustration(
        R.drawable.okou_load_failed,
        "content-read-failure-illustration",
        message,
        modifier,
        failureLayout,
        action = action,
    )
}

@Composable
fun ContentEmpty(
    @StringRes message: Int,
    viewportHeight: Dp,
    modifier: Modifier = Modifier,
    illustrationLayout: ContentIllustrationLayout = ContentIllustrationLayout.Viewport,
    @StringRes supportingText: Int? = null,
    horizontalInset: Dp = 0.dp,
    leadingContent: (@Composable () -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
) {
    ContentIllustration(
        R.drawable.okou_content_empty,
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
    )
}

private enum class IllustrationSlot {
    Leading,
    Label,
    Action,
    Art,
}

@Composable
private fun ContentIllustration(
    @DrawableRes artwork: Int,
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
) {
    val fillsViewport = illustrationLayout == ContentIllustrationLayout.Viewport
    val panel = illustrationLayout == ContentIllustrationLayout.Panel
    val compact = panel || isShortWindowHeight()
    val bitmap = ImageBitmap.imageResource(artwork)
    val aspectRatio = bitmap.width.toFloat() / bitmap.height
    val title = stringResource(message)
    val summary = supportingText?.let { stringResource(it) }
    val titleStyle = MaterialTheme.typography.titleMedium.copy(textAlign = TextAlign.Center)
    val supportingStyle = MaterialTheme.typography.bodyMedium.copy(textAlign = TextAlign.Center)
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
        val inset = if (panel && textOnlyIfNeeded) 0 else 16.dp.roundToPx()
        val sideInset = horizontalInset.roundToPx().coerceAtMost(loose.maxWidth / 2)
        val contentBounds = loose.copy(maxWidth = loose.maxWidth - 2 * sideInset)
        val labelBounds =
            if (constraints.hasBoundedHeight) {
                contentBounds.copy(
                    maxHeight =
                        (contentBounds.maxHeight - leadingHeight - 2 * inset).coerceAtLeast(0),
                )
            } else contentBounds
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
                            Spacer(Modifier.height(6.dp))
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
        val buttonGap = 8.dp.roundToPx()
        val buttonSpace = if (button == null) 0 else buttonGap + button.height
        val failureLabel = if (textOnlyIfNeeded) null else measureLabel(plain = false)
        // Reserve the centered text before choosing an art size. The displayed label and action
        // each have a single composition, including when the layout switches to text only.
        val labelHeight =
            if (textMeasurer == null) checkNotNull(failureLabel).height
            else {
                val titleHeight =
                    textMeasurer.measure(title, titleStyle, constraints = labelBounds).size.height
                val summaryHeight =
                    summary?.let {
                        6.dp.roundToPx() +
                            textMeasurer
                                .measure(it, supportingStyle, constraints = labelBounds)
                                .size
                                .height
                    } ?: 0
                titleHeight + summaryHeight
            }
        val artRoom = viewport - leadingHeight - labelHeight - buttonSpace - 2 * inset

        fun artSize(compactSize: Boolean, heightLimit: Int = Int.MAX_VALUE): IntSize {
            val maxWidth = (if (compactSize) 112.dp else 160.dp).roundToPx()
            val maxHeight =
                if (textOnlyIfNeeded) {
                    minOf((if (compactSize) 91.dp else 130.dp).roundToPx(), heightLimit)
                } else heightLimit
            val width =
                minOf(
                    maxWidth,
                    contentBounds.maxWidth,
                    (maxHeight.coerceAtLeast(0) * aspectRatio).toInt(),
                )
            return IntSize(width, (width / aspectRatio).roundToInt())
        }

        val regularGap = 16.dp.roundToPx()
        val compactGap = 12.dp.roundToPx()
        val regularArt = artSize(compactSize = false)
        val compactArt = artSize(compactSize = true)
        val (size, gap) =
            when {
                !textOnlyIfNeeded -> {
                    // Failure artwork may shrink proportionally as space runs out.
                    val gap = if (compact) compactGap else regularGap
                    val heightLimit =
                        if (!fillsViewport && !constraints.hasBoundedHeight) Int.MAX_VALUE
                        else artRoom - gap
                    artSize(compact, heightLimit) to gap
                }
                !compact && regularArt.height + regularGap <= artRoom -> regularArt to regularGap
                compactArt.height + compactGap <= artRoom -> compactArt to compactGap
                else -> IntSize.Zero to 0
            }
        val art =
            if (size.width > 0 && size.height > 0) {
                subcompose(IllustrationSlot.Art) {
                        DecoratedIllustration(bitmap, Modifier.testTag(tag))
                    }
                    .single()
                    .measure(Constraints.fixed(size.width, size.height))
            } else null
        val plain = art == null && textOnlyIfNeeded
        val text = failureLabel ?: measureLabel(plain)
        val topInset = if (plain && !panel) 24.dp.roundToPx() else inset
        val textOffset = if (art == null) 0 else art.height + gap
        val needed = leadingHeight + topInset + inset + textOffset + text.height + buttonSpace
        val height =
            constraints.constrainHeight(if (fillsViewport) maxOf(viewport, needed) else needed)
        val spare =
            if (fillsViewport || !textOnlyIfNeeded) (height - needed).coerceAtLeast(0) else 0
        val top = leadingHeight + topInset + if (plain) 0 else spare * 2 / 5
        layout(constraints.maxWidth, height) {
            leading?.placeRelative(0, 0)
            art?.placeRelative((constraints.maxWidth - art.width) / 2, top)
            val textStart = if (plain) sideInset else (constraints.maxWidth - text.width) / 2
            text.placeRelative(textStart, top + textOffset)
            if (button != null) {
                val buttonStart =
                    if (plain) sideInset else (constraints.maxWidth - button.width) / 2
                button.placeRelative(buttonStart, top + textOffset + text.height + buttonGap)
            }
        }
    }
}

@Composable
fun ReadFailureIllustration(modifier: Modifier = Modifier) {
    DecoratedIllustration(ImageBitmap.imageResource(R.drawable.okou_load_failed), modifier)
}

@Composable
private fun DecoratedIllustration(
    bitmap: ImageBitmap,
    modifier: Modifier,
) {
    val edge =
        if (LocalOkouDarkMode.current) {
            Modifier.illustrationEdge(bitmap, MaterialTheme.colorScheme.onSurface)
        } else {
            Modifier
        }
    Image(bitmap, contentDescription = null, modifier = modifier.then(edge))
}

private fun Modifier.illustrationEdge(bitmap: ImageBitmap, color: Color): Modifier = drawWithCache {
    val width = size.width.roundToInt()
    val height = size.height.roundToInt()
    if (width == 0 || height == 0) return@drawWithCache onDrawWithContent { drawContent() }

    // Blur the transparent silhouette at its displayed size to keep the edge one dp wide.
    val scaled = bitmap.asAndroidBitmap().scale(width, height)
    val offset = IntArray(2)
    val paint =
        Paint().apply { maskFilter = BlurMaskFilter(1.dp.toPx(), BlurMaskFilter.Blur.NORMAL) }
    val mask = scaled.extractAlpha(paint, offset).asImageBitmap()
    val tint = ColorFilter.tint(color.copy(alpha = 0.38f))
    onDrawWithContent {
        drawImage(mask, Offset(offset[0].toFloat(), offset[1].toFloat()), colorFilter = tint)
        drawContent()
    }
}

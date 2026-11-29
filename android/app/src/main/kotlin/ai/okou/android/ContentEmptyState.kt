package ai.okou.android

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp

private val regularEmptyArt = DpSize(160.dp, 130.dp)
private val compactEmptyArt = DpSize(112.dp, 91.dp)
private val emptyPadding = 16.dp

@Composable
internal fun ContentEmptyState(@StringRes message: Int, modifier: Modifier = Modifier) {
    val label = stringResource(message)
    val color = MaterialTheme.colorScheme.onSurface
    val style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)
    val status = Modifier.semantics {
        heading()
        liveRegion = LiveRegionMode.Polite
    }
    val measureText = rememberTextMeasurer()
    val shortWindow = isShortWindowHeight()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val viewportHeight = if (constraints.hasBoundedHeight) maxHeight else minHeight
        val contentWidth = (maxWidth - emptyPadding * 2).coerceAtLeast(0.dp)
        val labelHeight =
            with(LocalDensity.current) {
                measureText
                    .measure(
                        label,
                        style,
                        constraints = Constraints(maxWidth = contentWidth.roundToPx()),
                    )
                    .size
                    .height
                    .toDp()
            }
        val artSpace = viewportHeight - emptyPadding * 2 - labelHeight
        val illustrationSize =
            when {
                !shortWindow && artSpace >= regularEmptyArt.height + 16.dp -> regularEmptyArt
                artSpace >= compactEmptyArt.height + 12.dp -> compactEmptyArt
                else -> null
            }
        if (illustrationSize == null) {
            Text(
                label,
                Modifier.padding(
                        start = emptyPadding,
                        top = 24.dp,
                        end = emptyPadding,
                        bottom = emptyPadding,
                    )
                    .then(status),
                color = color,
                style = style.copy(fontWeight = FontWeight.SemiBold),
            )
        } else {
            val art = ImageBitmap.imageResource(R.drawable.okou_content_empty)
            val aspectRatio = art.width.toFloat() / art.height
            val slotWidth = minOf(illustrationSize.width, contentWidth)
            val artWidth = minOf(slotWidth, illustrationSize.height * aspectRatio)
            val gap = if (illustrationSize == regularEmptyArt) 16.dp else 12.dp
            Column(
                Modifier.fillMaxWidth().height(viewportHeight).padding(emptyPadding),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.weight(2f))
                Box(
                    Modifier.size(slotWidth, illustrationSize.height)
                        .testTag("content-empty-illustration"),
                    contentAlignment = Alignment.Center,
                ) {
                    ContentFeedbackIllustration(
                        art,
                        Modifier.size(artWidth, artWidth / aspectRatio),
                    )
                }
                Spacer(Modifier.height(gap))
                Text(label, status, color = color, style = style, textAlign = TextAlign.Center)
                Spacer(Modifier.weight(3f))
            }
        }
    }
}

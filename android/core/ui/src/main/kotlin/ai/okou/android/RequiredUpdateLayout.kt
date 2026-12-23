package ai.okou.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun RequiredUpdateLayout(
    title: @Composable (short: Boolean) -> String,
    details: @Composable (short: Boolean) -> Unit,
    action: @Composable (width: Dp) -> Unit,
) {
    val windowHeight = currentWindowSizeDp().height
    val compact = isShortWindowHeight(windowHeight)
    val groupSpacing = entrySpacing(compact)
    val base = with(LocalDensity.current) { 16.sp.toDp() }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(
            Modifier.fillMaxSize().safeDrawingPadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            val shortTitle = maxHeight < base * 13
            val actionWidth = (maxWidth - EntryContentGutter * 2).coerceIn(0.dp, EntryContentWidth)
            Column(
                Modifier.padding(horizontal = EntryContentGutter)
                    .widthIn(max = EntryContentWidth)
                    .fillMaxSize()
                    .padding(
                        top = entryTopPadding(windowHeight),
                        bottom = groupSpacing,
                    ),
            ) {
                RequiredUpdateContent(
                    title = title(shortTitle),
                    details = { details(shortTitle) },
                    compact = compact,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                action(actionWidth)
            }
        }
    }
}

@Composable
private fun RequiredUpdateContent(
    details: @Composable () -> Unit,
    title: String,
    compact: Boolean,
    modifier: Modifier,
) {
    val groupSpacing = entrySpacing(compact)
    val titleGap = 8.dp
    val titleStyle = entryTitleStyle(compact)
    val bodyStyle = MaterialTheme.typography.bodyMedium
    // The details and the complete page have different scroll origins.
    val detailsScroll = rememberScrollState()
    val pageScroll = rememberScrollState()
    BoxWithConstraints(modifier) {
        val measurer = rememberTextMeasurer()
        val brandHeight = measureEntryBrandHeight(compact, maxWidth, measurer)
        val (titleHeight, bodyLineHeight) =
            with(LocalDensity.current) {
                measurer
                    .measure(
                        title,
                        titleStyle,
                        constraints = Constraints(maxWidth = maxWidth.roundToPx()),
                    )
                    .size
                    .height
                    .toDp() to bodyStyle.lineHeight.toDp()
            }
        // In the shortest windows, let the heading scroll so there is room to read the details.
        val scrollHeading =
            maxHeight < brandHeight + groupSpacing + titleHeight + titleGap + bodyLineHeight
        Column(
            Modifier.fillMaxWidth()
                .then(if (scrollHeading) Modifier.keyboardReadingScroll(pageScroll) else Modifier),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            EntryBrand(compact)
            Spacer(Modifier.height(groupSpacing))
            Text(
                title,
                style = titleStyle,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(titleGap))
            val body = Modifier.fillMaxWidth()
            Column(
                if (scrollHeading) body else body.weight(1f).keyboardReadingScroll(detailsScroll),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                details()
            }
        }
    }
}

package ai.okou.android.chat

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.composer.R
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints

internal class ComposerFollowup(
    val prompt: String,
    val onFocusChanged: (Boolean) -> Unit,
    val onAccept: () -> Unit,
)

@Composable
private fun CompactFollowupHint(
    preview: String,
    style: TextStyle,
    expansion: () -> Float,
    modifier: Modifier,
) {
    val colors = LocalOkouColors.current
    var dots by remember(preview) { mutableStateOf<Rect?>(null) }
    Text(
        preview,
        modifier
            .clearAndSetSemantics {}
            .drawWithContent {
                drawContent()
                // Retire just the ellipsis before the wider line can put a letter in its place.
                dots?.let {
                    drawRect(
                        colors.composerFill,
                        topLeft = it.topLeft,
                        size = it.size,
                        alpha = (expansion() * 4f).coerceIn(0f, 1f),
                    )
                }
            },
        color = colors.placeholder,
        style = style,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { layout ->
            dots =
                if (layout.isLineEllipsized(0)) {
                    val end = layout.getLineEnd(0, visibleEnd = true)
                    val x = layout.getHorizontalPosition(end, usePrimaryDirection = true)
                    val h = layout.size.height.toFloat()
                    if (layout.getParagraphDirection(0) == ResolvedTextDirection.Rtl)
                        Rect(0f, 0f, x, h)
                    else Rect(x, 0f, layout.size.width.toFloat(), h)
                } else null
        },
    )
}

internal enum class FollowupPresentation {
    Compact,
    Preview,
    Actionable,
}

/** Preview and Actionable use the same line breaks and reserve the same button target. */
@Composable
internal fun ComposerFollowupHint(
    suggestion: ComposerFollowup,
    style: TextStyle,
    presentation: FollowupPresentation,
    expansion: () -> Float,
    modifier: Modifier = Modifier,
) {
    val prompt = suggestion.prompt
    val preview = remember(prompt) { prompt.lineSequence().joinToString(" ").trim() }
    if (presentation == FollowupPresentation.Compact) {
        CompactFollowupHint(preview, style, expansion, modifier)
        return
    }
    val colors = LocalOkouColors.current
    val actionable = presentation == FollowupPresentation.Actionable
    val label = stringResource(R.string.composer_use_followup)
    val labelStyle = MaterialTheme.typography.labelMedium
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val lineHeight = with(density) { messageLineHeight(style) }
    BoxWithConstraints(modifier) {
        val button =
            with(density) {
                maxOf(
                    OkouControl.minimumTarget.roundToPx(),
                    measurer.measure(label, labelStyle, softWrap = false).size.width +
                        OkouSpace.sm.roundToPx() * 2,
                )
            }
        val lastWidth =
            (constraints.maxWidth - button - with(density) { OkouSpace.sm.roundToPx() })
                .coerceAtLeast(1)
        fun firstBreak(width: Int): Int {
            val layout =
                measurer.measure(
                    preview,
                    style,
                    maxLines = 2,
                    constraints = Constraints(maxWidth = width),
                )
            return if (layout.lineCount > 1) layout.getLineStart(1) else 0
        }
        // When the text fits alone, move a word with Use instead of orphaning the button.
        val narrow = firstBreak(lastWidth)
        val split =
            if (narrow == 0 || maxHeight < lineHeight + OkouControl.minimumTarget) 0
            else firstBreak(constraints.maxWidth).takeIf { it > 0 } ?: narrow
        // Blend two opaque renderings of the same leading text so it stays at full contrast.
        Column(
            if (actionable) Modifier else Modifier.fillMaxWidth().background(colors.composerFill),
        ) {
            if (split > 0) {
                Text(
                    preview.take(split).trimEnd(),
                    Modifier.clearAndSetSemantics {},
                    color = colors.placeholder,
                    style = style,
                    maxLines = 1,
                )
            }
            Row {
                Text(
                    preview.drop(split).trimStart(),
                    Modifier.weight(1f, fill = false).clearAndSetSemantics {},
                    color = colors.placeholder,
                    style = style,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val action = stringResource(R.string.composer_accept_followup)
                val shape = RoundedCornerShape(OkouRadius.small)
                val interaction =
                    if (actionable) {
                        Modifier.onFocusChanged { suggestion.onFocusChanged(it.isFocused) }
                            .clickable(role = Role.Button, onClick = suggestion.onAccept)
                            .semantics {
                                contentDescription = action
                                stateDescription = prompt
                            }
                    } else Modifier.clearAndSetSemantics {}
                // Extend downwards so the tap target cannot steal touches from the first line.
                Box(
                    Modifier.padding(start = OkouSpace.sm)
                        .clip(shape)
                        .then(interaction)
                        .sizeIn(
                            minWidth = OkouControl.minimumTarget,
                            minHeight = OkouControl.minimumTarget,
                        ),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Box(Modifier.heightIn(min = lineHeight), contentAlignment = Alignment.Center) {
                        Text(
                            label,
                            Modifier.clearAndSetSemantics {}
                                .background(colors.tonalFill, shape)
                                .border(OkouSpace.hairline, colors.tokens.borderOnFill, shape)
                                .padding(horizontal = OkouSpace.sm, vertical = OkouSpace.two),
                            color = colors.tokens.foreground,
                            style = labelStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints

/** The expanded editor's placeholder. Only its last line shares space with the Use button. */
@Composable
internal fun ComposerFollowupHint(
    prompt: String,
    style: TextStyle,
    onAccept: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val preview = remember(prompt) { prompt.lineSequence().joinToString(" ").trim() }
    val label = stringResource(R.string.composer_use_followup)
    val labelStyle = MaterialTheme.typography.labelMedium
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val colors = LocalOkouColors.current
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
        Column {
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
                // Extend downwards so the tap target cannot steal touches from the first line.
                Box(
                    Modifier.padding(start = OkouSpace.sm)
                        .clip(shape)
                        .clickable(role = Role.Button, onClick = onAccept)
                        .semantics {
                            contentDescription = action
                            stateDescription = prompt
                        }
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

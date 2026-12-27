package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.content.OkouSelectableText
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The small muted spinner of a loading line: 16 dp on a 2 dp stroke. */
private val LoadingSpinnerSize = 16.dp
private val LoadingSpinnerStroke = 2.dp

/**
 * iOS `OkouLoadErrorRow` (Web `LoadErrorRow`): a read failed inside a list, a sheet or a card. One
 * 15 sp muted sentence in the place of the content it stands for, and a quiet medium ink text
 * action to try again. A failed read is not an alarm, so it is never red.
 */
@Composable
fun OkouLoadErrorRow(
    message: String,
    modifier: Modifier = Modifier,
    actionLabel: String = stringResource(R.string.okou_retry),
    isRetrying: Boolean = false,
    onRetry: (() -> Unit)? = null,
) {
    val tokens = LocalOkouColors.current.tokens
    val style = OkouStatusType.subheadline
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
    ) {
        // The action sits on the message's first baseline, as iOS's `.firstTextBaseline`.
        OkouSelectableText(
            message,
            Modifier.weight(1f).alignByBaseline(),
            style,
            tokens.mutedForeground,
        )
        if (onRetry != null) {
            val enabled = !isRetrying
            Box(
                Modifier.alignByBaseline()
                    .widthIn(min = OkouControl.minimumTarget)
                    .heightIn(min = OkouControl.inlineActionHeight)
                    .clickable(enabled = enabled, role = Role.Button, onClick = onRetry),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    actionLabel,
                    color =
                        if (enabled) tokens.foreground
                        else tokens.foreground.copy(alpha = DisabledAlpha),
                    style = style.copy(fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}

/**
 * iOS `OkouLoadingRow`: one quiet loading line for a list, sheet or card, a small muted spinner
 * (Material's indeterminate circular indicator) and what is loading, in 15 sp. Every loading line
 * reads the same app-wide instead of a bare spinner. [statusColumnWidth] centres the spinner in a
 * row's leading column.
 */
@Composable
fun OkouLoadingRow(title: String, modifier: Modifier = Modifier, statusColumnWidth: Dp? = null) {
    val tokens = LocalOkouColors.current.tokens
    Row(
        modifier.fillMaxWidth().heightIn(min = OkouControl.inlineActionHeight).semantics(
            mergeDescendants = true,
        ) {
            progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
        },
        horizontalArrangement =
            Arrangement.spacedBy(if (statusColumnWidth == null) OkouSpace.sm else OkouSpace.ten),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            // The spinner is a node of its own; the line announces the progress once.
            (if (statusColumnWidth == null) Modifier else Modifier.width(statusColumnWidth))
                .clearAndSetSemantics {},
            contentAlignment = Alignment.Center,
        ) {
            OkouCircularProgressIndicator(
                Modifier.size(LoadingSpinnerSize),
                color = tokens.mutedForeground,
                strokeWidth = LoadingSpinnerStroke,
            )
        }
        Text(title, color = tokens.mutedForeground, style = OkouStatusType.subheadline)
    }
}

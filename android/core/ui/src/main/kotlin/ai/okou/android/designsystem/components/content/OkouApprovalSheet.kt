package ai.okou.android.designsystem.components.content

import ai.okou.android.LocalWorkspaceFeedbackRequest
import ai.okou.android.OkouMonoFontFamily
import ai.okou.android.SettingsModal
import ai.okou.android.SettingsModalSnackbar
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.WorkspaceFeedbackLayer
import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.actions.OkouCloseButton
import ai.okou.android.designsystem.components.navigationandsearch.OkouTopAppBar
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints

/**
 * iOS `OkouApprovalSheet` in the app's one sheet ([SettingsModal]: Material 3's `ModalBottomSheet`
 * with a drag handle on a phone, a centred panel in a wide window): the grouped ground, an inline
 * centred title with a trailing close button (`CenterAlignedTopAppBar`), grouped sections 16 dp
 * apart that scroll, and a pinned [OkouSheetActionDock] holding [footer].
 *
 * While [dismissible] is false a write is in flight: no gesture, key or button closes the sheet.
 */
@Composable
fun OkouApprovalSheet(
    title: String,
    closeLabel: String,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    dismissible: Boolean = true,
    feedback: SettingsSheetFeedback? = null,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    // A workspace switch can fail before the first message mounts the popup.
    if (feedback != null)
        LocalWorkspaceFeedbackRequest.current?.Observe(feedback.state, WorkspaceFeedbackLayer.Sheet)
    SettingsModal(
        onDismissRequest,
        dismissible = dismissible,
        snackbar = feedback?.let { { width, above -> SettingsModalSnackbar(it, width, above) } },
    ) {
        Box(modifier) {
            OkouApprovalSheetContent(
                title,
                closeLabel,
                onDismissRequest,
                closeEnabled = dismissible,
                footer = footer,
                content = content,
            )
        }
    }
}

/** The sheet's body without the sheet, for hosts that already present one. */
@Composable
fun OkouApprovalSheetContent(
    title: String,
    closeLabel: String,
    onClose: () -> Unit,
    closeEnabled: Boolean = true,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        OkouTopAppBar(
            title,
            centered = true,
            actions = {
                OkouCloseButton(onClose, enabled = closeEnabled, contentDescription = closeLabel)
            },
            containerColor = Color.Transparent,
            windowInsets = WindowInsets(0),
        )
        Column(
            Modifier.weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = OkouSpace.lg)
                .padding(top = OkouSpace.sm, bottom = OkouSpace.lg),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.lg),
            content = content,
        )
        if (footer != null) OkouSheetActionDock(content = footer)
        else Spacer(Modifier.navigationBarsPadding())
    }
}

/**
 * iOS `OkouSheetActionDock`: the pinned footer of an approval sheet — its actions stacked 8 dp
 * apart, inset 16 dp at the sides, 12 dp at the top and 16 dp at the bottom above the navigation
 * bar, on the grouped ground under a hairline rule.
 */
@Composable
fun OkouSheetActionDock(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val okou = LocalOkouColors.current
    Column(modifier.fillMaxWidth().background(okou.groupedBackground)) {
        HorizontalDivider(thickness = OkouSpace.hairline, color = okou.tokens.border)
        Column(
            Modifier.fillMaxWidth()
                .navigationBarsPadding()
                .padding(
                    start = OkouSpace.lg,
                    end = OkouSpace.lg,
                    top = OkouSpace.md,
                    bottom = OkouSpace.lg,
                ),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

/**
 * One inset grouped section of an approval sheet on Material's `Card`: the grouped row surface at
 * the card radius, its rows separated by inset hairlines, with an optional supporting note under it
 * as iOS section footers.
 */
@Composable
fun OkouApprovalSection(
    modifier: Modifier = Modifier,
    footer: String? = null,
    content: @Composable () -> Unit,
) {
    val okou = LocalOkouColors.current
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
        Card(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(OkouRadius.card),
            colors =
                CardDefaults.cardColors(
                    containerColor = okou.groupedRow,
                    contentColor = okou.tokens.foreground,
                ),
        ) {
            SeparatedRows(content)
        }
        if (footer != null) {
            Text(
                footer,
                Modifier.padding(horizontal = OkouSpace.lg),
                style = MaterialTheme.typography.bodySmall,
                color = okou.tokens.mutedForeground,
            )
        }
    }
}

/** Stacks [content]'s rows with a hairline between each pair, inset to the text edge. */
@Composable
private fun SeparatedRows(content: @Composable () -> Unit) {
    val divider = LocalOkouColors.current.tokens.border
    SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
        val loose = constraints.copy(minHeight = 0)
        val rows = subcompose("rows", content).map { it.measure(loose) }
        val rules =
            List(maxOf(rows.size - 1, 0)) { index ->
                subcompose("rule-$index") {
                        HorizontalDivider(
                            Modifier.padding(start = OkouSpace.lg),
                            thickness = OkouSpace.hairline,
                            color = divider,
                        )
                    }
                    .single()
                    .measure(Constraints.fixedWidth(constraints.maxWidth))
            }
        val height = rows.sumOf { it.height }
        layout(constraints.maxWidth, height.coerceAtLeast(constraints.minHeight)) {
            var y = 0
            rows.forEachIndexed { index, row ->
                row.placeRelative(0, y)
                y += row.height
                if (index < rules.size) rules[index].placeRelative(0, y - rules[index].height)
            }
        }
    }
}

/**
 * iOS `OkouApprovalDetailRow`: a key-value row that wraps a long value instead of clipping it — the
 * title in body text on one line, the value trailing in `approvalValue` (or monospaced footnote),
 * selectable, both on the first baseline.
 */
@Composable
fun OkouApprovalDetailRow(
    title: String,
    value: String,
    modifier: Modifier = Modifier,
    monospaced: Boolean = false,
) {
    val okou = LocalOkouColors.current
    val body = MaterialTheme.typography.bodyLarge
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = OkouControl.groupedRow)
            .semantics(mergeDescendants = true) {}
            // Aligned baselines sit at the top of a taller row.
            .wrapContentHeight()
            .padding(horizontal = OkouSpace.lg, vertical = OkouSpace.md),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            Modifier.alignBy(FirstBaseline),
            style = body,
            color = okou.tokens.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        SelectionContainer(Modifier.alignBy(FirstBaseline).weight(1f)) {
            Text(
                value,
                style =
                    if (monospaced) {
                        MaterialTheme.typography.bodySmall.copy(fontFamily = OkouMonoFontFamily)
                    } else body,
                color = okou.approvalValue,
                textAlign = TextAlign.End,
            )
        }
    }
}

/** iOS `OkouApprovalLinkRow`: a quiet external link inside a grouped approval sheet. */
@Composable
fun OkouApprovalLinkRow(title: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val okou = LocalOkouColors.current
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = OkouControl.groupedRow)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = OkouSpace.lg, vertical = OkouSpace.md),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
            color = okou.tokens.foreground,
        )
        Icon(
            painterResource(R.drawable.okou_ic_open_in_new),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.inline),
            tint = okou.trailingValue,
        )
    }
}

/** The tone of an [OkouApprovalStatusRow] (iOS `OkouApprovalStatusRow.Tone`). */
enum class OkouApprovalTone {
    Success,
    Warning,
    Destructive,
    Muted,
}

/**
 * iOS `OkouApprovalStatusRow`: a prominent status line inside a grouped approval sheet — a 16 dp
 * glyph and a selectable medium Subheadline message in a readable shade of the same tone.
 */
@Composable
fun OkouApprovalStatusRow(
    message: String,
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    tone: OkouApprovalTone = OkouApprovalTone.Muted,
) {
    val okou = LocalOkouColors.current
    val (iconColor, textColor) =
        when (tone) {
            OkouApprovalTone.Success -> okou.success to okou.approvalSuccess
            OkouApprovalTone.Warning -> okou.warning to okou.approvalWarning
            OkouApprovalTone.Destructive -> okou.tokens.destructive to okou.approvalDestructive
            OkouApprovalTone.Muted -> okou.tokens.mutedForeground to okou.tokens.mutedForeground
        }
    val style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = OkouControl.groupedRow)
            .padding(horizontal = OkouSpace.lg, vertical = OkouSpace.md),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.inline),
            tint = iconColor,
        )
        SelectionContainer(Modifier.weight(1f)) {
            Text(message, style = style, color = textColor)
        }
    }
}

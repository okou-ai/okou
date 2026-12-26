package ai.okou.android.chat

import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouFilterChip
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.OkouFormLabel
import ai.okou.android.OkouFormLayout
import ai.okou.android.OkouOutlinedTextField
import ai.okou.android.SettingsSheet
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.feature.conversation.R
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.restoreFocusIfKeyboard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

data class ReplyFeedback(
    val runId: String,
    val state: ResponseFeedbackState,
    val model: ResponseFeedbackModel,
)

@Composable
internal fun ReplyFeedbackButtons(
    feedback: ReplyFeedback,
    active: Boolean,
    canInvoke: () -> Boolean,
) {
    val (runId, state, model) = feedback
    val editing = state.draft?.runId == runId
    val focus = LocalFocusManager.current
    val inputMode = LocalInputModeManager.current
    val downFocus = remember { FocusRequester() }
    var rowHasFocus by remember { mutableStateOf(false) }
    var restore by remember(runId, LocalConversationOverlayEpoch.current) { mutableStateOf(false) }
    LaunchedEffect(editing, active) {
        if (active && editing) {
            if (rowHasFocus) focus.clearFocus()
            restore = true
        } else {
            if (active && restore) downFocus.restoreFocusIfKeyboard(inputMode)
            restore = false
        }
    }
    val colors = MaterialTheme.colorScheme
    val glyph = LocalOkouColors.current.placeholder
    val dimmed = state.readPhase == ChatReadPhase.Failed || state.pending != null
    Row(Modifier.onFocusChanged { rowHasFocus = it.hasFocus }) {
        for (rating in ResponseRating.entries) {
            val up = rating == ResponseRating.UP
            val checked = state.ratings[runId] == rating
            val label =
                stringResource(
                    if (up) R.string.response_feedback_good else R.string.response_feedback_bad,
                )
            val saving =
                if (!editing && state.pending == (runId to rating))
                    stringResource(UiR.string.settings_saving)
                else null
            val iconSize = Modifier.size(OkouIconSize.inline)
            IconToggleButton(
                checked = checked,
                onCheckedChange = { if (canInvoke()) model.rate(runId, rating) },
                enabled = active && state.canRate,
                modifier =
                    Modifier.size(IconButtonDefaults.extraSmallContainerSize())
                        .then(if (up) Modifier else Modifier.focusRequester(downFocus))
                        .semantics {
                            contentDescription = label
                            if (saving != null) {
                                stateDescription = saving
                                liveRegion = LiveRegionMode.Polite
                            }
                        },
                colors =
                    IconButtonDefaults.iconToggleButtonColors(
                        contentColor = glyph,
                        disabledContainerColor =
                            if (checked) colors.secondaryContainer else Color.Unspecified,
                        disabledContentColor =
                            when {
                                dimmed -> Color.Unspecified
                                checked -> colors.onSecondaryContainer
                                else -> glyph
                            },
                        checkedContainerColor = colors.secondaryContainer,
                        checkedContentColor = colors.onSecondaryContainer,
                    ),
            ) {
                if (saving != null) {
                    OkouCircularProgressIndicator(
                        iconSize.clearAndSetSemantics {},
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(
                        painterResource(
                            if (up) R.drawable.okou_ic_thumb_up else R.drawable.okou_ic_thumb_down,
                        ),
                        null,
                        iconSize,
                    )
                }
            }
        }
    }
}

private val ResponseReason.label: Int
    get() =
        when (this) {
            ResponseReason.INACCURATE -> R.string.response_feedback_inaccurate
            ResponseReason.INSTRUCTIONS -> R.string.response_feedback_instructions
            ResponseReason.INCOMPLETE -> R.string.response_feedback_incomplete
            ResponseReason.FORMATTING -> R.string.response_feedback_formatting
            ResponseReason.SLOW -> R.string.response_feedback_slow
            ResponseReason.OTHER -> R.string.response_feedback_other
        }

@Composable
internal fun ResponseFeedbackSheet(
    state: ResponseFeedbackState,
    model: ResponseFeedbackModel,
) {
    val draft = state.draft ?: return
    val pending = state.pending != null
    val submit = stringResource(R.string.response_feedback_submit)
    val submitting = stringResource(UiR.string.okou_action_submitting)
    SettingsSheet(
        title = stringResource(R.string.response_feedback_title),
        modifier = Modifier.testTag("response_feedback_sheet"),
        onDismiss = model::dismiss,
        contentKey = draft.runId,
        dismissible = !pending,
        pinActions = true,
        actionStatusHeight = okouFormFooterAllowance(),
        actions = {
            OkouFormFooter(
                statusLabels = listOf(R.string.response_feedback_save_failed),
                status = {
                    if (draft.failed)
                        ConversationActionNote(
                            stringResource(R.string.response_feedback_save_failed),
                            error = true,
                        )
                },
            ) {
                OkouFormActions(
                    cancelLabel = stringResource(UiR.string.settings_cancel),
                    confirmLabel = if (pending) submitting else submit,
                    cancel = model::dismiss,
                    confirm = model::submit,
                    confirmEnabled = state.canRate,
                    cancelEnabled = !pending,
                    confirmLayoutLabels = listOf(submit, submitting),
                    confirmPending = pending,
                )
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(OkouFormLayout.GroupGap)) {
            Column {
                OkouFormLabel(
                    stringResource(R.string.response_feedback_reasons),
                    Modifier.padding(horizontal = 4.dp),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (reason in ResponseReason.entries) {
                        OkouFilterChip(
                            selected = reason in draft.reasons,
                            onClick = { model.toggle(reason) },
                            enabled = !pending,
                            multiSelect = true,
                            label = { Text(stringResource(reason.label)) },
                        )
                    }
                }
            }
            OkouOutlinedTextField(
                state = draft.comment,
                label = stringResource(R.string.response_feedback_comment),
                readOnly = pending,
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 5),
                minInputHeight = 112.dp,
                inputTransformation = InputTransformation.maxLengthReject(FeedbackCommentLimit),
                supportingText =
                    stringResource(
                        R.string.response_feedback_count,
                        draft.comment.text.length,
                        FeedbackCommentLimit,
                    ),
            )
        }
    }
}

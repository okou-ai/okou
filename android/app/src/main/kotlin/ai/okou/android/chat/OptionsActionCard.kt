package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouOutlinedSelectionField
import ai.okou.android.R
import ai.okou.android.SettingsChoiceSheet
import ai.okou.android.SettingsRadioRow
import ai.okou.android.core.ui.R as UiR
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalConversationFollowup = staticCompositionLocalOf<((String) -> Unit)?> { null }

@Composable
internal fun OptionsActionCard(
    request: OptionsActionRequest,
    modifier: Modifier = Modifier,
    links: ConversationLinkActions? = null,
) {
    val cards = LocalConversationActionCards.current
    val model = cards?.optionsActions
    if (cards == null || model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val state = model.activeCard(request)
    if (state.isUnavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val hasMultipleOptions = request.payload.options.size > 1
    val pickerFocus =
        if (hasMultipleOptions) {
            rememberCardOverlayFocus(
                cards,
                request,
                busy = state.isSubmitting,
                enabled = !state.controlsDisabled,
            )
        } else {
            null
        }
    ConversationActionCard(
        title = null,
        modifier = modifier,
        testTag = "options-action-card",
        titleText = request.payload.title,
    ) {
        if (hasMultipleOptions && pickerFocus != null) {
            Box(Modifier.padding(top = 8.dp)) {
                OkouOutlinedSelectionField(
                    label = stringResource(R.string.options_action_select_option),
                    value = state.selectedOption.label,
                    modifier =
                        Modifier.focusRequester(pickerFocus.requester)
                            .testTag("options-action-selector"),
                    enabled = !state.controlsDisabled,
                    onClick = { pickerFocus.open(ConversationCardOverlay.Options(request)) },
                )
            }
        }
        Surface(
            modifier =
                Modifier.fillMaxWidth().padding(top = 12.dp).testTag("options-action-preview"),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                key(state.selectedOption.id) {
                    Box(
                        Modifier.fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        OptionsPreviewMarkdown(
                            source = state.selectedOption.preview,
                            links = links,
                            modifier = Modifier.fillMaxWidth(),
                            focusPrefix = "options/${request.requestId}/${state.selectedOption.id}",
                        )
                    }
                }
                request.payload.note?.let { note ->
                    Text(
                        note,
                        modifier = Modifier.padding(top = 8.dp).testTag("options-action-note"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (state.isSettled) {
            if (state.followup == FollowupState.Sent) {
                Row(
                    modifier =
                        Modifier.padding(top = 8.dp).testTag("options-action-confirmed").semantics(
                            mergeDescendants = true,
                        ) {
                            liveRegion = LiveRegionMode.Polite
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_check),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        state.confirmedLabel ?: stringResource(R.string.options_action_confirmed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                followupStatusCopy(state.followup)?.let { ConversationActionNote(it) }
            }
        } else if (state.readStatus == OptionsReadStatus.Loading) {
            ConversationActionSkeleton(
                readScope = request.receiptKey,
                testTag = "options-action-loading",
                topPadding = 8.dp,
            )
        } else {
            if (state.followup == FollowupState.Failed) {
                ConversationActionNote(
                    stringResource(R.string.options_action_write_failed),
                    error = true,
                    announced = true,
                )
            } else if (state.readStatus == OptionsReadStatus.LoadFailed) {
                ConversationActionNote(
                    stringResource(R.string.options_action_read_failed),
                    error = false,
                )
            }
            val confirmAction = request.payload.confirmAction
            val prefillAction = request.payload.prefillAction
            val confirmingLabel = stringResource(R.string.options_action_confirming)
            val onFollowup = LocalConversationFollowup.current
            ConversationActionButtons {
                OkouActionButton(
                    label = if (state.isSubmitting) confirmingLabel else confirmAction.label,
                    onClick = { model.confirm(request) },
                    modifier = Modifier.testTag("options-action-confirm"),
                    enabled = !state.controlsDisabled,
                    layoutLabels = listOf(confirmAction.label, confirmingLabel),
                    retainDisabledFocus = state.isSubmitting,
                )
                if (prefillAction != null) {
                    OkouActionButton(
                        label = prefillAction.label,
                        onClick = {
                            if (!state.controlsDisabled) {
                                onFollowup?.invoke(
                                    resolveChatOptionsPrefillText(
                                        prefillAction.text,
                                        state.selectedOption.label,
                                    ),
                                )
                            }
                        },
                        modifier = Modifier.testTag("options-action-prefill"),
                        enabled = !state.controlsDisabled && onFollowup != null,
                        treatment = OkouActionTreatment.Outline,
                    )
                }
            }
        }
    }
}

@Composable
internal fun OptionsPickerSheet(
    request: OptionsActionRequest,
    selectedOptionId: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val options = request.payload.options
    SettingsChoiceSheet(
        title = request.payload.title,
        dismiss = onDismiss,
        options = options,
        selectedIndex = options.indexOfFirst { it.id == selectedOptionId }.coerceAtLeast(0),
        optionKey = { it.id },
    ) { option, position ->
        SettingsRadioRow(
            title = option.label,
            selected = option.id == selectedOptionId,
            enabled = true,
            supportingText = option.description,
            modifier = position,
            onClick = { onSelect(option.id) },
        )
    }
}

@Composable
internal fun OptionsActionModel.activeCard(request: OptionsActionRequest): OptionsCardState {
    LifecycleResumeEffect(this, request) {
        activate(request)
        onPauseOrDispose { deactivate(request) }
    }
    val card by
        remember(this, request) { observe(request) }
            .collectAsStateWithLifecycle(remember(this, request) { currentCard(request) })
    return card
}

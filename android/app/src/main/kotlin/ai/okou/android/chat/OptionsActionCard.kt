package ai.okou.android.chat

import ai.okou.android.OkouOutlinedSelectionField
import ai.okou.android.R
import ai.okou.android.SettingsChoiceSheet
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardButton
import ai.okou.android.designsystem.components.content.ChatCardButtonEmphasis
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.BorderStroke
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
        icon = UiR.drawable.okou_ic_description,
    ) {
        if (hasMultipleOptions && pickerFocus != null) {
            Box(Modifier.padding(top = OkouSpace.md)) {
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
        // The preview sits on iOS's inset content surface (`OkouCodeBlockStyle`): the neutral
        // `state-hover` fill with a hairline edge at the small corner, 12 dp inside.
        val okou = LocalOkouColors.current
        Surface(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(top = OkouSpace.md)
                    .testTag("options-action-preview"),
            shape = RoundedCornerShape(OkouRadius.small),
            color = okou.fillHover,
            border = BorderStroke(OkouSpace.hairline, okou.tokens.border),
        ) {
            Column(Modifier.fillMaxWidth().padding(OkouSpace.md)) {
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
                        modifier =
                            Modifier.padding(top = OkouSpace.sm).testTag("options-action-note"),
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
                        Modifier.padding(top = OkouSpace.sm)
                            .testTag("options-action-confirmed")
                            .semantics(mergeDescendants = true) {
                                liveRegion = LiveRegionMode.Polite
                            },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(OkouSpace.six),
                ) {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_check),
                        contentDescription = null,
                        modifier = Modifier.size(OkouIconSize.inline),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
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
                topPadding = OkouSpace.sm,
            )
        } else {
            if (state.followup == FollowupState.Failed) {
                followupStatusCopy(state.followup, R.string.options_action_write_failed)?.let {
                    ConversationActionNote(it)
                }
            } else if (state.readStatus == OptionsReadStatus.LoadFailed) {
                ConversationActionNote(ActionStatusNote(R.string.options_action_read_failed))
            }
            val confirmAction = request.payload.confirmAction
            val prefillAction = request.payload.prefillAction
            val confirmingLabel = stringResource(UiR.string.okou_action_submitting)
            val onFollowup = LocalConversationFollowup.current
            ConversationActionButtons {
                ChatCardButton(
                    label = if (state.isSubmitting) confirmingLabel else confirmAction.label,
                    onClick = { model.confirm(request) },
                    modifier = Modifier.testTag("options-action-confirm"),
                    emphasis = ChatCardButtonEmphasis.Primary,
                    enabled = !state.controlsDisabled,
                    layoutLabels = listOf(confirmAction.label, confirmingLabel),
                    pending = state.isSubmitting,
                )
                if (prefillAction != null) {
                    ChatCardButton(
                        label = prefillAction.label,
                        onClick = {
                            val current = model.currentCard(request)
                            if (!current.controlsDisabled) {
                                onFollowup?.invoke(
                                    resolveChatOptionsPrefillText(
                                        prefillAction.text,
                                        current.selectedOption.label,
                                    ),
                                )
                            }
                        },
                        modifier = Modifier.testTag("options-action-prefill"),
                        enabled = !state.controlsDisabled && onFollowup != null,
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
        OkouCheckRow(
            title = option.label,
            selected = option.id == selectedOptionId,
            detail = option.description,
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

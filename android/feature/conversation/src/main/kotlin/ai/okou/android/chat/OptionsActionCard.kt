package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouOutlinedSelectionField
import ai.okou.android.SettingsChoiceSheet
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

val LocalConversationFollowup = staticCompositionLocalOf<((String) -> Unit)?> { null }

@Composable
fun OptionsActionCard(
    request: OptionsActionRequest,
    modifier: Modifier = Modifier,
    links: ConversationLinkActions? = null,
) {
    val builtIn = LocalConversationBuiltInCards.current
    val model = builtIn?.optionsActions
    val state = model?.activeCard(request)?.takeUnless { it.isUnavailable }
    val replacement =
        when {
            model == null -> preparingAction
            state == null -> unavailableAction
            else -> null
        }
    val hasMultipleOptions = request.payload.options.size > 1
    val pickerFocus =
        if (hasMultipleOptions && builtIn != null && state != null) {
            rememberCardOverlayFocus(
                builtIn.overlays,
                request,
                busy = state.isSubmitting,
                enabled = !state.controlsDisabled,
            )
        } else null
    ConversationCardSlot(replacement, modifier.conversationFrame()) {
        ConversationActionCard(
            title = null,
            testTag = "options-action-card",
            titleText = request.payload.title,
            icon = UiR.drawable.okou_ic_description,
        ) {
            if (hasMultipleOptions) {
                Box(Modifier.padding(top = OkouSpace.md)) {
                    OkouOutlinedSelectionField(
                        label = stringResource(R.string.options_action_select_option),
                        value = state?.selectedOption?.label.orEmpty(),
                        singleLine = true,
                        modifier =
                            (pickerFocus?.modifier ?: Modifier).testTag("options-action-selector"),
                        enabled = state?.controlsDisabled == false,
                        onClick = {
                            if (model != null)
                                pickerFocus?.open(ConversationOptionsOverlay(request, model))
                        },
                    )
                }
            }
            val feedback =
                when {
                    state?.followup == FollowupState.Failed ->
                        followupStatusCopy(state.followup, R.string.options_action_write_failed)
                    state?.readStatus == OptionsReadStatus.LoadFailed ->
                        ActionStatusNote(R.string.options_action_read_failed)
                    else -> null
                }
            val extra = if (feedback == null) cardFeedbackHeight() else 0.dp
            val okou = LocalOkouColors.current
            Surface(
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(top = OkouSpace.md)
                        .testTag("options-action-preview"),
                shape = RoundedCornerShape(OkouRadius.small),
                color = okou.fieldFill,
            ) {
                Column(Modifier.fillMaxWidth().padding(OkouSpace.md)) {
                    key(state?.selectedOption?.id) {
                        Box(
                            Modifier.fillMaxWidth()
                                .height(
                                    with(LocalDensity.current) {
                                        maxOf(
                                                92.dp,
                                                messageLineHeight(
                                                    MaterialTheme.typography.bodyMedium,
                                                ) * 4,
                                            )
                                            .roundToPx()
                                            .toDp() + extra
                                    },
                                )
                                .verticalScroll(rememberScrollState()),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (state != null)
                                OptionsPreviewMarkdown(
                                    source = state.selectedOption.preview,
                                    links = links,
                                    modifier = Modifier.fillMaxWidth(),
                                    focusPrefix =
                                        "options/${request.requestId}/${state.selectedOption.id}",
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
            if (feedback != null) CardFeedback(feedback)
            val result: (@Composable () -> Unit)? =
                when {
                    state == null -> null
                    state.isSettled -> {
                        { OptionsReceipt(state) }
                    }
                    state.readStatus == OptionsReadStatus.Loading -> {
                        {
                            ConversationActionSkeleton(
                                readScope = request.receiptKey,
                                testTag = "options-action-loading",
                                topPadding = OkouSpace.sm,
                            )
                        }
                    }
                    else -> null
                }
            ConversationCardSlot(result) {
                val confirmAction = request.payload.confirmAction
                val prefillAction = request.payload.prefillAction
                val confirmingLabel = stringResource(UiR.string.okou_action_submitting)
                val onFollowup = LocalConversationFollowup.current
                ConversationActionButtons {
                    OkouActionButton(
                        label =
                            if (state?.isSubmitting == true) confirmingLabel
                            else confirmAction.label,
                        onClick = { model?.confirm(request) },
                        modifier = Modifier.testTag("options-action-confirm"),
                        enabled = state?.controlsDisabled == false,
                        layoutLabels = listOf(confirmAction.label, confirmingLabel),
                        pending = state?.isSubmitting == true,
                    )
                    if (prefillAction != null) {
                        OkouActionButton(
                            label = prefillAction.label,
                            onClick = {
                                val current = model?.currentCard(request)
                                if (current != null && !current.controlsDisabled) {
                                    onFollowup?.invoke(
                                        resolveChatOptionsPrefillText(
                                            prefillAction.text,
                                            current.selectedOption.label,
                                        ),
                                    )
                                }
                            },
                            modifier = Modifier.testTag("options-action-prefill"),
                            enabled = state?.controlsDisabled == false && onFollowup != null,
                            treatment = OkouActionTreatment.Outline,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OptionsReceipt(state: OptionsCardState) {
    Box(Modifier.verticalScroll(rememberScrollState())) {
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
fun OptionsActionModel.activeCard(request: OptionsActionRequest): OptionsCardState {
    DisposableEffect(this, request) {
        mount(request)
        onDispose { unmount(request) }
    }
    LifecycleResumeEffect(this, request) {
        activate(request)
        onPauseOrDispose { deactivate(request) }
    }
    val card by
        remember(this, request) { observe(request) }
            .collectAsStateWithLifecycle(remember(this, request) { currentCard(request) })
    return card
}

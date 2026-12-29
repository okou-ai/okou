package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.chat.BrowserAuthorizationModel.ApprovalState
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.feature.browser.R as BrowserR
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun BrowserAuthorizationCard(
    request: BrowserAuthorizationTarget,
    model: BrowserAuthorizationModel?,
    modifier: Modifier = Modifier,
) {
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    LifecycleResumeEffect(model, request) {
        model.activate(request)
        onPauseOrDispose { model.deactivate(request) }
    }
    val entry by
        remember(model, request) { model.observe(request) }
            .collectAsStateWithLifecycle(remember(model, request) { model.currentEntry(request) })
    if (entry.approval == ApprovalState.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val readyToAllow =
        !entry.reading &&
            (entry.approval == ApprovalState.Ready || entry.approval == ApprovalState.ApplyFailed)
    val readyToContinue =
        !entry.reading &&
            entry.approval == ApprovalState.Authorized &&
            request.prompt != null &&
            entry.followup.canSend
    val showAllowActions =
        entry.approval == ApprovalState.Ready ||
            entry.approval == ApprovalState.ApplyFailed ||
            entry.approval == ApprovalState.Applying
    val showContinueAction =
        entry.approval == ApprovalState.Authorized &&
            request.prompt != null &&
            (entry.followup.canSend || entry.followup == FollowupState.Sending)
    val status =
        when (entry.approval) {
            ApprovalState.Authorized ->
                followupStatusCopy(
                    entry.followup,
                    failedRes = CardsR.string.conversation_action_access_followup_failed,
                )
                    ?: ActionStatusNote(
                        BrowserR.string.conversation_browser_allowed,
                        tone = ConversationNoteTone.Success,
                    )
            ApprovalState.ReadFailed ->
                ActionStatusNote(BrowserR.string.conversation_browser_read_failed)
            ApprovalState.ApplyFailed ->
                ActionStatusNote(BrowserR.string.conversation_browser_allow_failed, error = true)
            ApprovalState.Canceled -> ActionStatusNote(CardsR.string.conversation_action_cancelled)
            else -> null
        }
    val applying = entry.approval == ApprovalState.Applying
    val sending = entry.followup == FollowupState.Sending
    val summary =
        when {
            entry.approval == ApprovalState.Reading ->
                stringResource(CardsR.string.conversation_approval_loading)
            applying -> stringResource(BrowserR.string.conversation_browser_approving)
            sending -> stringResource(UiR.string.composer_sending)
            status != null -> stringResource(status.labelRes)
            else -> stringResource(CardsR.string.conversation_approval_waiting)
        }
    ConversationApprovalCard(
        title = stringResource(BrowserR.string.conversation_browser_session_title),
        icon = UiR.drawable.okou_ic_language,
        status = summary,
        testTag = "conversation_browser_authorization",
        modifier = modifier,
        enabled = entry.approval != ApprovalState.Reading,
    ) { close ->
        val allowLabel = stringResource(BrowserR.string.conversation_browser_allow)
        val approvingLabel = stringResource(BrowserR.string.conversation_browser_approving)
        val continueLabel = stringResource(CardsR.string.conversation_action_continue)
        val sendingLabel = stringResource(UiR.string.composer_sending)
        ConversationApprovalSheet(
            title = stringResource(BrowserR.string.conversation_browser_title),
            onDismiss = close,
            footer = {
                if (!showAllowActions && !showContinueAction) {
                    ConversationApprovalDone(close)
                    return@ConversationApprovalSheet
                }
                ConversationApprovalActions {
                    if (showAllowActions) {
                        OkouActionButton(
                            label =
                                stringResource(CardsR.string.conversation_action_cancel_request),
                            onClick = { model.cancel(request) },
                            enabled = readyToAllow,
                            treatment = OkouActionTreatment.Outline,
                        )
                    }
                    OkouActionButton(
                        label =
                            when {
                                showContinueAction -> if (sending) sendingLabel else continueLabel
                                applying -> approvingLabel
                                else -> allowLabel
                            },
                        onClick = { model.allow(request) },
                        enabled = readyToAllow || readyToContinue,
                        layoutLabels =
                            if (showContinueAction) listOf(continueLabel, sendingLabel)
                            else listOf(allowLabel, approvingLabel),
                        pending = applying || sending,
                    )
                }
            },
        ) {
            status?.let { ConversationApprovalStatus(it) }
            OkouApprovalSection {
                ConversationApprovalText(
                    stringResource(BrowserR.string.conversation_browser_description),
                )
            }
        }
    }
}

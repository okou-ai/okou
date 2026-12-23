package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardButton
import ai.okou.android.designsystem.components.content.ChatCardButtonEmphasis
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalConversationAttachmentPicker = compositionLocalOf<(() -> Unit)?> { null }

internal fun conversationAttachmentPickerAction(
    hasComposer: Boolean,
    confirmedTarget: ComposerTarget?,
    draftKey: String?,
    sharing: Boolean,
    attachmentPicker: ChatAttachmentPicker?,
    onLaunch: () -> Unit = {},
): (() -> Unit)? {
    if (
        !hasComposer ||
            confirmedTarget == null ||
            draftKey == null ||
            sharing ||
            attachmentPicker == null ||
            attachmentPicker.active
    ) {
        return null
    }
    return {
        onLaunch()
        attachmentPicker.pick(false, draftKey, confirmedTarget.key, null)
    }
}

@Composable
internal fun GmailAttachmentCard(modifier: Modifier = Modifier) {
    val onPickAttachment = LocalConversationAttachmentPicker.current
    ConversationActionCard(
        title = R.string.gmail_attachment_title,
        modifier = modifier,
        description = R.string.gmail_attachment_hint,
        testTag = "gmail-attachment-card",
        icon = UiR.drawable.okou_ic_mail,
    ) {
        ConversationActionButtons {
            ChatCardButton(
                label = stringResource(UiR.string.okou_action_choose_file),
                onClick = { onPickAttachment?.invoke() },
                modifier = Modifier.testTag("gmail-attachment-choose-file"),
                emphasis = ChatCardButtonEmphasis.Primary,
                enabled = onPickAttachment != null,
            )
        }
    }
}

@Composable
internal fun GmailRunAttachmentCard(card: GmailAttachmentRequest, modifier: Modifier) {
    val cards = LocalConversationActionCards.current?.gmailActions ?: return
    val switches by cards.switches.collectAsStateWithLifecycle()
    if (switches[GmailActionSwitch] != true) return
    val model = cards.attachments ?: return
    val states by model.states.collectAsStateWithLifecycle()
    val state = states[card]
    key(card, model, state == null) {
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            model.check(card, refresh = model.states.value[card] is GmailAttachmentState.Review)
        }
    }
    ConversationActionCard(
        title = R.string.gmail_run_attachment_title,
        modifier = modifier,
        testTag = "gmail-run-attachment",
    ) {
        Text(
            stringResource(R.string.gmail_run_attachment_from, card.sender),
            style = MaterialTheme.typography.bodyMedium,
        )
        for (name in card.filenames) Text(name, style = MaterialTheme.typography.bodyMedium)
        when (state) {
            GmailAttachmentState.Closed ->
                Text(stringResource(R.string.gmail_run_attachment_closed))
            GmailAttachmentState.Submitted ->
                Text(stringResource(R.string.gmail_run_attachment_submitted))
            GmailAttachmentState.Unavailable,
            GmailAttachmentState.Unconfirmed -> {
                Text(
                    stringResource(
                        if (state == GmailAttachmentState.Unavailable)
                            R.string.gmail_run_attachment_unavailable
                        else R.string.gmail_run_attachment_failed,
                    ),
                    color = MaterialTheme.colorScheme.error,
                )
                OkouActionButton(
                    label = stringResource(UiR.string.conversation_action_check_status),
                    onClick = { model.check(card, refresh = true) },
                )
            }
            else -> {
                val connection =
                    (state as? GmailAttachmentState.Review)?.access as? GmailAccess.Connect
                Text(
                    if (connection == null) stringResource(R.string.gmail_run_attachment_review)
                    else stringResource(R.string.gmail_run_attachment_connect, connection.email),
                    style = MaterialTheme.typography.bodyMedium,
                )
                ConversationActionButtons {
                    OkouActionButton(
                        label = stringResource(UiR.string.settings_cancel),
                        onClick = { model.cancel(card) },
                        treatment = OkouActionTreatment.Outline,
                        enabled = state is GmailAttachmentState.Review,
                    )
                    OkouActionButton(
                        label = stringResource(R.string.gmail_run_attachment_approve),
                        onClick = { model.approve(card) },
                        enabled = state is GmailAttachmentState.Review,
                        pending =
                            state == GmailAttachmentState.Working ||
                                state == GmailAttachmentState.Checking,
                        modifier = Modifier.testTag("gmail-run-attachment-approve"),
                    )
                }
            }
        }
    }
}

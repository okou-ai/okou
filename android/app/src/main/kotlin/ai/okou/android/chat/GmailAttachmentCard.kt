package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.mail.R as MailR
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource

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
    ) {
        ConversationActionButtons {
            OkouActionButton(
                label = stringResource(UiR.string.okou_action_choose_file),
                onClick = { onPickAttachment?.invoke() },
                modifier = Modifier.testTag("gmail-attachment-choose-file"),
                enabled = onPickAttachment != null,
            )
        }
    }
}

@Composable
internal fun GmailRunAttachmentCard(card: GmailAttachmentRequest, modifier: Modifier) {
    ConversationActionCard(
        title = MailR.string.mail_review_gmail,
        modifier = modifier,
        testTag = "gmail-run-attachment",
    ) {
        Text(
            stringResource(R.string.gmail_run_attachment_from, card.sender),
            style = MaterialTheme.typography.bodyMedium,
        )
        for (name in card.filenames) Text(name, style = MaterialTheme.typography.bodyMedium)
        Text(
            stringResource(MailR.string.mail_review_gmail_attachments),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

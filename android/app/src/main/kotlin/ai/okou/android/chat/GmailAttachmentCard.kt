package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardButton
import ai.okou.android.designsystem.components.content.ChatCardButtonEmphasis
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
        icon = UiR.drawable.okou_ic_mail,
    ) {
        ConversationActionButtons {
            ChatCardButton(
                label = stringResource(R.string.gmail_attachment_choose_file),
                onClick = { onPickAttachment?.invoke() },
                modifier = Modifier.testTag("gmail-attachment-choose-file"),
                emphasis = ChatCardButtonEmphasis.Primary,
                enabled = onPickAttachment != null,
            )
        }
    }
}

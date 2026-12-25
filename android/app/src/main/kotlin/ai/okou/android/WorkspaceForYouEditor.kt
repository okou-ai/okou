package ai.okou.android

import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.chat.ChatAttachmentPicker
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerTopInset
import ai.okou.android.chat.ComposerDestination
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ComposerWorkflowOverlay
import ai.okou.android.chat.composerDestinationHeadroom
import ai.okou.android.chat.rememberWorkspaceComposerAttachmentPreviews
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.foryou.ForYouAction
import ai.okou.android.foryou.ForYouDirection
import ai.okou.android.foryou.ForYouModel
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun WorkspaceForYouEditor(
    model: ForYouModel,
    busy: Boolean,
    isCurrentDestination: () -> Boolean,
    composer: ChatComposerModel,
    attachmentPicker: ChatAttachmentPicker?,
    direction: ForYouDirection,
    open: Boolean,
    inset: Dp,
    onVoiceBusy: (Boolean) -> Unit,
    modifier: Modifier,
    snackbar: SnackbarHostState,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit,
    compact: Boolean,
    workflowOverlay: ComposerWorkflowOverlay,
    appBarHeight: Dp,
    openUploadedAttachment: ((ChatAttachmentReference) -> Unit)?,
    attachmentImages: InlineArtifactImages?,
) {
    val chat = direction.chat
    val target = ComposerTarget(threadId = chat?.id, suggestionId = direction.cardId)
    val attachmentPreviews =
        rememberWorkspaceComposerAttachmentPreviews(
            model = composer,
            target = target,
            threadId = target.threadId.orEmpty(),
            inlineImages = attachmentImages,
            openUploadedAttachment = openUploadedAttachment,
            hostDraftPreviewInRoute = true,
        )
    ChatComposerField(
        composer,
        target,
        modifier =
            modifier.padding(
                // The chip floats above the input's own top inset.
                top =
                    if (chat == null) 0.dp
                    else composerDestinationHeadroom() - ChatComposerTopInset,
            ),
        isCurrentDestination = {
            isCurrentDestination() && model.state.value.direction == direction
        },
        sendAvailable = open && !busy && direction.verified,
        attachmentPicker = attachmentPicker,
        attachmentPreviews = attachmentPreviews,
        workflowOverlay = workflowOverlay,
        appBarHeight = appBarHeight,
        conversationSnackbar = snackbar,
        onOptionsFeedbackInOverlay = onOptionsFeedbackInOverlay,
        inputLabel = R.string.for_you_note,
        focusOnOpen = open,
        editAvailable = open && !busy,
        sendContextVersion = direction.card.contextVersion,
        submitInPlace = {
            model.act(
                direction.cardId,
                ForYouAction.SendDirection(direction, composer.directionSubmission(it)),
            )
        },
        compactForIme = compact,
        sendDestination =
            chat?.let {
                ComposerDestination(
                    it.title?.takeIf(String::isNotBlank)
                        ?: stringResource(R.string.inline_reference_chat),
                    UiR.drawable.okou_ic_chat_bubble,
                )
            },
        hostDraftPreviewInRoute = true,
        horizontalInset = inset,
        onVoiceBusy = onVoiceBusy,
    )
}

internal fun ChatComposerModel.hasDirectionInput(cardId: String): Boolean {
    val state = uiState.value
    val target = ComposerTarget(suggestionId = cardId)
    return state.entry(target).pending != null ||
        state.inlineContent(target).hasContent ||
        state.attachments(target).isNotEmpty()
}

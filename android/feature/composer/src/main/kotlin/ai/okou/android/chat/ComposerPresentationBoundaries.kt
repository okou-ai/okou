package ai.okou.android.chat

import ai.okou.android.artifacts.LocalFileState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import java.io.File

/**
 * Host-supplied model status, picker content, and send-time policy for the composer. Provider
 * capabilities, account checks, and per-chat writes remain with their owners outside the editor.
 */
@Stable
interface ComposerModelControls {
    val mark: ComposerModelMark
    val label: String
    val selectionKnown: Boolean
    val visible: Boolean
    val enabled: Boolean
    val opens: Boolean
    val needsAttention: Boolean
    val catalogUnavailable: Boolean

    val hasPicker: Boolean
        get() = true

    val listPageTitle: String
    val optionsOwner: Any?

    fun setOptionsVisible(visible: Boolean)

    fun resolveSendPolicy(): DraftModelPolicy?

    @Composable
    fun PickerContent(
        listPage: Boolean,
        openList: (Boolean) -> Unit,
        focusedModel: MutableState<String?>,
        backFocus: FocusRequester,
    )
}

sealed interface ChatDraftPreviewTarget {
    val returnKey: String

    data class Images(val keys: List<String>, val start: Int) : ChatDraftPreviewTarget {
        override val returnKey: String
            get() = keys[start]
    }

    data class File(
        val key: String,
        val filename: String,
        val contentType: String,
        val size: Long?,
    ) : ChatDraftPreviewTarget {
        override val returnKey: String
            get() = key
    }
}

data class ChatDraftPreviewVisit(
    val composerTarget: ComposerTarget = ComposerTarget(),
    val targetKey: String = composerTarget.key,
    val draftKey: String,
    val target: ChatDraftPreviewTarget,
    val restoreKeyboard: Boolean,
    val inModal: Boolean = false,
)

data class ChatDraftPreviewReturn(
    val targetKey: String,
    val draftKey: String,
    val returnKey: String,
    val restoreKeyboard: Boolean,
)

typealias UploadedAttachmentThumbnail = @Composable (ChatAttachmentReference, Modifier) -> Unit

/**
 * Host-supplied external attachment previews and file actions. Local attachment editing, staging,
 * uploads, and focus restoration remain inside the composer.
 */
@Stable
interface ComposerAttachmentPreviews {
    val hostDraftPreviewInRoute: Boolean
        get() = false

    val openUploaded: ((ChatAttachmentReference) -> Unit)?
        get() = null

    val uploadedImageThumbnail: UploadedAttachmentThumbnail?
        get() = null

    fun canPreviewLocalFile(contentType: String, filename: String): Boolean = false

    @Composable
    fun UnsupportedFileSheet(
        filename: String,
        contentType: String,
        size: Long?,
        file: LocalFileState,
        tooLarge: Boolean,
        onClose: () -> Unit,
    ) = Unit

    @Composable
    fun ModalPreview(
        visit: ChatDraftPreviewVisit,
        attachments: List<DraftChatAttachment>,
        onClose: () -> Unit,
    ) = Unit
}

/**
 * Host-supplied first-send destination picker and new-project form. The editor owns chip layout,
 * draft synchronization, send blocking while open, and focus/IME restoration.
 */
@Stable
interface ComposerDestinationPicker {
    val isOpen: Boolean

    fun open()

    fun dismiss()

    @Composable
    fun destination(
        selected: DraftSendDestination,
        selectionEnabled: Boolean,
        onSelect: () -> Unit,
    ): ComposerDestination

    @Composable
    fun Overlay(
        selected: DraftSendDestination,
        unavailable: Boolean,
        visible: Boolean,
        onFolderAccessLost: (ProjectFolder) -> Unit,
        onSelect: (DraftSendDestination) -> Unit,
    )
}

/**
 * Host-supplied conversation link read by the editor for Stop, suggested follow-up, and active
 * editor binding. Concrete run controls and transcript recovery actions remain with the host.
 */
@Stable
interface ComposerConversationHost {
    val canStop: Boolean
    val stopping: Boolean
    val followup: String?

    fun stop()

    fun bindEditor(activeEditor: (() -> ChatComposerModel?)?, changeModel: (() -> Unit)?)
}

/**
 * Host-supplied voice playback coordination and compact draft-clip player. Keeps voice playback
 * with the message UI while preserving exclusive microphone/playback ownership.
 */
@Stable
interface ComposerVoicePlayback {
    val isRecording: Boolean

    fun beginCapture(owner: Any)

    fun endCapture(owner: Any)

    fun stopPlayback()

    @Composable
    fun DraftClip(
        fileIds: List<String>,
        localFile: File?,
        durationSeconds: Int?,
        modifier: Modifier,
        enabled: Boolean,
        onRetry: (() -> Unit)?,
    )
}

val LocalComposerVoiceOnly = staticCompositionLocalOf { false }

val LocalComposerVoicePlayback = staticCompositionLocalOf<ComposerVoicePlayback?> { null }

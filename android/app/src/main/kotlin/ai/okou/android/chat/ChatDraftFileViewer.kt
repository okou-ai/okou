package ai.okou.android.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.Dp

internal data class ChatDraftFileVisit(
    val targetKey: String,
    val draftKey: String,
    val key: String,
    val kind: LocalFilePreviewKind,
    val filename: String,
    val contentType: String,
    val size: Long?,
    val restoreKeyboard: Boolean,
)

@Composable
internal fun ChatDraftFileViewer(
    model: ChatComposerModel,
    target: ComposerTarget,
    visit: ChatDraftFileVisit,
    attachments: List<DraftChatAttachment>,
    listPaneWidth: Dp?,
    onBack: () -> Unit,
) {
    val byKey = remember(attachments) { attachments.filter { it.staged }.associateBy { it.key } }
    val active = byKey[visit.key]
    val file = remember(model, active?.key) { active?.let { model.attachmentFile(it.key) } }
    LocalFileViewer(
        accessKey = visit.key,
        kind = visit.kind,
        filename = active?.filename ?: visit.filename,
        contentType = active?.resolvedContentType() ?: visit.contentType,
        size = active?.size ?: visit.size,
        file = file,
        listPaneWidth = listPaneWidth,
        onBack = onBack,
        unavailable = active == null,
        canAccess = {
            model.draftFileVisit === visit &&
                model.uiState.value.draftKey(target) == visit.draftKey &&
                model.uiState.value.attachments(target).any { it.key == visit.key && it.staged }
        },
    )
}

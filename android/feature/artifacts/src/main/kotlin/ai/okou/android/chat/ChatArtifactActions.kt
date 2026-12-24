package ai.okou.android.chat

import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.InlineArtifactImages

data class ChatArtifactActions(
    val open: (link: String, focusKey: String) -> Unit,
    val restoreKey: String?,
    val restored: () -> Unit,
    val images: InlineArtifactImages? = null,
    val threadId: String = "",
    val restoreReply: () -> Unit = restored,
    val openPreview: ((ArtifactPreviewVisit, String) -> Unit)? = null,
    val openInlineImage: ((String, String) -> Unit)? = null,
    val openInlineVideo: ((String, String) -> Unit)? = null,
    val canOpenInlineMedia: Boolean = true,
    val mediaGalleryEnabled: Boolean = false,
    val openGalleryItem: ((source: String, focusKey: String, autoPlay: Boolean) -> Unit)? = null,
)

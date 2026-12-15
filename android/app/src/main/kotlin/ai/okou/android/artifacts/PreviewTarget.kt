package ai.okou.android.artifacts

import ai.okou.android.chat.ChatAttachmentReference
import android.net.Uri
import okhttp3.HttpUrl

internal const val ExternalImagePreviewPrefix = "external-image:"
private const val ChatAttachmentPreviewPrefix = "chat-attachment:"

internal sealed interface PreviewTarget {
    val rawId: String

    data class ChatAttachment(
        override val rawId: String,
        val attachment: ChatAttachmentReference,
    ) : PreviewTarget {
        val kind: ArtifactKind = fileArtifactKind(attachment.contentType, attachment.filename)
    }

    data class ExternalMedia(
        override val rawId: String,
        val rawUrl: String,
        val url: HttpUrl?,
        val videoMimeType: String?,
    ) : PreviewTarget {
        val isVideo: Boolean
            get() = videoMimeType != null

        val kind: ArtifactKind
            get() = if (isVideo) ArtifactKind.Video else ArtifactKind.Image
    }

    data class MessageLink(override val rawId: String, val artifact: MessageArtifact) :
        PreviewTarget

    data class Artifact(override val rawId: String) : PreviewTarget

    val knownKind: ArtifactKind?
        get() =
            when (this) {
                is ChatAttachment -> kind
                is ExternalMedia -> kind
                is MessageLink -> artifact.kind
                is Artifact -> null
            }

    val isImage: Boolean
        get() =
            when (this) {
                is ChatAttachment -> kind == ArtifactKind.Image
                is ExternalMedia -> !isVideo
                is MessageLink -> artifact.kind == ArtifactKind.Image
                is Artifact -> false
            }

    val isVideo: Boolean
        get() =
            when (this) {
                is ChatAttachment -> kind == ArtifactKind.Video
                is ExternalMedia -> isVideo
                is MessageLink -> artifact.kind.isVideoKind
                is Artifact -> false
            }

    val isPdf: Boolean
        get() =
            when (this) {
                is ChatAttachment -> kind == ArtifactKind.Pdf
                is ExternalMedia -> false
                is MessageLink -> artifact.kind == ArtifactKind.Pdf
                is Artifact -> false
            }

    val isVisualChatAttachment: Boolean
        get() = this is ChatAttachment && (kind == ArtifactKind.Image || kind == ArtifactKind.Video)

    val inlineRevokeSource: String?
        get() =
            when (this) {
                is ChatAttachment,
                is ExternalMedia -> rawId
                is MessageLink ->
                    when (artifact) {
                        is MessageArtifact.Reference,
                        is MessageArtifact.AuthenticatedFile -> artifact.canonicalLink
                        is MessageArtifact.PublishedFile -> externalMediaPreviewId(artifact.url)
                        else -> null
                    }
                is Artifact -> null
            }
}

internal fun externalMediaPreviewId(url: HttpUrl): String = "$ExternalImagePreviewPrefix$url"

internal fun externalMediaPreviewId(url: String): String = "$ExternalImagePreviewPrefix$url"

internal fun ChatAttachmentReference.attachmentPreviewId(): String =
    ChatAttachmentPreviewPrefix +
        listOf(id, filename, contentType).joinToString("/") { Uri.encode(it) }

internal fun parsePreviewTarget(
    rawId: String,
    parseArtifact: (String) -> MessageArtifact? = ::parseMessageArtifact,
): PreviewTarget {
    if (rawId.startsWith(ExternalImagePreviewPrefix)) {
        val rawUrl = rawId.removePrefix(ExternalImagePreviewPrefix)
        val url = artifactHttpsUrl(rawUrl)
        return PreviewTarget.ExternalMedia(
            rawId = rawId,
            rawUrl = rawUrl,
            url = url,
            videoMimeType = url?.let(::externalVideoMimeType),
        )
    }
    parseChatAttachment(rawId)?.let { attachment ->
        return PreviewTarget.ChatAttachment(rawId, attachment)
    }
    parseArtifact(rawId)?.let { artifact ->
        return PreviewTarget.MessageLink(rawId, artifact)
    }
    return PreviewTarget.Artifact(rawId)
}

private fun parseChatAttachment(value: String): ChatAttachmentReference? {
    if (!value.startsWith(ChatAttachmentPreviewPrefix)) return null
    val parts = value.removePrefix(ChatAttachmentPreviewPrefix).split('/')
    if (parts.size != 3) return null
    val (id, name, type) = parts.map(Uri::decode)
    return if (id.isNotBlank() && name.isNotBlank() && type.isNotBlank()) {
        ChatAttachmentReference(id, name, type)
    } else null
}

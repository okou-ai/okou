package ai.okou.android.artifacts

import ai.okou.android.api.parseHttpsUrl
import ai.okou.android.chat.ChatAttachmentReference
import android.net.Uri
import okhttp3.HttpUrl

const val ExternalImagePreviewPrefix = "external-image:"
private const val ChatAttachmentPreviewPrefix = "chat-attachment:"
private const val AnnotatedImagePreviewPrefix = "chat-annotated-image:"

sealed interface PreviewTarget {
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
        val kind: ArtifactKind
            get() = if (videoMimeType != null) ArtifactKind.Video else ArtifactKind.Image
    }

    data class MessageLink(override val rawId: String, val artifact: MessageArtifact) :
        PreviewTarget

    data class Artifact(override val rawId: String) : PreviewTarget

    val directKind: ArtifactKind?
        get() =
            when (this) {
                is ChatAttachment -> kind
                is ExternalMedia -> kind
                is MessageLink,
                is Artifact -> null
            }

    val isVideo: Boolean
        get() = (directKind ?: (this as? MessageLink)?.artifact?.kind)?.isVideoKind == true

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

fun externalMediaPreviewId(url: HttpUrl): String = "$ExternalImagePreviewPrefix$url"

fun externalMediaPreviewId(url: String): String = "$ExternalImagePreviewPrefix$url"

// Saved navigation retains this link but not the in-memory gallery or its entries.
fun ChatAttachmentReference.attachmentPreviewId(annotated: Boolean = false): String =
    (if (annotated) AnnotatedImagePreviewPrefix else ChatAttachmentPreviewPrefix) +
        listOf(id, filename, contentType).joinToString("/") { Uri.encode(it) }

internal fun String.isAnnotatedImagePreview(): Boolean = startsWith(AnnotatedImagePreviewPrefix)

fun parsePreviewTarget(
    rawId: String,
    parseArtifact: (String) -> MessageArtifact? = ::parseMessageArtifact,
): PreviewTarget {
    if (rawId.startsWith(ExternalImagePreviewPrefix)) {
        val rawUrl = rawId.removePrefix(ExternalImagePreviewPrefix)
        val url = parseHttpsUrl(rawUrl)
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
    val payload =
        when {
            value.isAnnotatedImagePreview() -> value.removePrefix(AnnotatedImagePreviewPrefix)
            value.startsWith(ChatAttachmentPreviewPrefix) ->
                value.removePrefix(ChatAttachmentPreviewPrefix)
            else -> return null
        }
    val parts = payload.split('/')
    if (parts.size != 3) return null
    val (id, name, type) = parts.map(Uri::decode)
    return if (id.isNotBlank() && name.isNotBlank() && type.isNotBlank()) {
        ChatAttachmentReference(id, name, type)
    } else null
}

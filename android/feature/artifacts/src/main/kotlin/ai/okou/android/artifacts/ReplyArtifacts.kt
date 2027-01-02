package ai.okou.android.artifacts

import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.MarkdownArtifactMatch
import ai.okou.android.chat.MarkdownInsert
import ai.okou.android.chat.ReplyArtifact
import ai.okou.android.chat.conversationLink

fun MessageArtifact.toMarkdownArtifactMatch(): MarkdownArtifactMatch<ReplyArtifact> =
    MarkdownArtifactMatch(
        identityKey = identityKey,
        defaultTitle = defaultTitle,
        card = this::replyArtifact,
        isImage = kind == ArtifactKind.Image,
        isMedia = kind == ArtifactKind.Image || kind == ArtifactKind.Video,
        mayRenderInlineMedia = mayRenderInlineMedia,
        readOnlyFallbackLabel =
            when (this) {
                is MessageArtifact.AuthenticatedFile -> filename
                is MessageArtifact.Reference -> if (mayRenderInlineMedia) null else defaultTitle
                is MessageArtifact.PublishedFile,
                is MessageArtifact.PublishedSite,
                is MessageArtifact.HostedSite -> defaultTitle
            },
    )

fun ConversationLink.messageArtifact(): MessageArtifact? =
    if (this is ConversationLink.Web && !hasParentTraversal) parseMessageArtifact(url.toString())
    else null

fun MessageArtifact.replyArtifact(title: String): ReplyArtifact =
    ReplyArtifact(previewLink, title, identityKey, kind, defaultTitle)

fun ReplyArtifact.previewEntry(): ArtifactPreviewEntry =
    ArtifactItem(link, title, kind, null).previewEntry()

fun MarkdownInsert.Image.previewEntry(
    canOpenLink: (ConversationLink) -> Boolean,
): ArtifactPreviewEntry? {
    val source = source ?: return null
    val outerArtifact = outerLink?.let(::messageArtifactLink) != null
    if (outerLink?.let(::conversationLink)?.let(canOpenLink) == true || outerArtifact) return null
    return ArtifactPreviewEntry(source, description)
}

fun inlineArtifactIdentity(source: String): String? =
    when (val target = parsePreviewTarget(source)) {
        is PreviewTarget.ExternalMedia -> messageArtifactIdentity(target.rawUrl)
        is PreviewTarget.MessageLink -> target.artifact.identityKey
        else -> null
    }

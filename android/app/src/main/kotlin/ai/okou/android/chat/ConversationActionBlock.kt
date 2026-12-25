package ai.okou.android.chat

import ai.okou.android.api.generated.ApiHeaders

internal data class ConversationActionContext(
    val threadId: String,
    val orgId: String? = null,
    val userId: String? = null,
    val htmlPreviewEnabled: Boolean = false,
    val chatFormsEnabled: Boolean = false,
    val confirmedThread: Boolean = true,
)

internal sealed interface ConversationActionBlock {
    val originalUrl: String

    /** A host-supplied external action card. Conversation owns placement and link focus. */
    interface External : ConversationActionBlock {
        val usesLinkFocus: Boolean
            get() = false
    }

    data class Unavailable(
        override val originalUrl: String,
        val retiredRemoteAccess: Boolean = false,
    ) : ConversationActionBlock

    data class Elicitation(
        override val originalUrl: String,
        val request: ElicitationActionRequest,
    ) : ConversationActionBlock {
        override fun toString() = "Elicitation"
    }

    data class Options(
        override val originalUrl: String,
        val request: OptionsActionRequest,
    ) : ConversationActionBlock {
        override fun toString() = "Options"
    }
}

private val escapedChatUploadedFilePath = Regex.escape(ApiHeaders.CHAT_UPLOADED_FILE_PATH)

private val artifactHintRegex =
    Regex(
        "[\\[<]|[Hh][Tt][Tt][Pp][Ss]?://|/(?:artifacts|f)/|$escapedChatUploadedFilePath\\?",
    )

internal fun mayContainArtifactCandidate(source: String): Boolean =
    artifactHintRegex.containsMatchIn(source)

/**
 * Classifies built-in conversation actions (questions/forms and options) and keeps malformed or
 * mismatched built-in action links inert as [ConversationActionBlock.Unavailable].
 */
internal fun classifyBuiltInConversationActionUrl(
    value: String,
    context: ConversationActionContext?,
    webOrigin: String = TrustedPlatformUrls.defaultWebOrigin,
    apiOrigin: String = TrustedPlatformUrls.defaultApiOrigin,
): ConversationActionBlock? {
    if (context == null) return null
    val url =
        TrustedPlatformUrls.parseTrustedPlatformUrl(value, webOrigin, apiOrigin) ?: return null
    val path = url.encodedPath
    val invalid = ConversationActionBlock.Unavailable(value)
    if (path.startsWith(ElicitationPath)) {
        val request = parseElicitationRequest(value, url, context.threadId) ?: return invalid
        return ConversationActionBlock.Elicitation(value, request)
    }
    if (path.startsWith(OptionsPath)) {
        val request = parseOptionsRequest(value, url, context.threadId) ?: return invalid
        return ConversationActionBlock.Options(value, request)
    }
    return null
}

package ai.okou.android.chat

import ai.okou.android.api.generated.ApiHeaders

data class ConversationActionContext(
    val threadId: String,
    val orgId: String? = null,
    val userId: String? = null,
    val chatFormsEnabled: Boolean = false,
    val confirmedThread: Boolean = true,
)

sealed interface ConversationActionBlock {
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
    Regex("[\\[<]|[Hh][Tt][Tt][Pp][Ss]?://|/(?:artifacts|f)/|$escapedChatUploadedFilePath\\?")

internal fun mayContainArtifactCandidate(source: String): Boolean =
    artifactHintRegex.containsMatchIn(source)

internal fun PlatformUrlCandidate.classifyAction(
    context: ConversationActionContext,
    externalActions: ConversationExternalActions?,
): ConversationActionBlock? =
    classifyBuiltInConversationActionUrl(this, context)
        ?: externalActions?.classifyUrl(this, context)

/**
 * Classifies built-in conversation actions (questions/forms and options) and keeps malformed or
 * mismatched built-in action links inert as [ConversationActionBlock.Unavailable].
 */
fun classifyBuiltInConversationActionUrl(
    destination: PlatformUrlCandidate,
    context: ConversationActionContext,
): ConversationActionBlock? {
    val url = destination.trustedUrl ?: return null
    val value = destination.value
    val path = url.encodedPath
    val invalid = ConversationActionBlock.Unavailable(value)
    if (path.startsWith(ElicitationPath)) {
        val request = parseElicitationRequest(value, url, context.threadId) ?: return invalid
        if (!request.payload.isChatQuestion) return null
        return ConversationActionBlock.Elicitation(value, request)
    }
    if (path.startsWith(OptionsPath)) {
        val request = parseOptionsRequest(value, url, context.threadId) ?: return invalid
        return ConversationActionBlock.Options(value, request)
    }
    return null
}

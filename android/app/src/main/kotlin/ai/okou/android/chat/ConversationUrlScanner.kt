package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.settings.CodexResetRequest
import okhttp3.HttpUrl

/** App-owned external conversation action blocks supplied through [WorkspaceExternalActions]. */
internal sealed interface ExternalConversationActionBlock : ConversationActionBlock.External {
    data class Approval(override val originalUrl: String, val id: String, val threadId: String?) :
        ExternalConversationActionBlock, MarkdownActionAfterLabel {
        override val usesLinkFocus: Boolean
            get() = true
    }

    data class Connector(
        override val originalUrl: String,
        val request: ConnectorConversationRequest,
    ) : ExternalConversationActionBlock

    data class RemoteDevice(
        override val originalUrl: String,
        val request: RemoteDeviceRequest,
    ) : ExternalConversationActionBlock

    data class WorkspaceAction(
        override val originalUrl: String,
        val request: CodexResetRequest,
    ) : ExternalConversationActionBlock

    data class BrowserAuthorization(
        override val originalUrl: String,
        val request: BrowserAuthorizationTarget,
    ) : ExternalConversationActionBlock

    data class Mail(
        override val originalUrl: String,
        val review: MailReviewLink,
    ) : ExternalConversationActionBlock {
        override val usesLinkFocus: Boolean
            get() = true
    }

    data class BrowserSession(override val originalUrl: String, val threadId: String) :
        ExternalConversationActionBlock

    data class GmailAttachment(
        override val originalUrl: String,
        val request: GmailAttachmentRequest? = null,
    ) : ExternalConversationActionBlock {
        override fun toString() = "GmailAttachment"
    }

    data class GmailTrigger(val request: GmailTriggerRequest) : ExternalConversationActionBlock {
        override val originalUrl
            get() = request.sourceUrl

        override fun toString() = "GmailTrigger"
    }

    data class BrowserUserAction(
        override val originalUrl: String,
        val request: BrowserUserActionRequest,
    ) : ExternalConversationActionBlock {
        override fun toString() = "BrowserUserAction"
    }
}

internal fun mailReviewLink(value: String): MailReviewLink? =
    mailReviewLink(value, BuildConfig.WEB_ORIGIN, BuildConfig.API_ORIGIN)

internal fun classifyStandaloneConversationAction(
    value: String,
): ConversationActionBlock.External? =
    approval(PlatformUrlCandidate(value, BuildConfig.WEB_ORIGIN, BuildConfig.API_ORIGIN), null)

private fun approval(
    destination: PlatformUrlCandidate,
    threadId: String?,
): ExternalConversationActionBlock.Approval? {
    val id = destination.chatActionId() ?: return null
    val target = destination.webOrigin.trimEnd('/') + "/actions/" + id
    return ExternalConversationActionBlock.Approval(target, id, threadId)
}

internal fun HttpUrl.isWorkspacePlanLink(): Boolean =
    encodedPath == "/" &&
        queryParameterValues("settings") == listOf("billing") &&
        queryParameterValues("billingView") == listOf("plans")

/**
 * Classifies native conversation actions (both built-in and app-owned external actions) and keeps
 * malformed, retired, or mismatched claims inert.
 */
internal fun classifyConversationActionUrl(
    value: String,
    context: ConversationActionContext?,
    webOrigin: String = BuildConfig.WEB_ORIGIN,
    apiOrigin: String = BuildConfig.API_ORIGIN,
): ConversationActionBlock? {
    if (context == null) return null
    val destination = PlatformUrlCandidate(value, webOrigin, apiOrigin)
    return classifyBuiltInConversationActionUrl(destination, context)
        ?: classifyExternalConversationActionUrl(destination, context)
}

/**
 * Classifies app-owned external conversation actions (connectors, remote devices, browser, mail,
 * subscription reset, and financial actions), keeping malformed or retired claims inert.
 */
internal fun classifyExternalConversationActionUrl(
    destination: PlatformUrlCandidate,
    context: ConversationActionContext,
): ConversationActionBlock? {
    val value = destination.value
    approval(destination, context.threadId)?.let {
        return it
    }
    val url = destination.trustedUrl ?: return null
    val searchUrl = url.withFormQuerySpaces()
    browserSessionThreadId(url, context.threadId)?.let { threadId ->
        return ExternalConversationActionBlock.BrowserSession(value, threadId)
    }
    if (searchUrl.isWorkspacePlanLink()) {
        return financialActions?.plan(
            value,
            url.toString(),
            searchUrl.queryParameterValues("presentationPaywallRun"),
        )
    }
    classifyBrowserUserActionLink(value, searchUrl, context.threadId)?.let { link ->
        return when (link) {
            is BrowserUserActionRequest ->
                ExternalConversationActionBlock.BrowserUserAction(value, link)
            BrowserUserActionLink.Unavailable -> ConversationActionBlock.Unavailable(value)
        }
    }

    return null
}

package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.settings.CodexResetRequest
import java.util.Locale
import okhttp3.HttpUrl
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Document
import org.commonmark.node.Link
import org.commonmark.node.Paragraph

/** App-owned external conversation action blocks supplied through [WorkspaceExternalActions]. */
internal sealed interface ExternalConversationActionBlock : ConversationActionBlock.External {
    data class Connector(
        override val originalUrl: String,
        val request: ConnectorConversationRequest,
    ) : ExternalConversationActionBlock

    data class ConnectorConfirmation(
        override val originalUrl: String,
        val link: ConversationLink.Web,
        val attemptId: String,
    ) : ExternalConversationActionBlock, MarkdownActionAfterLabel {
        override val usesLinkFocus: Boolean
            get() = true
    }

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

private val subscriptionResetPath = Regex("^/subscriptions/([^/]+)/reset$")
private val browserAuthorizationPath =
    Regex("^/browser/authorize/(vm0_browser_authorization_request_[A-Za-z0-9_-]{43})$")
private val gmailAttachmentPath = Regex("^/chats/([^/]+)$")
private val browserUserActionPath = Regex("^/browser/actions/([^/]+)$")
private val browserUserActionTokenPattern = Regex("^vm0_browser_user_action_[A-Za-z0-9_-]{43}$")

private const val MaxReasonLength = 500
private const val MaxBrowserCallbackPromptLength = 200

internal fun mailReviewLink(value: String): MailReviewLink? =
    mailReviewLink(value, BuildConfig.WEB_ORIGIN, BuildConfig.API_ORIGIN)

internal fun classifyStandaloneConversationAction(
    value: String,
): ConversationActionBlock.External? =
    mailReviewLink(value)?.let { ExternalConversationActionBlock.Mail(value, it) }

internal fun HttpUrl.isWorkspacePlanLink(): Boolean =
    encodedPath == "/" &&
        queryParameterValues("settings") == listOf("billing") &&
        queryParameterValues("billingView") == listOf("plans")

private fun String.hasGmailRequest() = "#gmail-trigger?" in this || "#gmail-attachment?" in this

internal fun gmailActionMatcher(
    blocks: List<HistoryBlock>,
    threadId: String,
    messageId: String,
    gmailAttachmentsEnabled: Boolean,
    gmailTriggersEnabled: Boolean,
): ConversationReplyExternalAction? {
    val source =
        blocks.singleOrNull { it.kind == HistoryBlockKind.Text && it.text.hasGmailRequest() }?.text
            ?: return null
    val action: ConversationActionBlock.External =
        if ("#gmail-trigger?" in source) {
            if (
                !gmailTriggersEnabled ||
                    "#gmail-attachment?" in source ||
                    source.indexOf("#gmail-trigger?") != source.lastIndexOf("#gmail-trigger?")
            ) {
                return null
            }
            GmailTriggerRequest.parse(threadId, messageId, source)?.let {
                ExternalConversationActionBlock.GmailTrigger(it)
            } ?: return null
        } else {
            if (!gmailAttachmentsEnabled) return null
            GmailAttachmentRequest.parse(threadId, messageId, source)?.let {
                ExternalConversationActionBlock.GmailAttachment(it.sourceUrl, it)
            } ?: return null
        }
    val offset = source.indexOf(action.originalUrl)
    return ConversationReplyExternalAction { blockText, destination, node ->
        if (blockText != source || destination != action.originalUrl) {
            return@ConversationReplyExternalAction null
        }
        // CommonMark lets a quote or list continue on a line without its marker.
        val paragraph = node.parent as? Paragraph ?: return@ConversationReplyExternalAction null
        val document = paragraph.parent as? Document ?: return@ConversationReplyExternalAction null
        // A decoded link elsewhere must not promote a literal example in a code block.
        val span = node.sourceSpans.singleOrNull() ?: return@ConversationReplyExternalAction null
        if (offset !in span.inputIndex until span.inputIndex + span.length) {
            return@ConversationReplyExternalAction null
        }
        // CommonMark decodes escapes and character references in Markdown destinations.
        var duplicate = false
        document.accept(
            object : AbstractVisitor() {
                override fun visit(link: Link) {
                    if (link !== node && link.destination.hasGmailRequest()) duplicate = true
                }
            },
        )
        action.takeUnless { duplicate }
    }
}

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
    financialActions?.wallet(value, context.threadId)?.let {
        return it
    }
    val url = destination.trustedUrl ?: return null
    if (isRetiredRemoteAuthorizationUrl(url)) {
        return ConversationActionBlock.Unavailable(value, retiredRemoteAccess = true)
    }
    val path = url.encodedPath
    if (path.startsWith("/connectors/")) {
        return when (
            val link =
                classifyConnectorConversationLink(
                    value,
                    url,
                    destination.webOrigin,
                    context.threadId,
                    context.orgId,
                    context.userId,
                )
        ) {
            is ConnectorConversationLink.Confirmation ->
                ExternalConversationActionBlock.ConnectorConfirmation(
                    value,
                    ConversationLink.Web(url),
                    link.attemptId,
                )
            is ConnectorConversationRequest ->
                ExternalConversationActionBlock.Connector(value, link)
            ConnectorConversationLink.Unavailable -> ConversationActionBlock.Unavailable(value)
            null -> null
        }
    }

    classifyRemoteDeviceConversationLink(value, url, context.threadId)?.let { link ->
        return when (link) {
            is RemoteDeviceRequest -> ExternalConversationActionBlock.RemoteDevice(value, link)
            RemoteDeviceConversationLink.Unavailable -> ConversationActionBlock.Unavailable(value)
        }
    }

    val searchUrl = url.withFormQuerySpaces()
    if (path.startsWith("/browsers/")) {
        val id = path.removePrefix("/browsers/").removeSuffix("/")
        return if (chatActionIdMatches(id, context.threadId)) {
            ExternalConversationActionBlock.BrowserSession(value, id.lowercase(Locale.ROOT))
        } else null
    }
    gmailAttachmentPath.matchEntire(path)?.let { match ->
        if (url.encodedFragment == GmailAttachmentFragment && url.encodedQuery == null) {
            val id = match.groupValues[1]
            return if (chatActionIdMatches(id, context.threadId)) {
                ExternalConversationActionBlock.GmailAttachment(value)
            } else null
        }
    }
    if (searchUrl.isWorkspacePlanLink()) {
        return financialActions?.plan(
            value,
            url.toString(),
            searchUrl.queryParameterValues("presentationPaywallRun"),
        )
    }
    val invalid = ConversationActionBlock.Unavailable(value)
    subscriptionResetPath.matchEntire(path)?.let { match ->
        val accountId = match.groupValues[1]
        val keys = searchUrl.queryParameterValues("idempotencyKey")
        if (
            url.fragment != null ||
                !isStrictUuid(accountId) ||
                searchUrl.querySize != 1 ||
                keys.size != 1 ||
                !isStrictUuid(keys[0])
        )
            return invalid
        return ExternalConversationActionBlock.WorkspaceAction(
            value,
            CodexResetRequest(
                accountId.lowercase(Locale.ROOT),
                checkNotNull(keys[0]).lowercase(Locale.ROOT),
            ),
        )
    }

    if (path.startsWith("/browser/authorize/")) {
        val token =
            browserAuthorizationPath.matchEntire(path)?.groupValues?.get(1) ?: return invalid
        if (
            url.fragment != null ||
                searchUrl.querySize != searchUrl.queryParameterNames.size ||
                searchUrl.queryParameterNames.any { it != "threadId" && it != "callbackPrompt" } ||
                !isValidOptionalCallback(searchUrl, context.threadId)
        )
            return invalid
        return ExternalConversationActionBlock.BrowserAuthorization(
            value,
            BrowserAuthorizationTarget(
                token,
                context.threadId,
                searchUrl.queryParameter("callbackPrompt"),
            ),
        )
    }

    if (path == BankingAccessPath) {
        val reason = searchUrl.queryParameterValues("reason").singleOrNull()?.trim().orEmpty()
        val valid =
            url.fragment == null &&
                url.username.isEmpty() &&
                url.password.isEmpty() &&
                hasValidPercentEncoding(value) &&
                searchUrl.queryParameterValues("threadId").size == 1 &&
                searchUrl.queryParameterValues("callbackPrompt").size == 1 &&
                reason.length in 1..MaxReasonLength &&
                isValidRequiredCallback(searchUrl, context.threadId)
        if (!valid) return invalid
        return financialActions?.banking(
            value,
            context.threadId.lowercase(Locale.ROOT),
            reason,
            checkNotNull(searchUrl.queryParameter("callbackPrompt")),
        )
    }

    if (path.startsWith("/browser/actions/")) {
        val token = browserUserActionPath.matchEntire(path)?.groupValues?.get(1) ?: return invalid
        val queryNames = searchUrl.queryParameterNames
        val threadIds = searchUrl.queryParameterValues("threadId")
        val prompts = searchUrl.queryParameterValues("callbackPrompt")
        val prompt = prompts.singleOrNull().orEmpty()
        val valid =
            url.fragment == null &&
                hasValidPercentEncoding(value) &&
                browserUserActionTokenPattern.matches(token) &&
                queryNames == setOf("threadId", "callbackPrompt") &&
                threadIds.size == 1 &&
                prompts.size == 1 &&
                chatActionIdMatches(threadIds[0], context.threadId) &&
                prompt.isNotBlank() &&
                prompt.length <= MaxBrowserCallbackPromptLength
        return if (valid) {
            ExternalConversationActionBlock.BrowserUserAction(
                value,
                BrowserUserActionRequest(token, context.threadId.lowercase(Locale.ROOT), prompt),
            )
        } else invalid
    }

    return null
}

package ai.okou.android.chat

import ai.okou.android.BuildConfig
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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

    data class RemoteDevice(
        override val originalUrl: String,
        val request: RemoteDeviceRequest,
    ) : ExternalConversationActionBlock

    data class WorkspaceAction(
        override val originalUrl: String,
        val request: ConversationWorkspaceRequest,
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

private fun parseRemoteService(value: String?): RemoteDeviceService? =
    when (value) {
        "control" -> RemoteDeviceService.CONTROL
        "network" -> RemoteDeviceService.NETWORK
        "exec" -> RemoteDeviceService.EXEC
        "fs" -> RemoteDeviceService.FS
        "forward" -> RemoteDeviceService.FORWARD
        "desktop" -> RemoteDeviceService.DESKTOP
        "resources" -> RemoteDeviceService.RESOURCES
        else -> null
    }

private val subscriptionResetPath = Regex("^/subscriptions/([^/]+)/reset$")
private val browserAuthorizationPath =
    Regex("^/browser/authorize/(vm0_browser_authorization_request_[A-Za-z0-9_-]{43})$")
private val gmailAttachmentPath = Regex("^/chats/([^/]+)$")
private val browserUserActionPath = Regex("^/browser/actions/([^/]+)$")
private val browserUserActionTokenPattern = Regex("^vm0_browser_user_action_[A-Za-z0-9_-]{43}$")

private const val MaxRemoteBatchUrlBytes = 8192
private const val MaxRemoteBatchItems = 20
private const val MaxReasonLength = 500
private const val MaxBrowserCallbackPromptLength = 200

private fun isValidRemoteReason(reason: String): Boolean =
    reason.isNotBlank() && reason.hasAtMostCodePoints(MaxReasonLength)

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
    classifyBuiltInConversationActionUrl(value, context, webOrigin, apiOrigin)?.let {
        return it
    }
    return classifyExternalConversationActionUrl(value, context, webOrigin, apiOrigin)
}

/**
 * Classifies app-owned external conversation actions (connectors, remote devices, browser, mail,
 * subscription reset, and financial actions), keeping malformed or retired claims inert.
 */
internal fun classifyExternalConversationActionUrl(
    value: String,
    context: ConversationActionContext?,
    webOrigin: String = BuildConfig.WEB_ORIGIN,
    apiOrigin: String = BuildConfig.API_ORIGIN,
): ConversationActionBlock? {
    if (context == null) return null
    financialActions?.wallet(value, context.threadId)?.let {
        return it
    }
    val url =
        TrustedPlatformUrls.parseTrustedPlatformUrl(value, webOrigin, apiOrigin) ?: return null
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
                    webOrigin,
                    context.threadId,
                    context.orgId,
                    context.userId,
                )
        ) {
            is ConnectorConversationRequest ->
                ExternalConversationActionBlock.Connector(value, link)
            ConnectorConversationLink.Unavailable -> ConversationActionBlock.Unavailable(value)
            null -> null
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
            ConversationWorkspaceRequest.Reset(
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

    if (path == RemoteBatchPath) {
        val threadId = searchUrl.queryParameter("threadId") ?: return invalid
        val actionId = searchUrl.queryParameter("actionId") ?: return invalid
        val prompt = searchUrl.queryParameter("callbackPrompt") ?: return invalid
        val encoded = searchUrl.queryParameter("items") ?: return invalid
        if (
            searchUrl.querySize != 4 ||
                !chatActionIdMatches(threadId, context.threadId) ||
                !isStrictUuid(actionId) ||
                prompt.isBlank() ||
                prompt.codePointCount(0, prompt.length) > 200 ||
                url.fragment != null ||
                value.toByteArray().size > MaxRemoteBatchUrlBytes
        )
            return invalid
        val items = remoteItems(encoded) ?: return invalid
        val first = items.first()
        return ExternalConversationActionBlock.RemoteDevice(
            value,
            RemoteDeviceRequest(
                context.threadId.lowercase(Locale.ROOT),
                first.deviceId,
                actionId.lowercase(Locale.ROOT),
                first.reason,
                prompt,
                first.service,
                RemoteBatch(encoded, items),
            ),
        )
    }

    if (isRemoteDeviceApprovalUrl(url)) {
        if ("remoteDeviceApproval" in searchUrl.queryParameterNames) return invalid
        val threadId = chatThreadPath.matchEntire(path)?.groupValues?.get(1)
        val deviceId = searchUrl.queryParameter("remoteConnectionApproval") ?: return invalid
        val actionId = searchUrl.queryParameter("actionId") ?: return invalid
        val reason = searchUrl.queryParameter("reason")?.trim().orEmpty()
        val hasService = "remoteService" in searchUrl.queryParameterNames
        val service =
            if (!hasService) null
            else parseRemoteService(searchUrl.queryParameter("remoteService")) ?: return invalid
        val valid =
            searchUrl.querySize == searchUrl.queryParameterNames.size &&
                chatActionIdMatches(threadId, context.threadId) &&
                isStrictUuid(deviceId) &&
                isStrictUuid(actionId) &&
                isValidRemoteReason(reason) &&
                isValidOptionalCallback(searchUrl, context.threadId)
        if (!valid) return invalid
        return ExternalConversationActionBlock.RemoteDevice(
            value,
            RemoteDeviceRequest(
                context.threadId.lowercase(Locale.ROOT),
                deviceId.lowercase(Locale.ROOT),
                actionId.lowercase(Locale.ROOT),
                reason,
                searchUrl.queryParameter("callbackPrompt"),
                service,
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

private fun remoteItems(raw: String): List<RemoteBatchItem>? {
    val rows = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return null
    if (rows.size !in 1..MaxRemoteBatchItems) return null
    val seen = mutableSetOf<Pair<String, RemoteDeviceService>>()
    return rows.map { row ->
        val obj = row as? JsonObject ?: return null
        fun field(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val id = field("deviceId")?.lowercase(Locale.ROOT) ?: return null
        val reason = field("reason") ?: return null
        val service = parseRemoteService(field("service")) ?: return null
        val operations =
            (obj["operations"] as? JsonArray)?.map { op ->
                parseRemoteService((op as? JsonPrimitive)?.contentOrNull) ?: return null
            } ?: return null
        if (
            obj.size != 4 ||
                !isStrictUuid(id) ||
                !isValidRemoteReason(reason) ||
                !seen.add(id to service) ||
                operations.isEmpty() ||
                operations.distinct().size != operations.size
        )
            return null
        when (service) {
            RemoteDeviceService.NETWORK ->
                if (operations != listOf(RemoteDeviceService.FORWARD)) return null
            RemoteDeviceService.CONTROL ->
                if (
                    operations.any {
                        it !in
                            listOf(
                                RemoteDeviceService.EXEC,
                                RemoteDeviceService.FS,
                                RemoteDeviceService.DESKTOP,
                                RemoteDeviceService.RESOURCES,
                            )
                    }
                )
                    return null
            else -> return null
        }
        RemoteBatchItem(id, service, reason, operations)
    }
}

package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.api.generated.ApiHeaders
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class ConversationActionContext(
    val threadId: String,
    val orgId: String? = null,
    val userId: String? = null,
    val htmlPreviewEnabled: Boolean = false,
    val chatFormsEnabled: Boolean = false,
    val gmailAttachmentsEnabled: Boolean = false,
    val gmailTriggersEnabled: Boolean = false,
)

internal sealed interface ConversationActionBlock {
    val originalUrl: String

    /** A validated app action. The transcript owns placement and link focus. */
    sealed interface External : ConversationActionBlock {
        val usesLinkFocus: Boolean
            get() = this is Mail
    }

    data class Handoff(
        override val originalUrl: String,
        val request: ConversationHandoff,
    ) : External

    data class Unavailable(
        override val originalUrl: String,
        val retiredRemoteAccess: Boolean = false,
    ) : ConversationActionBlock

    data class Connector(
        override val originalUrl: String,
        val request: ConnectorConversationRequest,
    ) : External

    data class RemoteDevice(
        override val originalUrl: String,
        val request: RemoteDeviceRequest,
    ) : External

    data class WorkspaceAction(
        override val originalUrl: String,
        val request: ConversationWorkspaceRequest,
    ) : ConversationActionBlock

    data class BrowserAuthorization(
        override val originalUrl: String,
        val request: BrowserAuthorizationTarget,
    ) : External

    data class Mail(
        override val originalUrl: String,
        val review: MailReviewLink,
    ) : External

    data class Banking(override val originalUrl: String, val request: BankingAccessRequest) :
        External

    data class BrowserSession(override val originalUrl: String, val threadId: String) : External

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

    data class GmailAttachment(
        override val originalUrl: String,
        val request: GmailAttachmentRequest? = null,
    ) : External {
        override fun toString() = "GmailAttachment"
    }

    data class GmailTrigger(val request: GmailTriggerRequest) : External {
        override val originalUrl
            get() = request.sourceUrl

        override fun toString() = "GmailTrigger"
    }

    data class BrowserUserAction(
        override val originalUrl: String,
        val request: BrowserUserActionRequest,
    ) : External {
        override fun toString() = "BrowserUserAction"
    }
}

private val escapedChatUploadedFilePath = Regex.escape(ApiHeaders.CHAT_UPLOADED_FILE_PATH)

private val artifactHintRegex =
    Regex(
        "[\\[<]|[Hh][Tt][Tt][Pp][Ss]?://|/(?:artifacts|f)/|$escapedChatUploadedFilePath\\?",
    )

internal fun mayContainArtifactCandidate(source: String): Boolean =
    artifactHintRegex.containsMatchIn(source)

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
private val strictJson = Json { ignoreUnknownKeys = false }

private const val MaxRemoteBatchUrlBytes = 8192
private const val MaxRemoteBatchItems = 20
private const val MaxReasonLength = 500
private const val MaxBrowserCallbackPromptLength = 200

internal fun mailReviewLink(value: String): MailReviewLink? =
    mailReviewLink(value, BuildConfig.WEB_ORIGIN, BuildConfig.API_ORIGIN)

internal fun classifyStandaloneConversationAction(
    value: String,
): ConversationActionBlock.External? =
    mailReviewLink(value)?.let { ConversationActionBlock.Mail(value, it) }

/**
 * Classifies native conversation actions and keeps malformed, retired, or mismatched claims inert.
 * Valid actions handled by the browser can remain ordinary links.
 */
internal fun classifyConversationActionUrl(
    value: String,
    context: ConversationActionContext?,
    webOrigin: String = BuildConfig.WEB_ORIGIN,
    apiOrigin: String = BuildConfig.API_ORIGIN,
): ConversationActionBlock? {
    if (context == null) return null
    parseWalletHandoff(value, context.threadId)?.let {
        return ConversationActionBlock.Handoff(value, it)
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
            is ConnectorConversationRequest -> ConversationActionBlock.Connector(value, link)
            ConnectorConversationLink.Unavailable -> ConversationActionBlock.Unavailable(value)
            null -> null
        }
    }

    val searchUrl = url.withFormQuerySpaces()
    if (path.startsWith("/browsers/")) {
        val id = path.removePrefix("/browsers/").removeSuffix("/")
        return if (chatActionIdMatches(id, context.threadId))
            ConversationActionBlock.BrowserSession(value, id.lowercase(Locale.ROOT))
        else null
    }
    gmailAttachmentPath.matchEntire(path)?.let { match ->
        if (url.encodedFragment == GmailAttachmentFragment && url.encodedQuery == null) {
            val id = match.groupValues[1]
            return if (chatActionIdMatches(id, context.threadId)) {
                ConversationActionBlock.GmailAttachment(value)
            } else null
        }
    }
    if (
        path == "/" &&
            searchUrl.queryParameterValues("settings") == listOf("billing") &&
            searchUrl.queryParameterValues("billingView") == listOf("plans")
    ) {
        val paywallRuns = searchUrl.queryParameterValues("presentationPaywallRun")
        val presentationPaywall = paywallRuns.size == 1 && isStrictUuid(paywallRuns[0])
        return ConversationActionBlock.Handoff(
            value,
            ConversationHandoff.Plan(url.toString(), presentationPaywall = presentationPaywall),
        )
    }
    val invalid = ConversationActionBlock.Unavailable(value)
    if (path.startsWith(ElicitationPath)) {
        val request = parseElicitationRequest(value, url, context.threadId) ?: return invalid
        return ConversationActionBlock.Elicitation(value, request)
    }
    if (path.startsWith(OptionsPath)) {
        val request = parseOptionsRequest(value, url, context.threadId) ?: return invalid
        return ConversationActionBlock.Options(value, request)
    }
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
        return ConversationActionBlock.WorkspaceAction(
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
        return ConversationActionBlock.BrowserAuthorization(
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
        return ConversationActionBlock.RemoteDevice(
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
                reason.length in 1..MaxReasonLength &&
                isValidOptionalCallback(searchUrl, context.threadId)
        if (!valid) return invalid
        return ConversationActionBlock.RemoteDevice(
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
        return if (valid)
            ConversationActionBlock.Banking(
                value,
                BankingAccessRequest(
                    context.threadId.lowercase(Locale.ROOT),
                    reason,
                    checkNotNull(searchUrl.queryParameter("callbackPrompt")),
                ),
            )
        else invalid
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
            ConversationActionBlock.BrowserUserAction(
                value,
                BrowserUserActionRequest(token, context.threadId.lowercase(Locale.ROOT), prompt),
            )
        } else invalid
    }

    return null
}

private val linkScopes =
    setOf("payment_methods.agentic", "userinfo:read", "financial_insights.transactions.read")

private val walletApprovalPath = Regex("^/(?:activity/)?approve(?:/|$)")
private val stripeVerificationPath = Regex("^/(?:redirect/authenticate|3d_secure_2/hosted)(?:/|$)")
private val walletHosts = setOf("login.link.com", "app.link.com", "hooks.stripe.com")

private fun parseWalletHandoff(value: String, threadId: String): ConversationHandoff? {
    if (
        !value.startsWith("https://", ignoreCase = true) ||
            value.length > 8192 ||
            value.any { it.isWhitespace() || it.isISOControl() || it == '\\' }
    )
        return null
    val authority = value.substringAfter("://").takeWhile { it !in "/?#" }.lowercase(Locale.ROOT)
    if (authority !in walletHosts || !hasValidPercentEncoding(value)) return null
    val url = value.toHttpUrlOrNull()?.takeIf { it.host == authority } ?: return null
    return when {
        authority == "login.link.com" && url.encodedPath == "/auth" -> {
            val query = url.withFormQuerySpaces()
            val scope = query.queryParameterValues("scope").singleOrNull() ?: return null
            if (scope.split(Regex("\\s+")).none { it in linkScopes }) return null
            val state =
                query.queryParameterValues("state").singleOrNull()?.takeIf { it.length in 43..128 }
                    ?: return null
            ConversationHandoff.Consent(value, threadId, state)
        }
        authority == "app.link.com" && walletApprovalPath.containsMatchIn(url.encodedPath) ->
            ConversationHandoff.Spend(value, threadId)
        authority == "app.link.com" ||
            authority == "hooks.stripe.com" &&
                stripeVerificationPath.containsMatchIn(url.encodedPath) ->
            ConversationHandoff.Hosted(value)
        else -> null
    }
}

private fun remoteItems(raw: String): List<RemoteBatchItem>? {
    val rows =
        runCatching { strictJson.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return null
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
                reason.isBlank() ||
                reason.length > MaxReasonLength ||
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

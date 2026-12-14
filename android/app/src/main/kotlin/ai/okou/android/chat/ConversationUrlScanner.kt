package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.api.RemoteDeviceService
import ai.okou.android.api.generated.ApiHeaders
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class ConversationActionContext(
    val threadId: String,
    val orgId: String? = null,
    val userId: String? = null,
    val mail: MailLinkPresentation? = null,
)

internal data class MailLinkPresentation(
    val batchEnabled: Boolean?,
    val unavailableBatches: Set<String> = emptySet(),
) {
    fun reviewLink(value: String): MailReviewLink? =
        mailReviewLink(value, batchEnabled != false)?.takeUnless {
            it is MailReviewLink.Batch && it.id in unavailableBatches
        }
}

internal sealed interface ConversationActionBlock {
    data class Handoff(
        override val originalUrl: String,
        val request: ConversationHandoff,
    ) : ConversationActionBlock

    val originalUrl: String

    data class Unavailable(
        override val originalUrl: String,
        val retiredRemoteAccess: Boolean = false,
    ) : ConversationActionBlock

    data class Connector(
        override val originalUrl: String,
        val request: ConnectorConversationRequest,
    ) : ConversationActionBlock

    data class RemoteDevice(
        override val originalUrl: String,
        val request: RemoteDeviceRequest,
    ) : ConversationActionBlock

    data class WorkspaceAction(
        override val originalUrl: String,
        val request: ConversationWorkspaceRequest,
    ) : ConversationActionBlock

    data class Mail(
        override val originalUrl: String,
        val review: MailReviewLink,
    ) : ConversationActionBlock

    data class Banking(override val originalUrl: String, val request: BankingAccessRequest) :
        ConversationActionBlock

    data class BrowserSession(override val originalUrl: String, val threadId: String) :
        ConversationActionBlock

    data class Elicitation(
        override val originalUrl: String,
        val request: ElicitationActionRequest,
    ) : ConversationActionBlock {
        override fun toString() = "Elicitation"
    }

    data class BrowserUserAction(
        override val originalUrl: String,
        val request: BrowserUserActionRequest,
    ) : ConversationActionBlock {
        override fun toString() = "BrowserUserAction"
    }
}

private const val ComputerUseAuthorizationPath = "/computer-use/authorize/"
private const val DesktopShellAuthorizationPath = "/computer-use/shell/authorize/"

internal data class ParsedHttpUrl(val url: HttpUrl, val relative: Boolean, val rawPath: String) {
    val hasParentTraversal: Boolean
        get() = rawPath.hasParentTraversal()
}

private fun String.hasParentTraversal(): Boolean =
    split('/').any { it.replace("%2e", ".", ignoreCase = true) == ".." }

internal object TrustedPlatformUrls {
    private val serviceHostPattern = Regex("(^|-)(platform|app|www|api)\\.")
    private val appHostPattern = Regex("(^|-)app\\.")
    private val serviceTargets = listOf("api", "www", "app", "platform")
    private val previewDomains = listOf("vm6.ai", "vm7.ai")

    val relativePrefixes =
        listOf(
            "/chats/",
            "/connectors/",
            "/mail/drafts/",
            "/subscriptions/",
            "/browser/actions/",
            "/browser/authorize/",
            "/browsers/",
            ElicitationPath,
            "/computer-use/",
            "/agents/",
            "/?settings=billing&billingView=",
            "/artifacts/",
            "/f/",
            "${ApiHeaders.CHAT_UPLOADED_FILE_PATH}?",
        )

    private val defaultWebOrigin: String
        get() = BuildConfig.WEB_ORIGIN

    private val defaultApiOrigin: String
        get() = BuildConfig.API_ORIGIN

    private val defaultPlatformOriginKeys: Set<String> by lazy {
        computePlatformOriginKeys(defaultWebOrigin, defaultApiOrigin)
    }

    fun originKey(url: HttpUrl): String =
        "${url.scheme.lowercase(Locale.ROOT)}://${url.host.lowercase(Locale.ROOT)}:${url.port}"

    fun platformOriginKeys(
        webOrigin: String = defaultWebOrigin,
        apiOrigin: String = defaultApiOrigin,
    ): Set<String> =
        if (webOrigin == defaultWebOrigin && apiOrigin == defaultApiOrigin)
            defaultPlatformOriginKeys
        else computePlatformOriginKeys(webOrigin, apiOrigin)

    private fun computePlatformOriginKeys(webOrigin: String, apiOrigin: String): Set<String> =
        buildSet {
            for (base in listOf(webOrigin, apiOrigin)) {
                val parsed = base.toHttpUrlOrNull() ?: continue
                add(originKey(parsed))
                val host = parsed.host.lowercase(Locale.ROOT)
                for (target in serviceTargets) {
                    val rewritten = serviceHostPattern.replaceFirst(host, "$1$target.")
                    add("${parsed.scheme.lowercase(Locale.ROOT)}://$rewritten:${parsed.port}")
                }
            }
        }

    fun isTrustedPlatformHostname(hostname: String): Boolean {
        val normalized = hostname.lowercase(Locale.ROOT)
        if (normalized == "app.okou.ai") return true
        return previewDomains.any { domain ->
            (normalized == domain || normalized.endsWith(".$domain")) &&
                serviceHostPattern.containsMatchIn(normalized)
        }
    }

    fun isTrustedPlatformOrigin(
        url: HttpUrl,
        webOrigin: String = defaultWebOrigin,
        apiOrigin: String = defaultApiOrigin,
    ): Boolean {
        if (
            (url.scheme != "https" && url.scheme != "http") ||
                url.username.isNotEmpty() ||
                url.password.isNotEmpty()
        ) {
            return false
        }
        return originKey(url) in platformOriginKeys(webOrigin, apiOrigin) ||
            (url.isHttps && url.port == 443 && isTrustedPlatformHostname(url.host))
    }

    fun isTrustedAppOrigin(
        value: String,
        url: HttpUrl,
        webOrigin: String = defaultWebOrigin,
    ): Boolean {
        if (value.startsWith("/") && !value.startsWith("//")) return true
        if (
            (url.scheme != "https" && url.scheme != "http") ||
                url.username.isNotEmpty() ||
                url.password.isNotEmpty()
        ) {
            return false
        }
        val urlKey = originKey(url)
        val parsedWeb = webOrigin.toHttpUrlOrNull()
        if (parsedWeb != null) {
            if (urlKey == originKey(parsedWeb)) return true
            val rewrittenApp =
                serviceHostPattern.replaceFirst(parsedWeb.host.lowercase(Locale.ROOT), "$1app.")
            if (
                urlKey ==
                    "${parsedWeb.scheme.lowercase(Locale.ROOT)}://$rewrittenApp:${parsedWeb.port}"
            ) {
                return true
            }
        }
        val normalizedHost = url.host.lowercase(Locale.ROOT)
        return url.isHttps &&
            url.port == 443 &&
            (normalizedHost == "app.okou.ai" ||
                previewDomains.any { domain ->
                    (normalizedHost == domain || normalizedHost.endsWith(".$domain")) &&
                        appHostPattern.containsMatchIn(normalizedHost)
                })
    }

    fun isProductionOrigin(webOrigin: String = defaultWebOrigin): Boolean {
        val host = webOrigin.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: return false
        return host == "okou.ai" || host.endsWith(".okou.ai")
    }

    fun isTrustedPlatformRelativePath(value: String): Boolean {
        if (!value.startsWith("/")) return false
        val pathOnly = rawHttpPath(value) ?: return false
        if (pathOnly == BankingAccessPath) return true
        return relativePrefixes.any { value.startsWith(it) }
    }

    fun parseHttpUrl(value: String, relativeBase: HttpUrl? = null): ParsedHttpUrl? {
        val rawPath = rawHttpPath(value) ?: return null
        val relative = value.startsWith("/")
        val url =
            (if (relative) relativeBase?.resolve(value) else value.toHttpUrlOrNull()) ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        return ParsedHttpUrl(url, relative, rawPath)
    }

    fun parseTrustedPlatformUrl(
        value: String,
        webOrigin: String = defaultWebOrigin,
        apiOrigin: String = defaultApiOrigin,
    ): HttpUrl? {
        val parsed = parseHttpUrl(value, webOrigin.toHttpUrlOrNull()) ?: return null
        return parsed.url.takeIf {
            !parsed.hasParentTraversal &&
                (parsed.relative || isTrustedPlatformOrigin(it, webOrigin, apiOrigin))
        }
    }

    private fun rawHttpPath(value: String): String? {
        if (
            value.isBlank() ||
                value.any { it.isWhitespace() || it == '\\' } ||
                value.startsWith("//")
        ) {
            return null
        }
        if (value.startsWith("/")) {
            val pathOnly = value.substringBefore('#').substringBefore('?')
            if (pathOnly.hasParentTraversal()) return null
            return pathOnly
        }
        if (
            (!value.startsWith("https://", ignoreCase = true) &&
                !value.startsWith("http://", ignoreCase = true)) ||
                value.substringAfter("://").takeWhile { it !in "/?#" }.contains('@')
        ) {
            return null
        }
        return value
            .substringBefore('#')
            .substringBefore('?')
            .substringAfter("://")
            .substringAfter('/', "")
            .let { "/$it" }
    }
}

private val escapedChatUploadedFilePath = Regex.escape(ApiHeaders.CHAT_UPLOADED_FILE_PATH)
private const val BareUrlExcludedDelimiters = "<>\"'（）【】《》「」『』“”‘’，。；：！？、"

internal fun isBareUrlCharacter(value: Char): Boolean =
    value != '\u0000' &&
        value != '`' &&
        !value.isWhitespace() &&
        value !in BareUrlExcludedDelimiters

internal class BareUrlBrackets {
    private var parenthesisDepth = 0
    private var squareDepth = 0
    private var braceDepth = 0

    fun accept(character: Char): Boolean {
        when (character) {
            '(' -> parenthesisDepth++
            '[' -> squareDepth++
            '{' -> braceDepth++
            ')' -> {
                if (parenthesisDepth == 0) return false
                parenthesisDepth--
            }
            ']' -> {
                if (squareDepth == 0) return false
                squareDepth--
            }
            '}' -> {
                if (braceDepth == 0) return false
                braceDepth--
            }
        }
        return true
    }
}

private val relativeUrlHints =
    (TrustedPlatformUrls.relativePrefixes + BankingAccessPath).joinToString("|") {
        Regex.escape(it)
    }
private val urlHintRegex = Regex("[Hh][Tt][Tt][Pp][Ss]?://|[Ww][Ww][Ww]\\.|$relativeUrlHints")

private val artifactHintRegex =
    Regex(
        "[\\[<]|[Hh][Tt][Tt][Pp][Ss]?://|/(?:artifacts|f)/|$escapedChatUploadedFilePath\\?",
    )

private const val EmbeddingDelimiters = "-./\\_*;~=&%+@#?"
internal const val TrailingSentencePunctuation = ")）]}>.,，。；;:：!！?？"

internal fun needsUrlBoundaryContext(codePoint: Int): Boolean =
    codePoint == '*'.code ||
        codePoint == '_'.code ||
        codePoint == '~'.code ||
        codePoint in 0xE0061..0xE007F ||
        isUrlGraphemeModifier(codePoint)

private fun isUrlGraphemeModifier(codePoint: Int): Boolean =
    when (Character.getType(codePoint).toByte()) {
        Character.NON_SPACING_MARK,
        Character.COMBINING_SPACING_MARK,
        Character.ENCLOSING_MARK,
        Character.MODIFIER_SYMBOL -> true
        else -> false
    }

internal val bareUrlWrappers =
    mapOf(
        '(' to ')',
        '（' to '）',
        '[' to ']',
        '{' to '}',
        '<' to '>',
        '【' to '】',
        '《' to '》',
        '「' to '」',
        '『' to '』',
        '“' to '”',
        '‘' to '’',
    )
private val streamingUrlClosingWrappers = bareUrlWrappers.values.toSet()

internal fun mayContainUrlCandidate(source: String): Boolean = urlHintRegex.containsMatchIn(source)

internal fun mayContainArtifactCandidate(source: String): Boolean =
    artifactHintRegex.containsMatchIn(source)

internal fun hasBareUrlBoundary(prefix: String): Boolean {
    if (endsWithEmojiKeycapOrFlag(prefix, prefix.length)) return true
    var cursor = prefix.length
    while (cursor > 0) {
        val codePoint = Character.codePointBefore(prefix, cursor)
        cursor -= Character.charCount(codePoint)
        if (isUrlGraphemeModifier(codePoint)) continue
        return isBareUrlBoundary(codePoint)
    }
    return true
}

internal fun isBareUrlBoundary(codePoint: Int): Boolean {
    if (codePoint <= 0 || Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
        return true
    }
    if (codePoint < 128 && codePoint.toChar() in EmbeddingDelimiters) return false
    return when (Character.getType(codePoint).toByte()) {
        Character.DASH_PUNCTUATION,
        Character.END_PUNCTUATION,
        Character.FINAL_QUOTE_PUNCTUATION,
        Character.INITIAL_QUOTE_PUNCTUATION,
        Character.OTHER_PUNCTUATION,
        Character.START_PUNCTUATION,
        Character.MATH_SYMBOL,
        Character.OTHER_SYMBOL -> true
        else -> false
    }
}

private fun endsWithEmojiKeycapOrFlag(source: String, end: Int): Boolean {
    if (end <= 0) return false
    val last = Character.codePointBefore(source, end)
    val lastStart = end - Character.charCount(last)
    // Keycap sequence: [#*0-9]\uFE0F?\u20E3
    if (last == 0x20E3 && lastStart > 0) {
        var prev = Character.codePointBefore(source, lastStart)
        var prevStart = lastStart - Character.charCount(prev)
        if (prev == 0xFE0F && prevStart > 0) {
            prev = Character.codePointBefore(source, prevStart)
        }
        return prev == '#'.code || prev == '*'.code || prev in '0'.code..'9'.code
    }
    // Subdivision flag: U+1F3F4 [U+E0061..U+E007A]+ U+E007F
    if (last == 0xE007F && lastStart > 0) {
        var cursor = lastStart
        var tags = 0
        while (cursor > 0) {
            val cp = Character.codePointBefore(source, cursor)
            cursor -= Character.charCount(cp)
            if (cp in 0xE0061..0xE007A) {
                tags++
            } else {
                return tags > 0 && cp == 0x1F3F4
            }
        }
    }
    return false
}

internal fun isImmediateStreamingUrlBoundary(character: Char): Boolean =
    character.isWhitespace() || character in streamingUrlClosingWrappers

internal fun isStreamingUrlPunctuation(character: Char): Boolean = character in ".,，。；;:：!！?？"

internal fun hasStreamingUrlBoundary(
    source: String,
    end: Int,
    allowTableSeparator: Boolean = false,
): Boolean {
    if (end >= source.length) return false
    if (
        isImmediateStreamingUrlBoundary(source[end]) || (allowTableSeparator && source[end] == '|')
    ) {
        return true
    }
    var cursor = end
    while (cursor < source.length && isStreamingUrlPunctuation(source[cursor])) {
        cursor++
    }
    return cursor > end &&
        cursor < source.length &&
        (source[cursor].isWhitespace() || (allowTableSeparator && source[cursor] == '|'))
}

internal fun HttpUrl.withFormQuerySpaces(): HttpUrl {
    val rawQuery = encodedQuery ?: return this
    if ('+' !in rawQuery) return this
    return newBuilder().encodedQuery(rawQuery.replace("+", "%20")).build()
}

internal fun isRetiredRemoteAuthorizationUrl(url: HttpUrl): Boolean =
    url.encodedPath.startsWith(DesktopShellAuthorizationPath) ||
        url.encodedPath.startsWith(ComputerUseAuthorizationPath)

internal fun isRemoteDeviceApprovalUrl(url: HttpUrl): Boolean {
    val path = url.encodedPath
    if (!remoteDeviceApprovalPath.matches(path)) return false
    val params = url.withFormQuerySpaces().queryParameterNames
    return "remoteConnectionApproval" in params || "remoteDeviceApproval" in params
}

private fun parseRemoteService(value: String?): RemoteDeviceService? =
    when (value) {
        "exec" -> RemoteDeviceService.EXEC
        "fs" -> RemoteDeviceService.FS
        "forward" -> RemoteDeviceService.FORWARD
        "desktop" -> RemoteDeviceService.DESKTOP
        "resources" -> RemoteDeviceService.RESOURCES
        else -> null
    }

private val strictUuidPattern =
    Regex(
        "^(?:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}|00000000-0000-0000-0000-000000000000|ffffffff-ffff-ffff-ffff-ffffffffffff)$",
    )
private val connectorSlugPattern = Regex("^[a-z0-9][a-z0-9-]*$")
private val customConnectorSlugPattern = Regex("^_[a-z0-9][a-z0-9-]{0,60}[a-z0-9]$")
private val subscriptionResetPath = Regex("^/subscriptions/([^/]+)/reset$")
private val browserAuthorizationPath =
    Regex("^/browser/authorize/(vm0_browser_authorization_request_[A-Za-z0-9_-]{43})$")
private val connectorActionPath =
    Regex("^/connectors/([^/]+)/(authorize|connect|reconnect/([^/]+))$")
private val connectorAccountActionPath =
    Regex("^/connectors/accounts/([^/]+)/(select|member-approval)$")
private val remoteDeviceApprovalPath = Regex("^/chats/([^/]+)/?$")
private val browserUserActionPath = Regex("^/browser/actions/([^/]+)$")
private val browserUserActionTokenPattern = Regex("^vm0_browser_user_action_[A-Za-z0-9_-]{43}$")
private val permissionExpiresInValues = setOf("1h", "24h", "7d", "always")
private val permissionBatchAllowedParams =
    setOf("items", "action", "expiresIn", "threadId", "callbackPrompt", "orgId", "userId")
private val invalidPercentPattern = Regex("%(?![0-9a-fA-F]{2})")
private val percentRunPattern = Regex("(?:%[0-9a-fA-F]{2})+")
private val strictJson = Json { ignoreUnknownKeys = false }

private const val PermissionSinglePath = "/connectors/permissions"
private const val PermissionBatchPath = "/connectors/permissions/batch"
internal const val BankingAccessPath = "/banking/access"
internal const val MailDraftBatchPath = "/mail/drafts/batch"
private const val MaxPermissionBatchUrlBytes = 8192
private const val MaxPermissionBatchItems = 20
private const val MaxConnectorSlugLength = 64
private const val MaxPermissionLength = 128
private const val MaxReasonLength = 500
private const val MaxBrowserCallbackPromptLength = 200

internal sealed interface MailReviewLink {
    val id: String

    data class Single(override val id: String) : MailReviewLink

    data class Batch(override val id: String) : MailReviewLink
}

internal fun mailReviewLink(
    value: String,
    batchEnabled: Boolean,
    webOrigin: String = BuildConfig.WEB_ORIGIN,
    apiOrigin: String = BuildConfig.API_ORIGIN,
): MailReviewLink? {
    if (!value.contains("/mail/drafts/")) return null
    val url =
        TrustedPlatformUrls.parseTrustedPlatformUrl(value, webOrigin, apiOrigin) ?: return null
    val path = url.encodedPath
    if (path != MailDraftBatchPath) {
        if (!path.startsWith("/mail/drafts/")) return null
        val id = path.removePrefix("/mail/drafts/").removeSuffix("/")
        return if (isStrictUuid(id)) MailReviewLink.Single(id.lowercase(Locale.ROOT)) else null
    }
    if (!batchEnabled || url.querySize != 1 || !url.encodedFragment.isNullOrEmpty()) return null
    val id = url.queryParameter("batch") ?: return null
    return if (isStrictUuid(id)) MailReviewLink.Batch(id.lowercase(Locale.ROOT)) else null
}

internal fun isStrictUuid(value: String?): Boolean =
    value != null && strictUuidPattern.matches(value)

private fun chatActionIdMatches(claimedId: String?, authoritativeId: String): Boolean =
    isStrictUuid(claimedId) &&
        isStrictUuid(authoritativeId) &&
        claimedId!!.lowercase(Locale.ROOT) == authoritativeId.lowercase(Locale.ROOT)

private fun isValidConnectorSlug(value: String?): Boolean =
    value != null &&
        value.length in 1..MaxConnectorSlugLength &&
        connectorSlugPattern.matches(value)

private fun isValidOptionalCallback(url: HttpUrl, context: ConversationActionContext): Boolean {
    if ("callbackPrompt" !in url.queryParameterNames && "threadId" !in url.queryParameterNames) {
        return true
    }
    val callbackPrompt = url.queryParameter("callbackPrompt")
    val threadId = url.queryParameter("threadId")
    return callbackPrompt != null &&
        callbackPrompt.isNotBlank() &&
        threadId != null &&
        chatActionIdMatches(threadId, context.threadId)
}

private fun isValidRequiredCallback(url: HttpUrl, context: ConversationActionContext): Boolean {
    val callbackPrompt = url.queryParameter("callbackPrompt")
    val threadId = url.queryParameter("threadId")
    return callbackPrompt != null &&
        callbackPrompt.isNotBlank() &&
        threadId != null &&
        chatActionIdMatches(threadId, context.threadId)
}

private fun isValidMemberOwner(url: HttpUrl, context: ConversationActionContext): Boolean {
    val orgIds = url.queryParameterValues("orgId")
    val userIds = url.queryParameterValues("userId")
    if (orgIds.size != 1 || userIds.size != 1) return false
    val orgId = orgIds[0] ?: return false
    val userId = userIds[0] ?: return false
    if (orgId.isEmpty() || orgId != orgId.trim() || userId.isEmpty() || userId != userId.trim()) {
        return false
    }
    return orgId == context.orgId && userId == context.userId
}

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
    val searchUrl = url.withFormQuerySpaces()
    val path = url.encodedPath
    if (path.startsWith("/browsers/")) {
        val id = path.removePrefix("/browsers/").removeSuffix("/")
        return if (chatActionIdMatches(id, context.threadId))
            ConversationActionBlock.BrowserSession(value, id.lowercase(Locale.ROOT))
        else null
    }
    if (
        path == "/" &&
            searchUrl.queryParameterValues("settings") == listOf("billing") &&
            searchUrl.queryParameterValues("billingView") == listOf("plans") &&
            "presentationPaywallRun" !in searchUrl.queryParameterNames
    ) {
        return ConversationActionBlock.Handoff(value, ConversationHandoff.Plan(url.toString()))
    }
    val invalid = ConversationActionBlock.Unavailable(value)
    if (path.startsWith(ElicitationPath)) {
        val request = parseElicitationRequest(value, url, context.threadId) ?: return invalid
        return ConversationActionBlock.Elicitation(value, request)
    }
    fun connector(action: ConnectorConversationAction) =
        ConversationActionBlock.Connector(
            value,
            ConnectorConversationRequest(
                context.threadId.lowercase(Locale.ROOT),
                searchUrl.queryParameter("callbackPrompt"),
                action,
            ),
        )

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
                !isValidOptionalCallback(searchUrl, context)
        )
            return invalid
        return ConversationActionBlock.WorkspaceAction(
            value,
            ConversationWorkspaceRequest.Browser(
                token,
                context.threadId,
                searchUrl.queryParameter("callbackPrompt"),
            ),
        )
    }

    connectorAccountActionPath.matchEntire(path)?.let { match ->
        if (match.groupValues[2] != "member-approval") return invalid
        val connectionId = match.groupValues[1]
        val kind = searchUrl.queryParameter("kind")
        val connectorSlug = searchUrl.queryParameter("connectorSlug")
        val customConnectorId = searchUrl.queryParameter("customConnectorId")
        val validTarget =
            when (kind) {
                "builtin" -> isValidConnectorSlug(connectorSlug) && customConnectorId == null
                "custom" -> isStrictUuid(customConnectorId) && connectorSlug == null
                else -> false
            }
        val requestId = searchUrl.queryParameter("requestId")
        val valid =
            searchUrl.querySize == searchUrl.queryParameterNames.size &&
                isStrictUuid(connectionId) &&
                validTarget &&
                isStrictUuid(requestId) &&
                isValidRequiredCallback(searchUrl, context)
        if (!valid) return invalid
        return connector(
            ConnectorConversationAction.MemberApproval(
                checkNotNull(connectorSlug ?: customConnectorId).lowercase(Locale.ROOT),
                kind == "custom",
                connectionId.lowercase(Locale.ROOT),
                checkNotNull(requestId).lowercase(Locale.ROOT),
            ),
        )
    }

    connectorActionPath.matchEntire(path)?.let { match ->
        if (!TrustedPlatformUrls.isTrustedAppOrigin(value, url, webOrigin)) return null
        val slug = match.groupValues[1].lowercase(Locale.ROOT)
        val action = match.groupValues[2]
        val connectionId = match.groupValues[3].takeIf { it.isNotEmpty() }
        val threadId = searchUrl.queryParameter("threadId")
        val validCallback =
            searchUrl.querySize == searchUrl.queryParameterNames.size &&
                threadId != null &&
                chatActionIdMatches(threadId, context.threadId) &&
                (!searchUrl.queryParameterNames.contains("callbackPrompt") ||
                    isValidRequiredCallback(searchUrl, context))
        if (!validCallback) return invalid
        if (connectionId != null) {
            if (!isStrictUuid(connectionId)) return invalid
            val normalizedConnectionId = connectionId.lowercase(Locale.ROOT)
            val customId = slug.takeIf { it.startsWith("custom:") }?.removePrefix("custom:")
            return when {
                isStrictUuid(customId) ->
                    connector(
                        ConnectorConversationAction.CustomReconnect(
                            checkNotNull(customId),
                            normalizedConnectionId,
                        ),
                    )
                isValidConnectorSlug(slug) ->
                    connector(ConnectorConversationAction.Authorize(slug, normalizedConnectionId))
                else -> invalid
            }
        }
        return when {
            isValidConnectorSlug(slug) ->
                connector(ConnectorConversationAction.Authorize(slug, connectionId = null))
            action == "connect" && customConnectorSlugPattern.matches(slug) ->
                connector(ConnectorConversationAction.CustomConnect(slug))
            else -> invalid
        }
    }

    if (isRemoteDeviceApprovalUrl(url)) {
        if ("remoteDeviceApproval" in searchUrl.queryParameterNames) return invalid
        val threadId = remoteDeviceApprovalPath.matchEntire(path)?.groupValues?.get(1)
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
                isValidOptionalCallback(searchUrl, context)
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

    if (path == PermissionBatchPath) {
        if (!isValidPermissionBatchUrl(value, url, searchUrl, context)) return invalid
        val items = permissionBatchItems(searchUrl.queryParameter("items")) ?: return invalid
        return connector(
            ConnectorConversationAction.Permissions(
                items,
                allow = true,
                duration = permissionDuration(searchUrl.queryParameter("expiresIn")),
                batch = true,
            ),
        )
    }

    if (path == PermissionSinglePath) {
        // Historical persisted permission messages emitted before CLI 9.270.1 use `ref` instead
        // of `connectorSlug` (mirrors Web `permission-action-block.ts`). Surface: historical
        // messages -> new Android client. Remove together with Web once pre-9.270.1 transcripts
        // are migrated or retired.
        val connectorSlug =
            searchUrl.queryParameter("connectorSlug") ?: searchUrl.queryParameter("ref")
        val permission = searchUrl.queryParameter("permission")
        val action = searchUrl.queryParameter("action") ?: "allow"
        val expiresIn = searchUrl.queryParameter("expiresIn")
        val validExpiresIn =
            when (action) {
                "allow" -> expiresIn == null || expiresIn in permissionExpiresInValues
                "deny" -> expiresIn == null
                else -> false
            }
        val valid =
            searchUrl.querySize == searchUrl.queryParameterNames.size &&
                isValidMemberOwner(searchUrl, context) &&
                isValidConnectorSlug(connectorSlug) &&
                permission != null &&
                permission.length in 1..MaxPermissionLength &&
                validExpiresIn &&
                isValidOptionalCallback(searchUrl, context)
        if (!valid) return invalid
        return connector(
            ConnectorConversationAction.Permissions(
                listOf(Permission(checkNotNull(connectorSlug), checkNotNull(permission))),
                allow = action == "allow",
                duration = permissionDuration(expiresIn),
                batch = false,
                method = searchUrl.queryParameter("method"),
                path = searchUrl.queryParameter("path"),
                reason = searchUrl.queryParameter("reason"),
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
                isValidRequiredCallback(searchUrl, context)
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

private fun isValidPermissionBatchUrl(
    value: String,
    url: HttpUrl,
    searchUrl: HttpUrl,
    context: ConversationActionContext,
): Boolean {
    if (
        value.toByteArray(Charsets.UTF_8).size > MaxPermissionBatchUrlBytes ||
            url.toString().toByteArray(Charsets.UTF_8).size > MaxPermissionBatchUrlBytes ||
            value.trim() != value ||
            value.any { it.code < 0x20 || it.code == 0x7F } ||
            url.fragment != null ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty() ||
            !hasValidPercentEncoding(value)
    ) {
        return false
    }
    val seen = mutableSetOf<String>()
    for (index in 0 until searchUrl.querySize) {
        val key = searchUrl.queryParameterName(index)
        if (key !in permissionBatchAllowedParams || !seen.add(key)) return false
    }
    if (!isValidMemberOwner(searchUrl, context)) return false
    if (searchUrl.queryParameter("action") != "allow") return false
    val expiresIn = searchUrl.queryParameter("expiresIn")
    if (expiresIn != null && expiresIn !in permissionExpiresInValues) return false
    if (!isValidOptionalCallback(searchUrl, context)) return false
    return true
}

private fun permissionDuration(raw: String?) =
    PermissionDuration.entries.find { it.wireValue == raw } ?: PermissionDuration.Hour

private fun hasValidPercentEncoding(value: String): Boolean {
    if (invalidPercentPattern.containsMatchIn(value)) return false
    val decoder =
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
    for (match in percentRunPattern.findAll(value)) {
        val raw = match.value
        val bytes = ByteArray(raw.length / 3)
        for (index in bytes.indices) {
            bytes[index] = raw.substring(index * 3 + 1, index * 3 + 3).toInt(16).toByte()
        }
        try {
            val decoded = decoder.decode(ByteBuffer.wrap(bytes)).toString()
            if (!decoded.toByteArray(Charsets.UTF_8).contentEquals(bytes)) return false
        } catch (_: CharacterCodingException) {
            return false
        }
    }
    return true
}

private fun permissionBatchItems(raw: String?): List<Permission>? {
    if (raw == null) return null
    val element =
        runCatching { strictJson.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return null
    if (element.isEmpty() || element.size > MaxPermissionBatchItems) return null
    val items = element.map { row ->
        val obj = row as? JsonObject ?: return null
        if (obj.keys != setOf("connectorSlug", "permission")) return null
        val slug = (obj["connectorSlug"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val permission =
            (obj["permission"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (!isValidConnectorSlug(slug)) return null
        if (permission == null || permission.length !in 1..MaxPermissionLength) return null
        Permission(checkNotNull(slug), permission)
    }
    return items.distinct().sortedWith(compareBy(Permission::slug, Permission::name))
}

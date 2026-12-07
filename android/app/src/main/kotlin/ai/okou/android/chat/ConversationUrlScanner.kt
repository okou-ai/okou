package ai.okou.android.chat

import ai.okou.android.BuildConfig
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
)

internal sealed interface ConversationActionBlock {
    val originalUrl: String

    data class Unavailable(override val originalUrl: String) : ConversationActionBlock
}

internal object TrustedPlatformUrls {
    private val serviceHostPattern = Regex("(^|-)(platform|app|www|api)\\.")
    private val appHostPattern = Regex("(^|-)app\\.")
    private val serviceTargets = listOf("api", "www", "app", "platform")
    private val previewDomains = listOf("vm6.ai", "vm7.ai")

    private val trustedRelativePrefixes =
        listOf(
            "/chats/",
            "/connectors/",
            "/mail/drafts/",
            "/subscriptions/",
            "/browser/actions/",
            "/browser/authorize/",
            "/browsers/",
            "/computer-use/",
            "/ssh/authorize/",
            "/vnc/authorize/",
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
        if (!value.startsWith("/") || value.startsWith("//")) return false
        if (value.any { it.isWhitespace() || it == '\\' }) return false
        val pathOnly = value.substringBefore('#').substringBefore('?')
        if (pathOnly.split('/').any { it == ".." }) return false
        if (pathOnly == "/banking/access") return true
        return trustedRelativePrefixes.any { value.startsWith(it) }
    }

    fun parseTrustedPlatformUrl(
        value: String,
        webOrigin: String = defaultWebOrigin,
        apiOrigin: String = defaultApiOrigin,
    ): HttpUrl? {
        if (
            value.isBlank() ||
                value.any { it.isWhitespace() || it == '\\' } ||
                value.startsWith("//")
        ) {
            return null
        }
        if (value.startsWith("/")) {
            val pathOnly = value.substringBefore('#').substringBefore('?')
            if (pathOnly.split('/').any { it == ".." }) return null
            val base = webOrigin.toHttpUrlOrNull() ?: return null
            val resolved = base.resolve(value) ?: return null
            return resolved.takeIf { it.username.isEmpty() && it.password.isEmpty() }
        }
        if (
            (!value.startsWith("https://", ignoreCase = true) &&
                !value.startsWith("http://", ignoreCase = true)) ||
                value.substringAfter("://").takeWhile { it !in "/?#" }.contains('@')
        ) {
            return null
        }
        val parsed = value.toHttpUrlOrNull() ?: return null
        return parsed.takeIf { isTrustedPlatformOrigin(it, webOrigin, apiOrigin) }
    }
}

private val escapedChatUploadedFilePath = Regex.escape(ApiHeaders.CHAT_UPLOADED_FILE_PATH)
private const val BareUrlExcludedDelimiters = "<>\"'()（）【】《》「」『』“”‘’，。；：！？、"
private const val BareUrlCharacter = "[^\\s\\p{Z}\\u001C-\\u001F$BareUrlExcludedDelimiters]"

private val bareUrlStartRegex =
    Regex(
        "(?:[Hh][Tt][Tt][Pp][Ss]?://|/(?:chats|agents|connectors|f|artifacts|browsers|computer-use)/|$escapedChatUploadedFilePath\\?|/(?:browser/(?:actions|authorize)|ssh/authorize|vnc/authorize)/|/subscriptions/|/mail/drafts/|/\\?settings=billing&billingView=)(?=$BareUrlCharacter)|/banking/access\\?|(/banking/access)(?![A-Za-z0-9_/-])",
    )

private val urlHintRegex =
    Regex(
        "[Hh][Tt][Tt][Pp][Ss]?://|/(?:chats|agents|connectors|f|artifacts|browsers|computer-use|subscriptions|mail/drafts|browser/(?:actions|authorize)|(?:ssh|vnc)/authorize|banking/access)|$escapedChatUploadedFilePath\\?|/\\?settings=billing&billingView=",
    )

private val artifactHintRegex =
    Regex(
        "[\\[<]|[Hh][Tt][Tt][Pp][Ss]?://|/(?:artifacts|f)/|$escapedChatUploadedFilePath\\?",
    )

private const val EmbeddingDelimiters = "-./\\_*;~=&%+@#?"
internal const val TrailingSentencePunctuation = ")）]}>.,，。；;:：!！?？"
private const val TrailingMarkdownMarks = "*_~`"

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

internal fun isBareUrlTokenTerminator(ch: Char?): Boolean =
    ch == null ||
        ch.isWhitespace() ||
        ch in TrailingSentencePunctuation ||
        ch in BareUrlExcludedDelimiters

internal fun mayContainUrlCandidate(source: String): Boolean = urlHintRegex.containsMatchIn(source)

internal fun mayContainArtifactCandidate(source: String): Boolean =
    artifactHintRegex.containsMatchIn(source)

internal class BareUrlSource(val text: String) {
    val htmlAttributes = text.indexOf('<').takeIf { it >= 0 }?.let { HtmlAttributeCursor(text, it) }

    inner class Token(val start: Int, val end: Int, private val pairedBracketEnd: Int) {
        val raw: String
            get() = text.substring(start, end)

        fun destination(): String {
            var sentenceEnd = end
            while (
                sentenceEnd > pairedBracketEnd &&
                    text[sentenceEnd - 1] in TrailingSentencePunctuation
            ) {
                sentenceEnd--
            }
            var trimmedEnd = sentenceEnd
            while (
                trimmedEnd > pairedBracketEnd &&
                    (text[trimmedEnd - 1] in TrailingMarkdownMarks ||
                        text[trimmedEnd - 1] in TrailingSentencePunctuation)
            ) {
                trimmedEnd--
            }
            val original = raw
            if (trimmedEnd == end || isMailDraftBatchUrl(original)) return original
            if (trimmedEnd < sentenceEnd) {
                val walletCandidate = text.substring(start, sentenceEnd)
                if (isWalletActionUrl(walletCandidate)) return walletCandidate
            }
            return text.substring(start, trimmedEnd)
        }
    }

    fun tokens(from: Int = 0, limit: Int = text.length): Sequence<Token> = sequence {
        val prefixes = bareUrlStartRegex.toPattern().matcher(text).region(from, limit)
        while (prefixes.find()) {
            val start = prefixes.start()
            val prefixEnd = prefixes.end()
            // The banking access path is also a complete URL without a query.
            val token =
                if (prefixes.start(1) >= 0) Token(start, prefixEnd, start)
                else readToken(start, prefixEnd, limit)
            yield(token)
            prefixes.region(token.end, limit)
        }
    }

    private fun readToken(start: Int, prefixEnd: Int, limit: Int): Token {
        val wrapper = text.getOrNull(start - 1)
        var squareDepth = 0
        var braceDepth = 0
        var pairedEnd = start
        var end = prefixEnd
        while (end < limit) {
            val ch = text[end]
            if (ch.isWhitespace() || ch in BareUrlExcludedDelimiters) break
            when (ch) {
                '[' -> squareDepth++
                '{' -> braceDepth++
                ']' ->
                    if (squareDepth > 0) {
                        squareDepth--
                        pairedEnd = end + 1
                    } else if (wrapper == '[') break
                '}' ->
                    if (braceDepth > 0) {
                        braceDepth--
                        pairedEnd = end + 1
                    } else if (wrapper == '{') break
            }
            end++
        }
        return Token(start, end, pairedEnd)
    }

    fun hasTokenBoundary(index: Int): Boolean {
        if (index <= 0) return true
        if (htmlAttributes?.contains(index) == true) return false
        if (endsWithEmojiKeycapOrFlag(text, index)) return true
        var cursor = index
        var baseCodePoint = -1
        while (cursor > 0) {
            val cp = Character.codePointBefore(text, cursor)
            cursor -= Character.charCount(cp)
            val type = Character.getType(cp)
            if (
                cp == 0xFE0E ||
                    cp == 0xFE0F ||
                    type == Character.NON_SPACING_MARK.toInt() ||
                    type == Character.COMBINING_SPACING_MARK.toInt() ||
                    type == Character.ENCLOSING_MARK.toInt() ||
                    type == Character.MODIFIER_SYMBOL.toInt()
            ) {
                continue
            }
            baseCodePoint = cp
            break
        }
        if (baseCodePoint < 0) return true
        if (Character.isWhitespace(baseCodePoint) || Character.isSpaceChar(baseCodePoint))
            return true
        if (baseCodePoint < 128 && baseCodePoint.toChar() in EmbeddingDelimiters) return false
        return when (Character.getType(baseCodePoint).toByte()) {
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

/** CommonMark keeps an unfinished HTML tag in prose until its closing bracket arrives. */
internal class HtmlAttributeCursor(private val text: String, private val firstAngle: Int) {
    private enum class State {
        Text,
        Tag,
        AfterEquals,
        SingleQuoted,
        DoubleQuoted,
    }

    private var scopeStart = 0
    private var position = firstAngle
    private var state = State.Text

    fun startAt(start: Int) {
        scopeStart = start
        position = maxOf(start, firstAngle)
        state = State.Text
    }

    fun skipMarkup(range: IntRange?) {
        if (range == null || range.last < firstAngle) return
        advanceTo(range.first)
        val end = range.last + 1
        if (state == State.Text) position = end else advanceTo(end, allowNewTag = false)
    }

    fun contains(end: Int): Boolean {
        if (end <= firstAngle) return false
        if (end < position) startAt(scopeStart)
        advanceTo(end)
        return state == State.SingleQuoted || state == State.DoubleQuoted
    }

    private fun advanceTo(end: Int, allowNewTag: Boolean = true) {
        while (position < end) {
            val ch = text[position++]
            when {
                state == State.SingleQuoted -> if (ch == '\'') state = State.Tag
                state == State.DoubleQuoted -> if (ch == '"') state = State.Tag
                ch == '<' && allowNewTag -> {
                    val nameEnd = htmlOpenTagNameEnd(text, position - 1)
                    state = if (nameEnd < 0) State.Text else State.Tag
                    if (nameEnd >= 0) position = minOf(nameEnd, end)
                }
                state != State.Text -> {
                    state =
                        when {
                            ch == '>' -> State.Text
                            ch == '=' -> State.AfterEquals
                            ch == '\'' && state == State.AfterEquals -> State.SingleQuoted
                            ch == '"' && state == State.AfterEquals -> State.DoubleQuoted
                            ch.isWhitespace() -> state
                            else -> State.Tag
                        }
                }
            }
        }
    }
}

private fun htmlOpenTagNameEnd(source: String, ltIndex: Int): Int {
    var cursor = ltIndex + 1
    if (cursor >= source.length || !source[cursor].isAsciiLetter()) return -1
    var escapeStart = ltIndex
    while (escapeStart > 0 && source[escapeStart - 1] == '\\') escapeStart--
    if ((ltIndex - escapeStart) % 2 != 0) return -1
    cursor++
    while (cursor < source.length) {
        val ch = source[cursor]
        if (ch.isAsciiLetter() || ch in '0'..'9' || ch == '-') {
            cursor++
        } else {
            break
        }
    }
    return if (cursor < source.length && source[cursor] in " \t\r\n") cursor else -1
}

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

internal fun hasStreamingUrlBoundary(source: String, end: Int): Boolean {
    if (end >= source.length) return false
    val first = source[end]
    if (first.isWhitespace() || first in streamingUrlClosingWrappers) return true
    var cursor = end
    while (cursor < source.length && source[cursor] in ".,，。；;:：!！?？") {
        cursor++
    }
    return cursor > end && cursor < source.length && source[cursor].isWhitespace()
}

private val stripeHostedPath = Regex("^/(?:redirect/authenticate|3d_secure_2/hosted)(?:/|$)")
private val walletConnectScopes =
    setOf(
        "payment_methods.agentic",
        "userinfo:read",
        "financial_insights.transactions.read",
    )

internal fun isWalletActionUrl(value: String): Boolean {
    if (
        !value.startsWith("https://", ignoreCase = true) ||
            value.any { it.isWhitespace() || it == '\\' }
    ) {
        return false
    }
    val url = value.toHttpUrlOrNull() ?: return false
    if (
        url.scheme != "https" ||
            url.port != 443 ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty()
    ) {
        return false
    }
    val host = url.host.lowercase(Locale.ROOT)
    val path = url.encodedPath
    return when (host) {
        "login.link.com" ->
            path == "/auth" &&
                url.withFormQuerySpaces().queryParameter("scope")?.split(Regex("\\s+"))?.any {
                    it in walletConnectScopes
                } == true
        "app.link.com" -> true
        "hooks.stripe.com" -> stripeHostedPath.containsMatchIn(path)
        else -> false
    }
}

internal fun HttpUrl.withFormQuerySpaces(): HttpUrl {
    val rawQuery = encodedQuery ?: return this
    if ('+' !in rawQuery) return this
    return newBuilder().encodedQuery(rawQuery.replace("+", "%20")).build()
}

internal fun isRemoteDeviceApprovalUrl(url: HttpUrl): Boolean {
    val path = url.encodedPath
    return remoteDeviceApprovalPath.matches(path) &&
        url.withFormQuerySpaces().queryParameterNames.contains("remoteDeviceApproval")
}

private val strictUuidPattern =
    Regex(
        "^(?:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}|00000000-0000-0000-0000-000000000000|ffffffff-ffff-ffff-ffff-ffffffffffff)$",
    )
private val connectorSlugPattern = Regex("^[a-z0-9][a-z0-9-]*$")
private val customConnectorSlugPattern = Regex("^_[a-z0-9][a-z0-9-]{0,60}[a-z0-9]$")
private val subscriptionResetPath = Regex("^/subscriptions/([^/]+)/reset$")
private val connectorActionPath =
    Regex("^/connectors/([^/]+)/(authorize|connect|reconnect/([^/]+))$")
private val connectorAccountActionPath =
    Regex("^/connectors/accounts/([^/]+)/(select|member-approval)$")
private val remoteDeviceApprovalPath = Regex("^/chats/([^/]+)$")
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
private const val BankingAccessPath = "/banking/access"
private const val MailDraftBatchPath = "/mail/drafts/batch"
private const val MaxPermissionBatchUrlBytes = 8192
private const val MaxPermissionBatchItems = 20
private const val MaxMailDraftBatchItems = 20
private const val MaxMailDraftBatchTitleLength = 120
private const val MaxConnectorSlugLength = 64
private const val MaxPermissionLength = 128
private const val MaxReasonLength = 500
private const val MaxBrowserCallbackPromptLength = 200

internal fun isMailDraftBatchUrl(
    value: String,
    webOrigin: String = BuildConfig.WEB_ORIGIN,
    apiOrigin: String = BuildConfig.API_ORIGIN,
): Boolean {
    val url =
        TrustedPlatformUrls.parseTrustedPlatformUrl(value, webOrigin, apiOrigin) ?: return false
    if (url.encodedPath != MailDraftBatchPath || url.fragment != null) return false
    val searchUrl = url.withFormQuerySpaces()
    val idsParams = searchUrl.queryParameterValues("ids")
    val titles = searchUrl.queryParameterValues("title")
    if (idsParams.size != 1 || titles.size > 1) return false
    val rawIds = idsParams[0] ?: return false
    val ids = rawIds.split(',')
    if (ids.size !in 1..MaxMailDraftBatchItems || !ids.all(::isStrictUuid)) return false
    val title = titles.singleOrNull()
    return title == null || title.trim().length in 1..MaxMailDraftBatchTitleLength
}

private fun isStrictUuid(value: String?): Boolean =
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
    val callbackPrompt = url.queryParameter("callbackPrompt")
    val threadId = url.queryParameter("threadId")
    if (callbackPrompt == null && threadId == null) return true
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
    if (context.orgId != null && orgId != context.orgId) return false
    if (context.userId != null && userId != context.userId) return false
    return true
}

/**
 * Classifies fail-closed conversation action URLs in Slice 1. Returns
 * [ConversationActionBlock.Unavailable] when a recognized claim-bearing action URL is malformed,
 * retired, cross-chat, or cross-member. Valid future-slice action URLs return null so they remain
 * clickable links opening Web until Slices 2-4 upgrade them to interactive cards.
 */
internal fun classifyConversationActionUrl(
    value: String,
    context: ConversationActionContext?,
    webOrigin: String = BuildConfig.WEB_ORIGIN,
    apiOrigin: String = BuildConfig.API_ORIGIN,
): ConversationActionBlock? {
    if (context == null) return null
    val url =
        TrustedPlatformUrls.parseTrustedPlatformUrl(value, webOrigin, apiOrigin) ?: return null
    val searchUrl = url.withFormQuerySpaces()
    val path = url.encodedPath
    val invalid = ConversationActionBlock.Unavailable(value)

    subscriptionResetPath.matchEntire(path)?.let { match ->
        val accountId = match.groupValues[1]
        val keys = searchUrl.queryParameterValues("idempotencyKey")
        val valid = isStrictUuid(accountId) && keys.size == 1 && isStrictUuid(keys[0])
        return if (valid) null else invalid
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
        return if (valid) null else invalid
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
        val valid =
            if (connectionId != null) {
                val customId = slug.takeIf { it.startsWith("custom:") }?.removePrefix("custom:")
                isStrictUuid(connectionId) && (isStrictUuid(customId) || isValidConnectorSlug(slug))
            } else {
                isValidConnectorSlug(slug) ||
                    (action == "connect" && customConnectorSlugPattern.matches(slug))
            }
        return if (valid) null else invalid
    }

    if (isRemoteDeviceApprovalUrl(url)) {
        val threadId = remoteDeviceApprovalPath.matchEntire(path)?.groupValues?.get(1)
        val deviceId = searchUrl.queryParameter("remoteDeviceApproval")
        val actionId = searchUrl.queryParameter("actionId")
        val reason = searchUrl.queryParameter("reason")?.trim().orEmpty()
        val valid =
            chatActionIdMatches(threadId, context.threadId) &&
                isStrictUuid(deviceId) &&
                isStrictUuid(actionId) &&
                reason.length in 1..MaxReasonLength &&
                isValidOptionalCallback(searchUrl, context)
        return if (valid) null else invalid
    }

    if (path == PermissionBatchPath) {
        return if (isValidPermissionBatchUrl(value, url, searchUrl, context)) null else invalid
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
        return if (valid) null else invalid
    }

    if (path == BankingAccessPath) {
        val reason = searchUrl.queryParameter("reason")?.trim().orEmpty()
        val valid =
            reason.length in 1..MaxReasonLength && isValidRequiredCallback(searchUrl, context)
        return if (valid) null else invalid
    }

    if (path.startsWith("/browser/actions/")) {
        val token = browserUserActionPath.matchEntire(path)?.groupValues?.get(1) ?: return invalid
        val queryNames = searchUrl.queryParameterNames
        val threadIds = searchUrl.queryParameterValues("threadId")
        val prompts = searchUrl.queryParameterValues("callbackPrompt")
        val prompt = prompts.singleOrNull().orEmpty()
        val valid =
            url.fragment == null &&
                browserUserActionTokenPattern.matches(token) &&
                queryNames == setOf("threadId", "callbackPrompt") &&
                threadIds.size == 1 &&
                prompts.size == 1 &&
                chatActionIdMatches(threadIds[0], context.threadId) &&
                prompt.isNotBlank() &&
                prompt.length <= MaxBrowserCallbackPromptLength
        return if (valid) null else invalid
    }

    return null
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
    return hasValidPermissionBatchItems(searchUrl.queryParameter("items"))
}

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

private fun hasValidPermissionBatchItems(raw: String?): Boolean {
    if (raw == null) return false
    val element =
        runCatching { strictJson.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return false
    if (element.isEmpty() || element.size > MaxPermissionBatchItems) return false
    for (row in element) {
        val obj = row as? JsonObject ?: return false
        if (obj.keys != setOf("connectorSlug", "permission")) return false
        val slug = (obj["connectorSlug"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val permission =
            (obj["permission"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (!isValidConnectorSlug(slug)) return false
        if (permission == null || permission.length !in 1..MaxPermissionLength) return false
    }
    return true
}

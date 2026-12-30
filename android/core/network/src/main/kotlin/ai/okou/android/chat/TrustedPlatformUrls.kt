package ai.okou.android.chat

import ai.okou.android.api.generated.ApiHeaders
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

const val ElicitationPath = "/elicitation/"
const val OptionsPath = "/options/"
const val BankingAccessPath = "/banking/access"
const val RemoteBatchPath = "/remote/permissions/batch"
const val GmailAttachmentFragment = "gmail-attachment"
val chatThreadPath = Regex("^/chats/([^/]+)/?$")

private const val ComputerUseAuthorizationPath = "/computer-use/authorize/"
private const val DesktopShellAuthorizationPath = "/computer-use/shell/authorize/"

data class ParsedHttpUrl(val url: HttpUrl, val relative: Boolean, val rawPath: String) {
    val hasParentTraversal: Boolean
        get() = rawPath.hasParentTraversal()
}

private fun String.hasParentTraversal(): Boolean =
    split('/').any { it.replace("%2e", ".", ignoreCase = true) == ".." }

/** A single parse shared by action classification and ordinary link handling. */
class PlatformUrlCandidate(
    val value: String,
    val webOrigin: String = TrustedPlatformUrls.defaultWebOrigin,
    apiOrigin: String = TrustedPlatformUrls.defaultApiOrigin,
) {
    val parsed =
        TrustedPlatformUrls.parseHttpUrl(
            value,
            relativeBase = if (value.startsWith('/')) webOrigin.toHttpUrlOrNull() else null,
        )

    val trustedOrigin =
        parsed != null &&
            (parsed.relative ||
                TrustedPlatformUrls.isTrustedPlatformOrigin(parsed.url, webOrigin, apiOrigin))

    val trustedUrl = parsed?.takeIf { trustedOrigin && !it.hasParentTraversal }?.url
}

private val chatActionPath =
    Regex("/actions/([0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12})")

/** Only canonical links on the configured Web origin can become approvals. */
fun PlatformUrlCandidate.chatActionId(): String? {
    val url = trustedUrl ?: return null
    val id = chatActionPath.matchEntire(url.encodedPath)?.groupValues?.get(1) ?: return null
    val target = webOrigin.trimEnd('/') + url.encodedPath
    return id.takeIf { value == url.encodedPath || value == target }
}

object TrustedPlatformUrls {
    private data class OriginDefaults(
        val webOrigin: String,
        val apiOrigin: String,
        val originKeys: Set<String>,
    )

    private val serviceHostPattern = Regex("(^|-)(platform|app|www|api)\\.")
    private val appHostPattern = Regex("(^|-)app\\.")
    private val serviceTargets = listOf("api", "www", "app", "platform")

    val relativePrefixes =
        listOf(
            "/actions/",
            "/chats/",
            "/connectors/",
            "/mail/drafts/",
            "/subscriptions/",
            "/browser/actions/",
            "/browser/authorize/",
            "/browsers/",
            "/remote/",
            ElicitationPath,
            OptionsPath,
            "/computer-use/",
            "/agents/",
            "/?settings=billing&billingView=",
            "/artifacts/",
            "/f/",
            "${ApiHeaders.CHAT_UPLOADED_FILE_PATH}?",
        )

    @Volatile
    private var defaults =
        OriginDefaults(
            webOrigin = "https://app.okou.ai",
            apiOrigin = "https://api.okou.ai",
            originKeys = computePlatformOriginKeys("https://app.okou.ai", "https://api.okou.ai"),
        )

    val defaultWebOrigin: String
        get() = defaults.webOrigin

    val defaultApiOrigin: String
        get() = defaults.apiOrigin

    fun configureDefaults(webOrigin: String, apiOrigin: String) {
        val current = defaults
        if (current.webOrigin == webOrigin && current.apiOrigin == apiOrigin) return
        defaults =
            OriginDefaults(
                webOrigin = webOrigin,
                apiOrigin = apiOrigin,
                originKeys = computePlatformOriginKeys(webOrigin, apiOrigin),
            )
    }

    fun originKey(url: HttpUrl): String =
        "${url.scheme.lowercase(Locale.ROOT)}://${url.host.lowercase(Locale.ROOT)}:${url.port}"

    fun platformOriginKeys(
        webOrigin: String = defaultWebOrigin,
        apiOrigin: String = defaultApiOrigin,
    ): Set<String> {
        val current = defaults
        return if (webOrigin == current.webOrigin && apiOrigin == current.apiOrigin) {
            current.originKeys
        } else {
            computePlatformOriginKeys(webOrigin, apiOrigin)
        }
    }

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
        return normalized.endsWith(".vm7.ai") && serviceHostPattern.containsMatchIn(normalized)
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
                (normalizedHost.endsWith(".vm7.ai") &&
                    appHostPattern.containsMatchIn(normalizedHost)))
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
    ): HttpUrl? = PlatformUrlCandidate(value, webOrigin, apiOrigin).trustedUrl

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

fun HttpUrl.threadShareUrl(id: String): HttpUrl =
    newBuilder().addPathSegments("share/threads").addPathSegment(id).build()

fun HttpUrl.withFormQuerySpaces(): HttpUrl {
    val rawQuery = encodedQuery ?: return this
    if ('+' !in rawQuery) return this
    return newBuilder().encodedQuery(rawQuery.replace("+", "%20")).build()
}

private val relativeUrlHints =
    (TrustedPlatformUrls.relativePrefixes + BankingAccessPath).joinToString("|") {
        Regex.escape(it)
    }
private val urlHintRegex = Regex("[Hh][Tt][Tt][Pp][Ss]?://|[Ww][Ww][Ww]\\.|$relativeUrlHints")

fun mayContainUrlCandidate(source: String): Boolean = urlHintRegex.containsMatchIn(source)

fun isRetiredRemoteAuthorizationUrl(url: HttpUrl): Boolean =
    url.encodedPath.startsWith(DesktopShellAuthorizationPath) ||
        url.encodedPath.startsWith(ComputerUseAuthorizationPath)

fun isRemoteDeviceApprovalUrl(url: HttpUrl): Boolean {
    val path = url.encodedPath
    if (path == RemoteBatchPath) return true
    if (!chatThreadPath.matches(path)) return false
    val params = url.withFormQuerySpaces().queryParameterNames
    return "remoteConnectionApproval" in params || "remoteDeviceApproval" in params
}

fun isGmailAttachmentFragment(url: HttpUrl): Boolean =
    url.encodedFragment == GmailAttachmentFragment

private val mailLocalPartSegment = Regex("""[A-Za-z0-9!#$%&'*+/=?^_\x60{|}~-]+""")
private val mailDomainLabel = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

fun parseMailtoUri(value: String): String? {
    if (
        !value.startsWith("mailto:", ignoreCase = true) ||
            value.any { it.isWhitespace() || it.isISOControl() }
    ) {
        return null
    }
    val uri =
        try {
            URI(value)
        } catch (_: URISyntaxException) {
            return null
        }
    if (uri.rawFragment != null || !uri.isOpaque) return null
    val raw = uri.rawSchemeSpecificPart
    val recipients = raw.substringBefore('?').split(',')
    if (
        recipients.any {
            // RFC 6068 uses percent encoding. Preserve '+' in the local part.
            !isMailAddress(URLDecoder.decode(it.replace("+", "%2B"), "UTF-8"))
        }
    ) {
        return null
    }
    return "mailto:$raw"
}

private fun isMailAddress(value: String): Boolean {
    val at = value.indexOf('@')
    if (at !in 1..64 || value.length - at - 1 !in 1..253) return false
    return value.substring(0, at).split('.').all { mailLocalPartSegment.matches(it) } &&
        value.substring(at + 1).split('.').all { mailDomainLabel.matches(it) }
}

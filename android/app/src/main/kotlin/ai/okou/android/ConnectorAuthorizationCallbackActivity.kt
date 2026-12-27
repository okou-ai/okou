package ai.okou.android

import ai.okou.android.chat.isStrictUuid
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val DEFAULT_CONNECTOR_RETURN_HOST = "app.okou.ai"
private const val NATIVE_AUTHORIZATION_PATH = "/native/connector-authorization"
private const val CONNECTOR_RETURN_SCHEME = "ai.okou.android"
private const val CONNECTOR_RETURN_HOST = "connector-authorization"

class ConnectorAuthorizationReturn(val id: Long, val attemptId: String, val ticket: String? = null)

class ConnectorAuthorizationReturnInbox {
    private val nextId = AtomicLong(0L)
    private val mutable = MutableStateFlow<ConnectorAuthorizationReturn?>(null)
    val pending: StateFlow<ConnectorAuthorizationReturn?> = mutable.asStateFlow()

    fun submit(attemptId: String, ticket: String? = null): ConnectorAuthorizationReturn {
        val event = ConnectorAuthorizationReturn(nextId.incrementAndGet(), attemptId, ticket)
        mutable.value = event
        return event
    }

    fun consume(id: Long): ConnectorAuthorizationReturn? {
        while (true) {
            val current = mutable.value ?: return null
            if (current.id != id) return null
            if (mutable.compareAndSet(current, null)) return current
        }
    }

    fun clear() {
        mutable.value = null
    }
}

/**
 * Trampoline entry for Android connector OAuth returns
 * (`https://app.okou.ai/native/connector-authorization` and
 * `ai.okou.android://connector-authorization/<attemptId>`). Only verified HTTPS returns may carry a
 * ticket. The foreground session matches the attempt and supplies its own proof. The intent
 * forwarded to [MainActivity] contains neither the link nor any credentials.
 */
class ConnectorAuthorizationCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (savedInstanceState == null) {
                val value =
                    extractConnectorAuthorizationReturn(
                        intent,
                        allowedConnectorReturnHosts(BuildConfig.WEB_ORIGIN),
                    )
                if (value != null) {
                    val inbox = (application as OkouApplication).connectorAuthorizationReturns
                    val event = inbox.submit(value.attemptId, value.ticket)
                    try {
                        startActivity(buildConnectorAuthorizationMainIntent(this))
                    } catch (failure: RuntimeException) {
                        inbox.consume(event.id)
                        throw failure
                    }
                }
            }
        } finally {
            finish()
        }
    }
}

internal fun allowedConnectorReturnHosts(webOrigin: String): Set<String> {
    val configuredHost = runCatching {
        URI(webOrigin)
    }
        .getOrNull()
        ?.takeIf { it.scheme == "https" && it.port == -1 && !it.host.isNullOrBlank() }
        ?.host
    return setOfNotNull(DEFAULT_CONNECTOR_RETURN_HOST, configuredHost)
}

internal class ConnectorReturnLink(val attemptId: String, val ticket: String?)

internal fun extractConnectorAuthorizationReturn(
    intent: Intent?,
    allowedHttpsHosts: Set<String> = setOf(DEFAULT_CONNECTOR_RETURN_HOST),
): ConnectorReturnLink? {
    if (intent == null || intent.action != Intent.ACTION_VIEW) return null
    if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
    val uri = intent.data ?: return null
    if (uri.userInfo != null || uri.port != -1) return null
    val ticket =
        uri.encodedFragment?.let {
            if (uri.scheme != "https" || !it.matches(Regex("ticket=[A-Za-z0-9_-]{43}"))) return null
            it.substringAfter('=')
        }
    val attemptId =
        when (uri.scheme) {
            "https" -> extractHttpsAttemptId(uri, allowedHttpsHosts)
            CONNECTOR_RETURN_SCHEME -> extractCustomSchemeAttemptId(uri)
            else -> null
        } ?: return null
    return ConnectorReturnLink(attemptId, ticket)
}

private fun extractHttpsAttemptId(uri: android.net.Uri, allowedHttpsHosts: Set<String>): String? {
    val host = uri.host ?: return null
    if (host !in allowedHttpsHosts || uri.encodedPath != NATIVE_AUTHORIZATION_PATH) return null
    val rawQuery = uri.encodedQuery ?: return null
    val params = mutableMapOf<String, String>()
    for (part in rawQuery.split('&')) {
        val separator = part.indexOf('=')
        if (separator <= 0 || separator == part.lastIndex) return null
        val key = part.substring(0, separator)
        val value = part.substring(separator + 1)
        if (key != "attemptId" && key != "platform") return null
        if (params.put(key, value) != null) return null
    }
    if (params["platform"] != "android") return null
    val attemptId = params["attemptId"] ?: return null
    return attemptId.takeIf(::isStrictUuid)?.lowercase(Locale.ROOT)
}

private fun extractCustomSchemeAttemptId(uri: android.net.Uri): String? {
    if (uri.host != CONNECTOR_RETURN_HOST || uri.encodedQuery != null) return null
    val segments = uri.pathSegments
    if (segments.size != 1) return null
    val attemptId = segments[0]
    if (uri.encodedPath != "/$attemptId") return null
    return attemptId.takeIf(::isStrictUuid)?.lowercase(Locale.ROOT)
}

internal fun buildConnectorAuthorizationMainIntent(context: Context): Intent =
    Intent(context, MainActivity::class.java).apply {
        addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
    }

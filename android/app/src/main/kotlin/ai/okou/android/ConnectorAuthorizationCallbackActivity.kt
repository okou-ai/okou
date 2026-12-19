package ai.okou.android

import ai.okou.android.connectors.DropboxAuthorizationReturn
import ai.okou.android.connectors.clearDropboxAuthorizationExtras
import ai.okou.android.connectors.dropboxCallbackScheme
import ai.okou.android.connectors.extractDropboxAuthorizationReturn
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val DEFAULT_CONNECTOR_RETURN_HOST = "app.okou.ai"
private const val NATIVE_AUTHORIZATION_PATH = "/native/connector-authorization"
private const val CONNECTOR_RETURN_SCHEME = "ai.okou.android"
private const val CONNECTOR_RETURN_HOST = "connector-authorization"
private val ATTEMPT_ID_REGEX =
    Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)

data class ConnectorAuthorizationReturn(val id: Long, val attemptId: String)

class ConnectorAuthorizationReturnInbox {
    private val nextId = AtomicLong(0L)
    private val mutable = MutableStateFlow<ConnectorAuthorizationReturn?>(null)
    val pending: StateFlow<ConnectorAuthorizationReturn?> = mutable.asStateFlow()

    fun submit(attemptId: String): ConnectorAuthorizationReturn {
        val event = ConnectorAuthorizationReturn(nextId.incrementAndGet(), attemptId)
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

class DropboxAuthorizationReturnInbox {
    private val pending = AtomicReference<DropboxAuthorizationReturn?>(null)

    fun submit(value: DropboxAuthorizationReturn): DropboxAuthorizationReturn {
        pending.set(value)
        return value
    }

    fun take(): DropboxAuthorizationReturn? = pending.getAndSet(null)

    fun clearIfSame(value: DropboxAuthorizationReturn) {
        pending.compareAndSet(value, null)
    }

    fun clear() {
        pending.set(null)
    }
}

/**
 * Trampoline entry for Android connector OAuth returns
 * (`https://app.okou.ai/native/connector-authorization`,
 * `ai.okou.android://connector-authorization/<attemptId>`, and configured `db-<key>` Dropbox app
 * returns). Validates return inputs, stores them in process-local inboxes, and brings
 * [MainActivity] to the front to resume authenticated verification or code exchange.
 */
class ConnectorAuthorizationCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (savedInstanceState == null) {
                val app = application as OkouApplication
                handleConnectorAuthorizationCallback(
                    context = this,
                    intent = intent,
                    webOrigin = BuildConfig.WEB_ORIGIN,
                    dropboxAppKey = BuildConfig.DROPBOX_APP_KEY,
                    attemptInbox = app.connectorAuthorizationReturns,
                    dropboxInbox = app.dropboxAuthorizationReturns,
                    startMain = ::startActivity,
                )
            }
        } finally {
            finish()
        }
    }
}

internal fun handleConnectorAuthorizationCallback(
    context: Context,
    intent: Intent?,
    webOrigin: String,
    dropboxAppKey: String,
    attemptInbox: ConnectorAuthorizationReturnInbox,
    dropboxInbox: DropboxAuthorizationReturnInbox,
    startMain: (Intent) -> Unit,
) {
    val dropboxScheme = dropboxCallbackScheme(dropboxAppKey)
    val dropboxReturn =
        if (dropboxScheme != null) {
            extractDropboxAuthorizationReturn(intent, expectedScheme = dropboxScheme)
        } else {
            null
        }
    clearDropboxAuthorizationExtras(intent)
    if (dropboxReturn != null) {
        val submitted = dropboxInbox.submit(dropboxReturn)
        try {
            startMain(buildConnectorAuthorizationMainIntent(context))
        } catch (failure: RuntimeException) {
            dropboxInbox.clearIfSame(submitted)
            throw failure
        }
        return
    }
    val attemptId =
        extractConnectorAuthorizationAttemptId(intent, allowedConnectorReturnHosts(webOrigin))
    if (attemptId != null) {
        val event = attemptInbox.submit(attemptId)
        try {
            startMain(buildConnectorAuthorizationMainIntent(context))
        } catch (failure: RuntimeException) {
            attemptInbox.consume(event.id)
            throw failure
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

internal fun extractConnectorAuthorizationAttemptId(
    intent: Intent?,
    allowedHttpsHosts: Set<String> = setOf(DEFAULT_CONNECTOR_RETURN_HOST),
): String? {
    if (intent == null || intent.action != Intent.ACTION_VIEW) return null
    if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
    val uri = intent.data ?: return null
    if (uri.userInfo != null || uri.port != -1 || uri.fragment != null) return null
    return when (uri.scheme) {
        "https" -> extractHttpsAttemptId(uri, allowedHttpsHosts)
        CONNECTOR_RETURN_SCHEME -> extractCustomSchemeAttemptId(uri)
        else -> null
    }
}

private fun extractHttpsAttemptId(uri: android.net.Uri, allowedHttpsHosts: Set<String>): String? {
    val host = uri.host ?: return null
    if (host !in allowedHttpsHosts || uri.path != NATIVE_AUTHORIZATION_PATH) return null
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
    return attemptId.takeIf(ATTEMPT_ID_REGEX::matches)?.lowercase(Locale.ROOT)
}

private fun extractCustomSchemeAttemptId(uri: android.net.Uri): String? {
    if (uri.host != CONNECTOR_RETURN_HOST || uri.encodedQuery != null) return null
    val segments = uri.pathSegments
    if (segments.size != 1) return null
    val attemptId = segments[0]
    if (uri.encodedPath != "/$attemptId") return null
    return attemptId.takeIf(ATTEMPT_ID_REGEX::matches)?.lowercase(Locale.ROOT)
}

internal fun buildConnectorAuthorizationMainIntent(context: Context): Intent =
    Intent(context, MainActivity::class.java).apply {
        addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
    }

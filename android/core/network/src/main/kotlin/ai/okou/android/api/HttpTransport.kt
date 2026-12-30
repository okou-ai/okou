package ai.okou.android.api

import ai.okou.android.chat.TrustedPlatformUrls
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.GzipSource
import okio.buffer

const val FALLBACK_BINARY_MIME_TYPE = "application/octet-stream"

const val SESSION_TOKEN_EXPIRED_HEADER = "X-Okou-Session-Token-Expired"

val DEFAULT_CALL_TIMEOUT = 30.seconds

class ResponseLimitExceeded : IOException("Response exceeds the supported size")

/** Extends [ProtocolException] so OkHttp never replays HTTP rejections on connection recovery. */
class HttpRejection(
    val status: Int,
    val retryAfter: String?,
    val envelope: String?,
    val contentRange: String? = null,
    val sessionTokenExpired: Boolean = false,
) : ProtocolException("HTTP $status")

fun retryAfter(value: String?, nowMillis: Long = System.currentTimeMillis()): Long? {
    val header = value?.trim(' ', '\t') ?: return null
    if (header.all { it in '0'..'9' }) return header.toLongOrNull()

    val formatter =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
            isLenient = false
        }
    val position = ParsePosition(0)
    val deadline = formatter.parse(header, position)?.time ?: return null
    if (position.index != header.length) return null

    val remaining = deadline - nowMillis
    // Keep the seconds-based API from retrying before the server's HTTP date.
    return if (remaining <= 0L) 0L else 1L + (remaining - 1L) / 1_000L
}

fun IOException.httpRejection(): HttpRejection? =
    when (this) {
        is HttpRejection -> this
        // OkHttp wraps an interceptor failure when the whole-call deadline expires.
        is InterruptedIOException -> cause as? HttpRejection
        else -> null
    }

private val DebugCleartextHosts = setOf("localhost", "127.0.0.1", "::1")

private fun HttpUrl.hasNoCredentials(): Boolean = username.isEmpty() && password.isEmpty()

private fun HttpUrl.hasAllowedTransportScheme(allowLoopbackCleartext: Boolean): Boolean =
    isHttps || (allowLoopbackCleartext && host in DebugCleartextHosts)

fun isAllowedTransportUrl(url: HttpUrl, allowLoopbackCleartext: Boolean = false): Boolean =
    url.hasNoCredentials() && url.hasAllowedTransportScheme(allowLoopbackCleartext)

fun parseHttpsUrl(value: String): HttpUrl? =
    TrustedPlatformUrls.parseHttpUrl(value)?.url?.takeIf { isAllowedTransportUrl(it) }

fun validateTransportUrl(url: HttpUrl, allowLoopbackCleartext: Boolean = false) {
    require(url.hasNoCredentials()) { "URL credentials are not allowed" }
    require(url.hasAllowedTransportScheme(allowLoopbackCleartext)) {
        "HTTPS is required; debug cleartext is limited to loopback"
    }
}

internal fun validatePositiveTimeout(timeout: Duration, name: String) {
    require(timeout.isFinite() && timeout.inWholeMilliseconds > 0) {
        "The HTTP $name timeout must be finite and at least one millisecond"
    }
}

fun httpClient(callTimeout: Duration = DEFAULT_CALL_TIMEOUT): OkHttpClient.Builder {
    validatePositiveTimeout(callTimeout, "call")
    return OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(callTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (!response.isSuccessful) {
                // OkHttp can otherwise follow up a 503 with Retry-After: 0 even with
                // connection retries disabled. Preserve the first result without replay.
                val envelope = response.use {
                    try {
                        val body = it.errorBody()
                        body
                            .source()
                            .timeout()
                            .deadline(callTimeout.inWholeNanoseconds, TimeUnit.NANOSECONDS)
                        body.bounded(64L * 1024).use { error -> error.string() }
                    } catch (_: IOException) {
                        null
                    }
                }
                throw HttpRejection(
                    response.code,
                    response.header("Retry-After"),
                    envelope,
                    response.header("Content-Range"),
                    response.header(SESSION_TOKEN_EXPIRED_HEADER) == "1",
                )
            }
            response
        }
}

/** Share the owner's dispatcher/pool and idle protection while allowing progressing reads. */
fun OkHttpClient.forCanonicalReads(readTimeout: Duration? = null): OkHttpClient {
    val builder = newBuilder().callTimeout(0, TimeUnit.MILLISECONDS)
    if (readTimeout != null) {
        validatePositiveTimeout(readTimeout, "read")
        builder.readTimeout(readTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    }
    return builder.build()
}

private fun Response.errorBody(): ResponseBody {
    val original = checkNotNull(body)
    if (!header("Content-Encoding").equals("gzip", ignoreCase = true)) return original
    // Rejections are captured before OkHttp's transparent decompression so they cannot replay.
    // Decode here to apply the envelope limit to the bytes the JSON reader actually consumes.
    val decoded = GzipSource(original.source()).buffer()
    return object : ResponseBody() {
        override fun contentType() = original.contentType()

        override fun contentLength() = -1L

        override fun source() = decoded
    }
}

fun OkHttpClient.closeTransport() {
    dispatcher.cancelAll()
    val executor = dispatcher.executorService
    if (connectionPool.connectionCount() > 0) {
        // Closing idle TLS sockets can write to the network.
        executor.execute(connectionPool::evictAll)
    }
    executor.shutdown()
}

fun ResponseBody.bounded(maximumBytes: Long): ResponseBody {
    val original = this
    if (contentLength() > maximumBytes) {
        close()
        throw ResponseLimitExceeded()
    }
    val limited =
        object : ForwardingSource(source()) {
                private var total = 0L

                override fun read(sink: Buffer, byteCount: Long): Long {
                    val read = super.read(sink, minOf(byteCount, maximumBytes - total + 1))
                    if (read > 0) total += read
                    if (total > maximumBytes) throw ResponseLimitExceeded()
                    return read
                }
            }
            .buffer()
    return object : ResponseBody() {
        override fun contentType() = original.contentType()

        override fun contentLength() = original.contentLength()

        override fun source() = limited
    }
}

suspend fun Call.awaitBytes(maximumBytes: Long): ByteArray = awaitBody { body ->
    body.bounded(maximumBytes).use { it.bytes() }
}

suspend fun <T> Call.awaitBody(read: (ResponseBody) -> T): T = awaitResponse {
    read(checkNotNull(it.body))
}

suspend fun <T> Call.awaitResponse(read: (Response) -> T): T =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    // Keep the Call cancellable until streamed body consumption and cleanup finish.
                    // This callback runs on OkHttp's IO executor, not the main thread.
                    continuation.resumeWith(runCatching { response.use(read) })
                }
            },
        )
    }

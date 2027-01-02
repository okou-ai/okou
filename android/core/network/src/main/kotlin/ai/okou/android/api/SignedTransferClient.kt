package ai.okou.android.api

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

val DEFAULT_TRANSFER_CONNECT_TIMEOUT = 20.seconds
val DEFAULT_TRANSFER_IO_TIMEOUT = 60.seconds

class SignedTransferHttpException(val status: Int, val retryAfterSeconds: Long?) :
    IOException("Signed transfer failed with HTTP $status")

class BoundedBytes(
    val bytes: ByteArray,
    val truncated: Boolean,
    val totalBytes: Long? = null,
)

/** Signed assets/storage have no access to API tokens, cookies or client identity. */
class SignedTransferClient(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    callTimeout: Duration = DEFAULT_CALL_TIMEOUT,
    private val allowLoopbackCleartext: Boolean = false,
    connectTimeout: Duration = DEFAULT_TRANSFER_CONNECT_TIMEOUT,
    readTimeout: Duration = DEFAULT_TRANSFER_IO_TIMEOUT,
    writeTimeout: Duration = DEFAULT_TRANSFER_IO_TIMEOUT,
) : Closeable {
    private val http = run {
        validatePositiveTimeout(connectTimeout, "connect")
        validatePositiveTimeout(readTimeout, "read")
        validatePositiveTimeout(writeTimeout, "write")
        httpClient(callTimeout)
            .connectTimeout(connectTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .writeTimeout(writeTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .connectionPool(ConnectionPool(5, 60, TimeUnit.SECONDS))
            .build()
    }
    private val reads = http.forCanonicalReads()
    private val closed = AtomicBoolean(false)

    suspend fun download(url: HttpUrl, maximumBytes: Long): ByteArray =
        withContext(dispatcher) {
            require(maximumBytes in 1..Int.MAX_VALUE.toLong())
            execute(Request.Builder().url(url).build(), maximumBytes)
        }

    /**
     * Reads up to [maximumBytes] from the beginning of [url] using HTTP Range (`bytes=0-N`,
     * requesting one probe byte beyond [maximumBytes] to distinguish exact-limit files from
     * truncated files even when the origin ignores `Range`). Treats `416` with a zero-length
     * `Content-Range` as an empty file and retries once without `Range` on other `416` rejections.
     */
    suspend fun downloadPrefix(url: HttpUrl, maximumBytes: Long): BoundedBytes =
        withContext(dispatcher) {
            require(maximumBytes in 1..(Int.MAX_VALUE - 1).toLong())
            currentCoroutineContext().ensureActive()
            check(!closed.get()) { "Transfer owner has closed" }
            validateTransportUrl(url, allowLoopbackCleartext)
            try {
                readPrefix(
                    Request.Builder().url(url).header("Range", "bytes=0-$maximumBytes").build(),
                    maximumBytes,
                )
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                val rejection = error.httpRejection()
                if (rejection?.status == 416) {
                    if (isZeroLengthContentRange(rejection.contentRange)) {
                        BoundedBytes(byteArrayOf(), truncated = false, totalBytes = 0L)
                    } else {
                        try {
                            readPrefix(Request.Builder().url(url).build(), maximumBytes)
                        } catch (retryError: IOException) {
                            currentCoroutineContext().ensureActive()
                            throw retryError.asSignedTransferFailure()
                        }
                    }
                } else {
                    throw error.asSignedTransferFailure()
                }
            }
        }

    /** Storage rejections retain their retry metadata and never imply lost workspace access. */
    suspend fun <T> downloadArchive(url: String, read: (InputStream) -> T): T =
        withContext(dispatcher) {
            val address = url.toHttpUrlOrNull() ?: throw ApiFailure.IncompatibleResponse()
            try {
                download(address, read)
            } catch (error: IOException) {
                if (error is SignedTransferHttpException) throw error
                throw ApiFailure.Network(error)
            } catch (_: SerializationException) {
                throw ApiFailure.IncompatibleResponse()
            } catch (_: IllegalArgumentException) {
                throw ApiFailure.IncompatibleResponse()
            }
        }

    suspend fun <T> download(url: HttpUrl, read: (InputStream) -> T): T = download(url, null, read)

    /** Stream into the consumer, enforcing the supplied size limit while reading. */
    suspend fun <T> download(url: HttpUrl, maximumBytes: Long?, read: (InputStream) -> T): T =
        withContext(dispatcher) {
            currentCoroutineContext().ensureActive()
            check(!closed.get()) { "Transfer owner has closed" }
            validateTransportUrl(url, allowLoopbackCleartext)
            try {
                val client = if (maximumBytes == null) reads else http
                client.newCall(Request.Builder().url(url).build()).awaitBody { body ->
                    (maximumBytes?.let { body.bounded(it) } ?: body).byteStream().use(read)
                }
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                throw error.asSignedTransferFailure()
            }
        }

    suspend fun upload(url: HttpUrl, bytes: ByteArray, headers: Map<String, String> = emptyMap()) =
        upload(url, bytes.toRequestBody(), headers, streamingBody = false)

    suspend fun upload(
        url: HttpUrl,
        body: RequestBody,
        headers: Map<String, String> = emptyMap(),
        streamingBody: Boolean = true,
    ) =
        withContext(dispatcher) {
            val request = Request.Builder().url(url).put(body)
            for ((name, value) in headers) {
                require(
                    !name.equals("authorization", true) &&
                        !name.equals("proxy-authorization", true) &&
                        !name.equals("cookie", true) &&
                        !name.equals("host", true) &&
                        !name.startsWith("x-client-", true),
                ) {
                    "API credentials and client headers do not belong on signed transfers"
                }
                request.header(name, value)
            }
            execute(request.build(), 64 * 1024, streamingBody)
            Unit
        }

    private suspend fun execute(
        request: Request,
        maximumBytes: Long,
        streamingBody: Boolean = false,
    ): ByteArray {
        currentCoroutineContext().ensureActive()
        check(!closed.get()) { "Transfer owner has closed" }
        validateTransportUrl(request.url, allowLoopbackCleartext)
        return try {
            val call = http.newCall(request)
            // A file body can make steady progress past the small-request deadline.
            if (streamingBody) call.timeout().clearTimeout()
            call.awaitBytes(maximumBytes)
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            throw error.asSignedTransferFailure()
        }
    }

    private suspend fun readPrefix(request: Request, maximumBytes: Long): BoundedBytes {
        val call = http.newCall(request)
        return call.awaitResponse { response ->
            val body = checkNotNull(response.body)
            val declaredBodyLength = body.contentLength()
            val prefix =
                body.byteStream().use { stream ->
                    val result = stream.readBytePrefix(maximumBytes.toInt(), declaredBodyLength)
                    if (result.hasMore && declaredBodyLength != result.bytesRead) call.cancel()
                    result
                }
            val encoding = response.header("Content-Encoding")?.trim()
            val uncompressed =
                encoding.isNullOrEmpty() || encoding.equals("identity", ignoreCase = true)
            val partial = response.code == 206
            val reportedLength =
                if (partial) {
                    val contentRange = response.header("Content-Range")?.trim()
                    val match = contentRange?.let { partialContentRangePattern.matchEntire(it) }
                    if (contentRange != null && match == null) {
                        throw IOException("Unexpected partial content range: $contentRange")
                    }
                    match?.groupValues?.get(2)?.toLongOrNull()
                } else {
                    response.header("Content-Length")?.trim()?.toLongOrNull()
                }
            val totalBytes = reportedLength?.takeIf { uncompressed && it >= prefix.bytesRead }
            val truncated =
                when {
                    prefix.hasMore -> true
                    totalBytes != null -> totalBytes > prefix.bytes.size
                    else -> partial
                }
            BoundedBytes(prefix.bytes, truncated, totalBytes)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) http.closeTransport()
    }
}

private val partialContentRangePattern =
    Regex("^bytes\\s+0-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)
private val zeroLengthContentRangePattern = Regex("^bytes\\s+\\*/0$", RegexOption.IGNORE_CASE)

private fun isZeroLengthContentRange(value: String?): Boolean =
    value != null && zeroLengthContentRangePattern.matches(value.trim())

private fun IOException.asSignedTransferFailure(): IOException =
    httpRejection()?.let { SignedTransferHttpException(it.status, retryAfter(it.retryAfter)) }
        ?: this

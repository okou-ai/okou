package ai.okou.android.api

import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.updates.isAndroidVersion
import java.io.Closeable
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

fun interface WorkspaceTokenProvider {
    suspend fun reverify(required: suspend () -> Boolean) = Unit

    /**
     * Resolve the current token for this client's identity/workspace; unexpired tokens may be
     * reused.
     */
    suspend fun token(): String?

    /** Resolve a replacement after the API rejected a credential for this workspace. */
    suspend fun renew(rejectedToken: String): String? = null
}

data class RequiredUpdate(val minimumSupportedVersion: String?)

val finiteReadRetryDelays = listOf(3_000L, 3_000L)

sealed class ApiFailure(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class Unauthenticated : ApiFailure("An authenticated workspace session is required")

    class Http(
        val status: Int,
        val code: String?,
        val serverMessage: String?,
        val retryAfterSeconds: Long?,
        val sessionTokenExpired: Boolean = false,
    ) : ApiFailure("API request failed with HTTP $status")

    class Network(cause: IOException) : ApiFailure("API transport failed", cause) {
        // The mutation transport disables connection retries and redirects. Timeouts and
        // interrupted response bodies still leave delivery uncertain.
        val connectionFailed =
            cause is ConnectException ||
                cause is NoRouteToHostException ||
                cause is UnknownHostException
    }

    class IncompatibleResponse(cause: Throwable? = null) :
        ApiFailure("Incompatible API response", cause)

    class UpdateRequired(val requirement: RequiredUpdate) :
        ApiFailure("An Android app update is required")
}

/**
 * Lazy, origin-bound transport shared across canonical API services within one session. The auth
 * owner supplies tokens and owns replacement/teardown.
 */
class ApiTransport(
    private val origin: HttpUrl,
    private val tokens: WorkspaceTokenProvider,
    val version: String,
    val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    callTimeout: Duration = DEFAULT_CALL_TIMEOUT,
    private val onUpdateRequired: (RequiredUpdate) -> Unit = {},
    allowLoopbackCleartext: Boolean = false,
    readTimeout: Duration? = null,
    isTestLab: () -> Boolean = { false },
) : Closeable {
    class Service<S : Any> internal constructor(internal val reads: S, internal val writes: S)

    private val sessionId = UUID.randomUUID().toString()
    private val closed = AtomicBoolean(false)
    private val required = MutableStateFlow<RequiredUpdate?>(null)
    val updateRequired = required.asStateFlow()
    private val http: OkHttpClient
    private val readHttp: OkHttpClient
    private val writeRetrofit: Retrofit
    private val readRetrofit: Retrofit

    init {
        validateTransportUrl(origin, allowLoopbackCleartext)
        require(origin.encodedPath == "/" && origin.query == null && origin.fragment == null) {
            "API URL must be an origin"
        }
        require(Regex("\\d+\\.\\d+\\.\\d+").matches(version)) {
            "Client version must be stable x.y.z"
        }
        http =
            httpClient(callTimeout)
                .addInterceptor { chain ->
                    val request = chain.request()
                    check(
                        request.url.scheme == origin.scheme &&
                            request.url.host == origin.host &&
                            request.url.port == origin.port,
                    ) {
                        "API request escaped its origin"
                    }
                    chain.proceed(
                        request
                            .newBuilder()
                            .header(ApiHeaders.TYPE_HEADER, ApiHeaders.CLIENT_TYPE)
                            .header(ApiHeaders.VERSION_HEADER, version)
                            .header(ApiHeaders.SESSION_HEADER, sessionId)
                            .header(ApiHeaders.REQUEST_HEADER, UUID.randomUUID().toString())
                            .apply {
                                if (
                                    request.method == "POST" &&
                                        request.url.encodedPath == ApiHeaders.CHAT_EVENTS_PATH &&
                                        isTestLab()
                                ) {
                                    header(ApiHeaders.FIREBASE_TEST_LAB_HEADER, "true")
                                }
                                if (request.header("Accept") == null) {
                                    header("Accept", "application/json")
                                }
                            }
                            .build(),
                    )
                }
                .build()
        readHttp = http.forCanonicalReads(readTimeout)
        writeRetrofit =
            Retrofit.Builder()
                .baseUrl(origin)
                .client(http)
                .addConverterFactory(StreamingJsonConverterFactory(OkouJson))
                .addConverterFactory(OkouJson.asConverterFactory("application/json".toMediaType()))
                .build()
        readRetrofit = writeRetrofit.newBuilder().client(readHttp).build()
    }

    fun <S : Any> createService(service: Class<S>): Service<S> =
        Service(readRetrofit.create(service), writeRetrofit.create(service))

    inline fun <reified S : Any> createService(): Service<S> = createService(S::class.java)

    suspend fun reverify(required: suspend () -> Boolean) = tokens.reverify(required)

    suspend fun <S : Any, T> read(
        service: Service<S>,
        request: suspend S.(String) -> Response<T>,
    ): T =
        send(200, renewOnUnauthorized = true) { service.reads.request(it) }.body()
            ?: throw ApiFailure.IncompatibleResponse()

    suspend fun <S : Any, T> readPublic(
        service: Service<S>,
        request: suspend S.() -> Response<T>,
    ): T =
        withContext(dispatcher) {
            checkAccess()
            val response =
                try {
                    service.reads.request()
                } catch (_: SerializationException) {
                    throw ApiFailure.IncompatibleResponse()
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    error.httpRejection()?.let { reject(it) }
                    throw ApiFailure.Network(error)
                }
            currentCoroutineContext().ensureActive()
            checkAccess()
            if (response.code() != 200) throw ApiFailure.IncompatibleResponse()
            response.body() ?: throw ApiFailure.IncompatibleResponse()
        }

    suspend fun <S : Any, T> write(
        service: Service<S>,
        success: Int = 200,
        request: suspend S.(String) -> Response<T>,
    ): T =
        send(success, renewOnUnauthorized = false) { service.writes.request(it) }.body()
            ?: throw ApiFailure.IncompatibleResponse()

    suspend fun <S : Any> writeNoContent(
        service: Service<S>,
        request: suspend S.(String) -> Response<Unit>,
    ) {
        send(204, renewOnUnauthorized = false) { service.writes.request(it) }
    }

    suspend fun <S : Any, T> sendWrite(
        service: Service<S>,
        success: Int,
        renewOnUnauthorized: Boolean,
        request: suspend S.(String) -> Response<T>,
    ): Response<T> =
        send(
            success = success,
            renewOnUnauthorized = renewOnUnauthorized,
        ) {
            service.writes.request(it)
        }

    suspend fun <T> executeRead(request: Request, read: (okhttp3.Response) -> T): T =
        readHttp.newCall(request).awaitResponse(read)

    private fun checkAccess() {
        check(!closed.get()) { "API owner has closed" }
        required.value?.let { throw ApiFailure.UpdateRequired(it) }
    }

    private suspend fun <T> send(
        success: Int,
        renewOnUnauthorized: Boolean,
        request: suspend (String) -> Response<T>,
    ): Response<T> =
        withContext(dispatcher) {
            checkAccess()
            val token =
                tokens.token()?.takeIf { it.isNotBlank() } ?: throw ApiFailure.Unauthenticated()
            currentCoroutineContext().ensureActive()
            checkAccess()
            val response =
                try {
                    requestWithToken(token, request)
                } catch (error: ApiFailure.Http) {
                    val canRenew = renewOnUnauthorized || error.sessionTokenExpired
                    if (!canRenew || error.status != 401) throw error
                    checkAccess()
                    val replacement =
                        try {
                            tokens.renew(token)
                        } catch (_: ApiFailure.Unauthenticated) {
                            // A rejected credential alone does not establish membership loss.
                            throw error
                        }
                    if (replacement.isNullOrBlank() || replacement == token) throw error
                    currentCoroutineContext().ensureActive()
                    checkAccess()
                    requestWithToken(replacement, request)
                }
            currentCoroutineContext().ensureActive()
            checkAccess()
            if (response.code() != success) throw ApiFailure.IncompatibleResponse()
            response
        }

    private suspend fun <T> requestWithToken(
        token: String,
        request: suspend (String) -> Response<T>,
    ): Response<T> =
        try {
            request("Bearer $token")
        } catch (_: SerializationException) {
            // Serializer diagnostics can contain response values or input snippets.
            throw ApiFailure.IncompatibleResponse()
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            error.httpRejection()?.let { reject(it) }
            throw ApiFailure.Network(error)
        }

    private fun reject(error: HttpRejection): Nothing {
        if (error.status == 426) {
            val minimum = parseUpgradeRequiredMinimum(error.envelope)
            required.compareAndSet(null, RequiredUpdate(minimum))
            // In-flight responses can report a stronger floor during an API rollout.
            onUpdateRequired(RequiredUpdate(minimum))
            throw ApiFailure.UpdateRequired(checkNotNull(required.value))
        }
        val parsed = parseHttpError(error.envelope)
        throw ApiFailure.Http(
            error.status,
            parsed?.first,
            parsed?.second,
            retryAfter(error.retryAfter),
            error.sessionTokenExpired,
        )
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) http.closeTransport()
    }

    /** Wait for callbacks before shutting down the server. Call off the UI and OkHttp threads. */
    fun closeAndAwaitTermination(timeout: Duration) {
        close()
        val executor = http.dispatcher.executorService
        check(executor.awaitTermination(timeout.inWholeNanoseconds, TimeUnit.NANOSECONDS)) {
            "HTTP dispatcher did not terminate within $timeout"
        }
        // A finishing call can return its connection after the asynchronous eviction in close().
        http.connectionPool.evictAll()
    }

    private fun parseHttpError(value: String?): Pair<String, String>? {
        val root = parseJsonObject(value) ?: return null
        val error = root["error"] as? JsonObject ?: return null
        val code = error.stringField("code") ?: return null
        val message = error.stringField("message") ?: return null
        return code to message
    }

    private fun parseUpgradeRequiredMinimum(value: String?): String? {
        val root = parseJsonObject(value) ?: return null
        val error = root["error"] as? JsonObject ?: return null
        val code = error.stringField("code") ?: return null
        if (code != ANDROID_UPDATE_REQUIRED_CODE) return null
        if (error.stringField("message") == null) return null
        return root.stringField("minimumSupportedVersion")?.takeIf(::isAndroidVersion)
    }

    private fun parseJsonObject(value: String?): JsonObject? {
        if (value == null) return null
        return try {
            OkouJson.parseToJsonElement(value) as? JsonObject
        } catch (_: SerializationException) {
            null
        }
    }

    private fun JsonObject.stringField(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    companion object {
        private const val ANDROID_UPDATE_REQUIRED_CODE = "ANDROID_UPDATE_REQUIRED"
    }
}

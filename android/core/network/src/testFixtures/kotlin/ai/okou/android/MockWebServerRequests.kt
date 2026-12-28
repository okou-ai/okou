package ai.okou.android

import ai.okou.android.api.*
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*

fun MockWebServer.requireRequest(): RecordedRequest =
    checkNotNull(takeRequest(5, TimeUnit.SECONDS)) {
        "Expected another HTTP request within 5 seconds (received $requestCount in total)"
    }

fun MockWebServer.requireRequest(method: String, path: String): RecordedRequest {
    val request = requireRequest()
    if (request.method != method || request.path != path)
        throw AssertionError("Expected $method $path, got ${request.method} ${request.path}")
    return request
}

fun MockWebServer.enqueueBody(vararg bodies: String) = bodies.forEach {
    enqueue(MockResponse().setBody(it))
}

fun MockWebServer.enqueueJson(vararg bodies: String) = bodies.forEach {
    enqueue(it.toJsonResponse())
}

fun String.toJsonResponse(status: Int = 200): MockResponse =
    MockResponse()
        .setResponseCode(status)
        .setHeader("Content-Type", "application/json")
        .setBody(this)

fun errorResponse(code: String, message: String, status: Int): MockResponse =
    """{"error":{"code":"$code","message":"$message"}}""".toJsonResponse(status)

fun MockWebServer.testApiTransport(
    version: String = "0.1.0",
    tokens: WorkspaceTokenProvider = WorkspaceTokenProvider { "token" },
) = ApiTransport(url("/"), tokens, version, allowLoopbackCleartext = true)

inline fun <T> withMockApiTransport(
    tokens: WorkspaceTokenProvider = WorkspaceTokenProvider { "token" },
    version: String = "0.1.0",
    dispatcher: Dispatcher? = null,
    block: (MockWebServer, ApiTransport) -> T,
): T =
    MockWebServer().use { server ->
        if (dispatcher != null) server.dispatcher = dispatcher
        server.start()
        server.testApiTransport(version, tokens).use { transport -> block(server, transport) }
    }

fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

fun RecordedRequest.jsonBody(): JsonObject =
    Json.parseToJsonElement(body.clone().readUtf8()).jsonObject

open class MockApiCommands {
    @Volatile var commandResponse: (RecordedRequest) -> MockResponse? = { null }

    fun interceptCommand(handler: (RecordedRequest) -> MockResponse?) {
        val previous = commandResponse
        commandResponse = { request -> handler(request) ?: previous(request) }
    }

    fun interceptCommandPath(
        path: String,
        method: String? = null,
        handler: (RecordedRequest) -> MockResponse?,
    ) = interceptCommand { request ->
        if (request.requestUrl?.encodedPath == path && (method == null || request.method == method))
            handler(request)
        else null
    }
}

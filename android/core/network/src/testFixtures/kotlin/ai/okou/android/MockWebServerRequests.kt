package ai.okou.android

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

fun MockWebServer.requireRequest(): RecordedRequest =
    checkNotNull(takeRequest(5, TimeUnit.SECONDS)) {
        "Expected another HTTP request within 5 seconds (received $requestCount in total)"
    }

fun MockWebServer.requireRequest(method: String, path: String): RecordedRequest {
    val request = requireRequest()
    if (request.method != method || request.path != path) {
        throw AssertionError("Expected $method $path, got ${request.method} ${request.path}")
    }
    return request
}

fun MockWebServer.enqueueBody(vararg bodies: String) = bodies.forEach {
    enqueue(MockResponse().setBody(it))
}

fun MockWebServer.enqueueJson(vararg bodies: String) = bodies.forEach {
    enqueue(jsonResponse(it))
}

fun jsonResponse(body: String): MockResponse =
    MockResponse().setHeader("Content-Type", "application/json").setBody(body)

fun errorResponse(code: String, message: String, status: Int): MockResponse =
    jsonResponse("""{"error":{"code":"$code","message":"$message"}}""").setResponseCode(status)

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

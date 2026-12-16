package ai.okou.android

import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

fun MockWebServer.requireRequest(): RecordedRequest =
    checkNotNull(takeRequest(5, TimeUnit.SECONDS)) {
        "Expected another HTTP request within 5 seconds (received $requestCount in total)"
    }

fun jsonResponse(body: String): MockResponse =
    MockResponse().setHeader("Content-Type", "application/json").setBody(body)

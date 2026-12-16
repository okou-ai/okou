package ai.okou.android.api

import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

internal fun MockWebServer.requireRequest(): RecordedRequest =
    checkNotNull(takeRequest(5, TimeUnit.SECONDS)) {
        "Expected another HTTP request within 5 seconds (received $requestCount in total)"
    }

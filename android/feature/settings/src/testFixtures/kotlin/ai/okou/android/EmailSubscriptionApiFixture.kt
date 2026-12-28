package ai.okou.android

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*

class EmailSubscriptionApiFixture {
    @Volatile private var subscribed = false
    @Volatile var delivery = "available"
    @Volatile var statusAfterWrite = 200
    val reads = AtomicInteger()
    val writes = CopyOnWriteArrayList<Boolean>()

    fun respond(request: RecordedRequest): MockResponse? {
        if (request.requestUrl?.encodedPath != "/api/preferences/email-subscription") return null
        check(request.getHeader("Authorization") == "Bearer fixture-token")
        return when (request.method) {
            "GET" -> {
                reads.incrementAndGet()
                val address = if (delivery == "no-email") "null" else "\"$emailAddress\""
                """{"subscribed":$subscribed,"email":$address,"deliveryStatus":"$delivery"}"""
                    .toJsonResponse()
            }
            "PUT" -> {
                val value = request.jsonBody().getValue("subscribed").jsonPrimitive.boolean
                writes += value
                subscribed = value
                val status = statusAfterWrite
                if (status == 200) """{"subscribed":$value}""".toJsonResponse()
                else errorResponse("UNAVAILABLE", "Unavailable", status)
            }
            else -> error("Unexpected email subscription method: ${request.method}")
        }
    }

    companion object {
        const val emailAddress = "hello@example.com"
    }
}

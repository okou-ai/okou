package ai.okou.android

import ai.okou.android.settings.ProactiveSetting
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.assertEquals

class ProactiveSettingsApiFixture {
    @Volatile var suggestionsEligible = true
    @Volatile var morningEnabled = false
    @Volatile var morningNeedsTimezone = false
    @Volatile var suggestionsEnabled = false
    @Volatile var suggestionsNeedsTimezone = false
    @Volatile var cardsEnabled = false
    @Volatile var whatsNew = true
    @Volatile var offers = true
    @Volatile var systemUpdates = true
    @Volatile var readStatus = 200
    @Volatile var sourcesReadStatus = 200
    @Volatile var morningWriteStatus = 200
    @Volatile var suggestionsWriteStatus = 200
    @Volatile var sourceWriteStatus = 200
    @Volatile var commitBeforeError = false
    @Volatile var scheduleError = false
    @Volatile var sourcesReadOverride: () -> MockResponse? = { null }
    @Volatile var suggestionsReadOverride: () -> MockResponse? = { null }
    @Volatile var beforeMorningRead: () -> Unit = {}
    @Volatile var beforeMorningWrite: () -> Unit = {}
    @Volatile var beforeSuggestionsReadResponse: () -> Unit = {}
    @Volatile var beforeSourcesReadResponse: () -> Unit = {}
    @Volatile var beforeSourceWriteResponse: (ProactiveSetting) -> Unit = {}
    val reads = CopyOnWriteArrayList<String>()
    val writes = CopyOnWriteArrayList<Pair<ProactiveSetting, Boolean>>()

    fun respond(request: RecordedRequest): MockResponse? {
        return when (request.requestUrl?.encodedPath) {
            "/api/preferences/morning-brief" -> {
                if (request.method == "PUT") {
                    val choice = request.enabled()
                    writes += ProactiveSetting.MorningBrief to choice
                    beforeMorningWrite()
                    if (morningWriteStatus == 200 || commitBeforeError) morningEnabled = choice
                    morning(morningWriteStatus)
                } else {
                    verifyRead(request, "morning-brief")
                    val response = morning(readStatus)
                    beforeMorningRead()
                    response
                }
            }
            "/api/preferences/proactive-suggestions" -> {
                verifyRead(request, "suggestions")
                suggestionsReadOverride()?.let {
                    return it
                }
                val response = suggestions(if (suggestionsEligible) readStatus else 403)
                beforeSuggestionsReadResponse()
                response
            }
            "/api/feed/sources" ->
                if (request.method == "PATCH") writeSource(request)
                else {
                    verifyRead(request, "feed-sources")
                    sourcesReadOverride()?.let {
                        return it
                    }
                    val response = sources(sourcesReadStatus)
                    beforeSourcesReadResponse()
                    response
                }
            "/api/preferences/proactive-suggestions/with-feed" -> {
                assertEquals("PUT", request.method)
                val choice = request.enabled()
                writes += ProactiveSetting.Suggestions to choice
                if (suggestionsWriteStatus == 200 || commitBeforeError) {
                    suggestionsEnabled = choice
                    cardsEnabled = choice
                }
                suggestions(suggestionsWriteStatus)
            }
            else -> null
        }
    }

    private fun RecordedRequest.jsonBody() =
        Json.parseToJsonElement(body.clone().readUtf8()).jsonObject

    private fun writeSource(request: RecordedRequest): MockResponse {
        assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
        val (key, value) = request.jsonBody().entries.single()
        val enabled = value.jsonPrimitive.boolean
        val (setting, save) =
            when (key) {
                "whatsNew" -> ProactiveSetting.WhatsNew to { whatsNew = enabled }
                "offers" -> ProactiveSetting.Offers to { offers = enabled }
                "systemUpdates" -> ProactiveSetting.SystemUpdates to { systemUpdates = enabled }
                else -> error("Unexpected source patch: $key")
            }
        writes += setting to enabled
        val code = sourceWriteStatus
        if (code == 200 || commitBeforeError) save()
        val response = sources(code)
        beforeSourceWriteResponse(setting)
        return response
    }

    private fun sources(code: Int): MockResponse =
        if (code == 200)
            """{"suggestions":$cardsEnabled,"whatsNew":$whatsNew,"offers":$offers,"systemUpdates":$systemUpdates}"""
                .toJsonResponse()
        else
            errorResponse("FIXTURE", "Unavailable", code).apply {
                if (code == 429) setHeader("Retry-After", "0")
            }

    private fun verifyRead(request: RecordedRequest, resource: String) {
        assertEquals("GET", request.method)
        assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
        reads += resource
    }

    private fun RecordedRequest.enabled(): Boolean {
        assertEquals("Bearer fixture-token", getHeader("Authorization"))
        val body = jsonBody()
        assertEquals(setOf("enabled"), body.keys)
        return body.getValue("enabled").jsonPrimitive.boolean
    }

    private fun morning(code: Int): MockResponse =
        if (code == 409)
            errorResponse(
                "MORNING_BRIEF_STATE_CONFLICT",
                "Morning Brief changed concurrently",
                code,
            )
        else preference(code, morningEnabled, morningNeedsTimezone, scheduleError)

    private fun suggestions(code: Int): MockResponse =
        preference(code, suggestionsEnabled, suggestionsNeedsTimezone)

    private fun preference(
        code: Int,
        enabled: Boolean,
        needsTimezone: Boolean = false,
        scheduleError: Boolean = false,
    ): MockResponse {
        if (code != 200) return errorResponse("FIXTURE", "Unavailable", code)
        val status =
            when {
                !enabled -> "paused"
                scheduleError -> "error"
                needsTimezone -> "preparing"
                else -> "enabled"
            }
        val reason = if (needsTimezone) "\"missing-timezone\"" else "null"
        val body = """{"enabled":$enabled,"status":"$status","unavailableReason":$reason}"""
        return body.toJsonResponse()
    }
}

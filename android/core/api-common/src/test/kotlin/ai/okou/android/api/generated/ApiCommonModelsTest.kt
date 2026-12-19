package ai.okou.android.api.generated

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class ApiCommonModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

    @Test
    fun canonicalPrimitivesAndSessionOutputDeltaRoundTripOnWire() {
        assertEquals("true", json.encodeToString(CanonicalTrue))
        assertEquals(CanonicalTrue, json.decodeFromString<CanonicalTrue>("true"))
        assertEquals("0", json.encodeToString(CanonicalZero))
        assertEquals("1", json.encodeToString(CanonicalInteger1))
        assertEquals("[]", json.encodeToString(CanonicalEmptyArray))

        val delta =
            SessionOutputDelta(
                threadId = "11111111-1111-4111-8111-111111111111",
                runId = "99999999-9999-4999-8999-999999999999",
                eventId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
                runEventId = "message",
                createdAt = "2026-11-16T00:00:00Z",
                chunkIndex = 0L,
                delta = "hello",
            )
        assertEquals(delta, json.decodeFromString<SessionOutputDelta>(json.encodeToString(delta)))
    }
}

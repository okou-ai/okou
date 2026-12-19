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
    fun canonicalPrimitivesAndEnvelopesRoundTripOnWire() {
        assertEquals("true", json.encodeToString(CanonicalTrue))
        assertEquals(CanonicalTrue, json.decodeFromString<CanonicalTrue>("true"))
        assertEquals("0", json.encodeToString(CanonicalZero))
        assertEquals("1", json.encodeToString(CanonicalInteger1))
        assertEquals("[]", json.encodeToString(CanonicalEmptyArray))

        val error = ApiError(ApiErrorError(message = "Try again", code = "RETRY"))
        assertEquals(error, json.decodeFromString<ApiError>(json.encodeToString(error)))

        val upgrade =
            AndroidUpgradeRequired(
                error =
                    AndroidUpgradeRequiredError(
                        code = AndroidUpgradeRequiredErrorCode.ANDROID_UPDATE_REQUIRED,
                        message = "Update required",
                    ),
                minimumSupportedVersion = "1.2.3",
            )
        assertEquals(
            upgrade,
            json.decodeFromString<AndroidUpgradeRequired>(json.encodeToString(upgrade)),
        )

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
        assertEquals("Android", ApiHeaders.CLIENT_TYPE)
    }
}

package ai.okou.android.api.generated.push

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PushApiModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

    @Test
    fun pushRegistrationAndReconcileContractsRoundTripOnWire() {
        val register =
            RegisterAndroidPushRequest(
                installationId = "install-1",
                revision = 3L,
                fcmToken = "fcm-token-1",
                applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID,
            )
        val encoded = json.encodeToString(register)
        assertTrue(encoded.contains(""""applicationId":"ai.okou.android""""))
        assertEquals(register, json.decodeFromString<RegisterAndroidPushRequest>(encoded))

        val unregister = UnregisterAndroidPushRequest(installationId = "install-1", revision = 4L)
        assertEquals(
            unregister,
            json.decodeFromString<UnregisterAndroidPushRequest>(json.encodeToString(unregister)),
        )

        val response = ReconcileAndroidNotificationsResponse(listOf("notif-1", "notif-2"))
        assertEquals(
            response,
            json.decodeFromString<ReconcileAndroidNotificationsResponse>(
                json.encodeToString(response),
            ),
        )
    }
}

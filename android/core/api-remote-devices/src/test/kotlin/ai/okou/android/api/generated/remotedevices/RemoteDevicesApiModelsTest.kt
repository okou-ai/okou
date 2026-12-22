package ai.okou.android.api.generated.remotedevices

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteDevicesApiModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

    @Test
    fun remoteDeviceDirectoryDecodesPolymorphicSharingVariants() {
        val payload =
            """
            {
              "devices": [
                {
                  "id": "dev-owned",
                  "displayName": "Build Mini",
                  "accessAllowed": false,
                  "accessExpiresAt": null,
                  "connections": [],
                  "sharing": {"scope": "members", "userIds": ["user-2", "user-3"]}
                },
                {
                  "id": "dev-shared",
                  "displayName": "Team Mac",
                  "accessAllowed": true,
                  "accessExpiresAt": null,
                  "connections": [],
                  "sharing": {"scope": "organization"}
                }
              ]
            }
            """
                .trimIndent()
        val decoded = json.decodeFromString<RemoteDeviceDirectory>(payload)
        assertEquals(2, decoded.devices.size)
        assertEquals(
            RemoteDeviceDirectoryDevicesItemSharingVariant3(
                RemoteDeviceDirectoryDevicesItemSharingVariant3Scope.MEMBERS,
                listOf("user-2", "user-3"),
            ),
            decoded.devices[0].sharing,
        )
        assertTrue(decoded.devices[1].sharing is RemoteDeviceDirectoryDevicesItemSharingVariant2)
    }

    @Test
    fun setRemoteDeviceSharingRequestSerializesPolymorphicVariants() {
        val privateShare: SetRemoteDeviceSharingRequest =
            SetRemoteDeviceSharingRequestVariant1(
                SetRemoteDeviceSharingRequestVariant1Scope.PRIVATE,
            )
        val orgShare: SetRemoteDeviceSharingRequest =
            SetRemoteDeviceSharingRequestVariant2(
                SetRemoteDeviceSharingRequestVariant2Scope.ORGANIZATION,
            )
        val membersShare: SetRemoteDeviceSharingRequest =
            SetRemoteDeviceSharingRequestVariant3(
                SetRemoteDeviceSharingRequestVariant3Scope.MEMBERS,
                listOf("u-1"),
            )
        assertEquals("""{"scope":"private"}""", json.encodeToString(privateShare))
        assertEquals("""{"scope":"organization"}""", json.encodeToString(orgShare))
        assertEquals("""{"scope":"members","userIds":["u-1"]}""", json.encodeToString(membersShare))
    }
}

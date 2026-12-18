package ai.okou.android.api.generated.remotedevices

import ai.okou.android.api.generated.CanonicalTrue
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteDevicesApiModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

    @Test
    fun remoteDeviceDirectoryDecodesSharedCanonicalTrueMarkers() {
        val payload =
            """
            {
              "devices": [
                {
                  "id": "dev-1",
                  "displayName": "Mac Studio",
                  "accessAllowed": true,
                  "accessExpiresAt": "2026-12-18T12:00:00Z",
                  "connections": [],
                  "managed": true,
                  "ownerAccess": true,
                  "supportsResources": true,
                  "desktopUpdateRequired": true,
                  "unifiedAccess": true,
                  "services": [
                    {
                      "service": "exec",
                      "action": "allow",
                      "expiresAt": "2026-12-18T12:00:00Z"
                    }
                  ],
                  "resourcePolicy": {
                    "action": "ask",
                    "expiresAt": null
                  }
                }
              ]
            }
            """
                .trimIndent()
        val decoded = json.decodeFromString<RemoteDeviceDirectory>(payload)
        val device = decoded.devices.single()
        assertEquals("dev-1", device.id)
        assertEquals(true, device.ownerAccess)
        assertEquals(true, device.supportsResources)
        assertEquals(CanonicalTrue, device.managed)
        assertEquals(CanonicalTrue, device.desktopUpdateRequired)
        assertEquals(
            RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
            device.services?.single()?.service,
        )
        assertEquals(
            RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK,
            device.resourcePolicy?.action,
        )
    }
}

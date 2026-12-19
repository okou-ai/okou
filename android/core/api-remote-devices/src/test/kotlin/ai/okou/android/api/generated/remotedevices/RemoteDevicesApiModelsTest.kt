package ai.okou.android.api.generated.remotedevices

import ai.okou.android.api.generated.CanonicalTrue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun remoteDeviceDirectoryDecodesSharingSoftwareDurationsAndConnections() {
        val payload =
            """
            {
              "devices": [
                {
                  "id": "dev-owned",
                  "displayName": "Build Mini",
                  "accessAllowed": false,
                  "accessExpiresAt": null,
                  "connections": [
                    {
                      "id": "host-1",
                      "kind": "desktop",
                      "displayName": "Build Mini Desktop",
                      "lastSeenAt": "2026-12-18T11:30:00Z",
                      "supportsTerminal": true,
                      "supportsRemoteDesktop": true,
                      "sshDependencyIds": []
                    }
                  ],
                  "accessDurations": ["1h", "24h"],
                  "sharing": {"scope": "members", "userIds": ["user-2", "user-3"]},
                  "sharedWithMe": false,
                  "batchAccess": true,
                  "serviceSessions": true,
                  "software": {
                    "product": "desktop",
                    "version": "1.2.3",
                    "supportsRemoteUpdate": true
                  }
                },
                {
                  "id": "dev-shared",
                  "displayName": "Team Mac",
                  "accessAllowed": true,
                  "accessExpiresAt": null,
                  "connections": [],
                  "sharing": {"scope": "organization"},
                  "sharedWithMe": true
                }
              ]
            }
            """
                .trimIndent()
        val decoded = json.decodeFromString<RemoteDeviceDirectory>(payload)
        assertEquals(2, decoded.devices.size)
        val owned = decoded.devices[0]
        assertEquals(listOf("1h", "24h"), owned.accessDurations)
        assertEquals(
            RemoteDeviceDirectoryDevicesItemSharingVariant3(
                RemoteDeviceDirectoryDevicesItemSharingVariant3Scope.MEMBERS,
                listOf("user-2", "user-3"),
            ),
            owned.sharing,
        )
        assertEquals(true, owned.batchAccess)
        assertEquals(
            RemoteDeviceDirectoryDevicesItemSoftwareProduct.DESKTOP,
            owned.software?.product,
        )
        assertEquals("1.2.3", owned.software?.version)
        assertEquals(true, owned.software?.supportsRemoteUpdate)
        assertEquals(true, owned.connections.single().supportsTerminal)

        val shared = decoded.devices[1]
        assertEquals(true, shared.sharedWithMe)
        assertTrue(shared.sharing is RemoteDeviceDirectoryDevicesItemSharingVariant2)
    }

    @Test
    fun remoteDeviceReleasesAndComputerUseHostStatusDecode() {
        val releases =
            json.decodeFromString<RemoteDeviceReleases>("""{"desktop":"1.4.0","node":null}""")
        assertEquals("1.4.0", releases.desktop)
        assertNull(releases.node)

        val host =
            json.decodeFromString<ComputerUseHostStatus>(
                """
                {
                  "id": "host-1",
                  "displayName": "Mac Studio",
                  "appVersion": "1.4.0",
                  "osVersion": "15.2",
                  "status": "online",
                  "lastSeenAt": "2026-12-18T12:00:00Z"
                }
                """
                    .trimIndent(),
            )
        assertEquals("host-1", host.id)
        assertEquals(ComputerUseHostStatusStatus.ONLINE, host.status)
        assertEquals("2026-12-18T12:00:00Z", host.lastSeenAt)
    }

    @Test
    fun mutationRequestsSerializeExpectedWireShapes() {
        val update = json.encodeToString(UpdateRemoteDeviceRequest(currentVersion = "1.2.0"))
        assertEquals("""{"currentVersion":"1.2.0"}""", update)

        val rename = json.encodeToString(RenameRemoteDeviceRequest(displayName = "Studio"))
        assertEquals("""{"displayName":"Studio"}""", rename)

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

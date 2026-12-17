package ai.okou.android.api

import ai.okou.android.api.generated.RemoteDevice
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicy
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicyAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItem
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemService
import ai.okou.android.requireRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteDeviceApprovalApiTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val legacyDeviceId = "22222222-2222-4222-8222-222222222222"

    @Test
    fun declinedReverificationStopsApprovalAfterCheckingPolicy() = runTest {
        val tokens =
            object : WorkspaceTokenProvider {
                override suspend fun token(): String = "test-session"

                override suspend fun reverify(required: suspend () -> Boolean) {
                    check(required())
                    throw IllegalArgumentException("cancelled")
                }
            }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"enabled":true,"required":true}"""))
            ApiClient(server.url("/"), tokens, version = "0.1.0", allowLoopbackCleartext = true)
                .use { api ->
                    val result = runCatching { api.approveRemoteConnection(threadId, deviceId) }
                    assertEquals("cancelled", result.exceptionOrNull()?.message)
                    assertEquals(1, server.requestCount)
                    assertEquals("/api/org/reverification", server.requireRequest().path)
                }
        }
    }

    @Test
    fun remoteDeviceDirectoryDecodesDevicesWithAndWithoutServices() = runTest {
        MockWebServer().use { server ->
            val expiry = "2026-12-13T12:00:00.000Z"
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "devices": [
                            {
                              "id": "$deviceId",
                              "displayName": "Build Mac",
                              "accessAllowed": true,
                              "accessExpiresAt": null,
                              "connections": [
                                {
                                  "id": "$deviceId",
                                  "kind": "desktop",
                                  "displayName": "Build Mac",
                                  "lastSeenAt": "$expiry",
                                  "supportsRemoteDesktop": true,
                                  "sshDependencyIds": []
                                }
                              ],
                              "ownerAccess": true,
                              "supportsResources": true,
                              "unifiedAccess": true,
                              "services": [
                                {"service": "exec", "action": "allow", "expiresAt": "$expiry"},
                                {"service": "fs", "action": "ask", "expiresAt": null},
                                {"service": "forward", "action": "deny", "expiresAt": null},
                                {"service": "desktop", "action": "ask", "expiresAt": null}
                              ],
                              "resourcePolicy": {"action": "ask", "expiresAt": null}
                            },
                            {
                              "id": "$legacyDeviceId",
                              "displayName": "Office Mac",
                              "accessAllowed": false,
                              "accessExpiresAt": null,
                              "connections": [
                                {
                                  "id": "$legacyDeviceId",
                                  "kind": "desktop",
                                  "displayName": "Office Mac",
                                  "lastSeenAt": null,
                                  "sshDependencyIds": []
                                }
                              ]
                            }
                          ]
                        }
                        """
                            .trimIndent(),
                    ),
            )
            ApiClient(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    val directory = api.remoteDeviceDirectory()
                    assertEquals(2, directory.devices.size)
                    val desktop = directory.devices[0]
                    assertEquals(deviceId, desktop.id)
                    assertEquals(
                        listOf(
                            RemoteDeviceDirectoryDevicesItemServicesItem(
                                RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                                RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                                expiry,
                            ),
                            RemoteDeviceDirectoryDevicesItemServicesItem(
                                RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                                RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                                null,
                            ),
                            RemoteDeviceDirectoryDevicesItemServicesItem(
                                RemoteDeviceDirectoryDevicesItemServicesItemService.FORWARD,
                                RemoteDeviceDirectoryDevicesItemServicesItemAction.DENY,
                                null,
                            ),
                            RemoteDeviceDirectoryDevicesItemServicesItem(
                                RemoteDeviceDirectoryDevicesItemServicesItemService.DESKTOP,
                                RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                                null,
                            ),
                        ),
                        desktop.services,
                    )
                    assertEquals(true, desktop.ownerAccess)
                    assertEquals(true, desktop.supportsResources)
                    assertEquals(true, desktop.unifiedAccess)
                    assertEquals(
                        RemoteDeviceDirectoryDevicesItemResourcePolicy(
                            RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK,
                            null,
                        ),
                        desktop.resourcePolicy,
                    )
                    val legacyDevice = directory.devices[1]
                    assertEquals(legacyDeviceId, legacyDevice.id)
                    assertNull(legacyDevice.unifiedAccess)
                    assertNull(legacyDevice.services)
                    assertNull(legacyDevice.resourcePolicy)
                }
            val recorded = server.requireRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/remote-devices/directory", recorded.path)
            assertEquals("Bearer test-token", recorded.getHeader("Authorization"))
        }
    }

    @Test
    fun approveRemoteConnectionPostsCanonicalConnectionApprovalRoute() = runTest {
        MockWebServer().use { server ->
            val expiry = "2026-12-13T12:00:00.000Z"
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """{"id":"$deviceId","displayName":"Build Mac","accessAllowed":true,"accessExpiresAt":"$expiry"}""",
                    ),
            )
            ApiClient(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    val device = api.approveRemoteConnection(threadId, deviceId)
                    assertEquals(RemoteDevice(deviceId, "Build Mac", true, expiry), device)
                }
            val recorded = server.requireRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/chat-threads/$threadId/remote-connection-approval", recorded.path)
            assertEquals("Bearer test-token", recorded.getHeader("Authorization"))
            val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
            assertEquals(setOf("deviceId"), body.keys)
            assertEquals(deviceId, body.getValue("deviceId").jsonPrimitive.content)
        }
    }

    @Test
    fun approveRemoteDeviceServicePutsCanonicalApprovePayloadForEveryService() = runTest {
        val cases =
            listOf(
                RemoteDeviceAccessTarget.EXEC to "exec",
                RemoteDeviceAccessTarget.FS to "fs",
                RemoteDeviceAccessTarget.FORWARD to "forward",
                RemoteDeviceAccessTarget.DESKTOP to "desktop",
                RemoteDeviceAccessTarget.RESOURCES to "resources",
                RemoteDeviceAccessTarget.MAC to "mac",
            )
        MockWebServer().use { server ->
            repeat(cases.size) { server.enqueue(MockResponse().setResponseCode(204)) }
            ApiClient(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    for ((target, wireValue) in cases) {
                        api.approveRemoteDeviceService(deviceId, target, threadId)
                        val recorded = server.requireRequest()
                        assertEquals("PUT", recorded.method)
                        assertEquals("/api/remote-devices/$deviceId/service-access", recorded.path)
                        assertEquals("Bearer test-token", recorded.getHeader("Authorization"))
                        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
                        assertEquals(setOf("service", "action", "threadId"), body.keys)
                        assertEquals(wireValue, body.getValue("service").jsonPrimitive.content)
                        assertEquals("approve", body.getValue("action").jsonPrimitive.content)
                        assertEquals(threadId, body.getValue("threadId").jsonPrimitive.content)
                    }
                }
        }
    }
}

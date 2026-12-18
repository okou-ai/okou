package ai.okou.android.chat

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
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
    fun declinedReverificationStopsApprovalBeforeWriting() = runTest {
        var reverifyCalls = 0
        MockWebServer().use { server ->
            ApiTransport(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-session" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val service =
                        CanonicalRemoteDeviceActionService(transport) {
                            reverifyCalls++
                            throw IllegalArgumentException("cancelled")
                        }
                    val connectionResult = runCatching {
                        service.approveRemoteConnection(threadId, deviceId)
                    }
                    assertEquals("cancelled", connectionResult.exceptionOrNull()?.message)
                    val serviceResult = runCatching {
                        service.approveRemoteDeviceService(
                            deviceId,
                            RemoteDeviceAccessTarget.EXEC,
                            threadId,
                        )
                    }
                    assertEquals("cancelled", serviceResult.exceptionOrNull()?.message)
                    assertEquals(2, reverifyCalls)
                    assertEquals(0, server.requestCount)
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
            ApiTransport(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val api = CanonicalRemoteDeviceActionService(transport) {}
                    val directory = api.remoteDeviceDirectory()
                    assertEquals(2, directory.devices.size)
                    val desktop = directory.devices[0]
                    assertEquals(deviceId, desktop.id)
                    assertEquals(
                        listOf(
                            RemoteDeviceServicePolicy(
                                RemoteDevicePolicyService.EXEC,
                                RemoteDevicePolicyAction.ALLOW,
                                expiry,
                            ),
                            RemoteDeviceServicePolicy(
                                RemoteDevicePolicyService.FS,
                                RemoteDevicePolicyAction.ASK,
                                null,
                            ),
                            RemoteDeviceServicePolicy(
                                RemoteDevicePolicyService.FORWARD,
                                RemoteDevicePolicyAction.DENY,
                                null,
                            ),
                            RemoteDeviceServicePolicy(
                                RemoteDevicePolicyService.DESKTOP,
                                RemoteDevicePolicyAction.ASK,
                                null,
                            ),
                        ),
                        desktop.services,
                    )
                    assertEquals(true, desktop.unifiedAccess)
                    assertEquals(
                        RemoteDeviceResourcePolicy(RemoteDevicePolicyAction.ASK, null),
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
            ApiTransport(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val api = CanonicalRemoteDeviceActionService(transport) {}
                    val device = api.approveRemoteConnection(threadId, deviceId)
                    assertEquals(
                        ApprovedRemoteDevice(deviceId, "Build Mac", true, expiry),
                        device,
                    )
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
                RemoteDeviceAccessTarget.CONTROL to "control",
                RemoteDeviceAccessTarget.EXEC to "exec",
                RemoteDeviceAccessTarget.FS to "fs",
                RemoteDeviceAccessTarget.FORWARD to "forward",
                RemoteDeviceAccessTarget.DESKTOP to "desktop",
                RemoteDeviceAccessTarget.RESOURCES to "resources",
                RemoteDeviceAccessTarget.MAC to "mac",
            )
        MockWebServer().use { server ->
            repeat(cases.size) { server.enqueue(MockResponse().setResponseCode(204)) }
            ApiTransport(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val api = CanonicalRemoteDeviceActionService(transport) {}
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

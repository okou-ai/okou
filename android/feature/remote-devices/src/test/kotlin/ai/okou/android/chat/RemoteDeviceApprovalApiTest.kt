package ai.okou.android.chat

import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.requireRequest
import ai.okou.android.withMockApiTransport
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
    fun declinedReverificationStopsApprovalBeforeWriting() {
        var reverifyCalls = 0
        withApprovalService(
            token = "test-session",
            reverify = {
                reverifyCalls++
                throw IllegalArgumentException("cancelled")
            },
        ) { server, service ->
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

    @Test
    fun remoteDeviceDirectoryDecodesDevicesWithAndWithoutServices() {
        val expiry = "2026-12-13T12:00:00.000Z"
        val hostId = "33333333-3333-4333-8333-333333333333"
        withApprovalService(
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
                              "id": "$hostId",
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
                          "sharedWithMe": true,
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
        ) { server, api ->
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
            server.assertAuthorizedRequest("GET", "/api/remote-devices/directory")
            assertEquals(emptyList<String>(), legacyDevice.ownedDesktopHostIds)
            assertEquals(listOf(hostId), desktop.ownedDesktopHostIds)
            server.enqueue(
                MockResponse()
                    .setBody(
                        """{"id":"$hostId","displayName":"Build Mac","appVersion":"1.4.0","osVersion":"15.2","status":"offline","lastSeenAt":"$expiry"}""",
                    ),
            )
            assertEquals(
                RemoteDeviceHostLiveState.Offline,
                api.hostPresence(desktop.ownedDesktopHostIds.single()),
            )
            server.assertAuthorizedRequest("GET", "/api/computer-use/hosts/$hostId")
        }
    }

    @Test
    fun approveRemoteConnectionPostsCanonicalConnectionApprovalRoute() {
        val expiry = "2026-12-13T12:00:00.000Z"
        withApprovalService(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"id":"$deviceId","displayName":"Build Mac","accessAllowed":true,"accessExpiresAt":"$expiry"}""",
                ),
        ) { server, api ->
            val device = api.approveRemoteConnection(threadId, deviceId)
            assertEquals(ApprovedRemoteDevice(deviceId, "Build Mac", true, expiry), device)
            val recorded =
                server.assertAuthorizedRequest(
                    "POST",
                    "/api/chat-threads/$threadId/remote-connection-approval",
                )
            val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
            assertEquals(setOf("deviceId"), body.keys)
            assertEquals(deviceId, body.getValue("deviceId").jsonPrimitive.content)
        }
    }

    @Test
    fun approveRemoteDeviceServicePutsCanonicalApprovePayloadForEveryService() {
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
        withApprovalService(
            *Array(cases.size) { MockResponse().setResponseCode(204) },
        ) { server, api ->
            for ((target, wireValue) in cases) {
                api.approveRemoteDeviceService(deviceId, target, threadId)
                val recorded =
                    server.assertAuthorizedRequest(
                        "PUT",
                        "/api/remote-devices/$deviceId/service-access",
                    )
                val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
                assertEquals(setOf("service", "action", "threadId"), body.keys)
                assertEquals(wireValue, body.getValue("service").jsonPrimitive.content)
                assertEquals("approve", body.getValue("action").jsonPrimitive.content)
                assertEquals(threadId, body.getValue("threadId").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun approveRemoteDeviceServiceMapsEveryRemoteDeviceDurationForServiceAndBatch() {
        val batchRequest =
            RemoteDeviceRequest(
                threadId = threadId,
                deviceId = deviceId,
                actionId = "33333333-3333-4333-8333-333333333333",
                reason = "Build",
                callbackPrompt = "Resume",
                service = RemoteDeviceService.CONTROL,
                batch =
                    RemoteBatch(
                        encoded = "[]",
                        items =
                            listOf(
                                RemoteBatchItem(
                                    deviceId = deviceId,
                                    service = RemoteDeviceService.CONTROL,
                                    reason = "Build",
                                    operations = listOf(RemoteDeviceService.EXEC),
                                ),
                            ),
                    ),
            )
        val durations = RemoteDeviceDuration.entries
        withApprovalService(
            *Array(durations.size * 2) { MockResponse().setResponseCode(204) },
        ) { server, api ->
            for (duration in durations) {
                api.approveRemoteDeviceService(
                    deviceId = deviceId,
                    target = RemoteDeviceAccessTarget.EXEC,
                    threadId = threadId,
                    duration = duration,
                )
                val singleRecorded =
                    server.assertAuthorizedRequest(
                        "PUT",
                        "/api/remote-devices/$deviceId/service-access",
                    )
                val singleBody = Json.parseToJsonElement(singleRecorded.body.readUtf8()).jsonObject
                if (duration == RemoteDeviceDuration.HOUR_1) {
                    assertNull(singleBody["expiresIn"])
                } else {
                    assertEquals(
                        duration.wireValue,
                        singleBody.getValue("expiresIn").jsonPrimitive.content,
                    )
                }

                api.approveRemoteDeviceService(
                    deviceId = deviceId,
                    target = RemoteDeviceAccessTarget.CONTROL,
                    threadId = threadId,
                    duration = duration,
                    batch = batchRequest,
                )
                val batchRecorded =
                    server.assertAuthorizedRequest(
                        "POST",
                        "/api/remote-devices/batch-approval",
                    )
                val batchBody = Json.parseToJsonElement(batchRecorded.body.readUtf8()).jsonObject
                assertEquals(
                    duration.wireValue,
                    batchBody.getValue("expiresIn").jsonPrimitive.content,
                )
            }
        }
    }

    private fun withApprovalService(
        vararg responses: MockResponse,
        token: String = "test-token",
        reverify: suspend () -> Unit = {},
        block: suspend (MockWebServer, CanonicalRemoteDeviceActionService) -> Unit,
    ) = runTest {
        withMockApiTransport(tokens = { token }, version = "0.1.0") { server, transport ->
            responses.forEach(server::enqueue)
            block(server, CanonicalRemoteDeviceActionService(transport, reverify))
        }
    }

    private fun MockWebServer.assertAuthorizedRequest(
        method: String,
        path: String,
        token: String = "test-token",
    ) =
        requireRequest().also { recorded ->
            assertEquals(method, recorded.method)
            assertEquals(path, recorded.path)
            assertEquals("Bearer $token", recorded.getHeader("Authorization"))
        }
}

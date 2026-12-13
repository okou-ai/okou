package ai.okou.android.api

import ai.okou.android.api.generated.RemoteDevice
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemService
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteDeviceApprovalApiTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val deviceId = "11111111-1111-4111-8111-111111111111"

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
            ApiClient(server.url("/"), WorkspaceTokenProvider { "test-token" }, version = "0.1.0")
                .use { api ->
                    val device = api.approveRemoteConnection(threadId, deviceId)
                    assertEquals(RemoteDevice(deviceId, "Build Mac", true, expiry), device)
                }
            val recorded = server.takeRequest()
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
                RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC to "exec",
                RemoteDeviceDirectoryDevicesItemServicesItemService.FS to "fs",
                RemoteDeviceDirectoryDevicesItemServicesItemService.FORWARD to "forward",
                RemoteDeviceDirectoryDevicesItemServicesItemService.DESKTOP to "desktop",
            )
        MockWebServer().use { server ->
            repeat(cases.size) { server.enqueue(MockResponse().setResponseCode(204)) }
            ApiClient(server.url("/"), WorkspaceTokenProvider { "test-token" }, version = "0.1.0")
                .use { api ->
                    for ((service, wireValue) in cases) {
                        api.approveRemoteDeviceService(deviceId, service, threadId)
                        val recorded = server.takeRequest()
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

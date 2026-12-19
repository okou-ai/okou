package ai.okou.android.remotedevices

import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.chat.RemoteDeviceAccessTarget
import ai.okou.android.requireRequest
import ai.okou.android.state.ComputersDirectoryScope
import ai.okou.android.state.ComputersDirectoryState
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteDevicesServiceAndStateTest {
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val hostId = "22222222-2222-4222-8222-222222222222"

    @Test
    fun computersDirectoryStateTracksSelectionScopeAndReset() {
        val state = ComputersDirectoryState()
        assertNull(state.deviceId)
        assertEquals(ComputersDirectoryScope.All, state.scope)

        state.deviceId = deviceId
        state.scope = ComputersDirectoryScope.SharedWithMe
        assertEquals(deviceId, state.deviceId)
        assertEquals(ComputersDirectoryScope.SharedWithMe, state.scope)

        state.reset()
        assertNull(state.deviceId)
        assertEquals(ComputersDirectoryScope.All, state.scope)
    }

    @Test
    fun computersReturnRowPositionIndexesActiveChatsAndDeviceRows() {
        val owned = RemoteDeviceItem("dev-1", "Mac Studio", accessAllowed = true)
        val shared =
            RemoteDeviceItem("dev-2", "Shared Mac", accessAllowed = true, sharedWithMe = true)
        val sections = ComputersCatalogSections(mine = listOf(owned), shared = listOf(shared))
        val chats = listOf(ActiveCloudChat("chat-1", "Build"), ActiveCloudChat("chat-2", "Test"))

        // Cloud card (0), My active chats heading (1), chat-1 (2), chat-2 (3), scope hint (4),
        // My devices heading (5), dev-1 (6), Shared with me heading (7), dev-2 (8).
        assertEquals(
            RowPosition(activeCloudChatRowKey("chat-2"), 3),
            computersReturnRowPosition(
                sections = sections,
                showCloudCard = true,
                key = activeCloudChatRowKey("chat-2"),
                activeChats = chats,
                showEmptyActiveChats = false,
                showActiveChatsScopeHint = true,
            ),
        )
        assertEquals(
            RowPosition(computerRowKey("dev-1"), 6),
            computersReturnRowPosition(
                sections = sections,
                showCloudCard = true,
                key = computerRowKey("dev-1"),
                activeChats = chats,
                showEmptyActiveChats = false,
                showActiveChatsScopeHint = true,
            ),
        )
        assertEquals(
            RowPosition(computerRowKey("dev-2"), 8),
            computersReturnRowPosition(
                sections = sections,
                showCloudCard = true,
                key = computerRowKey("dev-2"),
                activeChats = chats,
                showEmptyActiveChats = false,
                showActiveChatsScopeHint = true,
            ),
        )
        // With empty active chats + no scope hint: cloud card (0), heading (1), empty (2),
        // My devices heading (3), dev-1 (4).
        assertEquals(
            RowPosition(computerRowKey("dev-1"), 4),
            computersReturnRowPosition(
                sections = sections,
                showCloudCard = true,
                key = computerRowKey("dev-1"),
                activeChats = emptyList(),
                showEmptyActiveChats = true,
                showActiveChatsScopeHint = false,
            ),
        )
    }

    @Test
    fun canonicalServiceReadsReleasesPresenceAndRunsMutations() = runTest {
        var reverifyCount = 0
        val resources =
            object : RemoteDeviceWorkspaceResources {
                override suspend fun orgMembers(): List<WorkspaceMemberSummary> = emptyList()

                override suspend fun cloudComputersUsage(): CloudComputersUsage =
                    CloudComputersUsage(limit = 3, active = 1, available = 2)
            }
        MockWebServer().use { server ->
            ApiTransport(
                    server.url("/"),
                    WorkspaceTokenProvider { "session-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val service =
                        CanonicalRemoteDeviceDirectoryService(
                            transport = transport,
                            reverify = { reverifyCount++ },
                            workspaceResources = resources,
                        )

                    server.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"desktop":"1.5.0","node":"0.9.1"}"""),
                    )
                    val releases = service.releases()
                    assertEquals("1.5.0", releases.desktop)
                    assertEquals("0.9.1", releases.node)
                    assertEquals("/api/remote-devices/releases", server.requireRequest().path)

                    server.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                """{"id":"$hostId","displayName":"Mac","appVersion":"1.4.0","osVersion":"15.2","status":"online","lastSeenAt":"2026-12-18T12:00:00Z"}""",
                            ),
                    )
                    val presence = service.hostPresence(hostId)
                    assertEquals(RemoteDeviceHostLiveState.Online, presence.state)
                    assertEquals("/api/computer-use/hosts/$hostId", server.requireRequest().path)

                    // Update accepts HTTP 202
                    server.enqueue(MockResponse().setResponseCode(202))
                    service.updateDevice(deviceId, "1.4.0")
                    val updateReq = server.requireRequest()
                    assertEquals("POST", updateReq.method)
                    assertEquals("/api/remote-devices/$deviceId/update", updateReq.path)
                    assertEquals(
                        "1.4.0",
                        Json.parseToJsonElement(updateReq.body.readUtf8())
                            .jsonObject["currentVersion"]
                            ?.jsonPrimitive
                            ?.content,
                    )

                    // Rename
                    server.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                """{"id":"$deviceId","displayName":"New Mac","accessAllowed":true,"accessExpiresAt":null}""",
                            ),
                    )
                    assertEquals("New Mac", service.renameDevice(deviceId, "New Mac"))
                    val renameReq = server.requireRequest()
                    assertEquals("PATCH", renameReq.method)
                    assertEquals("/api/remote-devices/$deviceId", renameReq.path)

                    // Delete returns HTTP 204
                    server.enqueue(MockResponse().setResponseCode(204))
                    service.deleteDevice(deviceId)
                    val deleteReq = server.requireRequest()
                    assertEquals("DELETE", deleteReq.method)
                    assertEquals("/api/remote-devices/$deviceId", deleteReq.path)
                    assertEquals(0, reverifyCount)
                }
        }
    }

    @Test
    fun canonicalServiceTriggersReverifyOnlyOnAccessGrantsAndSharingExpansions() = runTest {
        var reverifyCount = 0
        val resources =
            object : RemoteDeviceWorkspaceResources {
                override suspend fun orgMembers(): List<WorkspaceMemberSummary> = emptyList()

                override suspend fun cloudComputersUsage(): CloudComputersUsage =
                    CloudComputersUsage(limit = 1, active = 0, available = 1)
            }
        MockWebServer().use { server ->
            ApiTransport(
                    server.url("/"),
                    WorkspaceTokenProvider { "session-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val service =
                        CanonicalRemoteDeviceDirectoryService(
                            transport = transport,
                            reverify = { reverifyCount++ },
                            workspaceResources = resources,
                        )

                    // Allow -> reverifies (HTTP 204)
                    server.enqueue(MockResponse().setResponseCode(204))
                    service.setServiceAccess(
                        deviceId,
                        RemoteDeviceAccessTarget.CONTROL,
                        RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.DAYS_7),
                    )
                    val allowReq = server.requireRequest()
                    assertEquals("/api/remote-devices/$deviceId/service-access", allowReq.path)
                    val allowBody = Json.parseToJsonElement(allowReq.body.readUtf8()).jsonObject
                    assertEquals("control", allowBody["service"]?.jsonPrimitive?.content)
                    assertEquals("allow", allowBody["action"]?.jsonPrimitive?.content)
                    assertEquals("7d", allowBody["expiresIn"]?.jsonPrimitive?.content)
                    assertEquals(1, reverifyCount)

                    // Stop network -> does NOT reverify (HTTP 204)
                    server.enqueue(MockResponse().setResponseCode(204))
                    service.setServiceAccess(
                        deviceId,
                        RemoteDeviceAccessTarget.CONTROL,
                        RemoteDevicePolicyChoice.StopNetwork,
                    )
                    val stopBody =
                        Json.parseToJsonElement(server.requireRequest().body.readUtf8()).jsonObject
                    assertEquals("forward", stopBody["service"]?.jsonPrimitive?.content)
                    assertEquals("ask", stopBody["action"]?.jsonPrimitive?.content)
                    assertEquals(1, reverifyCount)

                    // Sharing expansion -> reverifies; narrowing -> does NOT reverify (HTTP 204)
                    server.enqueue(MockResponse().setResponseCode(204))
                    service.setSharing(
                        deviceId,
                        RemoteDeviceSharingAudience.Organization,
                        requireReverification = true,
                    )
                    assertEquals(
                        "/api/remote-devices/$deviceId/sharing",
                        server.requireRequest().path,
                    )
                    assertEquals(2, reverifyCount)

                    server.enqueue(MockResponse().setResponseCode(204))
                    service.setSharing(
                        deviceId,
                        RemoteDeviceSharingAudience.Private,
                        requireReverification = false,
                    )
                    assertEquals(
                        "/api/remote-devices/$deviceId/sharing",
                        server.requireRequest().path,
                    )
                    assertEquals(2, reverifyCount)
                }
        }
    }
}

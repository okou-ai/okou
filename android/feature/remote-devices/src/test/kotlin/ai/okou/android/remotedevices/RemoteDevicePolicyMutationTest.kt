package ai.okou.android.remotedevices

import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.RemoteDeviceAccessTarget
import ai.okou.android.requireRequest
import ai.okou.android.state.ComputersDirectoryScope
import ai.okou.android.withMockApiTransport
import java.net.ConnectException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDevicePolicyMutationTest : RemoteDeviceDirectoryFixture() {
    @Test
    fun changePolicyUsesControlOrMacTargetAndRefreshesDirectory() = runHarness { h ->
        val controlDevice = ownedDevice(id = "dev-control", unifiedAccess = false)
        val macDevice = ownedDevice(id = "dev-mac", unifiedAccess = true, batchAccess = false)
        openWith(h, controlDevice, macDevice)

        h.model.changePolicy(
            controlDevice.id,
            RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.HOURS_24),
        )
        runCurrent()
        h.model.changePolicy(macDevice.id, RemoteDevicePolicyChoice.StopNetwork)
        runCurrent()

        assertEquals(
            listOf(
                Triple(
                    controlDevice.id,
                    RemoteDeviceAccessTarget.CONTROL,
                    RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.HOURS_24),
                ),
                Triple(
                    macDevice.id,
                    RemoteDeviceAccessTarget.MAC,
                    RemoteDevicePolicyChoice.StopNetwork,
                ),
            ),
            h.service.policyCalls,
        )
        assertEquals(1, h.service.reverifyCalls)
        assertEquals(2, h.mutations)
        assertEquals(3, h.service.listCalls)
    }

    @Test
    fun policyLimitRejectionRefreshesDirectoryAndEmitsAccessLimitFeedback() = runHarness { h ->
        val device = ownedDevice()
        h.service.setServiceAccessHandler = { _, _, _ ->
            throw ApiFailure.Http(403, "COMPUTER_ACCESS_LIMIT", "Too long", null)
        }
        openWith(h, device)

        h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.ALWAYS))
        runCurrent()

        assertEquals(2, h.service.listCalls)
        assertEquals(
            listOf(RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.AccessLimit)),
            h.model.uiState.value.detailFeedback.map { it.value },
        )
    }

    @Test
    fun policyRevocationPendingAndGenericFailureEmitDistinctFeedback() = runHarness { h ->
        val device = ownedDevice()
        openWith(h, device)

        h.service.setServiceAccessHandler = { _, _, _ ->
            throw ApiFailure.Http(503, "REVOCATION_PENDING", "Pending", null)
        }
        h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Ask)
        runCurrent()
        val firstReceipt = h.model.uiState.value.detailFeedback.single()
        assertEquals(
            RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.RevocationPending),
            firstReceipt.value,
        )
        h.model.dismissFeedback(firstReceipt)

        h.service.setServiceAccessHandler = { _, _, _ ->
            throw ApiFailure.Http(500, null, "Server error", null)
        }
        h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Deny)
        runCurrent()
        assertEquals(
            listOf(
                RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.PolicySaveFailed),
            ),
            h.model.uiState.value.detailFeedback.map { it.value },
        )
    }

    @Test
    fun sharingExpansionRequiresReverificationWhileNarrowingDoesNot() = runHarness { h ->
        val device = ownedDevice(sharing = RemoteDeviceSharingAudience.Private)
        openWith(h, device)
        val membersA = RemoteDeviceSharingAudience.Members(listOf("u-1"))
        val membersAB = RemoteDeviceSharingAudience.Members(listOf("u-1", "u-2"))
        val steps =
            listOf(
                membersA to 1, // Private -> Members (reverify)
                membersAB to 2, // Members(u-1) -> Members(u-1, u-2) (reverify)
                membersA to 2, // Members(u-1, u-2) -> Members(u-1) (narrow, no reverify)
                RemoteDeviceSharingAudience.Organization to 3, // Members -> Organization (reverify)
                RemoteDeviceSharingAudience.Private to 3, // Organization -> Private (no reverify)
            )
        for ((audience, expectedReverify) in steps) {
            h.service.listDevicesHandler = { listOf(device.copy(sharing = audience)) }
            assertEquals(
                RemoteDeviceMutationResult.Succeeded,
                saveSharingAndRun(h, device.id, audience),
            )
            assertEquals(expectedReverify, h.service.reverifyCalls)
        }
        assertEquals(steps.map { it.first }, h.service.sharingCalls.map { it.second })
    }

    @Test
    fun saveSharingRejectsEmptyMembersAndSharedWithMeDevices() = runHarness { h ->
        val mine = ownedDevice(id = "dev-mine", sharing = RemoteDeviceSharingAudience.Private)
        val shared = sharedDevice(id = "dev-shared")
        openWith(h, mine, shared)

        val overLimit = (1..(RemoteDeviceSharingMaxMembers + 1)).map { "u-$it" }
        assertEquals(
            RemoteDeviceMutationResult.Cancelled,
            saveSharingAndRun(h, mine.id, RemoteDeviceSharingAudience.Members(emptyList())),
        )
        assertEquals(
            RemoteDeviceMutationResult.Cancelled,
            saveSharingAndRun(h, mine.id, RemoteDeviceSharingAudience.Members(overLimit)),
        )
        assertEquals(
            RemoteDeviceMutationResult.Cancelled,
            saveSharingAndRun(h, shared.id, RemoteDeviceSharingAudience.Private),
        )
        assertTrue(h.service.sharingCalls.isEmpty())
    }

    @Test
    fun saveSharingFailureReturnsInlineRevocationPendingOrGenericFailureWithoutPaneFeedback() =
        runHarness { h ->
            val device = ownedDevice(sharing = RemoteDeviceSharingAudience.Private)
            openWith(h, device)

            h.service.setSharingHandler = { _, _ ->
                throw ApiFailure.Http(503, "REVOCATION_PENDING", "Pending", null)
            }
            assertEquals(
                RemoteDeviceMutationResult.Failed(RemoteDeviceFeedbackKind.RevocationPending),
                saveSharingAndRun(h, device.id, RemoteDeviceSharingAudience.Organization),
            )
            assertTrue(h.model.uiState.value.detailFeedback.isEmpty())

            h.service.setSharingHandler = { _, _ ->
                throw ApiFailure.Http(500, null, "Failed", null)
            }
            assertEquals(
                RemoteDeviceMutationResult.Failed(RemoteDeviceFeedbackKind.SharingSaveFailed),
                saveSharingAndRun(h, device.id, RemoteDeviceSharingAudience.Organization),
            )
            assertTrue(h.model.uiState.value.detailFeedback.isEmpty())
        }

    @Test
    fun isSharingAudienceExpandedCoversAllTransitions() {
        val p = RemoteDeviceSharingAudience.Private
        val o = RemoteDeviceSharingAudience.Organization
        val m1 = RemoteDeviceSharingAudience.Members(listOf("a"))
        val m12 = RemoteDeviceSharingAudience.Members(listOf("a", "b"))
        val m2 = RemoteDeviceSharingAudience.Members(listOf("b"))

        assertFalse(isSharingAudienceExpanded(p, p))
        assertTrue(isSharingAudienceExpanded(p, m1))
        assertTrue(isSharingAudienceExpanded(p, o))
        assertFalse(isSharingAudienceExpanded(o, p))
        assertFalse(isSharingAudienceExpanded(o, m12))
        assertFalse(isSharingAudienceExpanded(o, o))
        assertFalse(isSharingAudienceExpanded(m12, m1))
        assertFalse(isSharingAudienceExpanded(m12, p))
        assertTrue(isSharingAudienceExpanded(m1, m12))
        assertTrue(isSharingAudienceExpanded(m1, m2))
        assertTrue(isSharingAudienceExpanded(m1, o))
    }

    @Test
    fun policyMutationAfterCloseInvalidatesDirectorySnapshotWithoutBackgroundRead() =
        runHarness { h ->
            val device = ownedDevice()
            val policyGate = CompletableDeferred<Unit>()
            h.service.setServiceAccessHandler = { _, _, _ -> policyGate.await() }
            openWith(h, device)
            val listCallsBefore = h.service.listCalls

            h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Deny)
            runCurrent()
            h.model.setOpen(open = false)
            policyGate.complete(Unit)
            runCurrent()

            assertNull(h.model.uiState.value.directoryConfirmedAt)
            assertEquals(listCallsBefore, h.service.listCalls)
        }

    @Test
    fun policyAndSharingRetryUnexecuted429WithoutRepeatingReverificationAndRefreshOn404() =
        runHarness { h ->
            val device = ownedDevice(sharing = RemoteDeviceSharingAudience.Private)
            openWith(h, device)
            assertEquals(1, h.service.listCalls)

            var policyAttempts = 0
            h.service.setServiceAccessHandler = { _, _, _ ->
                if (++policyAttempts == 1) throw ApiFailure.Http(429, null, "Rate limited", 1L)
            }
            assert429RetriesOnce({ policyAttempts }) {
                h.model.changePolicy(
                    device.id,
                    RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.HOUR_1),
                )
            }
            assertEquals(1, h.service.reverifyCalls)
            assertEquals(2, h.service.listCalls)

            h.service.setServiceAccessHandler = { _, _, _ ->
                throw ApiFailure.Http(404, null, "Missing", null)
            }
            h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Ask)
            runCurrent()
            assertEquals(1, h.service.reverifyCalls)
            assertEquals(3, h.service.listCalls)

            var sharingAttempts = 0
            h.service.setSharingHandler = { _, _ ->
                if (++sharingAttempts == 1) throw ApiFailure.Http(429, null, "Rate limited", 1L)
            }
            var sharingResult: RemoteDeviceMutationResult? = null
            assert429RetriesOnce({ sharingAttempts }) {
                h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Organization) {
                    sharingResult = it
                }
            }
            assertEquals(2, h.service.reverifyCalls)
            assertEquals(RemoteDeviceMutationResult.Succeeded, sharingResult)
            assertEquals(4, h.service.listCalls)

            h.service.setSharingHandler = { _, _ ->
                throw ApiFailure.Http(404, null, "Missing", null)
            }
            assertEquals(
                RemoteDeviceMutationResult.Failed(RemoteDeviceFeedbackKind.SharingSaveFailed),
                saveSharingAndRun(h, device.id, RemoteDeviceSharingAudience.Private),
            )
            assertEquals(2, h.service.reverifyCalls)
            assertEquals(5, h.service.listCalls)
        }

    @Test
    fun reverificationConnectionFailureDoesNotRetryPromptOrExecuteWrite() = runHarness { h ->
        val device = ownedDevice(sharing = RemoteDeviceSharingAudience.Private)
        h.service.reverifyHandler = { throw ApiFailure.Network(ConnectException("offline")) }
        openWith(h, device)

        h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.HOUR_1))
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, h.service.reverifyCalls)
        assertTrue(h.service.policyCalls.isEmpty())
        assertEquals(
            listOf(
                RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.PolicySaveFailed),
            ),
            h.model.uiState.value.detailFeedback.map { it.value },
        )

        val sharingResult =
            saveSharingAndRun(h, device.id, RemoteDeviceSharingAudience.Organization)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(2, h.service.reverifyCalls)
        assertTrue(h.service.sharingCalls.isEmpty())
        assertEquals(
            RemoteDeviceMutationResult.Failed(RemoteDeviceFeedbackKind.SharingSaveFailed),
            sharingResult,
        )
    }

    @Test
    fun saveSharingReverificationCancellationReturnsCancelledSilently() = runHarness { h ->
        val device = ownedDevice(sharing = RemoteDeviceSharingAudience.Private)
        h.service.reverifyHandler = { throw CancellationException("reverify cancelled") }
        openWith(h, device)

        assertEquals(
            RemoteDeviceMutationResult.Cancelled,
            saveSharingAndRun(h, device.id, RemoteDeviceSharingAudience.Organization),
        )
        assertTrue(h.service.sharingCalls.isEmpty())
        assertTrue(h.model.uiState.value.detailFeedback.isEmpty())
    }

    @Test
    fun computersReturnRowPositionIndexesActiveChatsAndDeviceRows() {
        val owned = RemoteDeviceItem("dev-1", "Mac Studio", accessAllowed = true)
        val shared =
            RemoteDeviceItem("dev-2", "Shared Mac", accessAllowed = true, sharedWithMe = true)
        val sections = ComputersCatalogSections(mine = listOf(owned), shared = listOf(shared))
        val chats = listOf(ActiveCloudChat("chat-1", "Build"), ActiveCloudChat("chat-2", "Test"))
        fun assertPos(
            key: String,
            index: Int,
            activeChats: List<ActiveCloudChat> = chats,
            showEmpty: Boolean = false,
            showScopeHint: Boolean = true,
        ) =
            assertEquals(
                RowPosition(key, index),
                computersReturnRowPosition(
                    sections = sections,
                    showCloudCard = true,
                    key = key,
                    activeChats = activeChats,
                    showEmptyActiveChats = showEmpty,
                    showActiveChatsScopeHint = showScopeHint,
                ),
            )

        // Cloud card (0), My active chats heading (1), chat-1 (2), chat-2 (3), scope hint (4),
        // My devices heading (5), dev-1 (6), Shared with me heading (7), dev-2 (8).
        assertPos(activeCloudChatRowKey("chat-2"), 3)
        assertPos(computerRowKey("dev-1"), 6)
        assertPos(computerRowKey("dev-2"), 8)
        // With empty active chats + no scope hint: cloud card (0), heading (1), empty (2),
        // My devices heading (3), dev-1 (4).
        assertPos(computerRowKey("dev-1"), 4, emptyList(), showEmpty = true, showScopeHint = false)
    }

    @Test
    fun setupHeadingAccountsForSharedOnlyReturnPositions() {
        val shared =
            RemoteDeviceItem("shared", "Shared Mac", accessAllowed = false, sharedWithMe = true)
        val state = RemoteDeviceDirectoryUiState(devices = listOf(shared))
        val key = computerRowKey(shared.id)
        val all = computersCatalogSections(state, ComputersDirectoryScope.All, "")
        // Cloud and active chats headings, My devices with Connect, then Shared with me.
        assertEquals(
            RowPosition(key, 4),
            computersReturnRowPosition(all, true, key, showConnect = true),
        )
        assertEquals(
            RowPosition(key, 3),
            computersReturnRowPosition(all, true, key, showConnect = false),
        )
    }

    @Test
    fun phoneSharesTheDeviceLimitWithoutDesktopSessionsOrUpdateActions() =
        withDirectoryService(CloudComputersUsage(limit = 3, active = 1, available = 2)) {
            server,
            service,
            _ ->
            val deviceId = "11111111-1111-4111-8111-111111111111"
            val hostId = "22222222-2222-4222-8222-222222222222"
            val nodeId = "33333333-3333-4333-8333-333333333333"
            val phoneId = "44444444-4444-4444-8444-444444444444"
            server.enqueueCode(
                200,
                """
                    {"devices":[
                      {"id":"$deviceId","displayName":"Mac","accessAllowed":false,"accessExpiresAt":null,
                       "connections":[{"id":"$deviceId","kind":"desktop","hostKind":"desktop",
                         "displayName":"Mac","lastSeenAt":null,"sshDependencyIds":[]}]},
                      {"id":"$hostId","displayName":"Pixel","accessAllowed":false,"accessExpiresAt":null,
                       "supportsTunnelV3":true,"services":[],
                       "connections":[{"id":"$hostId","kind":"desktop","hostKind":"android",
                         "displayName":"Pixel","lastSeenAt":null,"sshDependencyIds":[]}]},
                      {"id":"$nodeId","displayName":"Node","accessAllowed":false,"accessExpiresAt":null,
                       "connections":[{"id":"$nodeId","kind":"standalone","displayName":"Node","lastSeenAt":null}]},
                      {"id":"$phoneId","displayName":"Phone","accessAllowed":false,"accessExpiresAt":null,
                       "connections":[{"id":"$phoneId","kind":"android","displayName":"Phone","lastSeenAt":null}]}
                    ]}
                    """
                    .trimIndent(),
            )
            val devices = service.listDevices()
            assertEquals(listOf(false, true, false, true), devices.map { it.isAndroidHost })
            val phone = devices.last()
            assertNull(phone.software)
            assertEquals(false, phone.canShare)
            assertEquals(false, ComputerMode.entries.any { it.supportedBy(phone) })
            val state =
                RemoteDeviceDirectoryUiState(
                    devices = devices,
                    setup = ComputerSetupState(initialHostIds = emptySet()),
                )
            assertEquals(4, state.linkedComputerCount)
            assertEquals(listOf(deviceId, nodeId), state.newComputers.map { it.id })
        }

    @Test
    fun canonicalServiceReadsReleasesPresenceAndRunsMutations() =
        withDirectoryService(CloudComputersUsage(limit = 3, active = 1, available = 2)) {
            server,
            service,
            reverifyCount ->
            val deviceId = "11111111-1111-4111-8111-111111111111"
            val hostId = "22222222-2222-4222-8222-222222222222"
            server.enqueueCode(200, """{"desktop":"1.5.0","node":"0.9.1"}""")
            val releases = service.releases()
            assertEquals("1.5.0", releases.desktop)
            assertEquals("0.9.1", releases.node)
            assertEquals("/api/remote-devices/releases", server.requireRequest().path)

            server.enqueueCode(
                200,
                """{"id":"$hostId","displayName":"Mac","appVersion":"1.4.0","osVersion":"15.2","status":"online","lastSeenAt":"2026-12-18T12:00:00Z"}""",
            )
            val presence = service.hostPresence(hostId)
            assertEquals(RemoteDeviceHostLiveState.Online, presence.state)
            assertEquals("/api/computer-use/hosts/$hostId", server.requireRequest().path)

            // Update accepts HTTP 202
            server.enqueueCode(202)
            service.updateDevice(deviceId, "1.4.0")
            val updateReq = server.requireRequest()
            assertEquals("POST", updateReq.method)
            assertEquals("/api/remote-devices/$deviceId/update", updateReq.path)
            assertEquals("1.4.0", updateReq.bodyJson()["currentVersion"]?.jsonPrimitive?.content)

            // Rename
            server.enqueueCode(
                200,
                """{"id":"$deviceId","displayName":"New Mac","accessAllowed":true,"accessExpiresAt":null}""",
            )
            assertEquals("New Mac", service.renameDevice(deviceId, "New Mac"))
            val renameReq = server.requireRequest()
            assertEquals("PATCH", renameReq.method)
            assertEquals("/api/remote-devices/$deviceId", renameReq.path)

            // Delete returns HTTP 204
            server.enqueueCode(204)
            service.deleteDevice(deviceId)
            val deleteReq = server.requireRequest()
            assertEquals("DELETE", deleteReq.method)
            assertEquals("/api/remote-devices/$deviceId", deleteReq.path)
            assertEquals(0, reverifyCount())
        }

    @Test
    fun canonicalServiceDelegatesReverifyAndEncodesServiceAccessAndSharingRequests() =
        withDirectoryService(CloudComputersUsage(limit = 1, active = 0, available = 1)) {
            server,
            service,
            reverifyCount ->
            val deviceId = "11111111-1111-4111-8111-111111111111"
            service.reverify()
            assertEquals(1, reverifyCount())

            // Allow request body encodes target service, action, and duration without
            // calling reverify inside the transport write.
            server.enqueueCode(204)
            service.setServiceAccess(
                deviceId,
                RemoteDeviceAccessTarget.CONTROL,
                RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.DAYS_7),
            )
            val allowReq = server.requireRequest()
            assertEquals("/api/remote-devices/$deviceId/service-access", allowReq.path)
            val allowBody = allowReq.bodyJson()
            assertEquals("control", allowBody["service"]?.jsonPrimitive?.content)
            assertEquals("allow", allowBody["action"]?.jsonPrimitive?.content)
            assertEquals("7d", allowBody["expiresIn"]?.jsonPrimitive?.content)
            assertEquals(1, reverifyCount())

            // Stop network encodes forward/ask (HTTP 204)
            server.enqueueCode(204)
            service.setServiceAccess(
                deviceId,
                RemoteDeviceAccessTarget.CONTROL,
                RemoteDevicePolicyChoice.StopNetwork,
            )
            val stopBody = server.requireRequest().bodyJson()
            assertEquals("forward", stopBody["service"]?.jsonPrimitive?.content)
            assertEquals("ask", stopBody["action"]?.jsonPrimitive?.content)
            assertEquals(1, reverifyCount())

            // Sharing writes send the audience payload directly without re-entering reverify.
            for (audience in
                listOf(
                    RemoteDeviceSharingAudience.Organization,
                    RemoteDeviceSharingAudience.Private,
                )) {
                server.enqueueCode(204)
                service.setSharing(deviceId, audience)
                assertEquals("/api/remote-devices/$deviceId/sharing", server.requireRequest().path)
                assertEquals(1, reverifyCount())
            }
        }

    private fun MockWebServer.enqueueCode(code: Int, body: String? = null) {
        enqueue(MockResponse().setResponseCode(code).apply { if (body != null) setBody(body) })
    }

    private fun RecordedRequest.bodyJson(): JsonObject =
        Json.parseToJsonElement(body.readUtf8()).jsonObject

    private fun withDirectoryService(
        usage: CloudComputersUsage,
        block: suspend (MockWebServer, CanonicalRemoteDeviceDirectoryService, () -> Int) -> Unit,
    ) = runTest {
        var reverifyCount = 0
        val resources =
            object : RemoteDeviceWorkspaceResources {
                override suspend fun orgMembers(): List<WorkspaceMemberSummary> = emptyList()

                override suspend fun cloudComputersUsage(): CloudComputersUsage = usage
            }
        withMockApiTransport(tokens = { "session-token" }, version = "0.1.0") { server, transport ->
            val service =
                CanonicalRemoteDeviceDirectoryService(
                    transport = transport,
                    reverify = { reverifyCount++ },
                    workspaceResources = resources,
                )
            block(server, service) { reverifyCount }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.openWith(
    h: RemoteDeviceDirectoryFixture.Harness,
    vararg devices: RemoteDeviceItem,
) {
    h.service.listDevicesHandler = { devices.toList() }
    h.model.setOpen(open = true, catalogOpen = true)
    runCurrent()
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.renameAndRun(
    h: RemoteDeviceDirectoryFixture.Harness,
    deviceId: String,
    name: String,
): RemoteDeviceMutationResult? {
    var result: RemoteDeviceMutationResult? = null
    h.model.renameDevice(deviceId, name) { result = it }
    runCurrent()
    return result
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.deleteAndRun(
    h: RemoteDeviceDirectoryFixture.Harness,
    deviceId: String,
): RemoteDeviceMutationResult? {
    var result: RemoteDeviceMutationResult? = null
    h.model.deleteDevice(deviceId) { result = it }
    runCurrent()
    return result
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.saveSharingAndRun(
    h: RemoteDeviceDirectoryFixture.Harness,
    deviceId: String,
    audience: RemoteDeviceSharingAudience,
): RemoteDeviceMutationResult? {
    var result: RemoteDeviceMutationResult? = null
    h.model.saveSharing(deviceId, audience) { result = it }
    runCurrent()
    return result
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.assert429RetriesOnce(attempts: () -> Int, start: () -> Unit) {
    start()
    runCurrent()
    assertEquals(1, attempts())
    advanceTimeBy(1_000)
    runCurrent()
    assertEquals(2, attempts())
}

internal fun presence(
    state: RemoteDeviceHostLiveState,
    lastSeenAt: String? = "2026-12-18T12:00:00Z",
) = RemoteDeviceHostPresence(state, lastSeenAt)

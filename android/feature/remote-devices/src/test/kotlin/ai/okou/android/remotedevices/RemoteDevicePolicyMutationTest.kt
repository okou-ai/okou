package ai.okou.android.remotedevices

import ai.okou.android.*
import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.api.*
import ai.okou.android.chat.RemoteDeviceAccessTarget as Target
import ai.okou.android.remotedevices.RemoteDeviceDetailFeedback as DetailFeedback
import ai.okou.android.remotedevices.RemoteDeviceDirectoryFixture as DirectoryFixture
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind as FeedbackKind
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.RevocationPending
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.SharingSaveFailed
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Cancelled
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Failed
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Succeeded
import ai.okou.android.remotedevices.RemoteDevicePolicyChoice.Allow
import ai.okou.android.remotedevices.RemoteDevicePolicyChoice.Ask
import ai.okou.android.remotedevices.RemoteDevicePolicyChoice.Deny
import ai.okou.android.remotedevices.RemoteDevicePolicyChoice.StopNetwork
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Members
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Organization
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Private
import ai.okou.android.state.ComputersDirectoryScope
import java.net.ConnectException
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDevicePolicyMutationTest : DirectoryFixture() {
    private val device = ownedDevice()
    private val deviceId = "11111111-1111-4111-8111-111111111111"

    @Test
    fun changePolicyUsesControlOrMacTargetAndRefreshesDirectory() = runHarness { h ->
        val controlDevice = ownedDevice(id = "dev-control")
        val macDevice = ownedDevice(id = "dev-mac", unifiedAccess = true)
        openWith(h, controlDevice, macDevice)
        runStep { h.model.changePolicy(controlDevice.id, Allow(RemoteDeviceDuration.HOURS_24)) }
        runStep { h.model.changePolicy(macDevice.id, Ask) }
        val expected =
            listOf(
                Triple(controlDevice.id, Target.CONTROL, Allow(RemoteDeviceDuration.HOURS_24)),
                Triple(macDevice.id, Target.MAC, Ask),
            )
        assertEquals(expected, h.service.policyCalls)
        assertEquals(1, h.service.reverifyCalls)
        assertEquals(2, h.mutations)
        assertEquals(3, h.service.listCalls)
    }

    @Test
    fun policyLimitRejectionRefreshesDirectoryAndEmitsAccessLimitFeedback() = runHarness { h ->
        h.service.setServiceAccessHandler = { _, _, _ ->
            throw httpError(403, "COMPUTER_ACCESS_LIMIT", message = "Too long")
        }
        openWith(h, device)
        runStep { h.model.changePolicy(device.id, Allow(RemoteDeviceDuration.ALWAYS)) }
        assertEquals(2, h.service.listCalls)
        val expectedList = listOf(DetailFeedback(device.id, FeedbackKind.AccessLimit))
        assertEquals(expectedList, h.ui.detailFeedback.map { it.value })
    }

    @Test
    fun policyRevocationPendingAndGenericFailureEmitDistinctFeedback() = runHarness { h ->
        openWith(h, device)
        h.service.setServiceAccessHandler = { _, _, _ ->
            throw httpError(503, "REVOCATION_PENDING", message = "Pending")
        }
        runStep { h.model.changePolicy(device.id, Ask) }
        val firstReceipt = h.ui.detailFeedback.single()
        assertEquals(DetailFeedback(device.id, RevocationPending), firstReceipt.value)
        h.model.dismissFeedback(firstReceipt)
        h.service.setServiceAccessHandler = { _, _, _ ->
            throw httpError(500, message = "Server error")
        }
        runStep { h.model.changePolicy(device.id, Deny) }
        val expectedList = listOf(DetailFeedback(device.id, FeedbackKind.PolicySaveFailed))
        assertEquals(expectedList, h.ui.detailFeedback.map { it.value })
    }

    @Test
    fun saveSharingRejectsSharedWithMeDevices() = runHarness { h ->
        val shared = sharedDevice()
        openWith(h, shared)
        runStep { h.startSharing(shared.id, SharingAudienceMode.Private) }
        assertNull(h.model.editor)
        assertTrue(h.service.sharingCalls.isEmpty())
    }

    @Test
    fun saveSharingFailureReturnsInlineRevocationPendingOrGenericFailureWithoutPaneFeedback() =
        runHarness { h ->
            openWith(h, device)
            h.service.setSharingHandler = { _, _ ->
                throw httpError(503, "REVOCATION_PENDING", message = "Pending")
            }
            assertEquals(Failed(RevocationPending), saveSharingAndRun(h, device.id))
            assertTrue(h.ui.detailFeedback.isEmpty())
            h.service.setSharingHandler = { _, _ ->
                throw httpError(500, message = "Failed")
            }
            assertEquals(Failed(SharingSaveFailed), saveSharingAndRun(h, device.id))
            assertTrue(h.ui.detailFeedback.isEmpty())
        }

    @Test
    fun isSharingAudienceExpandedCoversAllTransitions() {
        val p = Private
        val o = Organization
        val m1 = Members(listOf("a"))
        val m12 = Members(listOf("a", "b"))
        val m2 = Members(listOf("b"))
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
            val policyGate = CompletableDeferred<Unit>()
            h.service.setServiceAccessHandler = { _, _, _ -> policyGate.await() }
            openWith(h, device)
            val listCallsBefore = h.service.listCalls
            runStep { h.model.changePolicy(device.id, Deny) }
            h.model.setOpen(open = false)
            runStep { policyGate.complete(Unit) }
            assertNull(h.ui.directoryConfirmedAt)
            assertEquals(listCallsBefore, h.service.listCalls)
        }

    @Test
    fun policyAndSharingRetryUnexecuted429WithoutRepeatingReverificationAndRefreshOn404() =
        runHarness { h ->
            openWith(h, device)
            assertEquals(1, h.service.listCalls)
            var policyAttempts = 0
            h.service.setServiceAccessHandler = { _, _, _ ->
                if (++policyAttempts == 1)
                    throw httpError(429, message = "Rate limited", retryAfter = 1L)
            }
            assert429RetriesOnce({ policyAttempts }) {
                h.model.changePolicy(device.id, Allow(RemoteDeviceDuration.HOUR_1))
            }
            assertEquals(1, h.service.reverifyCalls)
            assertEquals(2, h.service.listCalls)
            h.service.setServiceAccessHandler = { _, _, _ ->
                throw httpError(404, message = "Missing")
            }
            runStep { h.model.changePolicy(device.id, Ask) }
            assertEquals(1, h.service.reverifyCalls)
            assertEquals(3, h.service.listCalls)
            var sharingAttempts = 0
            h.service.setSharingHandler = { _, _ ->
                if (++sharingAttempts == 1)
                    throw httpError(429, message = "Rate limited", retryAfter = 1L)
            }
            h.service.listDevicesHandler = { listOf(device.copy(sharing = Organization)) }
            lateinit var editor: ComputerEditor.Sharing
            assert429RetriesOnce({ sharingAttempts }) {
                editor = h.startSharing(device.id, SharingAudienceMode.Organization)
            }
            assertEquals(2, h.service.reverifyCalls)
            assertEquals(Succeeded, editor.result)
            assertEquals(4, h.service.listCalls)
            h.service.setSharingHandler = { _, _ ->
                throw httpError(404, message = "Missing")
            }
            assertEquals(
                Failed(SharingSaveFailed),
                saveSharingAndRun(h, device.id, SharingAudienceMode.Private),
            )
            assertEquals(2, h.service.reverifyCalls)
            assertEquals(5, h.service.listCalls)
        }

    @Test
    fun reverificationConnectionFailureDoesNotRetryPromptOrExecuteWrite() = runHarness { h ->
        h.service.reverifyHandler = { throw ApiFailure.Network(ConnectException("offline")) }
        openWith(h, device)
        runStep { h.model.changePolicy(device.id, Allow(RemoteDeviceDuration.HOUR_1)) }
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, h.service.reverifyCalls)
        assertTrue(h.service.policyCalls.isEmpty())
        val expectedList = listOf(DetailFeedback(device.id, FeedbackKind.PolicySaveFailed))
        assertEquals(expectedList, h.ui.detailFeedback.map { it.value })
        val sharingResult = saveSharingAndRun(h, device.id)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(2, h.service.reverifyCalls)
        assertTrue(h.service.sharingCalls.isEmpty())
        assertEquals(Failed(SharingSaveFailed), sharingResult)
    }

    @Test
    fun saveSharingReverificationCancellationReturnsCancelledSilently() = runHarness { h ->
        h.service.reverifyHandler = { throw CancellationException("reverify cancelled") }
        openWith(h, device)
        assertEquals(Cancelled, saveSharingAndRun(h, device.id))
        assertAllTrue(h.service.sharingCalls.isEmpty(), h.ui.detailFeedback.isEmpty())
    }

    @Test
    fun setupHeadingAccountsForSharedOnlyReturnPositions() {
        val shared = RemoteDeviceItem("shared", "Shared Mac", sharedWithMe = true)
        val state = RemoteDeviceDirectoryUiState(devices = listOf(shared))
        val key = computerRowKey(shared.id)
        val all =
            ComputersCatalog(state).sections(ComputersDirectoryScope.All, "", state.recentAccess)
        // My computers with Connect, then Shared with me.
        val expected = RowPosition(key, 2)
        assertEquals(expected, computersReturnRowPosition(all, true, key, showConnect = true))
        val position = RowPosition(key, 1)
        assertEquals(position, computersReturnRowPosition(all, true, key, showConnect = false))
        // With the top This phone section (heading + card), this phone sits at 1 and remote rows
        // shift by 2.
        assertEquals(
            RowPosition(computerRowKey(ThisPhoneId), 1),
            computersReturnRowPosition(
                all,
                showCloudCard = true,
                key = computerRowKey(ThisPhoneId),
                showConnect = true,
                showPhone = true,
            ),
        )
        assertEquals(
            RowPosition(key, 4),
            computersReturnRowPosition(
                all,
                showCloudCard = true,
                key = key,
                showConnect = true,
                showPhone = true,
            ),
        )
    }

    @Test
    fun phoneSharesTheDeviceLimitWithoutDesktopSessionsOrUpdateActions() =
        withDirectoryService(CloudComputersUsage(limit = 3, active = 1, available = 2)) {
            server,
            service,
            _ ->
            val nodeId = "33333333-3333-4333-8333-333333333333"
            val phoneId = "44444444-4444-4444-8444-444444444444"
            server.enqueueCode(
                200,
                """
                    {"devices":[
                      {"id":"$deviceId","displayName":"Mac","accessAllowed":false,"accessExpiresAt":null,
                       "connections":[{"id":"$deviceId","kind":"desktop","displayName":"Mac","lastSeenAt":null}]},
                      {"id":"$nodeId","displayName":"Node","accessAllowed":false,"accessExpiresAt":null,
                       "connections":[{"id":"$nodeId","kind":"standalone","displayName":"Node","lastSeenAt":null}]},
                      {"id":"$phoneId","displayName":"Phone","accessAllowed":false,"accessExpiresAt":null,
                       "supportsTunnelV3":true,"services":[],
                       "connections":[{"id":"$phoneId","kind":"android","displayName":"Phone","lastSeenAt":null}]}
                    ]}
                    """
                    .trimIndent(),
            )
            val devices = service.listDevices()
            assertEquals(listOf(false, false, true), devices.map { it.isAndroidHost })
            val phone = devices.last()
            assertNull(phone.software)
            assertEquals(true, phone.isLinkedComputer)
            assertEquals(false, phone.copy(connections = emptyList()).isLinkedComputer)
            assertEquals(false, phone.canShare)
            assertEquals(false, ComputerMode.entries.any { it.supportedBy(phone) })
            val state =
                RemoteDeviceDirectoryUiState(
                    devices = devices,
                    setup = ComputerSetupState(initialHostIds = emptySet()),
                )
            assertEquals(listOf(deviceId, nodeId), state.newComputers.map { it.id })
        }

    @Test
    fun canonicalServiceReadsReleasesPresenceAndRunsMutations() =
        withDirectoryService(CloudComputersUsage(limit = 3, active = 1, available = 2)) {
            server,
            service,
            reverifyCount ->
            val hostId = "22222222-2222-4222-8222-222222222222"
            server.enqueueCode(200, """{"desktop":"1.5.0","node":"0.9.1"}""")
            val releases = service.releases()
            assertEquals("1.5.0", releases.desktop)
            assertEquals("0.9.1", releases.node)
            assertEquals("/api/remote-devices/releases", server.requireRequest().path)
            val jsonText =
                """{"id":"$hostId","displayName":"Mac","appVersion":"1.4.0","osVersion":"15.2","status":"online","lastSeenAt":"2026-12-18T12:00:00Z"}"""
            server.enqueueCode(200, jsonText)
            assertEquals(RemoteDeviceHostLiveState.Online, service.hostPresence(hostId).state)
            assertEquals("/api/computer-use/hosts/$hostId", server.requireRequest().path)
            // Update accepts HTTP 202
            server.enqueueCode(202)
            service.updateDevice(deviceId, "1.4.0")
            val updateReq = server.requireRequest("POST", "/api/remote-devices/$deviceId/update")
            assertEquals("1.4.0", updateReq.bodyJson()["currentVersion"]?.jsonPrimitive?.content)
            // Rename
            val payload =
                """{"id":"$deviceId","displayName":"New Mac","accessAllowed":true,"accessExpiresAt":null}"""
            server.enqueueCode(200, payload)
            assertEquals("New Mac", service.renameDevice(deviceId, "New Mac"))
            server.requireRequest("PATCH", "/api/remote-devices/$deviceId")
            // Delete returns HTTP 204
            server.enqueueCode(204)
            service.deleteDevice(deviceId) {}
            server.requireRequest("DELETE", "/api/remote-devices/$deviceId")
            assertEquals(0, reverifyCount())
        }

    @Test
    fun expiredTokenCannotReplayADeleteAfterTheReviewIsRetired() {
        var current = true
        val tokens =
            object : WorkspaceTokenProvider {
                override suspend fun token() = "initial"

                override suspend fun renew(rejectedToken: String): String {
                    current = false
                    return "renewed"
                }
            }
        withDirectoryService(CloudComputersUsage(limit = 1, active = 0, available = 1), tokens) {
            server,
            service,
            _ ->
            server.enqueue(
                MockResponse().setResponseCode(401).setHeader(SESSION_TOKEN_EXPIRED_HEADER, "1"),
            )
            server.enqueueCode(204)
            expectFailure<CancellationException> {
                service.deleteDevice(deviceId) {
                    if (!current) throw CancellationException("Selection changed")
                }
            }
            server.requireRequest("DELETE", "/api/remote-devices/$deviceId")
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun canonicalServiceDelegatesReverifyAndEncodesServiceAccessAndSharingRequests() =
        withDirectoryService(CloudComputersUsage(limit = 1, active = 0, available = 1)) {
            server,
            service,
            reverifyCount ->
            service.reverify()
            assertEquals(1, reverifyCount())
            // Allow request body encodes target service, action, and duration without
            // calling reverify inside the transport write.
            server.enqueueCode(204)
            service.setServiceAccess(deviceId, Target.CONTROL, Allow(RemoteDeviceDuration.DAYS_7))
            val allowReq = server.requireRequest()
            assertEquals("/api/remote-devices/$deviceId/service-access", allowReq.path)
            val allowBody = allowReq.bodyJson()
            assertEquals("control", allowBody["service"]?.jsonPrimitive?.content)
            assertEquals("allow", allowBody["action"]?.jsonPrimitive?.content)
            assertEquals("7d", allowBody["expiresIn"]?.jsonPrimitive?.content)
            assertEquals(1, reverifyCount())
            // Stop network encodes forward/ask (HTTP 204)
            server.enqueueCode(204)
            service.setServiceAccess(deviceId, Target.CONTROL, StopNetwork)
            val stopBody = server.requireRequest().bodyJson()
            assertEquals("forward", stopBody["service"]?.jsonPrimitive?.content)
            assertEquals("ask", stopBody["action"]?.jsonPrimitive?.content)
            assertEquals(1, reverifyCount())
            // Sharing writes send the audience payload directly without re-entering reverify.
            for (audience in listOf(Organization, Private)) {
                server.enqueueCode(204)
                service.setSharing(deviceId, audience)
                assertEquals("/api/remote-devices/$deviceId/sharing", server.requireRequest().path)
                assertEquals(1, reverifyCount())
            }
        }

    private fun MockWebServer.enqueueCode(code: Int, body: String? = null) =
        enqueue(MockResponse().setResponseCode(code).apply { if (body != null) setBody(body) })

    private fun RecordedRequest.bodyJson(): JsonObject =
        Json.parseToJsonElement(body.readUtf8()).jsonObject

    private fun withDirectoryService(
        usage: CloudComputersUsage,
        tokens: WorkspaceTokenProvider = WorkspaceTokenProvider { "session-token" },
        block: suspend (MockWebServer, CanonicalRemoteDeviceDirectoryService, () -> Int) -> Unit,
    ) = runTest {
        var reverifyCount = 0
        val resources =
            object : RemoteDeviceWorkspaceResources {
                override suspend fun orgMembers(): List<WorkspaceMemberSummary> = emptyList()

                override suspend fun cloudComputersUsage(): CloudComputersUsage = usage
            }
        withMockApiTransport(tokens = tokens) { server, transport ->
            val service =
                CanonicalRemoteDeviceDirectoryService(transport, { reverifyCount++ }, resources)
            block(server, service) { reverifyCount }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.openWith(h: DirectoryFixture.Harness, vararg devices: RemoteDeviceItem) {
    h.service.listDevicesHandler = { devices.toList() }
    runStep { h.model.setOpen(open = true, catalogOpen = true) }
}

private fun TestScope.mutationResult(
    submit: ((RemoteDeviceMutationResult) -> Unit) -> Unit,
): RemoteDeviceMutationResult? {
    var result: RemoteDeviceMutationResult? = null
    runStep { submit { result = it } }
    return result
}

internal fun TestScope.renameAndRun(h: DirectoryFixture.Harness, deviceId: String, name: String) =
    mutationResult {
        h.model.renameDevice(deviceId, name, it)
    }

internal fun TestScope.deleteAndRun(
    h: DirectoryFixture.Harness,
    reviewed: ComputerDeleteTarget = checkNotNull(h.ui.deleteTarget),
) = mutationResult { h.model.deleteDevice(reviewed, it) }

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.saveSharingAndRun(
    h: DirectoryFixture.Harness,
    deviceId: String,
    mode: SharingAudienceMode = SharingAudienceMode.Organization,
): RemoteDeviceMutationResult? {
    val editor = h.startSharing(deviceId, mode)
    runCurrent()
    return editor.result
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.assert429RetriesOnce(attempts: () -> Int, start: () -> Unit) {
    runStep { start() }
    assertEquals(1, attempts())
    advanceTimeBy(1_000)
    runCurrent()
    assertEquals(2, attempts())
}

internal fun presence(
    state: RemoteDeviceHostLiveState,
    lastSeenAt: String? = "2026-12-18T12:00:00Z",
) = RemoteDeviceHostPresence(state, lastSeenAt)

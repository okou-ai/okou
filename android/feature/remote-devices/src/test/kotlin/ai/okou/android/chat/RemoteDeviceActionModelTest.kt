package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.RemoteDeviceActionModel.ApprovalState
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.requireRequest
import ai.okou.android.withMockApiTransport
import java.io.IOException
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

internal typealias RemoteWireService = RemoteDevicePolicyService

internal typealias RemoteWireAction = RemoteDevicePolicyAction

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceActionModelTest : RemoteDeviceActionFixture() {
    @Test
    fun offscreenEntriesKeepInFlightApprovalsAndOnlyRecentSettledCards() = runFixture { fixture ->
        val model = fixture.model
        val holdGrant = CompletableDeferred<Unit>()
        fixture.beforeGrant = { holdGrant.await() }
        val inFlight = noFollowupRequest()
        fixture.activate(inFlight)
        fixture.allow(inFlight)
        model.deactivate(inFlight)
        assertEquals(ApprovalState.Submitting, fixture.entry(inFlight)?.approval)

        fun cancelOffscreen(card: RemoteDeviceRequest) {
            model.activate(card)
            model.cancel(card)
            model.deactivate(card)
            runCurrent()
        }
        val cards = (1..65).map { inFlight.copy(actionId = "card-$it") }
        cards.take(64).forEach(::cancelOffscreen)
        model.activate(cards.first())
        model.deactivate(cards.first())
        cancelOffscreen(cards.last())
        assertEquals(ApprovalState.Cancelled, fixture.entry(cards.first())?.approval)
        assertNull(fixture.entry(cards[1]))
        assertEquals(ApprovalState.Submitting, fixture.entry(inFlight)?.approval)

        holdGrant.complete(Unit)
        runCurrent()
        assertNull(fixture.entry(inFlight))
        assertEquals(64, model.state.value.entries.size)
    }

    @Test
    fun oneGrantAndContinuationSurviveDuplicateTapsAndReopeningWithRecordedHistory() =
        runFixture { fixture ->
            val holdGrant = CompletableDeferred<Unit>()
            fixture.beforeGrant = { holdGrant.await() }
            fixture.activate(request)
            fixture.allow(request, request)
            assertEquals(Status.Approving, fixture.status(request))
            fixture.model.cancel(request)
            holdGrant.complete(Unit)
            runCurrent()

            assertAllowedAndSent(fixture, request)
            assertEquals(listOf(request.threadId to request.deviceId), fixture.grants)
            val sent = fixture.sends.single()
            assertEquals(request.threadId, sent.threadId)
            assertEquals(request.actionId, sent.clientEventId)
            assertEquals(request.actionId, sent.chatThreadSortEventId)
            assertEquals(request.callbackPrompt, sent.prompt)
            assertEquals(listOf(request.threadId), fixture.refreshedChats)

            fixture.recordHistory(request.threadId, request.actionId)
            val reopened = fixture.newOwner()
            reopened.activate(request)
            runCurrent()
            assertEquals(
                FollowupState.Sent,
                reopened.currentState(request, fixture.clock.now()).followup,
            )
            reopened.allow(request)
            runCurrent()
            assertEquals(1, fixture.grants.size)
            assertEquals(1, fixture.sends.size)
        }

    @Test
    fun failedFollowupRemainsRetryableWithSameIdempotentIdAndReportsSessionFailure() =
        runFixture { fixture ->
            val unauthorized = httpError(401)
            val reported = mutableListOf<ApiFailure>()
            fixture.onSessionFailure = { reported += it }
            fixture.beforeSend = { throw unauthorized }
            fixture.activate(request)
            fixture.allow(request)

            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(FollowupState.Failed, fixture.followup(request))
            assertTrue(fixture.state(request).canContinue)
            assertEquals(listOf(unauthorized), reported)
            assertEquals(1, fixture.grants.size)
            assertEquals(1, fixture.sends.size)
            assertTrue(fixture.refreshedChats.isEmpty())

            fixture.beforeSend = {}
            fixture.continueAccess(request)
            assertAllowedAndSent(fixture, request)
            assertEquals(1, fixture.grants.size)
            assertEquals(
                listOf(request.actionId, request.actionId),
                fixture.sends.map { it.clientEventId },
            )
            assertEquals(listOf(request.threadId), fixture.refreshedChats)
        }

    @Test
    fun rejectedAndRevokedHistoryReceiptsSettleWithoutGrantOrSend() = runTest {
        listOf(
                FollowupDelivery.Rejected to FollowupState.Rejected,
                FollowupDelivery.Revoked to FollowupState.Revoked,
            )
            .forEach { (delivery, expected) ->
                withFixture { fixture ->
                    fixture.recordHistory(request.threadId, request.actionId, delivery)
                    fixture.activate(request)
                    fixture.allow(request)
                    assertEquals("delivery=$delivery", expected, fixture.followup(request))
                    assertNoWrites(fixture, "delivery=$delivery")
                    assertTrue("delivery=$delivery", fixture.refreshedChats.isEmpty())
                }
            }
    }

    @Test
    fun failedGrantRemainsRetryableAndRecoversOnRetryOrExternalGrant() = runTest {
        fun Fixture.failInitialGrant() {
            beforeGrant = { throw networkError("grant receipt lost") }
            activate(request)
            allow(request)
            assertEquals(Status.ApprovalFailed, status(request))
        }
        withFixture { fixture ->
            fixture.failInitialGrant()
            assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
            assertEquals(1, fixture.directoryReads)
            assertEquals(1, fixture.grants.size)
            assertTrue(fixture.sends.isEmpty())

            fixture.beforeGrant = {}
            fixture.allow(request)
            assertAllowedAndSent(fixture, request)
            assertEquals(2, fixture.grants.size)
            assertEquals(request.actionId, fixture.sends.single().clientEventId)
        }
        withFixture { fixture ->
            fixture.failInitialGrant()
            fixture.setDirectory(granted = true)
            fixture.emitDirectoryChange()
            assertEquals(Status.Allowed, fixture.status(request))
            assertTrue(fixture.sends.isEmpty())

            fixture.continueAccess(request)
            assertAllowedAndSent(fixture, request)
            assertEquals(request.actionId, fixture.sends.single().clientEventId)
            assertEquals(1, fixture.grants.size)
        }
    }

    @Test
    fun continueDoesNotSendOrGrantAfterTheExistingGrantExpires() = runFixture { fixture ->
        fixture.setDirectory(granted = true, expiry = fixture.clock.now() + 1.seconds)
        val observed = mutableListOf<RemoteDeviceActionModel.CardState>()
        val collector = launch { fixture.model.observe(request).collect { observed += it } }
        fixture.activate(request)
        assertEquals(Status.Allowed, fixture.status(request))
        assertEquals(Status.Allowed, observed.last().status)
        fixture.advance(1_000)
        fixture.continueAccess(request)

        assertEquals(Status.Ready, observed.last().status)
        assertEquals(Status.Ready, fixture.status(request))
        assertFalse(fixture.state(request).canContinue)
        assertNoWrites(fixture)
        collector.cancel()
    }

    @Test
    fun unavailableCardDoesNotPreventVisibleSiblingFromRefreshingAFailedDirectory() =
        runFixture { fixture ->
            val valid = request.copy(actionId = "44444444-4444-4444-8444-444444444444")
            fixture.beforeGrant = { throw httpError(404) }
            fixture.activate(request)
            fixture.allow(request)
            assertEquals(Status.Unavailable, fixture.status(request))
            fixture.model.deactivate(request)

            fixture.readDirectory = { throw httpError(400) }
            fixture.activate(valid)
            assertEquals(DirectoryStatus.Failed, fixture.directoryStatus)
            fixture.model.deactivate(valid)

            fixture.setDirectory("Updated desktop")
            val previousReads = fixture.directoryReads
            fixture.model.activate(request)
            fixture.emitDirectoryChange()
            assertEquals(previousReads, fixture.directoryReads)
            fixture.activate(valid)
            assertEquals(Status.Unavailable, fixture.status(request))
            assertEquals("Updated desktop", fixture.deviceName())
        }

    @Test
    fun cancellationAndConflictingCopiesCannotActOnTheSameRequest() = runFixture { fixture ->
        val noFollowup = noFollowupRequest()
        val conflicting = noFollowup.copy(deviceId = "another-device")
        fixture.activate(noFollowup, conflicting)
        assertEquals(Status.Ready, fixture.status(noFollowup))
        assertEquals(Status.Unavailable, fixture.status(conflicting))
        fixture.model.cancel(noFollowup)
        fixture.allow(noFollowup, conflicting)
        assertEquals(Status.Cancelled, fixture.status(noFollowup))
        assertNoWrites(fixture)
    }

    @Test
    fun directoryInvalidationDuringAReadFetchesTheNewDirectoryAndNoReadOccursBeforeUse() =
        runFixture { fixture ->
            val firstRead = CompletableDeferred<RemoteDeviceDirectorySnapshot>()
            fixture.readDirectory = { firstRead.await() }
            runCurrent()
            fixture.emitDirectoryChange()
            assertEquals(0, fixture.directoryReads)

            val noFollowup = noFollowupRequest()
            fixture.activate(noFollowup)
            assertEquals(1, fixture.directoryReads)
            fixture.emitDirectoryChange()
            fixture.setDirectory("Renamed desktop")
            firstRead.complete(fixture.directory("Desktop"))
            runCurrent()

            assertEquals(2, fixture.directoryReads)
            assertEquals("Renamed desktop", fixture.deviceName())
            fixture.allow(noFollowup)
            assertEquals(Status.Allowed, fixture.status(noFollowup))
            assertTrue(fixture.sends.isEmpty())
        }

    @Test
    fun visibleCardReflectsGrantExpiryAndRevocationWithoutWriting() = runFixture { fixture ->
        fixture.activate(request)
        assertEquals(Status.Ready, fixture.status(request))

        val second = request.copy(actionId = "44444444-4444-4444-8444-444444444444")
        fixture.activate(second)
        assertEquals(1, fixture.directoryReads)

        fixture.setDirectory(granted = true, expiry = fixture.clock.now() + 1.seconds)
        fixture.emitDirectoryChange()
        assertEquals(Status.Allowed, fixture.status(request))
        fixture.advance(1_000)
        assertEquals(Status.Ready, fixture.status(request))
        assertEquals(Status.Ready, fixture.status(second))
        assertEquals(2, fixture.directoryReads)

        fixture.setDirectory()
        fixture.emitDirectoryChange()
        assertEquals(Status.Ready, fixture.status(request))

        fixture.model.deactivate(request)
        fixture.model.deactivate(second)
        fixture.emitDirectoryChange()
        assertEquals(3, fixture.directoryReads)
        assertNoWrites(fixture)
    }

    @Test
    fun olderDirectoryReadCannotReplaceConfirmedGrant() = runFixture { fixture ->
        val noFollowup = noFollowupRequest()
        fixture.activate(noFollowup)

        val approve = CompletableDeferred<Unit>()
        fixture.beforeGrant = { approve.await() }
        fixture.allow(noFollowup)
        assertEquals(Status.Approving, fixture.status(noFollowup))

        val oldDirectory = CompletableDeferred<RemoteDeviceDirectorySnapshot>()
        fixture.readDirectory = { oldDirectory.await() }
        fixture.emitDirectoryChange()
        approve.complete(Unit)
        runCurrent()
        assertEquals(Status.Allowed, fixture.status(noFollowup))

        oldDirectory.complete(fixture.directory("Desktop"))
        runCurrent()
        assertEquals(Status.Allowed, fixture.status(noFollowup))
        assertEquals(2, fixture.directoryReads)

        fixture.setDirectory()
        fixture.emitDirectoryChange()
        assertEquals(Status.Ready, fixture.status(noFollowup))
        assertEquals(3, fixture.directoryReads)
        assertEquals(1, fixture.grants.size)
    }

    private fun assertAllowedAndSent(fixture: Fixture, request: RemoteDeviceRequest) {
        assertEquals(Status.Allowed, fixture.status(request))
        assertEquals(FollowupState.Sent, fixture.followup(request))
    }

    private fun assertNoWrites(fixture: Fixture, label: String = "") {
        assertTrue(label, fixture.grants.isEmpty())
        assertTrue(label, fixture.sends.isEmpty())
    }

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
                service.approveRemoteConnection(request.threadId, request.deviceId)
            }
            assertEquals("cancelled", connectionResult.exceptionOrNull()?.message)
            val serviceResult = runCatching {
                service.approveRemoteDeviceService(
                    request.deviceId,
                    RemoteDeviceAccessTarget.EXEC,
                    request.threadId,
                )
            }
            assertEquals("cancelled", serviceResult.exceptionOrNull()?.message)
            assertEquals(2, reverifyCalls)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun remoteDeviceDirectoryDecodesDevicesWithAndWithoutServices() {
        val deviceId = request.deviceId
        val legacyDeviceId = "22222222-2222-4222-8222-222222222222"
        val hostId = "33333333-3333-4333-8333-333333333333"
        val expiry = "2026-12-13T12:00:00.000Z"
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
        val deviceId = request.deviceId
        val threadId = request.threadId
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
        val deviceId = request.deviceId
        val threadId = request.threadId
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
        val deviceId = request.deviceId
        val threadId = request.threadId
        val batch =
            batchRequest(
                serviceRequest(RemoteDeviceService.CONTROL)
                    .copy(reason = "Build", callbackPrompt = "Resume"),
                actionId = "33333333-3333-4333-8333-333333333333",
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
                    batch = batch,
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

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceReceiptTest : RemoteDeviceActionFixture() {
    @Test
    fun sameChatHistoryReceiptSettlesBeforeOrAfterTheGrantWithoutWriting() = runTest {
        for (grantFirst in listOf(true, false)) {
            val label = "grantFirst=$grantFirst"
            withFixture { fixture ->
                fixture.activate(request)
                if (grantFirst) {
                    fixture.setDirectory(granted = true)
                    fixture.emitDirectoryChange()
                    assertEquals(label, Status.Allowed, fixture.status(request))
                }
                fixture.recordHistory(threadId = "other-chat")
                fixture.recordHistory(actionId = "other-input")
                assertEquals(
                    label,
                    if (grantFirst) Status.Allowed else Status.Ready,
                    fixture.status(request),
                )

                fixture.recordHistory()
                assertEquals(label, FollowupState.Sent, fixture.followup(request))
                if (!grantFirst) {
                    fixture.setDirectory(granted = true)
                    fixture.emitDirectoryChange()
                }
                assertEquals(label, FollowupState.Sent, fixture.followup(request))
                assertTrue(label, fixture.grants.isEmpty())
                assertTrue(label, fixture.sends.isEmpty())
            }
        }
    }

    @Test
    fun sentResponseCannotUndoARevocationReceivedDuringThePost() = runFixture { fixture ->
        val response = CompletableDeferred<Unit>()
        fixture.beforeSend = { response.await() }
        fixture.activate(request)
        fixture.allow(request)
        assertEquals(request.actionId, fixture.sends.single().clientEventId)
        fixture.recordHistory(delivery = FollowupDelivery.Revoked)
        response.complete(Unit)
        runCurrent()
        assertEquals(FollowupState.Revoked, fixture.followup(request))
        assertEquals(FollowupState.Revoked, fixture.entry(request)?.followup)
        assertTrue(fixture.refreshedChats.isEmpty())
        assertEquals(1, fixture.grants.size)
    }

    @Test
    fun directoryRetriesStopAfterTheLastCardLeavesAndRecoverOnReentry() = runFixture { fixture ->
        fixture.activate(request)
        fixture.readDirectory = { throw networkError("Offline") }
        fixture.emitDirectoryChange()
        assertEquals(2, fixture.directoryReads)
        fixture.model.deactivate(request)
        fixture.advance(10.seconds)
        assertEquals(2, fixture.directoryReads)
        val idleState = fixture.state(request)
        assertEquals(DirectoryStatus.Initial, idleState.directoryStatus)
        assertFalse(idleState.directoryFailed)
        assertFalse(idleState.canAllow)

        fixture.setDirectory(granted = true)
        fixture.activate(request)
        assertEquals(Status.Allowed, fixture.status(request))
        assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
        assertEquals(3, fixture.directoryReads)
        assertTrue(fixture.grants.isEmpty())
        assertTrue(fixture.sends.isEmpty())
    }

    @Test
    fun receiptDuringFailingGrantOrDirectoryRefreshSettlesWithoutLockingUnavailable() = runTest {
        for (mode in listOf("legacy-404", "unified-404", "unified-refresh-failed")) {
            val label = "mode=$mode"
            withFixture { fixture ->
                val gate = CompletableDeferred<Unit>()
                if (mode != "legacy-404") {
                    fixture.enableUnified(
                        services =
                            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK)),
                    )
                }
                when (mode) {
                    "legacy-404" -> fixture.beforeGrant = {
                            gate.await()
                            throw httpError(404)
                        }
                    "unified-404" -> fixture.beforeServiceGrant = {
                            gate.await()
                            throw httpError(404)
                        }
                    "unified-refresh-failed" -> fixture.beforeServiceGrant = {
                            fixture.readDirectory = {
                                gate.await()
                                throw networkError("Offline")
                            }
                        }
                }
                fixture.activate(request)
                fixture.allow(request)
                assertEquals(label, Status.Approving, fixture.status(request))

                fixture.recordHistory(request.threadId, request.actionId, FollowupDelivery.Revoked)
                gate.complete(Unit)
                fixture.advance(10.seconds)

                assertEquals(label, FollowupState.Revoked, fixture.followup(request))
                val entry = checkNotNull(fixture.entry(request))
                assertEquals(label, ApprovalState.Idle, entry.approval)
                assertEquals(label, FollowupState.Revoked, entry.followup)
                assertTrue(label, fixture.sends.isEmpty())
            }
        }
    }

    @Test
    fun failedApprovalAndFollowupSurviveOffscreenTransitions() = runFixture { fixture ->
        val holdGrant = CompletableDeferred<Unit>()
        val approvalCard = request.copy(actionId = "offscreen-approval-failed")
        fixture.beforeGrant = {
            holdGrant.await()
            throw httpError(503)
        }
        fixture.activate(approvalCard)
        fixture.allow(approvalCard)
        fixture.model.deactivate(approvalCard)
        holdGrant.complete(Unit)
        runCurrent()

        fixture.activate(approvalCard)
        assertEquals(Status.ApprovalFailed, fixture.status(approvalCard))
        fixture.model.deactivate(approvalCard)

        val holdSend = CompletableDeferred<Unit>()
        val followupCard = request.copy(actionId = "offscreen-followup-failed")
        fixture.beforeGrant = {}
        fixture.beforeSend = {
            holdSend.await()
            throw httpError(503)
        }
        fixture.activate(followupCard)
        fixture.allow(followupCard)
        fixture.model.deactivate(followupCard)
        holdSend.complete(Unit)
        runCurrent()

        repeat(2) { pass ->
            if (pass > 0) fixture.model.deactivate(followupCard)
            fixture.activate(followupCard)
            assertEquals("pass=$pass status", Status.Allowed, fixture.status(followupCard))
            assertEquals(
                "pass=$pass followup",
                FollowupState.Failed,
                fixture.followup(followupCard),
            )
        }

        fixture.beforeSend = {}
        fixture.continueAccess(followupCard)
        assertEquals(Status.Allowed, fixture.status(followupCard))
        assertEquals(FollowupState.Sent, fixture.followup(followupCard))
    }

    @Test
    fun initialDirectoryFailureHidesCancelUntilDirectoryLoads() = runFixture { fixture ->
        var failDirectory = true
        fixture.readDirectory = {
            if (failDirectory) throw httpError(503, retryAfterSeconds = 0)
            fixture.directory("Desktop", granted = false)
        }
        fun assertFlags(
            label: String,
            loaded: Boolean,
            failed: Boolean,
            allow: Boolean,
            cancel: Boolean,
        ) {
            val state = fixture.state(request)
            assertEquals("$label loaded", loaded, state.hasLoadedDirectory)
            assertEquals("$label failed", failed, state.directoryFailed)
            assertEquals("$label allow", allow, state.canAllow)
            assertEquals("$label cancel", cancel, state.canCancel)
        }

        fixture.model.activate(request)
        fixture.advance(10.seconds)
        assertFlags("initial failure", loaded = false, failed = true, allow = false, cancel = false)

        // Once directory loads, Cancel and Allow become available.
        failDirectory = false
        fixture.emitDirectoryChange()
        assertFlags("loaded", loaded = true, failed = false, allow = true, cancel = true)

        // Subsequent refresh failure keeps Cancel available because directory was loaded.
        failDirectory = true
        fixture.directoryChanges.emit(Unit)
        fixture.advance(10.seconds)
        assertFlags("later failure", loaded = true, failed = true, allow = false, cancel = true)
    }

    @Test
    fun cancelledDirectoryReadFailureDoesNotClobberReactivatedRefresh() = runFixture { fixture ->
        var calls = 0
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        fixture.readDirectory = {
            when (++calls) {
                1 -> fixture.directory("Desktop", granted = false)
                2 -> {
                    firstStarted.complete(Unit)
                    withContext(NonCancellable) {
                        releaseFirst.await()
                        throw httpError(503, retryAfterSeconds = 0)
                    }
                }
                else -> {
                    secondStarted.complete(Unit)
                    releaseSecond.await()
                    fixture.directory("Desktop Fresh", granted = false)
                }
            }
        }
        fixture.activate(request)
        assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)

        // Start refresh #2, then deactivate before it completes.
        fixture.emitDirectoryChange()
        firstStarted.await()
        assertEquals(DirectoryStatus.Loading, fixture.directoryStatus)

        fixture.model.deactivate(request)
        runCurrent()
        assertEquals(DirectoryStatus.Initial, fixture.directoryStatus)

        // Reactivate to start refresh #3, then let cancelled refresh #2 throw ApiFailure.
        fixture.activate(request)
        secondStarted.await()
        assertEquals(DirectoryStatus.Loading, fixture.directoryStatus)

        releaseFirst.complete(Unit)
        runCurrent()
        assertEquals(DirectoryStatus.Loading, fixture.directoryStatus)

        releaseSecond.complete(Unit)
        runCurrent()
        assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
        assertEquals("Desktop Fresh", fixture.state(request).deviceName)
    }

    @Test
    fun batchAvailabilitySurvivesUnrelatedSingleCardAndFailedRefreshes() = runFixture { fixture ->
        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
        val single = serviceRequest(RemoteDeviceService.CONTROL)
        val batch = batchRequest(single)

        fixture.activate(single, batch)
        assertTrue(fixture.state(batch).canAllow)

        fixture.model.deactivate(batch)
        fixture.emitDirectoryChange()
        fixture.activate(batch)
        assertTrue(fixture.state(batch).canAllow)
        var failRead = true
        val original = fixture.readDirectory
        fixture.readDirectory = {
            if (failRead) throw httpError(503, retryAfterSeconds = 0)
            original()
        }
        fixture.emitDirectoryChange()
        fixture.advance(10.seconds)
        assertEquals(DirectoryStatus.Failed, fixture.directoryStatus)
        assertEquals(Status.Ready, fixture.status(batch))
        assertTrue(fixture.state(batch).hasLoadedDirectory)

        failRead = false
        fixture.emitDirectoryChange()
        assertTrue(fixture.state(batch).canAllow)
    }

    @Test
    fun selectedDurationPersistsAcrossOffscreenDeactivateAndResetsOnClearOrGrant() =
        runFixture { fixture ->
            fixture.servicePolicies =
                listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
            val card = serviceRequest(RemoteDeviceService.EXEC, callbackPrompt = null)

            fixture.activate(card)
            assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).selectedDuration)

            fixture.model.selectDuration(card, RemoteDeviceDuration.HOURS_24)
            assertEquals(RemoteDeviceDuration.HOURS_24, fixture.state(card).selectedDuration)

            fixture.model.deactivate(card)
            fixture.activate(card)
            assertEquals(RemoteDeviceDuration.HOURS_24, fixture.state(card).selectedDuration)

            fixture.model.clearChosenDuration(card)
            assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).selectedDuration)

            fixture.model.selectDuration(card, RemoteDeviceDuration.DAYS_7)
            assertEquals(RemoteDeviceDuration.DAYS_7, fixture.state(card).selectedDuration)
            fixture.model.allow(card, RemoteDeviceDuration.DAYS_7)
            fixture.run()
            assertEquals(Status.Allowed, fixture.status(card))
            assertFalse(fixture.state(card).canContinue)
            assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).selectedDuration)
        }

    @Test
    fun permanentlyUnavailableBatchDoesNotBlockNextBatch() = runFixture { fixture ->
        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
        val single = serviceRequest(RemoteDeviceService.CONTROL)
        // Same key as single makes this batch permanently unavailable on activate().
        val conflictingBatch = batchRequest(single).copy(actionId = single.actionId)
        val validBatch = batchRequest(single).copy(actionId = "valid-batch-action")

        fixture.activate(single)
        assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)

        fixture.activate(conflictingBatch)
        assertEquals(Status.Unavailable, fixture.status(conflictingBatch))

        fixture.activate(validBatch)
        assertTrue(fixture.state(validBatch).hasLoadedDirectory)
        assertTrue(fixture.state(validBatch).canAllow)
    }

    @Test
    fun continueAccessResetsChosenDurationAfterExternalGrant() = runFixture { fixture ->
        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
        val card = serviceRequest(RemoteDeviceService.EXEC)

        fixture.activate(card)
        fixture.model.selectDuration(card, RemoteDeviceDuration.HOURS_24)
        assertEquals(RemoteDeviceDuration.HOURS_24, fixture.state(card).selectedDuration)

        // Grant externally, fail follow-up, then revoke -> duration resets to default 1h.
        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ALLOW))
        fixture.emitDirectoryChange()
        assertEquals(Status.Allowed, fixture.status(card))
        assertTrue(fixture.state(card).canContinue)

        fixture.beforeSend = { throw networkError() }
        fixture.continueAccess(card)
        assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).selectedDuration)

        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
        fixture.emitDirectoryChange()
        assertEquals(Status.Ready, fixture.status(card))
        assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).selectedDuration)
    }

    @Test
    fun forbidden403EvictsCachedDirectoryAndStopsPendingRefreshes() = runFixture { fixture ->
        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
        val single = serviceRequest(RemoteDeviceService.CONTROL)
        val batch = batchRequest(single)
        fixture.activate(single, batch)
        assertTrue(fixture.state(single).canAllow)
        assertTrue(fixture.state(batch).canAllow)

        val directoryGate = CompletableDeferred<Unit>()
        var directoryCalls = 0
        fixture.readDirectory = {
            directoryCalls++
            directoryGate.await()
            throw httpError(403)
        }
        fixture.emitDirectoryChange()
        fixture.run()
        // Overlapping invalidation during in-flight 403 must be dropped once 403 settles.
        fixture.emitDirectoryChange()
        directoryGate.complete(Unit)
        fixture.run()

        assertEquals(1, directoryCalls)
        assertEquals(DirectoryStatus.Failed, fixture.directoryStatus)
        assertFalse(fixture.state(single).hasLoadedDirectory)
        assertFalse(fixture.state(single).canAllow)
        assertFalse(fixture.state(batch).hasLoadedDirectory)
        assertFalse(fixture.state(batch).canAllow)
    }

    @Test
    fun emptyDurationIntersectionResolvesToUnavailableUnlessAlreadyActive() =
        runFixture { fixture ->
            val secondDeviceId = "22222222-2222-4222-8222-222222222222"
            var secondAction = RemoteWireAction.ASK
            var firstAction = RemoteWireAction.ASK
            fixture.readDirectory = {
                RemoteDeviceDirectorySnapshot(
                    listOf(
                        RemoteDeviceDirectoryEntry(
                            id = request.deviceId,
                            displayName = "Alpha Mac",
                            accessAllowed = true,
                            batchAccess = true,
                            services = listOf(servicePolicy(RemoteWireService.EXEC, firstAction)),
                            accessDurations = listOf("1h"),
                        ),
                        RemoteDeviceDirectoryEntry(
                            id = secondDeviceId,
                            displayName = "Beta Mac",
                            accessAllowed = true,
                            batchAccess = true,
                            services = listOf(servicePolicy(RemoteWireService.EXEC, secondAction)),
                            accessDurations = listOf("24h"),
                        ),
                    ),
                )
            }
            val firstItem =
                RemoteBatchItem(
                    request.deviceId,
                    RemoteDeviceService.CONTROL,
                    "Build",
                    listOf(RemoteDeviceService.EXEC),
                )
            val secondItem =
                RemoteBatchItem(
                    secondDeviceId,
                    RemoteDeviceService.CONTROL,
                    "Test",
                    listOf(RemoteDeviceService.EXEC),
                )
            val batch =
                serviceRequest(RemoteDeviceService.CONTROL)
                    .copy(
                        actionId = "disjoint-batch",
                        batch = RemoteBatch("[]", listOf(firstItem, secondItem)),
                    )

            fixture.activate(batch)
            assertEquals(Status.Unavailable, fixture.status(batch))
            assertTrue(fixture.state(batch).durations.isEmpty())
            assertFalse(fixture.state(batch).canAllow)

            // Single device with empty accessDurations also becomes Unavailable when not active,
            // and Allowed when already granted.
            val single = serviceRequest(RemoteDeviceService.EXEC)
            fixture.readDirectory = {
                RemoteDeviceDirectorySnapshot(
                    listOf(
                        RemoteDeviceDirectoryEntry(
                            id = request.deviceId,
                            displayName = "Alpha Mac",
                            accessAllowed = true,
                            services = listOf(servicePolicy(RemoteWireService.EXEC, firstAction)),
                            accessDurations = emptyList(),
                        ),
                    ),
                )
            }
            fixture.emitDirectoryChange()
            fixture.activate(single)
            assertEquals(Status.Unavailable, fixture.status(single))

            firstAction = RemoteWireAction.ALLOW
            fixture.emitDirectoryChange()
            assertEquals(Status.Allowed, fixture.status(single))
            assertTrue(fixture.state(single).canContinue)
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class RemoteDeviceActionFixture {
    protected val request =
        RemoteDeviceRequest(
            "01a24a49-3810-796a-a869-67ff8a19c3ee",
            "11111111-1111-4111-8111-111111111111",
            "22222222-2222-4222-8222-222222222222",
            "Check build",
            "Continue the device check",
        )

    protected data class RecordedFollowupSend(
        val threadId: String,
        val clientEventId: String,
        val chatThreadSortEventId: String,
        val prompt: String,
    )

    protected class Fixture(
        private val request: RemoteDeviceRequest,
        val clock: Clock,
        private val scope: TestScope? = null,
    ) : RemoteDeviceActionService, ConversationActionContinuation, AutoCloseable {
        private val ownerScopes = mutableListOf<CoroutineScope>()
        val directoryChanges = MutableSharedFlow<Unit>()
        private val receipts =
            MutableStateFlow<Map<Pair<String, String>, FollowupDelivery>>(emptyMap())
        val grants = mutableListOf<Pair<String, String>>()
        val serviceGrants = mutableListOf<Triple<String, RemoteDeviceAccessTarget, String>>()
        val sends = mutableListOf<RecordedFollowupSend>()
        val refreshedChats = mutableListOf<String>()
        var beforeGrant: suspend () -> Unit = {}
        var beforeServiceGrant: suspend (RemoteDeviceAccessTarget) -> Unit = {}
        var beforeSend: suspend () -> Unit = {}
        var onSessionFailure: (ApiFailure) -> Unit = {
            throw AssertionError("Unexpected session failure", it)
        }
        private var grantConfirmed = false
        var unifiedAccess: Boolean? = null
        var servicePolicies: List<RemoteDeviceServicePolicy>? = null
        var resourcePolicy: RemoteDeviceResourcePolicy? = null
        var readDirectory: suspend () -> RemoteDeviceDirectorySnapshot = {
            directory(
                "Desktop",
                granted = grantConfirmed,
                services = servicePolicies,
                resourcePolicy = resourcePolicy,
                unifiedAccess = unifiedAccess,
            )
        }
        var directoryReads = 0
        var readPresence: suspend (String) -> RemoteDeviceHostLiveState = {
            error("Unexpected host $it")
        }
        var directoryChangedCallbacks = 0
        val model = newOwner()

        fun newOwner(): RemoteDeviceActionModel {
            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            ownerScopes += ownerScope
            val created =
                RemoteDeviceActionModel(
                    this,
                    this,
                    ownerScope,
                    { refreshedChats += it },
                    { onSessionFailure(it) },
                    clock = clock,
                    onDirectoryChanged = { directoryChangedCallbacks++ },
                )
            ownerScope.launch { directoryChanges.collect { created.onDirectoryInvalidated() } }
            return created
        }

        fun state(request: RemoteDeviceRequest) = model.currentState(request, clock.now())

        fun status(request: RemoteDeviceRequest) = state(request).status

        fun followup(request: RemoteDeviceRequest) = state(request).followup

        fun entry(request: RemoteDeviceRequest) = model.state.value.entries[request.key]

        val directoryStatus: DirectoryStatus
            get() = model.state.value.directoryStatus

        fun deviceName(deviceId: String = request.deviceId) =
            model.state.value.devices[deviceId]?.displayName

        fun run() = checkNotNull(scope).runCurrent()

        fun advance(millis: Long) {
            checkNotNull(scope).advanceTimeBy(millis)
            run()
        }

        fun advance(duration: Duration) {
            checkNotNull(scope).advanceTimeBy(duration)
            run()
        }

        fun activate(vararg requests: RemoteDeviceRequest) {
            requests.forEach(model::activate)
            run()
        }

        fun allow(vararg requests: RemoteDeviceRequest) {
            requests.forEach(model::allow)
            run()
        }

        fun continueAccess(request: RemoteDeviceRequest) {
            model.continueAccess(request)
            run()
        }

        suspend fun emitDirectoryChange() {
            directoryChanges.emit(Unit)
            run()
        }

        fun recordHistory(
            threadId: String = request.threadId,
            actionId: String = request.actionId,
            delivery: FollowupDelivery = FollowupDelivery.Sent,
        ) {
            receipts.value =
                receipts.value +
                    ((threadId.lowercase(Locale.ROOT) to actionId.lowercase(Locale.ROOT)) to
                        delivery)
            run()
        }

        override fun recorded(threadId: String, actionId: String): FollowupDelivery? =
            receipts.value[threadId.lowercase(Locale.ROOT) to actionId.lowercase(Locale.ROOT)]

        override fun observeRecorded(threadId: String, actionId: String): Flow<FollowupDelivery?> =
            receipts
                .map { it[threadId.lowercase(Locale.ROOT) to actionId.lowercase(Locale.ROOT)] }
                .distinctUntilChanged()

        override suspend fun send(
            threadId: String,
            actionId: String,
            prompt: String,
            sortEventId: String,
        ): FollowupDelivery {
            recorded(threadId, actionId)?.let {
                return it
            }
            sends += RecordedFollowupSend(threadId, actionId, sortEventId, prompt)
            beforeSend()
            return recorded(threadId, actionId) ?: FollowupDelivery.Sent
        }

        fun setDirectory(
            name: String = "Desktop",
            granted: Boolean = false,
            expiry: Instant? = null,
        ) {
            readDirectory = { directory(name, granted = granted, expiry = expiry) }
        }

        fun directory(
            name: String,
            granted: Boolean = false,
            expiry: Instant? = null,
            services: List<RemoteDeviceServicePolicy>? = null,
            resourcePolicy: RemoteDeviceResourcePolicy? = null,
            unifiedAccess: Boolean? = null,
        ) =
            RemoteDeviceDirectorySnapshot(
                listOf(
                    RemoteDeviceDirectoryEntry(
                        request.deviceId,
                        name,
                        granted,
                        expiry?.toString(),
                        services = services,
                        resourcePolicy = resourcePolicy,
                        unifiedAccess = unifiedAccess,
                    ),
                ),
            )

        override suspend fun remoteDeviceDirectory(): RemoteDeviceDirectorySnapshot {
            directoryReads++
            return readDirectory()
        }

        override suspend fun hostPresence(hostId: String) = readPresence(hostId)

        override suspend fun approveRemoteConnection(
            threadId: String,
            deviceId: String,
        ): ApprovedRemoteDevice {
            grants += threadId to deviceId
            beforeGrant()
            grantConfirmed = true
            return ApprovedRemoteDevice(
                deviceId,
                "Desktop",
                true,
                (clock.now() + 1.hours).toString(),
            )
        }

        override suspend fun approveRemoteDeviceService(
            deviceId: String,
            target: RemoteDeviceAccessTarget,
            threadId: String,
            duration: RemoteDeviceDuration,
            batch: ai.okou.android.chat.RemoteDeviceRequest?,
        ) {
            serviceGrants += Triple(deviceId, target, threadId)
            beforeServiceGrant(target)
            val expiresAt = (clock.now() + 1.hours).toString()
            if (target != RemoteDeviceAccessTarget.RESOURCES) {
                servicePolicies = servicePolicies?.map { policy ->
                    val matched =
                        when (target) {
                            RemoteDeviceAccessTarget.MAC -> true
                            RemoteDeviceAccessTarget.CONTROL ->
                                policy.service != RemoteWireService.FORWARD
                            RemoteDeviceAccessTarget.EXEC ->
                                policy.service == RemoteWireService.EXEC
                            RemoteDeviceAccessTarget.FS -> policy.service == RemoteWireService.FS
                            RemoteDeviceAccessTarget.FORWARD ->
                                policy.service == RemoteWireService.FORWARD
                            RemoteDeviceAccessTarget.DESKTOP ->
                                policy.service == RemoteWireService.DESKTOP
                            RemoteDeviceAccessTarget.RESOURCES -> false
                        }
                    if (matched) {
                        policy.copy(action = RemoteWireAction.ALLOW, expiresAt = expiresAt)
                    } else policy
                }
            }
            if (
                target == RemoteDeviceAccessTarget.MAC ||
                    target == RemoteDeviceAccessTarget.CONTROL ||
                    target == RemoteDeviceAccessTarget.RESOURCES
            ) {
                resourcePolicy =
                    resourcePolicy?.copy(
                        action = RemoteWireAction.ALLOW,
                        expiresAt = expiresAt,
                    )
            }
        }

        override fun close() {
            ownerScopes.forEach { it.cancel() }
            ownerScopes.clear()
        }
    }

    protected fun runFixture(block: suspend TestScope.(Fixture) -> Unit) = runTest {
        withFixture { block(it) }
    }

    protected fun noFollowupRequest(actionId: String = request.actionId) =
        request.copy(actionId = actionId, callbackPrompt = null)

    protected fun serviceRequest(
        service: RemoteDeviceService = RemoteDeviceService.EXEC,
        callbackPrompt: String? = request.callbackPrompt,
        actionId: String = request.actionId,
    ) = request.copy(actionId = actionId, callbackPrompt = callbackPrompt, service = service)

    protected fun batchRequest(
        single: RemoteDeviceRequest,
        actionId: String = "batch-action",
    ): RemoteDeviceRequest {
        val item =
            RemoteBatchItem(
                single.deviceId,
                RemoteDeviceService.CONTROL,
                single.reason,
                listOf(RemoteDeviceService.EXEC),
            )
        return single.copy(actionId = actionId, batch = RemoteBatch("[]", listOf(item)))
    }

    protected fun servicePolicy(
        service: RemoteWireService,
        action: RemoteWireAction,
        expiresAt: String? = null,
    ) = RemoteDeviceServicePolicy(service, action, expiresAt)

    protected fun resourcePolicy(
        action: RemoteWireAction,
        expiresAt: String? = null,
    ) = RemoteDeviceResourcePolicy(action, expiresAt)

    protected fun unifiedPolicies(
        action: RemoteWireAction = RemoteWireAction.ASK,
        expiresAt: String? = null,
    ) =
        listOf(
                RemoteWireService.EXEC,
                RemoteWireService.FS,
                RemoteWireService.FORWARD,
                RemoteWireService.DESKTOP,
            )
            .map { servicePolicy(it, action, expiresAt) }

    protected fun Fixture.enableUnified(
        services: List<RemoteDeviceServicePolicy>? = unifiedPolicies(),
        resource: RemoteDeviceResourcePolicy? = null,
    ) {
        unifiedAccess = true
        servicePolicies = services
        resourcePolicy = resource
    }

    protected fun httpError(code: Int, message: String? = null, retryAfterSeconds: Long? = null) =
        ApiFailure.Http(code, null, message, retryAfterSeconds)

    protected fun networkError(message: String = "offline") =
        ApiFailure.Network(IOException(message))

    protected suspend fun TestScope.withFixture(block: suspend (Fixture) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val start = Clock.System.now()
            val clock =
                object : Clock {
                    override fun now() = start + testScheduler.currentTime.milliseconds
                }
            Fixture(request, clock, this).use { block(it) }
        } finally {
            Dispatchers.resetMain()
        }
    }
}

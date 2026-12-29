package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.chat.FollowupDelivery as Delivery
import ai.okou.android.chat.FollowupState as Followup
import ai.okou.android.chat.RemoteDeviceAccessTarget as Target
import ai.okou.android.chat.RemoteDeviceActionModel.ApprovalState
import ai.okou.android.chat.RemoteDeviceActionModel.BatchCardAction
import ai.okou.android.chat.RemoteDeviceActionModel.CardState
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.chat.RemoteDeviceService as DeviceService
import ai.okou.android.chat.RemoteWireService as WireService
import ai.okou.android.remotedevices.*
import java.io.IOException
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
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
            runStep { model.deactivate(card) }
        }
        val cards = (1..65).map { inFlight.copy(actionId = "card-$it") }
        cards.take(64).forEach(::cancelOffscreen)
        model.activate(cards.first())
        model.deactivate(cards.first())
        cancelOffscreen(cards.last())
        assertEquals(ApprovalState.Cancelled, fixture.entry(cards.first())?.approval)
        assertNull(fixture.entry(cards[1]))
        assertEquals(ApprovalState.Submitting, fixture.entry(inFlight)?.approval)

        runStep { holdGrant.complete(Unit) }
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
            runStep { holdGrant.complete(Unit) }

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
            runStep { reopened.activate(request) }
            val actualFollowup = reopened.currentState(request, fixture.clock.now()).followup
            assertEquals(Followup.Sent, actualFollowup)
            runStep { reopened.allow(reopened.currentState(request).choice) }
            assertEachCount(1, fixture.grants.size, fixture.sends.size)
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
            assertEquals(Followup.Failed, fixture.followup(request))
            assertTrue(fixture.state(request).canContinue)
            assertEquals(listOf(unauthorized), reported)
            assertEachCount(1, fixture.grants.size, fixture.sends.size)
            assertTrue(fixture.refreshedChats.isEmpty())

            fixture.beforeSend = {}
            fixture.continueAccess(request)
            assertAllowedAndSent(fixture, request)
            assertEquals(1, fixture.grants.size)
            val expected = listOf(request.actionId, request.actionId)
            assertEquals(expected, fixture.sends.map { it.clientEventId })
            assertEquals(listOf(request.threadId), fixture.refreshedChats)
        }

    @Test
    fun rejectedAndRevokedHistoryReceiptsSettleWithoutGrantOrSend() = runTest {
        listOf(Delivery.Rejected to Followup.Rejected, Delivery.Revoked to Followup.Revoked)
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
            assertEachCount(1, fixture.directoryReads, fixture.grants.size)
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

    private fun TestScope.observeCard(
        fixture: Fixture,
        card: RemoteDeviceRequest,
    ): List<CardState> {
        val observed = mutableListOf<CardState>()
        backgroundScope.launch { fixture.model.observe(card).toList(observed) }
        runCurrent()
        return observed
    }

    @Test
    fun continueDoesNotSendOrGrantAfterTheExistingGrantExpires() = runFixture { fixture ->
        fixture.setDirectory(granted = true, expiry = fixture.clock.now() + 1.seconds)
        fixture.activate(request)
        val observed = observeCard(fixture, request)

        // Tap at the deadline before the scheduled expiry has run.
        advanceTimeBy(1_000)
        assertTrue(observed.last().canContinue)
        fixture.continueAccess(request)

        assertEquals(Status.Ready, observed.last().status)
        assertEquals(Status.Ready, fixture.status(request))
        assertFalse(fixture.state(request).canContinue)
        assertNoWrites(fixture)
    }

    @Test
    fun openCardExpiresAfterAnotherCopyLeavesWithoutRefreshingOrTapping() = runFixture { fixture ->
        fixture.setDirectory(granted = true, expiry = fixture.clock.now() + 1.seconds)
        fixture.activate(request, request)
        val observed = observeCard(fixture, request)
        val duplicate = mutableListOf<CardState>()
        val other = backgroundScope.launch { fixture.model.observe(request).toList(duplicate) }
        runCurrent()
        assertTrue(duplicate.single().canContinue)
        other.cancel()
        fixture.model.deactivate(request)

        fixture.advance(999)
        assertTrue(observed.single().canContinue)
        fixture.advance(1)
        assertEquals(listOf(Status.Allowed, Status.Ready), observed.map { it.status })
        assertFalse(observed.last().canContinue)
        assertTrue(observed.last().canAllow)
        assertEachCount(1, duplicate.size, fixture.directoryReads)
        assertNoWrites(fixture)
    }

    @Test
    fun renewedGrantReplacesTheDeadlineOnTheSameCollector() = runFixture { fixture ->
        val start = fixture.clock.now()
        fixture.setDirectory(granted = true, expiry = start + 1.seconds)
        fixture.activate(request)
        val observed = observeCard(fixture, request)
        fixture.advance(500)
        assertTrue(observed.single().canContinue)

        fixture.setDirectory(granted = true, expiry = start + 2.seconds)
        fixture.emitDirectoryChange()
        fixture.advance(1_499)
        assertTrue(observed.all { it.status == Status.Allowed })
        assertTrue(observed.last().canContinue)
        fixture.advance(1)
        assertTrue(observed.last().canAllow)
        assertEquals(2, fixture.directoryReads)
        assertNoWrites(fixture)
    }

    private fun controlAndNetworkBatch(): RemoteDeviceRequest {
        val control =
            RemoteBatchItem(
                request.deviceId,
                DeviceService.CONTROL,
                request.reason,
                listOf(DeviceService.EXEC, DeviceService.RESOURCES),
            )
        val network =
            RemoteBatchItem(
                request.deviceId,
                DeviceService.NETWORK,
                request.reason,
                listOf(DeviceService.FORWARD),
            )
        return serviceRequest(control.service)
            .copy(batch = RemoteBatch("[]", listOf(control, network)))
    }

    @Test
    fun openBatchLosesNetworkThenControlAtTheResourceDeadline() = runFixture { fixture ->
        val start = fixture.clock.now()
        fixture.servicePolicies =
            listOf(
                servicePolicy(WireService.EXEC, RemoteWireAction.ALLOW),
                servicePolicy(
                    WireService.FORWARD,
                    RemoteWireAction.ALLOW,
                    (start + 1.seconds).toString(),
                ),
            )
        fixture.resourcePolicy =
            resourcePolicy(RemoteWireAction.ALLOW, (start + 2.seconds).toString())
        val batch = controlAndNetworkBatch()
        fixture.activate(batch)
        val observed = observeCard(fixture, batch)
        assertTrue(observed.single().canContinue)

        fixture.advance(1_000)
        assertEquals(BatchCardAction.Review, observed.last().batchCardAction)
        assertEquals(DeviceService.CONTROL, observed.last().granted.single().service)
        fixture.advance(1_000)
        assertTrue(observed.last().granted.isEmpty())
        assertTrue(observed.last().canAllow)
        assertEquals(1, fixture.directoryReads)
        assertNoWrites(fixture)
    }

    @Test
    fun revocationStopsBatchExpiryWhileApprovalIsPending() = runFixture { fixture ->
        val approval = CompletableDeferred<Unit>()
        fixture.beforeServiceGrant = { approval.await() }
        val expiry = fixture.clock.now() + 1.seconds
        fixture.servicePolicies =
            listOf(
                servicePolicy(WireService.EXEC, RemoteWireAction.ASK),
                servicePolicy(WireService.FORWARD, RemoteWireAction.ALLOW, expiry.toString()),
            )
        fixture.resourcePolicy = resourcePolicy(RemoteWireAction.ASK)
        val batch = controlAndNetworkBatch()
        fixture.activate(batch)
        val observed = observeCard(fixture, batch)
        fixture.allow(batch)
        fixture.recordHistory(actionId = batch.actionId, delivery = Delivery.Revoked)
        assertEquals(Status.Approving, observed.last().status)
        assertEquals(DeviceService.NETWORK, observed.last().granted.single().service)

        val count = observed.size
        fixture.advance(1_000)
        assertEquals(count, observed.size)
        assertEquals(1, fixture.directoryReads)
        runStep { approval.complete(Unit) }
        assertEquals(Followup.Revoked, observed.last().followup)
        assertEquals(1, fixture.serviceGrants.size)
        assertEquals(2, fixture.directoryReads)
        assertTrue(fixture.sends.isEmpty())
    }

    @Test
    fun recordedBatchReceiptStopsPendingGrantExpiry() = runFixture { fixture ->
        val batch = batchRequest(serviceRequest(DeviceService.CONTROL))
        val expiry = fixture.clock.now() + 1.seconds
        fixture.servicePolicies =
            listOf(servicePolicy(WireService.EXEC, RemoteWireAction.ALLOW, expiry.toString()))
        fixture.activate(batch)
        val observed = observeCard(fixture, batch)
        assertTrue(observed.single().canContinue)
        fixture.recordHistory(actionId = batch.actionId)
        assertEquals(Followup.Sent, observed.last().followup)

        fixture.advance(1_000)
        assertEquals(listOf(Followup.Idle, Followup.Sent), observed.map { it.followup })
        assertEquals(1, fixture.directoryReads)
        assertNoWrites(fixture)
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
            runStep { fixture.readDirectory = { firstRead.await() } }
            fixture.emitDirectoryChange()
            assertEquals(0, fixture.directoryReads)

            val noFollowup = noFollowupRequest()
            fixture.activate(noFollowup)
            assertEquals(1, fixture.directoryReads)
            fixture.emitDirectoryChange()
            fixture.setDirectory("Renamed desktop")
            runStep { firstRead.complete(fixture.directory("Desktop")) }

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
        runStep { approve.complete(Unit) }
        assertEquals(Status.Allowed, fixture.status(noFollowup))

        runStep { oldDirectory.complete(fixture.directory("Desktop")) }
        assertEquals(Status.Allowed, fixture.status(noFollowup))
        assertEquals(2, fixture.directoryReads)

        fixture.setDirectory()
        fixture.emitDirectoryChange()
        assertEquals(Status.Ready, fixture.status(noFollowup))
        assertEquals(3, fixture.directoryReads)
        assertEquals(1, fixture.grants.size)
    }

    @Test
    fun queuedReadRemovesAnotherDeviceWithoutRevertingAConcurrentGrant() = runFixture { fixture ->
        val card = noFollowupRequest()
        val other = card.copy(deviceId = "other", actionId = "other-action")
        val device = fixture.directory("Desktop").devices.single()
        val both = directorySnapshot(device, device.copy(id = other.deviceId))
        val grant = SuspendGate()
        val last = SuspendGate()
        val followUp = SuspendGate()
        fixture.beforeGrant = grant::hold
        fixture.readDirectory = {
            when (fixture.directoryReads) {
                1 -> both
                2,
                3 -> throw httpError(429, retryAfter = 0)
                4 -> {
                    last.hold()
                    both
                }
                else -> {
                    followUp.hold()
                    directorySnapshot(device)
                }
            }
        }
        completeOnExit(grant.release, last.release, followUp.release) {
            fixture.activate(card, other)
            assertTrue(fixture.state(other).canAllow)
            fixture.allow(card)
            fixture.emitDirectoryChange()
            assertTrue(last.started.isCompleted)
            fixture.emitDirectoryChange()
            runStep { last.release.complete(Unit) }
            assertTrue(followUp.started.isCompleted)
            runStep { grant.release.complete(Unit) }
            assertFalse(fixture.state(other).canAllow)
        }
        runCurrent()

        assertEquals(5, fixture.directoryReads)
        assertEquals(Status.Allowed, fixture.status(card))
        assertEquals(Status.Unavailable, fixture.status(other))
        assertFalse(fixture.state(other).canAllow)

        fixture.emitDirectoryChange()
        assertTrue(fixture.state(card).canAllow)
    }

    @Test
    fun grantCannotEnableAnotherCardWhenItsReentryReadFailsOrIsCancelled() = runTest {
        for (cancel in listOf(false, true)) {
            withFixture { fixture ->
                val card = noFollowupRequest()
                val other = card.copy(deviceId = "other", actionId = "other-action")
                val device = fixture.directory("Desktop").devices.single()
                fixture.readDirectory = {
                    directorySnapshot(device, device.copy(id = other.deviceId))
                }
                val grant = SuspendGate()
                val last = SuspendGate()
                fixture.beforeGrant = grant::hold
                completeOnExit(grant.release, last.release) {
                    fixture.activate(card)
                    fixture.allow(card)
                    fixture.model.deactivate(card)
                    fixture.readDirectory = {
                        if (fixture.directoryReads == 4) {
                            last.hold()
                            if (cancel) throw CancellationException()
                        }
                        throw httpError(429, retryAfter = 0)
                    }
                    fixture.activate(other)
                    assertTrue(last.started.isCompleted)
                    runStep { grant.release.complete(Unit) }
                }
                runCurrent()

                assertEquals(4, fixture.directoryReads)
                assertEquals(Status.Allowed, fixture.status(card))
                assertEquals(!cancel, fixture.state(other).directoryFailed)
                assertFalse(fixture.state(other).canAllow)
            }
        }
    }

    @Test
    fun grantKeepsOtherCardsDisabledAfterSyncDuringBackoff() =
        grantDuringLastAttempt(syncAt = 1_000L)

    @Test
    fun grantKeepsOtherCardsDisabledAfterSyncDuringLastAttempt() =
        grantDuringLastAttempt(syncAt = 18_000L)

    private fun grantDuringLastAttempt(syncAt: Long) = runFixture { fixture ->
        val card = noFollowupRequest()
        val other = card.copy(deviceId = "other", actionId = "other-action")
        val device = fixture.directory("Desktop").devices.single()
        fixture.readDirectory = { directorySnapshot(device, device.copy(id = other.deviceId)) }
        fixture.activate(card, other)
        assertTrue(fixture.state(other).canAllow)

        val grant = SuspendGate()
        val last = SuspendGate()
        completeOnExit(grant.release, last.release) {
            fixture.beforeGrant = grant::hold
            fixture.allow(card)
            fixture.readDirectory = {
                if (fixture.directoryReads == 4) last.hold()
                throw httpError(429, retryAfter = 9)
            }
            fixture.emitDirectoryChange()
            fixture.advance(syncAt)
            fixture.emitDirectoryChange()
            fixture.advance(18_000L - syncAt)
            assertTrue(last.started.isCompleted)
            runStep { grant.release.complete(Unit) }
        }
        runCurrent()

        assertEquals(4, fixture.directoryReads)
        assertEquals(Status.Allowed, fixture.status(card))
        assertTrue(fixture.state(other).directoryFailed)
        assertFalse(fixture.state(other).canAllow)
    }

    private fun assertAllowedAndSent(fixture: Fixture, request: RemoteDeviceRequest) {
        assertEquals(Status.Allowed, fixture.status(request))
        assertEquals(Followup.Sent, fixture.followup(request))
    }
}

internal class RemoteDeviceActionServiceTest : RemoteDeviceActionFixture() {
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
                service.approveRemoteConnection(request.threadId, request.deviceId) {}
            }
            assertEquals("cancelled", connectionResult.exceptionOrNull()?.message)
            val serviceResult = runCatching {
                service.approveRemoteDeviceService(
                    request.deviceId,
                    Target.EXEC,
                    request.threadId,
                ) {}
            }
            assertEquals("cancelled", serviceResult.exceptionOrNull()?.message)
            assertEquals(2, reverifyCalls)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun everyApprovalChecksTheChoiceAfterObtainingTheToken() = runTest {
        var current = true
        withMockApiTransport(
            tokens = {
                current = false
                "test-token"
            },
        ) { server, transport ->
            val api = CanonicalRemoteDeviceActionService(transport) { current = true }
            fun requireCurrent() {
                if (!current) throw CancellationException("Choice changed")
            }
            val batch = batchRequest(serviceRequest(DeviceService.CONTROL))
            repeat(3) { server.enqueue(MockResponse().setResponseCode(403)) }
            val connection = runCatching {
                api.approveRemoteConnection(request.threadId, request.deviceId, ::requireCurrent)
            }
            val single = runCatching {
                api.approveRemoteDeviceService(
                    request.deviceId,
                    Target.EXEC,
                    request.threadId,
                    requireCurrent = ::requireCurrent,
                )
            }
            val multiple = runCatching {
                api.approveRemoteDeviceService(
                    request.deviceId,
                    Target.CONTROL,
                    request.threadId,
                    batch = batch,
                    requireCurrent = ::requireCurrent,
                )
            }
            assertEquals(0, server.requestCount)
            for (result in listOf(connection, single, multiple)) {
                assertTrue(result.exceptionOrNull() is CancellationException)
            }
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
                    """{"devices":[{"id":"$deviceId","displayName":"Build Mac","accessAllowed":true,"accessExpiresAt":null,"connections":[{"id":"$hostId","kind":"desktop","displayName":"Build Mac","lastSeenAt":"$expiry","supportsRemoteDesktop":true}],"ownerAccess":true,"supportsResources":true,"unifiedAccess":true,"services":[{"service":"exec","action":"allow","expiresAt":"$expiry"},{"service":"fs","action":"ask","expiresAt":null},{"service":"forward","action":"deny","expiresAt":null},{"service":"desktop","action":"ask","expiresAt":null}],"resourcePolicy":{"action":"ask","expiresAt":null}},{"id":"$legacyDeviceId","displayName":"Office Mac","sharedWithMe":true,"accessAllowed":false,"accessExpiresAt":null,"connections":[{"id":"$legacyDeviceId","kind":"desktop","displayName":"Office Mac","lastSeenAt":null}]}]}""",
                ),
        ) { server, api ->
            val directory = api.remoteDeviceDirectory()
            assertEquals(2, directory.devices.size)
            val desktop = directory.devices[0]
            assertEquals(deviceId, desktop.id)
            val expected =
                listOf(
                    servicePolicy(WireService.EXEC, RemoteWireAction.ALLOW, expiry),
                    servicePolicy(WireService.FS, RemoteWireAction.ASK),
                    servicePolicy(WireService.FORWARD, RemoteWireAction.DENY),
                    servicePolicy(WireService.DESKTOP, RemoteWireAction.ASK),
                )
            assertEquals(expected, desktop.services)
            assertEquals(true, desktop.unifiedAccess)
            assertEquals(resourcePolicy(RemoteWireAction.ASK), desktop.resourcePolicy)
            assertEquals(listOf(hostId), desktop.ownedDesktopHostIds)

            val legacyDevice = directory.devices[1]
            assertEquals(legacyDeviceId, legacyDevice.id)
            assertAllNull(legacyDevice.unifiedAccess, legacyDevice.services)
            assertNull(legacyDevice.resourcePolicy)
            assertEquals(emptyList<String>(), legacyDevice.ownedDesktopHostIds)
            server.assertAuthorizedRequest("GET", "/api/remote-devices/directory")

            server.enqueueBody(
                """{"id":"$hostId","displayName":"Build Mac","appVersion":"1.4.0","osVersion":"15.2","status":"offline","lastSeenAt":"$expiry"}""",
            )
            val actual = api.hostPresence(desktop.ownedDesktopHostIds.single())
            assertEquals(RemoteDeviceHostLiveState.Offline, actual)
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
            val device = api.approveRemoteConnection(threadId, deviceId) {}
            assertEquals(ApprovedRemoteDevice(deviceId, "Build Mac", true, expiry), device)
            val path = "/api/chat-threads/$threadId/remote-connection-approval"
            val body = server.assertAuthorizedJson("POST", path)
            assertEquals(setOf("deviceId"), body.keys)
            assertEquals(deviceId, body.str("deviceId"))
        }
    }

    @Test
    fun approveRemoteDeviceServicePutsSingleAndBatchApprovalPayloads() {
        val deviceId = request.deviceId
        val threadId = request.threadId
        val batch =
            batchRequest(
                serviceRequest(DeviceService.CONTROL)
                    .copy(reason = "Build", callbackPrompt = "Resume"),
                actionId = "33333333-3333-4333-8333-333333333333",
            )
        val targets =
            listOf(
                Target.CONTROL to "control",
                Target.EXEC to "exec",
                Target.FS to "fs",
                Target.FORWARD to "forward",
                Target.DESKTOP to "desktop",
                Target.RESOURCES to "resources",
                Target.MAC to "mac",
            )
        val durations = RemoteDeviceDuration.entries
        withApprovalService(
            *Array(targets.size + durations.size * 2) { MockResponse().setResponseCode(204) },
        ) { server, api ->
            val servicePath = "/api/remote-devices/$deviceId/service-access"
            for ((target, wireValue) in targets) {
                api.approveRemoteDeviceService(deviceId, target, threadId) {}
                val body = server.assertAuthorizedJson("PUT", servicePath)
                assertEquals(setOf("service", "action", "threadId"), body.keys)
                assertEquals(wireValue, body.str("service"))
                assertEquals("approve", body.str("action"))
                assertEquals(threadId, body.str("threadId"))
            }

            for (duration in durations) {
                api.approveRemoteDeviceService(deviceId, Target.EXEC, threadId, duration) {}
                val singleBody = server.assertAuthorizedJson("PUT", servicePath)
                if (duration == RemoteDeviceDuration.HOUR_1) assertNull(singleBody["expiresIn"])
                else assertEquals(duration.wireValue, singleBody.str("expiresIn"))

                api.approveRemoteDeviceService(
                    deviceId,
                    Target.CONTROL,
                    threadId,
                    duration,
                    batch,
                ) {}
                val batchBody =
                    server.assertAuthorizedJson("POST", "/api/remote-devices/batch-approval")
                assertEquals(duration.wireValue, batchBody.str("expiresIn"))
            }
        }
    }

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    private fun withApprovalService(
        vararg responses: MockResponse,
        token: String = "test-token",
        reverify: suspend () -> Unit = {},
        block: suspend (MockWebServer, CanonicalRemoteDeviceActionService) -> Unit,
    ) = runTest {
        withMockApiTransport(tokens = { token }) { server, transport ->
            responses.forEach(server::enqueue)
            block(server, CanonicalRemoteDeviceActionService(transport, reverify))
        }
    }

    private fun MockWebServer.assertAuthorizedRequest(
        method: String,
        path: String,
    ) =
        requireRequest().also { recorded ->
            assertEquals(method, recorded.method)
            assertEquals(path, recorded.path)
            assertEquals("Bearer test-token", recorded.getHeader("Authorization"))
        }

    private fun MockWebServer.assertAuthorizedJson(method: String, path: String) =
        Json.parseToJsonElement(assertAuthorizedRequest(method, path).body.readUtf8()).jsonObject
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
                assertEquals(label, Followup.Sent, fixture.followup(request))
                if (!grantFirst) {
                    fixture.setDirectory(granted = true)
                    fixture.emitDirectoryChange()
                }
                assertEquals(label, Followup.Sent, fixture.followup(request))
                assertNoWrites(fixture, label)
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
        fixture.recordHistory(delivery = Delivery.Revoked)
        runStep { response.complete(Unit) }
        assertEquals(Followup.Revoked, fixture.followup(request))
        assertEquals(Followup.Revoked, fixture.entry(request)?.followup)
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
        assertAllFalse(idleState.directoryFailed, idleState.canAllow)

        fixture.setDirectory(granted = true)
        fixture.activate(request)
        assertEquals(Status.Allowed, fixture.status(request))
        assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
        assertEquals(3, fixture.directoryReads)
        assertNoWrites(fixture)
    }

    @Test
    fun receiptDuringFailingGrantOrDirectoryRefreshSettlesWithoutLockingUnavailable() = runTest {
        for (mode in listOf("legacy-404", "unified-404", "unified-refresh-failed")) {
            val label = "mode=$mode"
            withFixture { fixture ->
                val gate = CompletableDeferred<Unit>()
                if (mode != "legacy-404") {
                    val services = listOf(servicePolicy(WireService.EXEC, RemoteWireAction.ASK))
                    fixture.enableUnified(services = services)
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

                fixture.recordHistory(request.threadId, request.actionId, Delivery.Revoked)
                gate.complete(Unit)
                fixture.advance(10.seconds)

                assertEquals(label, Followup.Revoked, fixture.followup(request))
                val entry = checkNotNull(fixture.entry(request))
                assertEquals(label, ApprovalState.Idle, entry.approval)
                assertEquals(label, Followup.Revoked, entry.followup)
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
        runStep { holdGrant.complete(Unit) }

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
        runStep { holdSend.complete(Unit) }

        repeat(2) { pass ->
            if (pass > 0) fixture.model.deactivate(followupCard)
            fixture.activate(followupCard)
            assertEquals("pass=$pass status", Status.Allowed, fixture.status(followupCard))
            assertEquals("pass=$pass followup", Followup.Failed, fixture.followup(followupCard))
        }

        fixture.beforeSend = {}
        fixture.continueAccess(followupCard)
        assertEquals(Status.Allowed, fixture.status(followupCard))
        assertEquals(Followup.Sent, fixture.followup(followupCard))
    }

    @Test
    fun initialDirectoryFailureHidesCancelUntilDirectoryLoads() = runFixture { fixture ->
        var failDirectory = true
        fixture.readDirectory = {
            if (failDirectory) throw httpError(503, retryAfter = 0)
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
        val secondGate = SuspendGate()
        fixture.readDirectory = {
            when (++calls) {
                1 -> fixture.directory("Desktop", granted = false)
                2 -> {
                    firstStarted.complete(Unit)
                    withContext(NonCancellable) {
                        releaseFirst.await()
                        throw httpError(503, retryAfter = 0)
                    }
                }
                else -> {
                    secondGate.hold()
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

        runStep { fixture.model.deactivate(request) }
        assertEquals(DirectoryStatus.Initial, fixture.directoryStatus)

        // Reactivate to start refresh #3, then let cancelled refresh #2 throw ApiFailure.
        fixture.activate(request)
        secondGate.started.await()
        assertEquals(DirectoryStatus.Loading, fixture.directoryStatus)

        runStep { releaseFirst.complete(Unit) }
        assertEquals(DirectoryStatus.Loading, fixture.directoryStatus)

        runStep { secondGate.release.complete(Unit) }
        assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
        assertEquals("Desktop Fresh", fixture.state(request).deviceName)
    }

    @Test
    fun batchAvailabilitySurvivesUnrelatedSingleCardAndFailedRefreshes() = runFixture { fixture ->
        fixture.setExecPolicy()
        val single = serviceRequest(DeviceService.CONTROL)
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
            if (failRead) throw httpError(503, retryAfter = 0)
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
            fixture.setExecPolicy()
            val card = noFollowupService()

            fixture.activate(card)
            assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).choice.duration)

            fixture.model.selectDuration(card, RemoteDeviceDuration.HOURS_24)
            assertEquals(RemoteDeviceDuration.HOURS_24, fixture.state(card).choice.duration)

            fixture.model.deactivate(card)
            fixture.activate(card)
            assertEquals(RemoteDeviceDuration.HOURS_24, fixture.state(card).choice.duration)

            fixture.model.clearChosenDuration(card)
            assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).choice.duration)

            fixture.model.selectDuration(card, RemoteDeviceDuration.DAYS_7)
            assertEquals(RemoteDeviceDuration.DAYS_7, fixture.state(card).choice.duration)
            fixture.allow(card)
            assertEquals(Status.Allowed, fixture.status(card))
            assertFalse(fixture.state(card).canContinue)
            assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).choice.duration)
        }

    @Test
    fun permanentlyUnavailableBatchDoesNotBlockNextBatch() = runFixture { fixture ->
        fixture.setExecPolicy()
        val single = serviceRequest(DeviceService.CONTROL)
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
    fun failedContinueResetsDurationButAllowsANewChoiceAfterRevocation() = runFixture { fixture ->
        fixture.setExecPolicy()
        val card = serviceRequest()

        fixture.activate(card)
        fixture.model.selectDuration(card, RemoteDeviceDuration.HOURS_24)
        assertEquals(RemoteDeviceDuration.HOURS_24, fixture.state(card).choice.duration)

        // Grant externally, fail follow-up, then revoke -> duration resets to default 1h.
        fixture.setExecPolicy(RemoteWireAction.ALLOW)
        fixture.emitDirectoryChange()
        assertEquals(Status.Allowed, fixture.status(card))
        assertTrue(fixture.state(card).canContinue)

        fixture.beforeSend = { throw networkError() }
        fixture.continueAccess(card)
        assertEquals(Followup.Failed, fixture.followup(card))
        assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).choice.duration)

        fixture.setExecPolicy()
        fixture.emitDirectoryChange()
        assertEquals(Status.Ready, fixture.status(card))
        val oneHour = fixture.state(card).choice
        assertEquals(RemoteDeviceDuration.HOUR_1, oneHour.duration)

        fixture.beforeSend = {}
        fixture.model.selectDuration(card, RemoteDeviceDuration.HOURS_24)
        assertEquals(RemoteDeviceDuration.HOURS_24, fixture.state(card).choice.duration)
        runStep { fixture.model.allow(oneHour) }
        fixture.allow(card)
        assertEquals(listOf(RemoteDeviceDuration.HOURS_24), fixture.grantDurations)
        assertEquals(Followup.Sent, fixture.followup(card))
    }

    @Test
    fun cancelledRefreshCannotEnableGrantsFromAnOlderDirectory() = runFixture { fixture ->
        fixture.activate(request)
        assertTrue(fixture.state(request).canAllow)
        fixture.readDirectory = { throw CancellationException("Refresh cancelled") }
        fixture.emitDirectoryChange()
        assertFalse(fixture.state(request).canAllow)

        fixture.setDirectory("Confirmed")
        fixture.emitDirectoryChange()
        assertTrue(fixture.state(request).canAllow)
        assertEquals("Confirmed", fixture.state(request).deviceName)
    }

    @Test
    fun directoryRetryCoversInvalidationsDuringBackoff() = runFixture { fixture ->
        val times = mutableListOf<Long>()
        fixture.readDirectory = {
            times += testScheduler.currentTime
            if (times.size == 1) throw networkError()
            fixture.directory("Recovered")
        }

        fixture.activate(request)
        fixture.advance(1_000L)
        fixture.emitDirectoryChange()
        fixture.advance(2_000L)

        assertEquals(listOf(0L, 3_000L), times)
        assertEquals("Recovered", fixture.state(request).deviceName)
        assertTrue(fixture.state(request).canAllow)
    }

    @Test
    fun lastDirectoryFailureSettlesDespiteQueuedChanges() = runFixture { fixture ->
        val times = mutableListOf<Long>()
        val lastAttempt = SuspendGate()
        fixture.readDirectory = {
            times += testScheduler.currentTime
            if (times.size == 3) lastAttempt.hold()
            throw httpError(429, retryAfter = 9)
        }

        completeOnExit(lastAttempt.release) {
            fixture.activate(request)
            fixture.advance(1_000L)
            fixture.emitDirectoryChange()
            fixture.advance(17_000L)
            assertTrue(lastAttempt.started.isCompleted)
            fixture.emitDirectoryChange()
        }
        runCurrent()

        assertEquals(listOf(0L, 9_000L, 18_000L), times)
        assertTrue(fixture.state(request).directoryFailed)

        fixture.advance(1_000L)
        fixture.setDirectory("Recovered")
        fixture.emitDirectoryChange()
        assertEquals(4, fixture.directoryReads)
        assertEquals("Recovered", fixture.state(request).deviceName)
        assertTrue(fixture.state(request).canAllow)
    }

    @Test
    fun changesDuringTheLastAttemptKeepGrantsDisabledUntilOneFollowUpSettles() =
        runFixture { fixture ->
            val times = mutableListOf<Long>()
            val retry = SuspendGate()
            val followUp = SuspendGate()
            fixture.readDirectory = {
                times += testScheduler.currentTime
                when (times.size) {
                    1,
                    2 -> throw httpError(429, retryAfter = 9)
                    3 -> retry.hold()
                    else -> followUp.hold()
                }
                fixture.directory("Desktop ${times.size}")
            }
            completeOnExit(retry.release, followUp.release) {
                fixture.activate(request)
                fixture.advance(18_000L)
                assertTrue(retry.started.isCompleted)
                repeat(2) { fixture.emitDirectoryChange() }
                runStep { retry.release.complete(Unit) }
                assertTrue(followUp.started.isCompleted)
                assertEquals(DirectoryStatus.Loading, fixture.directoryStatus)
                assertFalse(fixture.state(request).canAllow)
            }
            runCurrent()
            assertEquals(listOf(0L, 9_000L, 18_000L, 18_000L), times)
            assertEquals("Desktop 4", fixture.state(request).deviceName)
            assertTrue(fixture.state(request).canAllow)
        }

    @Test
    fun authorizationLossEvictsCachedDirectoryAndStopsPendingRefreshes() {
        val forbidden = httpError(403)
        val update = ApiFailure.UpdateRequired(RequiredUpdate("0.4.0"))
        for (failure in listOf(forbidden, httpError(401), update)) {
            runFixture { fixture ->
                fixture.setExecPolicy()
                val single = serviceRequest(DeviceService.CONTROL)
                val batch = batchRequest(single)
                fixture.activate(single, batch)
                assertTrue(fixture.state(single).canAllow)
                assertTrue(fixture.state(batch).canAllow)

                val sessions = mutableListOf<ApiFailure>()
                fixture.onSessionFailure = { sessions += it }
                val times = mutableListOf<Long>()
                val gate = SuspendGate()
                fixture.readDirectory = {
                    times += testScheduler.currentTime
                    gate.hold()
                    throw failure
                }
                completeOnExit(gate.release) {
                    fixture.emitDirectoryChange()
                    fixture.advance(1_000L)
                    fixture.emitDirectoryChange()
                }
                advanceUntilIdle()

                assertEquals(listOf(0L), times)
                assertEquals(if (failure === forbidden) emptyList() else listOf(failure), sessions)
                assertEquals(DirectoryStatus.Failed, fixture.directoryStatus)
                assertFalse(fixture.state(single).hasLoadedDirectory)
                assertFalse(fixture.state(single).canAllow)
                assertFalse(fixture.state(batch).hasLoadedDirectory)
                assertFalse(fixture.state(batch).canAllow)
            }
        }
    }

    @Test
    fun emptyDurationIntersectionResolvesToUnavailableUnlessAlreadyActive() =
        runFixture { fixture ->
            val secondDeviceId = "22222222-2222-4222-8222-222222222222"
            var firstAction = RemoteWireAction.ASK
            fun entry(
                id: String,
                name: String,
                action: RemoteWireAction,
                durations: List<String>,
                batchAccess: Boolean? = null,
            ) =
                RemoteDeviceDirectoryEntry(
                    id = id,
                    displayName = name,
                    accessAllowed = true,
                    batchAccess = batchAccess,
                    services = listOf(servicePolicy(WireService.EXEC, action)),
                    accessDurations = durations,
                )
            fun batchItem(deviceId: String, reason: String) =
                RemoteBatchItem(deviceId, DeviceService.CONTROL, reason, listOf(DeviceService.EXEC))
            fixture.readDirectory = {
                directorySnapshot(
                    entry(request.deviceId, "Alpha Mac", firstAction, listOf("1h"), true),
                    entry(secondDeviceId, "Beta Mac", RemoteWireAction.ASK, listOf("24h"), true),
                )
            }
            val batch =
                serviceRequest(DeviceService.CONTROL)
                    .copy(
                        actionId = "disjoint-batch",
                        batch =
                            RemoteBatch(
                                "[]",
                                listOf(
                                    batchItem(request.deviceId, "Build"),
                                    batchItem(secondDeviceId, "Test"),
                                ),
                            ),
                    )

            fixture.activate(batch)
            assertEquals(Status.Unavailable, fixture.status(batch))
            assertTrue(fixture.state(batch).durations.isEmpty())
            assertFalse(fixture.state(batch).canAllow)

            // Single device with empty accessDurations also becomes Unavailable when not active,
            // and Allowed when already granted.
            val single = serviceRequest()
            fixture.readDirectory = {
                directorySnapshot(entry(request.deviceId, "Alpha Mac", firstAction, emptyList()))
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
        private val receipts = MutableStateFlow<Map<Pair<String, String>, Delivery>>(emptyMap())
        val grants = mutableListOf<Pair<String, String>>()
        val serviceGrants = mutableListOf<Triple<String, Target, String>>()
        val grantDurations = mutableListOf<RemoteDeviceDuration>()
        val sends = mutableListOf<RecordedFollowupSend>()
        val refreshedChats = mutableListOf<String>()
        var reverify: suspend () -> Unit = {}
        var beforeGrant: suspend () -> Unit = {}
        var beforeServiceGrant: suspend (Target) -> Unit = {}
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
            requests.forEach { model.allow(state(it).choice) }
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
            delivery: Delivery = Delivery.Sent,
        ) {
            receipts.value =
                receipts.value +
                    ((threadId.lowercase(Locale.ROOT) to actionId.lowercase(Locale.ROOT)) to
                        delivery)
            run()
        }

        fun leaveChat() {
            receipts.value = emptyMap()
            run()
        }

        val receiptCollectors: Int
            get() = receipts.subscriptionCount.value

        override fun recorded(threadId: String, actionId: String): Delivery? =
            receipts.value[threadId.lowercase(Locale.ROOT) to actionId.lowercase(Locale.ROOT)]

        override fun observeRecorded(threadId: String, actionId: String): Flow<Delivery?> =
            receipts
                .map { it[threadId.lowercase(Locale.ROOT) to actionId.lowercase(Locale.ROOT)] }
                .distinctUntilChanged()

        override suspend fun send(
            threadId: String,
            actionId: String,
            prompt: String,
            sortEventId: String,
        ): Delivery {
            recorded(threadId, actionId)?.let {
                return it
            }
            sends += RecordedFollowupSend(threadId, actionId, sortEventId, prompt)
            beforeSend()
            return recorded(threadId, actionId) ?: Delivery.Sent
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
            directorySnapshot(
                RemoteDeviceDirectoryEntry(
                    request.deviceId,
                    name,
                    granted,
                    expiry?.toString(),
                    services = services,
                    resourcePolicy = resourcePolicy,
                    unifiedAccess = unifiedAccess,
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
            requireCurrent: () -> Unit,
        ): ApprovedRemoteDevice {
            reverify()
            requireCurrent()
            grants += threadId to deviceId
            beforeGrant()
            grantConfirmed = true
            val accessExpiresAt = (clock.now() + 1.hours).toString()
            return ApprovedRemoteDevice(deviceId, "Desktop", true, accessExpiresAt)
        }

        override suspend fun approveRemoteDeviceService(
            deviceId: String,
            target: Target,
            threadId: String,
            duration: RemoteDeviceDuration,
            batch: ai.okou.android.chat.RemoteDeviceRequest?,
            requireCurrent: () -> Unit,
        ) {
            reverify()
            requireCurrent()
            grantDurations += duration
            serviceGrants += Triple(deviceId, target, threadId)
            beforeServiceGrant(target)
            val expiresAt = (clock.now() + 1.hours).toString()
            if (target != Target.RESOURCES)
                servicePolicies = servicePolicies?.map { policy ->
                    val matched =
                        when (target) {
                            Target.MAC -> true
                            Target.CONTROL -> policy.service != WireService.FORWARD
                            Target.EXEC -> policy.service == WireService.EXEC
                            Target.FS -> policy.service == WireService.FS
                            Target.FORWARD -> policy.service == WireService.FORWARD
                            Target.DESKTOP -> policy.service == WireService.DESKTOP
                            Target.RESOURCES -> false
                        }
                    if (matched) {
                        policy.copy(action = RemoteWireAction.ALLOW, expiresAt = expiresAt)
                    } else policy
                }
            if (target == Target.MAC || target == Target.CONTROL || target == Target.RESOURCES)
                resourcePolicy =
                    resourcePolicy?.copy(action = RemoteWireAction.ALLOW, expiresAt = expiresAt)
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

    protected fun noFollowupService(
        service: DeviceService = DeviceService.EXEC,
        actionId: String = request.actionId,
    ) = serviceRequest(service, callbackPrompt = null, actionId = actionId)

    protected fun serviceRequest(
        service: DeviceService = DeviceService.EXEC,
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
                DeviceService.CONTROL,
                single.reason,
                listOf(DeviceService.EXEC),
            )
        return single.copy(actionId = actionId, batch = RemoteBatch("[]", listOf(item)))
    }

    protected fun servicePolicy(
        service: WireService,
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
        listOf(WireService.EXEC, WireService.FS, WireService.FORWARD, WireService.DESKTOP).map {
            servicePolicy(it, action, expiresAt)
        }

    protected fun Fixture.setServicePolicies(vararg policies: Pair<WireService, RemoteWireAction>) {
        servicePolicies = policies.map { (service, action) -> servicePolicy(service, action) }
    }

    protected fun Fixture.setExecPolicy(action: RemoteWireAction = RemoteWireAction.ASK) =
        setServicePolicies(WireService.EXEC to action)

    protected fun Fixture.enableUnified(
        services: List<RemoteDeviceServicePolicy>? = unifiedPolicies(),
        resource: RemoteDeviceResourcePolicy? = null,
    ) {
        unifiedAccess = true
        servicePolicies = services
        resourcePolicy = resource
    }

    protected fun assertNoWrites(fixture: Fixture, label: String = "") {
        assertTrue(label, fixture.grants.isEmpty())
        assertTrue(label, fixture.serviceGrants.isEmpty())
        assertTrue(label, fixture.sends.isEmpty())
    }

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

internal fun directorySnapshot(vararg devices: RemoteDeviceDirectoryEntry) =
    RemoteDeviceDirectorySnapshot(devices.asList())

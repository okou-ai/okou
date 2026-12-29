package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.chat.FollowupDelivery as Delivery
import ai.okou.android.chat.FollowupState as Followup
import ai.okou.android.chat.RemoteDeviceAccessTarget as Target
import ai.okou.android.chat.RemoteDeviceActionModel.ApprovalState
import ai.okou.android.chat.RemoteDeviceActionModel.CardState
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.chat.RemoteDeviceService as DeviceService
import ai.okou.android.chat.RemoteWireService as WireService
import ai.okou.android.remotedevices.*
import java.io.IOException
import java.net.URLEncoder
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
        fixture.beforeServiceGrant = { holdGrant.await() }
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
            fixture.beforeServiceGrant = { holdGrant.await() }
            fixture.activate(request)
            fixture.allow(request, request)
            assertEquals(Status.Approving, fixture.status(request))
            fixture.model.cancel(request)
            runStep { holdGrant.complete(Unit) }

            assertAllowedAndSent(fixture, request)
            assertEquals(
                listOf(Triple(request.deviceId, Target.CONTROL, request.threadId)),
                fixture.serviceGrants,
            )
            assertEquals(2, fixture.directoryReads)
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
            assertEachCount(1, fixture.serviceGrants.size, fixture.sends.size)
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
            assertEachCount(1, fixture.serviceGrants.size, fixture.sends.size)
            assertTrue(fixture.refreshedChats.isEmpty())

            fixture.beforeSend = {}
            fixture.continueAccess(request)
            assertAllowedAndSent(fixture, request)
            assertEquals(1, fixture.serviceGrants.size)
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
            beforeServiceGrant = { throw networkError("grant receipt lost") }
            activate(request)
            allow(request)
            assertEquals(Status.ApprovalFailed, status(request))
        }
        withFixture { fixture ->
            fixture.failInitialGrant()
            assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
            assertEachCount(1, fixture.directoryReads, fixture.serviceGrants.size)
            assertTrue(fixture.sends.isEmpty())

            fixture.beforeServiceGrant = {}
            fixture.allow(request)
            assertAllowedAndSent(fixture, request)
            assertEquals(2, fixture.serviceGrants.size)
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
            assertEquals(1, fixture.serviceGrants.size)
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
        fixture.beforeServiceGrant = { approve.await() }
        fixture.allow(noFollowup)
        assertEquals(Status.Approving, fixture.status(noFollowup))

        val stale = fixture.directory("Desktop")
        val oldDirectory = CompletableDeferred<RemoteDeviceDirectorySnapshot>()
        fixture.readDirectory = { oldDirectory.await() }
        fixture.emitDirectoryChange()
        fixture.readDirectory = { fixture.directory("Desktop") }
        runStep { approve.complete(Unit) }
        assertEquals(Status.Allowed, fixture.status(noFollowup))

        runStep { oldDirectory.complete(stale) }
        assertEquals(Status.Allowed, fixture.status(noFollowup))
        assertEquals(3, fixture.directoryReads)

        fixture.setDirectory()
        fixture.emitDirectoryChange()
        assertEquals(Status.Ready, fixture.status(noFollowup))
        assertEquals(4, fixture.directoryReads)
        assertEquals(1, fixture.serviceGrants.size)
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
            val serviceResult = runCatching {
                service.approveRemoteDeviceService(
                    request.deviceId,
                    Target.EXEC,
                    request.threadId,
                ) {}
            }
            assertEquals("cancelled", serviceResult.exceptionOrNull()?.message)
            val batchResult = runCatching {
                service.approveRemoteDeviceService(
                    request.deviceId,
                    Target.CONTROL,
                    request.threadId,
                    batch = batchRequest(serviceRequest(DeviceService.CONTROL)),
                ) {}
            }
            assertEquals("cancelled", batchResult.exceptionOrNull()?.message)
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
            repeat(2) { server.enqueue(MockResponse().setResponseCode(403)) }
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
            for (result in listOf(single, multiple)) {
                assertTrue(result.exceptionOrNull() is CancellationException)
            }
        }
    }

    private val batchItems =
        """
        [{"deviceId":"${request.deviceId}","service":"control","reason":"Build","operations":["exec","fs","resources"]},
         {"deviceId":"${request.deviceId}","service":"network","reason":"Preview","operations":["forward"]}]
        """
            .trimIndent()

    private fun approvalBatch(): RemoteDeviceRequest {
        val link =
            "$RemoteBatchPath?threadId=${request.threadId}&actionId=${request.actionId}" +
                "&callbackPrompt=Resume&items=${URLEncoder.encode(batchItems, "UTF-8")}"
        val url = checkNotNull(TrustedPlatformUrls.parseTrustedPlatformUrl(link))
        return classifyRemoteDeviceConversationLink(link, url, request.threadId)
            as RemoteDeviceRequest
    }

    @Test
    fun aggregateAccessCannotConfirmControlAfterAServiceWrite() {
        val deviceId = request.deviceId
        val confirmation =
            """
            {"devices":[{"id":"$deviceId","displayName":"Desktop","connections":[],
             "accessAllowed":true,"accessExpiresAt":null,"batchAccess":true}]}
            """
                .trimIndent()
        assertUnconfirmedApproval(request, confirmation) {
            val body = assertAuthorizedJson("PUT", "/api/remote-devices/$deviceId/service-access")
            assertEquals("control", body.str("service"))
        }
    }

    @Test
    fun batchCannotContinueWhenConfirmationDropsARequestedOperation() {
        val confirmation =
            """
            {"devices":[{"id":"${request.deviceId}","displayName":"Desktop","connections":[],
             "accessAllowed":true,"accessExpiresAt":null,"batchAccess":true,"unifiedAccess":true,
             "services":[{"service":"exec","action":"allow","expiresAt":null},
                         {"service":"fs","action":"allow","expiresAt":null},
                         {"service":"forward","action":"allow","expiresAt":null}]}]}
            """
                .trimIndent()
        assertUnconfirmedApproval(approvalBatch(), confirmation) {
            val body = assertAuthorizedJson("POST", "/api/remote-devices/batch-approval")
            assertEquals(request.actionId, body.str("actionId"))
            assertEquals(request.threadId, body.str("threadId"))
            assertEquals("Resume", body.str("callbackPrompt"))
            assertEquals(batchItems, body.str("items"))
        }
    }

    private fun assertUnconfirmedApproval(
        approval: RemoteDeviceRequest,
        confirmation: String,
        verifyWrite: MockWebServer.() -> Unit,
    ) = runFixture { fixture ->
        val directoryPath = "/api/remote-devices/directory"
        withMockApiTransport(tokens = { "test-token" }) { server, transport ->
            server.enqueueJson(
                """
                {"devices":[{"id":"${approval.deviceId}","displayName":"Desktop","connections":[],
                 "accessAllowed":true,"accessExpiresAt":null,"batchAccess":true,
                 "supportsResources":true,"resourcePolicy":{"action":"ask","expiresAt":null},
                 "services":[{"service":"exec","action":"ask","expiresAt":null},
                             {"service":"fs","action":"ask","expiresAt":null},
                             {"service":"forward","action":"allow","expiresAt":null}]}]}
                """
                    .trimIndent(),
            )
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueueJson(confirmation)
            val model = fixture.newOwner(CanonicalRemoteDeviceActionService(transport) {})
            model.activate(approval)
            val card = model.observe(approval).first { it.directoryStatus == DirectoryStatus.Ready }
            assertTrue(card.canAllow)
            model.allow(card.choice)
            val settled = model.observe(approval).first { it.status != Status.Approving }
            assertEquals(Status.Unavailable, settled.status)
            assertAllFalse(settled.canContinue, settled.canAllow)
            assertTrue(fixture.sends.isEmpty())
            server.assertAuthorizedRequest("GET", directoryPath)
            server.verifyWrite()
            server.assertAuthorizedRequest("GET", directoryPath)
        }
    }

    @Test
    fun serviceAndBatchApprovalsUseTheRequestedScopeAndDuration() {
        val deviceId = request.deviceId
        val threadId = request.threadId
        val batch = approvalBatch()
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
        assertEquals(1, fixture.serviceGrants.size)
    }

    @Test
    fun receiptDuringFailingGrantOrDirectoryRefreshSettlesWithoutLockingUnavailable() = runTest {
        for (failReadback in listOf(false, true)) {
            val label = "failReadback=$failReadback"
            withFixture { fixture ->
                val gate = CompletableDeferred<Unit>()
                fixture.enableUnified()
                fixture.beforeServiceGrant = {
                    if (failReadback) {
                        fixture.readDirectory = {
                            gate.await()
                            throw networkError("Offline")
                        }
                    } else {
                        gate.await()
                        throw httpError(404)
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
        val card = serviceRequest()
        fixture.setExecPolicy()
        val times = mutableListOf<Long>()
        val lastAttempt = SuspendGate()
        fixture.readDirectory = {
            times += testScheduler.currentTime
            if (times.size == 3) lastAttempt.hold()
            throw httpError(429, retryAfter = 9)
        }

        completeOnExit(lastAttempt.release) {
            fixture.activate(card)
            fixture.advance(1_000L)
            fixture.emitDirectoryChange()
            fixture.advance(17_000L)
            assertTrue(lastAttempt.started.isCompleted)
            fixture.emitDirectoryChange()
        }
        runCurrent()

        assertEquals(listOf(0L, 9_000L, 18_000L), times)
        assertTrue(fixture.state(card).directoryFailed)

        fixture.advance(1_000L)
        fixture.readDirectory = {
            fixture.directory("Recovered", services = fixture.servicePolicies)
        }
        fixture.emitDirectoryChange()
        assertEquals(4, fixture.directoryReads)
        assertEquals("Recovered", fixture.state(card).deviceName)
        assertTrue(fixture.state(card).canAllow)
    }

    @Test
    fun changesDuringTheLastAttemptKeepGrantsDisabledUntilOneFollowUpSettles() =
        runFixture { fixture ->
            val card = serviceRequest()
            fixture.setExecPolicy()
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
                fixture.directory("Desktop ${times.size}", services = fixture.servicePolicies)
            }
            completeOnExit(retry.release, followUp.release) {
                fixture.activate(card)
                fixture.advance(18_000L)
                assertTrue(retry.started.isCompleted)
                repeat(2) { fixture.emitDirectoryChange() }
                runStep { retry.release.complete(Unit) }
                assertTrue(followUp.started.isCompleted)
                assertEquals(DirectoryStatus.Loading, fixture.directoryStatus)
                assertFalse(fixture.state(card).canAllow)
            }
            runCurrent()
            assertEquals(listOf(0L, 9_000L, 18_000L, 18_000L), times)
            assertEquals("Desktop 4", fixture.state(card).deviceName)
            assertTrue(fixture.state(card).canAllow)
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
        val serviceGrants = mutableListOf<Triple<String, Target, String>>()
        val grantDurations = mutableListOf<RemoteDeviceDuration>()
        val sends = mutableListOf<RecordedFollowupSend>()
        val refreshedChats = mutableListOf<String>()
        var reverify: suspend () -> Unit = {}
        var beforeServiceGrant: suspend (Target) -> Unit = {}
        var beforeSend: suspend () -> Unit = {}
        var onSessionFailure: (ApiFailure) -> Unit = {
            throw AssertionError("Unexpected session failure", it)
        }
        var unifiedAccess: Boolean? = null
        var servicePolicies: List<RemoteDeviceServicePolicy>? =
            listOf(RemoteDeviceServicePolicy(WireService.EXEC, RemoteWireAction.ASK))
        var resourcePolicy: RemoteDeviceResourcePolicy? = null
        var readDirectory: suspend () -> RemoteDeviceDirectorySnapshot = { directory("Desktop") }
        var directoryReads = 0
        var readPresence: suspend (String) -> RemoteDeviceHostLiveState = {
            error("Unexpected host $it")
        }
        var directoryChangedCallbacks = 0
        val model = newOwner()

        fun newOwner(service: RemoteDeviceActionService = this): RemoteDeviceActionModel {
            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            ownerScopes += ownerScope
            val created =
                RemoteDeviceActionModel(
                    service,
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
            unifiedAccess = null
            servicePolicies =
                listOf(
                    RemoteDeviceServicePolicy(
                        WireService.EXEC,
                        if (granted) RemoteWireAction.ALLOW else RemoteWireAction.ASK,
                        expiry?.toString(),
                    ),
                )
            readDirectory = { directory(name) }
        }

        fun directory(
            name: String,
            services: List<RemoteDeviceServicePolicy>? = servicePolicies,
            resourcePolicy: RemoteDeviceResourcePolicy? = this.resourcePolicy,
            unifiedAccess: Boolean? = this.unifiedAccess,
        ) =
            directorySnapshot(
                RemoteDeviceDirectoryEntry(
                    request.deviceId,
                    name,
                    services = services,
                    resourcePolicy = resourcePolicy,
                    unifiedAccess = unifiedAccess,
                    batchAccess = if (unifiedAccess == true) null else true,
                ),
            )

        override suspend fun remoteDeviceDirectory(): RemoteDeviceDirectorySnapshot {
            directoryReads++
            return readDirectory()
        }

        override suspend fun hostPresence(hostId: String) = readPresence(hostId)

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
        val encoded =
            """[{"deviceId":"${item.deviceId}","service":"control","reason":"${item.reason}","operations":["exec"]}]"""
        return single.copy(actionId = actionId, batch = RemoteBatch(encoded, listOf(item)))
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

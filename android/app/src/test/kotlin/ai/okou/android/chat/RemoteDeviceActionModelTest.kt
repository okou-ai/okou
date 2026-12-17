package ai.okou.android.chat

import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RemoteDeviceAccessTarget
import ai.okou.android.api.RemoteDeviceService
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.RemoteDevice
import ai.okou.android.api.generated.RemoteDeviceDirectory
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItem
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicy
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicyAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItem
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemService
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.RemoteDeviceActionModel.ApprovalState
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal typealias RemoteWireServiceItem = RemoteDeviceDirectoryDevicesItemServicesItem

internal typealias RemoteWireService = RemoteDeviceDirectoryDevicesItemServicesItemService

internal typealias RemoteWireAction = RemoteDeviceDirectoryDevicesItemServicesItemAction

internal typealias RemoteWireResourceAction = RemoteDeviceDirectoryDevicesItemResourcePolicyAction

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

        val cards = (1..65).map { inFlight.copy(actionId = "card-$it") }
        for (card in cards.take(64)) {
            model.activate(card)
            model.cancel(card)
            model.deactivate(card)
            runCurrent()
        }
        model.activate(cards.first())
        model.deactivate(cards.first())
        val newest = cards.last()
        model.activate(newest)
        model.cancel(newest)
        model.deactivate(newest)
        runCurrent()
        assertEquals(ApprovalState.Cancelled, fixture.entry(cards.first())?.approval)
        assertEquals(null, fixture.entry(cards[1]))
        assertEquals(ApprovalState.Submitting, fixture.entry(inFlight)?.approval)

        holdGrant.complete(Unit)
        runCurrent()
        assertEquals(null, fixture.entry(inFlight))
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

            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(FollowupState.Sent, fixture.followup(request))
            assertEquals(listOf(request.threadId to request.deviceId), fixture.grants)
            val sent = fixture.sends.single()
            assertEquals(request.threadId, sent.threadId)
            assertEquals(request.actionId, sent.clientEventId)
            assertEquals(request.actionId, sent.chatThreadSortEventId)
            assertEquals(request.callbackPrompt, sent.prompt)
            assertEquals(listOf(request.threadId), fixture.refreshedChats)

            fixture.history.value = historyWithInput(request.threadId, request.actionId)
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
            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(FollowupState.Sent, fixture.followup(request))
            assertEquals(1, fixture.grants.size)
            assertEquals(
                listOf(request.actionId, request.actionId),
                fixture.sends.map { it.clientEventId },
            )
            assertEquals(listOf(request.threadId), fixture.refreshedChats)
        }

    @Test
    fun rejectedAndRevokedHistoryReceiptsSettleWithoutGrantOrSend() = runTest {
        for ((delivery, expected) in
            listOf(
                FollowupDelivery.Rejected to FollowupState.Rejected,
                FollowupDelivery.Revoked to FollowupState.Revoked,
            )) {
            withFixture { fixture ->
                fixture.history.value =
                    historyWithInput(request.threadId, request.actionId, delivery)
                fixture.activate(request)
                fixture.allow(request)
                assertEquals(expected, fixture.followup(request))
                assertTrue(fixture.sends.isEmpty())
                assertTrue(fixture.grants.isEmpty())
                assertTrue(fixture.refreshedChats.isEmpty())
            }
        }
    }

    @Test
    fun failedGrantRemainsRetryableAndRecoversOnRetryOrExternalGrant() = runTest {
        withFixture { fixture ->
            fixture.beforeGrant = { throw networkError("grant receipt lost") }
            fixture.activate(request)
            fixture.allow(request)
            assertEquals(Status.ApprovalFailed, fixture.status(request))
            assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
            assertEquals(1, fixture.directoryReads)
            assertEquals(1, fixture.grants.size)
            assertTrue(fixture.sends.isEmpty())

            fixture.beforeGrant = {}
            fixture.allow(request)
            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(FollowupState.Sent, fixture.followup(request))
            assertEquals(2, fixture.grants.size)
            assertEquals(request.actionId, fixture.sends.single().clientEventId)
        }

        withFixture { fixture ->
            fixture.beforeGrant = { throw networkError("grant receipt lost") }
            fixture.activate(request)
            fixture.allow(request)
            assertEquals(Status.ApprovalFailed, fixture.status(request))

            fixture.setDirectory(granted = true)
            fixture.emitDirectoryChange()
            assertEquals(Status.Allowed, fixture.status(request))
            assertTrue(fixture.sends.isEmpty())

            fixture.continueAccess(request)
            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(FollowupState.Sent, fixture.followup(request))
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
        assertTrue(fixture.grants.isEmpty())
        assertTrue(fixture.sends.isEmpty())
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
        assertTrue(fixture.grants.isEmpty())
        assertTrue(fixture.sends.isEmpty())
    }

    @Test
    fun directoryInvalidationDuringAReadFetchesTheNewDirectoryAndNoReadOccursBeforeUse() =
        runFixture { fixture ->
            val firstRead = CompletableDeferred<RemoteDeviceDirectory>()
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
        assertTrue(fixture.grants.isEmpty())
        assertTrue(fixture.sends.isEmpty())
    }

    @Test
    fun olderDirectoryReadCannotReplaceConfirmedGrant() = runFixture { fixture ->
        val noFollowup = noFollowupRequest()
        fixture.activate(noFollowup)

        val approve = CompletableDeferred<Unit>()
        fixture.beforeGrant = { approve.await() }
        fixture.allow(noFollowup)
        assertEquals(Status.Approving, fixture.status(noFollowup))

        val oldDirectory = CompletableDeferred<RemoteDeviceDirectory>()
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
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceReceiptTest : RemoteDeviceActionFixture() {
    @Test
    fun sameChatHistoryReceiptSettlesBeforeOrAfterTheGrantWithoutWriting() = runTest {
        for (grantFirst in listOf(true, false)) {
            withFixture { fixture ->
                fixture.activate(request)
                if (grantFirst) {
                    fixture.setDirectory(granted = true)
                    fixture.emitDirectoryChange()
                    assertEquals(Status.Allowed, fixture.status(request))
                }
                fixture.recordHistory(threadId = "other-chat")
                fixture.recordHistory(actionId = "other-input")
                assertEquals(
                    if (grantFirst) Status.Allowed else Status.Ready,
                    fixture.status(request),
                )

                fixture.recordHistory()
                assertEquals(FollowupState.Sent, fixture.followup(request))
                if (!grantFirst) {
                    fixture.setDirectory(granted = true)
                    fixture.emitDirectoryChange()
                }
                assertEquals(FollowupState.Sent, fixture.followup(request))
                assertTrue(fixture.sends.isEmpty())
                assertTrue(fixture.grants.isEmpty())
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

        fixture.setDirectory(granted = true)
        fixture.activate(request)
        assertEquals(Status.Allowed, fixture.status(request))
        assertEquals(3, fixture.directoryReads)
        assertTrue(fixture.sends.isEmpty())
        assertTrue(fixture.grants.isEmpty())
    }

    @Test
    fun receiptDuringFailingGrantOrDirectoryRefreshSettlesWithoutLockingUnavailable() = runTest {
        for (mode in listOf("legacy-404", "unified-404", "unified-refresh-failed")) {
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
                assertEquals(Status.Approving, fixture.status(request))

                fixture.history.value =
                    historyWithInput(request.threadId, request.actionId, FollowupDelivery.Revoked)
                gate.complete(Unit)
                fixture.advance(10.seconds)

                assertEquals(FollowupState.Revoked, fixture.followup(request))
                val entry = checkNotNull(fixture.entry(request))
                assertEquals(ApprovalState.Idle, entry.approval)
                assertEquals(FollowupState.Revoked, entry.followup)
                assertTrue(fixture.sends.isEmpty())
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

        fixture.activate(followupCard)
        assertEquals(Status.Allowed, fixture.status(followupCard))
        assertEquals(FollowupState.Failed, fixture.followup(followupCard))

        fixture.model.deactivate(followupCard)
        fixture.activate(followupCard)
        assertEquals(Status.Allowed, fixture.status(followupCard))
        assertEquals(FollowupState.Failed, fixture.followup(followupCard))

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
        fixture.model.activate(request)
        fixture.advance(10.seconds)

        val initialFailure = fixture.state(request)
        assertFalse(initialFailure.hasLoadedDirectory)
        assertTrue(initialFailure.directoryFailed)
        assertFalse(initialFailure.canAllow)
        assertFalse(initialFailure.canCancel)

        // Once directory loads, Cancel and Allow become available.
        failDirectory = false
        fixture.emitDirectoryChange()
        val loaded = fixture.state(request)
        assertTrue(loaded.hasLoadedDirectory)
        assertFalse(loaded.directoryFailed)
        assertTrue(loaded.canAllow)
        assertTrue(loaded.canCancel)

        // Subsequent refresh failure keeps Cancel available because directory was loaded.
        failDirectory = true
        fixture.directoryChanges.emit(Unit)
        fixture.advance(10.seconds)
        val laterFailure = fixture.state(request)
        assertTrue(laterFailure.hasLoadedDirectory)
        assertTrue(laterFailure.directoryFailed)
        assertFalse(laterFailure.canAllow)
        assertTrue(laterFailure.canCancel)
    }

    @Test
    fun concurrentWritesForSameKeySerializeViaExclusiveSlot() = runFixture { fixture ->
        val holdGrant = CompletableDeferred<Unit>()
        fixture.beforeGrant = { holdGrant.await() }
        fixture.activate(request)

        fixture.allow(request)
        assertEquals(Status.Approving, fixture.status(request))

        // Concurrent allow/continue on the same key are ignored while exclusive job runs.
        fixture.model.allow(request)
        fixture.continueAccess(request)
        assertEquals(1, fixture.grants.size)
        assertTrue(fixture.sends.isEmpty())

        holdGrant.complete(Unit)
        runCurrent()
        assertEquals(1, fixture.grants.size)
        assertEquals(1, fixture.sends.size)
        assertEquals(Status.Allowed, fixture.status(request))
        assertEquals(FollowupState.Sent, fixture.followup(request))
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

    protected class Fixture(
        private val request: RemoteDeviceRequest,
        val clock: Clock,
        private val scope: TestScope? = null,
    ) : RemoteDeviceActionService, ChatComposerService by TestChatComposerService(), AutoCloseable {
        private val owners = ViewModelStore()
        val directoryChanges = MutableSharedFlow<Unit>()
        val history = MutableStateFlow(ConversationUiState())
        val grants = mutableListOf<Pair<String, String>>()
        val serviceGrants = mutableListOf<Triple<String, RemoteDeviceAccessTarget, String>>()
        val sends = mutableListOf<SendRequestVariant1>()
        val refreshedChats = mutableListOf<String>()
        var beforeGrant: suspend () -> Unit = {}
        var beforeServiceGrant: suspend (RemoteDeviceAccessTarget) -> Unit = {}
        var beforeSend: suspend () -> Unit = {}
        var onSessionFailure: (ApiFailure) -> Unit = {
            throw AssertionError("Unexpected session failure", it)
        }
        private var grantConfirmed = false
        var unifiedAccess: Boolean? = null
        var servicePolicies: List<RemoteDeviceDirectoryDevicesItemServicesItem>? = null
        var resourcePolicy: RemoteDeviceDirectoryDevicesItemResourcePolicy? = null
        var readDirectory: suspend () -> RemoteDeviceDirectory = {
            directory(
                "Desktop",
                granted = grantConfirmed,
                services = servicePolicies,
                resourcePolicy = resourcePolicy,
                unifiedAccess = unifiedAccess,
            )
        }
        var directoryReads = 0
        private var ownerCount = 0
        val model = newOwner()

        fun newOwner(): RemoteDeviceActionModel {
            val cards =
                ConversationActionCards.forTesting(
                    directoryChanges.map { ChatChanges(remoteDevices = true) },
                ) { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                this,
                                this,
                                scope,
                                { refreshedChats += it },
                                { onSessionFailure(it) },
                                clock = clock,
                                history = history,
                            ),
                    )
                }
            owners.put("owner-${ownerCount++}", cards)
            return checkNotNull(cards.remoteDeviceActions)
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
            history.value = historyWithInput(threadId, actionId, delivery)
            run()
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
            services: List<RemoteDeviceDirectoryDevicesItemServicesItem>? = null,
            resourcePolicy: RemoteDeviceDirectoryDevicesItemResourcePolicy? = null,
            unifiedAccess: Boolean? = null,
        ) =
            RemoteDeviceDirectory(
                listOf(
                    RemoteDeviceDirectoryDevicesItem(
                        request.deviceId,
                        name,
                        granted,
                        expiry?.toString(),
                        emptyList(),
                        services = services,
                        resourcePolicy = resourcePolicy,
                        unifiedAccess = unifiedAccess,
                    ),
                ),
            )

        override suspend fun remoteDeviceDirectory(): RemoteDeviceDirectory {
            directoryReads++
            return readDirectory()
        }

        override suspend fun approveRemoteConnection(
            threadId: String,
            deviceId: String,
        ): RemoteDevice {
            grants += threadId to deviceId
            beforeGrant()
            grantConfirmed = true
            return RemoteDevice(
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
        ) {
            serviceGrants += Triple(deviceId, target, threadId)
            beforeServiceGrant(target)
            val expiresAt = (clock.now() + 1.hours).toString()
            if (
                target == RemoteDeviceAccessTarget.MAC || target == RemoteDeviceAccessTarget.CONTROL
            ) {
                servicePolicies = servicePolicies?.map { policy ->
                    if (
                        target == RemoteDeviceAccessTarget.CONTROL &&
                            policy.service ==
                                RemoteDeviceDirectoryDevicesItemServicesItemService.FORWARD
                    )
                        return@map policy
                    policy.copy(
                        action = RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                        expiresAt = expiresAt,
                    )
                }
                resourcePolicy =
                    resourcePolicy?.copy(
                        action = RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW,
                        expiresAt = expiresAt,
                    )
                return
            }
            if (target == RemoteDeviceAccessTarget.RESOURCES) {
                resourcePolicy =
                    resourcePolicy?.copy(
                        action = RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW,
                        expiresAt = expiresAt,
                    )
                return
            }
            val wireService =
                when (target) {
                    RemoteDeviceAccessTarget.EXEC ->
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC
                    RemoteDeviceAccessTarget.FS ->
                        RemoteDeviceDirectoryDevicesItemServicesItemService.FS
                    RemoteDeviceAccessTarget.FORWARD ->
                        RemoteDeviceDirectoryDevicesItemServicesItemService.FORWARD
                    RemoteDeviceAccessTarget.DESKTOP ->
                        RemoteDeviceDirectoryDevicesItemServicesItemService.DESKTOP
                    RemoteDeviceAccessTarget.RESOURCES,
                    RemoteDeviceAccessTarget.CONTROL,
                    RemoteDeviceAccessTarget.MAC -> error("Handled above")
                }
            servicePolicies = servicePolicies?.map { policy ->
                if (policy.service == wireService) {
                    policy.copy(
                        action = RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                        expiresAt = expiresAt,
                    )
                } else {
                    policy
                }
            }
        }

        override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
            sends += request
            beforeSend()
            return AcceptedInput(checkNotNull(request.threadId))
        }

        override fun close() = owners.clear()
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

    protected fun servicePolicy(
        service: RemoteWireService,
        action: RemoteWireAction,
        expiresAt: String? = null,
    ) = RemoteDeviceDirectoryDevicesItemServicesItem(service, action, expiresAt)

    protected fun resourcePolicy(
        action: RemoteWireResourceAction,
        expiresAt: String? = null,
    ) = RemoteDeviceDirectoryDevicesItemResourcePolicy(action, expiresAt)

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
        services: List<RemoteWireServiceItem>? = unifiedPolicies(),
        resource: RemoteDeviceDirectoryDevicesItemResourcePolicy? = null,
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

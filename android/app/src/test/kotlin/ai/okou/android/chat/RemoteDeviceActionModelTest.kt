package ai.okou.android.chat

import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RemoteDeviceAccessTarget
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

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceActionModelTest : RemoteDeviceActionFixture() {
    @Test
    fun offscreenEntriesKeepInFlightApprovalsAndOnlyRecentSettledCards() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            val holdGrant = CompletableDeferred<Unit>()
            fixture.beforeGrant = { holdGrant.await() }
            val inFlight = request.copy(callbackPrompt = null)
            model.activate(inFlight)
            runCurrent()
            model.allow(inFlight)
            runCurrent()
            model.deactivate(inFlight)
            assertEquals(
                ApprovalState.Submitting,
                model.state.value.entries[inFlight.key]?.approval,
            )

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
            assertEquals(
                ApprovalState.Cancelled,
                model.state.value.entries[cards.first().key]?.approval,
            )
            assertEquals(null, model.state.value.entries[cards[1].key])
            assertEquals(
                ApprovalState.Submitting,
                model.state.value.entries[inFlight.key]?.approval,
            )

            holdGrant.complete(Unit)
            runCurrent()
            assertEquals(null, model.state.value.entries[inFlight.key])
            assertEquals(64, model.state.value.entries.size)
        }
    }

    @Test
    fun oneGrantAndContinuationSurviveDuplicateTapsAndReopeningWithRecordedHistory() = runTest {
        withFixture { fixture ->
            val holdGrant = CompletableDeferred<Unit>()
            fixture.beforeGrant = { holdGrant.await() }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            fixture.model.allow(request)
            runCurrent()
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
    }

    @Test
    fun failedFollowupRemainsRetryableWithSameIdempotentIdAndReportsSessionFailure() = runTest {
        withFixture { fixture ->
            val unauthorized = ApiFailure.Http(401, null, null, null)
            val reported = mutableListOf<ApiFailure>()
            fixture.onSessionFailure = { reported += it }
            fixture.beforeSend = { throw unauthorized }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()

            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(FollowupState.Failed, fixture.followup(request))
            assertTrue(fixture.model.currentState(request, fixture.clock.now()).canContinue)
            assertEquals(listOf(unauthorized), reported)
            assertEquals(1, fixture.grants.size)
            assertEquals(1, fixture.sends.size)
            assertTrue(fixture.refreshedChats.isEmpty())

            fixture.beforeSend = {}
            fixture.model.continueAccess(request)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(FollowupState.Sent, fixture.followup(request))
            assertEquals(1, fixture.grants.size)
            assertEquals(
                listOf(request.actionId, request.actionId),
                fixture.sends.map { it.clientEventId },
            )
            assertEquals(listOf(request.threadId), fixture.refreshedChats)
        }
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
                fixture.model.activate(request)
                runCurrent()
                fixture.model.allow(request)
                runCurrent()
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
            fixture.beforeGrant = { throw ApiFailure.Network(IOException("grant receipt lost")) }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.ApprovalFailed, fixture.status(request))
            assertEquals(DirectoryStatus.Ready, fixture.model.state.value.directoryStatus)
            assertEquals(1, fixture.directoryReads)
            assertEquals(1, fixture.grants.size)
            assertTrue(fixture.sends.isEmpty())

            fixture.beforeGrant = {}
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(FollowupState.Sent, fixture.followup(request))
            assertEquals(2, fixture.grants.size)
            assertEquals(request.actionId, fixture.sends.single().clientEventId)
        }

        withFixture { fixture ->
            fixture.beforeGrant = { throw ApiFailure.Network(IOException("grant receipt lost")) }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.ApprovalFailed, fixture.status(request))

            fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            assertTrue(fixture.sends.isEmpty())

            fixture.model.continueAccess(request)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(FollowupState.Sent, fixture.followup(request))
            assertEquals(request.actionId, fixture.sends.single().clientEventId)
            assertEquals(1, fixture.grants.size)
        }
    }

    @Test
    fun continueDoesNotSendOrGrantAfterTheExistingGrantExpires() = runTest {
        withFixture { fixture ->
            val expiry = fixture.clock.now() + 1.seconds
            fixture.readDirectory = {
                fixture.directory("Desktop", granted = true, expiry = expiry)
            }
            val observed = mutableListOf<RemoteDeviceActionModel.CardState>()
            val collector = launch { fixture.model.observe(request).collect { observed += it } }
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(Status.Allowed, observed.last().status)
            advanceTimeBy(1_000)
            runCurrent()
            fixture.model.continueAccess(request)
            runCurrent()

            assertEquals(Status.Ready, observed.last().status)
            assertEquals(Status.Ready, fixture.status(request))
            assertFalse(fixture.model.currentState(request, fixture.clock.now()).canContinue)
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.sends.isEmpty())
            collector.cancel()
        }
    }

    @Test
    fun unavailableCardDoesNotPreventVisibleSiblingFromRefreshingAFailedDirectory() = runTest {
        withFixture { fixture ->
            val valid = request.copy(actionId = "44444444-4444-4444-8444-444444444444")
            fixture.beforeGrant = {
                throw ApiFailure.Http(404, null, null, retryAfterSeconds = null)
            }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(request))
            fixture.model.deactivate(request)

            fixture.readDirectory = {
                throw ApiFailure.Http(400, null, null, retryAfterSeconds = null)
            }
            fixture.model.activate(valid)
            runCurrent()
            assertEquals(DirectoryStatus.Failed, fixture.model.state.value.directoryStatus)
            fixture.model.deactivate(valid)

            fixture.readDirectory = { fixture.directory("Updated desktop") }
            val previousReads = fixture.directoryReads
            fixture.model.activate(request)
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(previousReads, fixture.directoryReads)
            fixture.model.activate(valid)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(request))
            assertEquals(
                "Updated desktop",
                fixture.model.state.value.devices[request.deviceId]?.displayName,
            )
        }
    }

    @Test
    fun cancellationAndConflictingCopiesCannotActOnTheSameRequest() = runTest {
        withFixture { fixture ->
            val noFollowup = request.copy(callbackPrompt = null)
            val conflicting = noFollowup.copy(deviceId = "another-device")
            fixture.model.activate(noFollowup)
            fixture.model.activate(conflicting)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(noFollowup))
            assertEquals(Status.Unavailable, fixture.status(conflicting))
            fixture.model.cancel(noFollowup)
            fixture.model.allow(noFollowup)
            fixture.model.allow(conflicting)
            runCurrent()
            assertEquals(Status.Cancelled, fixture.status(noFollowup))
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.sends.isEmpty())
        }
    }

    @Test
    fun directoryInvalidationDuringAReadFetchesTheNewDirectoryAndNoReadOccursBeforeUse() = runTest {
        withFixture { fixture ->
            val firstRead = CompletableDeferred<RemoteDeviceDirectory>()
            fixture.readDirectory = { firstRead.await() }
            runCurrent()
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(0, fixture.directoryReads)

            val noFollowup = request.copy(callbackPrompt = null)
            fixture.model.activate(noFollowup)
            runCurrent()
            assertEquals(1, fixture.directoryReads)
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            fixture.readDirectory = { fixture.directory("Renamed desktop") }
            firstRead.complete(fixture.directory("Desktop"))
            runCurrent()

            assertEquals(2, fixture.directoryReads)
            assertEquals(
                "Renamed desktop",
                fixture.model.state.value.devices[request.deviceId]?.displayName,
            )
            fixture.model.allow(noFollowup)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(noFollowup))
            assertTrue(fixture.sends.isEmpty())
        }
    }

    @Test
    fun visibleCardReflectsGrantExpiryAndRevocationWithoutWriting() = runTest {
        withFixture { fixture ->
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(request))

            val second = request.copy(actionId = "44444444-4444-4444-8444-444444444444")
            fixture.model.activate(second)
            runCurrent()
            assertEquals(1, fixture.directoryReads)

            val expiry = fixture.clock.now() + 1.seconds
            fixture.readDirectory = {
                fixture.directory("Desktop", granted = true, expiry = expiry)
            }
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(request))
            assertEquals(Status.Ready, fixture.status(second))
            assertEquals(2, fixture.directoryReads)

            fixture.readDirectory = { fixture.directory("Desktop") }
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(request))

            fixture.model.deactivate(request)
            fixture.model.deactivate(second)
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(3, fixture.directoryReads)
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.sends.isEmpty())
        }
    }

    @Test
    fun olderDirectoryReadCannotReplaceConfirmedGrant() = runTest {
        withFixture { fixture ->
            val noFollowup = request.copy(callbackPrompt = null)
            fixture.model.activate(noFollowup)
            runCurrent()

            val approve = CompletableDeferred<Unit>()
            fixture.beforeGrant = { approve.await() }
            fixture.model.allow(noFollowup)
            runCurrent()
            assertEquals(Status.Approving, fixture.status(noFollowup))

            val oldDirectory = CompletableDeferred<RemoteDeviceDirectory>()
            fixture.readDirectory = { oldDirectory.await() }
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            approve.complete(Unit)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(noFollowup))

            oldDirectory.complete(fixture.directory("Desktop"))
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(noFollowup))
            assertEquals(2, fixture.directoryReads)

            fixture.readDirectory = { fixture.directory("Desktop") }
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(noFollowup))
            assertEquals(3, fixture.directoryReads)
            assertEquals(1, fixture.grants.size)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceReceiptTest : RemoteDeviceActionFixture() {
    @Test
    fun sameChatHistoryReceiptSettlesBeforeOrAfterTheGrantWithoutWriting() = runTest {
        for (grantFirst in listOf(true, false)) {
            withFixture { fixture ->
                fixture.model.activate(request)
                runCurrent()
                if (grantFirst) {
                    fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
                    fixture.directoryChanges.emit(Unit)
                    runCurrent()
                    assertEquals(Status.Allowed, fixture.status(request))
                }
                fixture.history.value = historyWithInput("other-chat", request.actionId)
                runCurrent()
                fixture.history.value = historyWithInput(request.threadId, "other-input")
                runCurrent()
                assertEquals(
                    if (grantFirst) Status.Allowed else Status.Ready,
                    fixture.status(request),
                )

                fixture.history.value = historyWithInput(request.threadId, request.actionId)
                runCurrent()
                assertEquals(FollowupState.Sent, fixture.followup(request))
                if (!grantFirst) {
                    fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
                    fixture.directoryChanges.emit(Unit)
                    runCurrent()
                }
                assertEquals(FollowupState.Sent, fixture.followup(request))
                assertTrue(fixture.sends.isEmpty())
                assertTrue(fixture.grants.isEmpty())
            }
        }
    }

    @Test
    fun sentResponseCannotUndoARevocationReceivedDuringThePost() = runTest {
        withFixture { fixture ->
            val response = CompletableDeferred<Unit>()
            fixture.beforeSend = { response.await() }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(request.actionId, fixture.sends.single().clientEventId)
            fixture.history.value =
                historyWithInput(request.threadId, request.actionId, FollowupDelivery.Revoked)
            runCurrent()
            response.complete(Unit)
            runCurrent()
            assertEquals(FollowupState.Revoked, fixture.followup(request))
            assertEquals(
                FollowupState.Revoked,
                fixture.model.state.value.entries[request.key]?.followup,
            )
            assertTrue(fixture.refreshedChats.isEmpty())
            assertEquals(1, fixture.grants.size)
        }
    }

    @Test
    fun directoryRetriesStopAfterTheLastCardLeavesAndRecoverOnReentry() = runTest {
        withFixture { fixture ->
            fixture.model.activate(request)
            runCurrent()
            fixture.readDirectory = { throw ApiFailure.Network(IOException("Offline")) }
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(2, fixture.directoryReads)
            fixture.model.deactivate(request)
            advanceTimeBy(10.seconds)
            runCurrent()
            assertEquals(2, fixture.directoryReads)

            fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(3, fixture.directoryReads)
            assertTrue(fixture.sends.isEmpty())
            assertTrue(fixture.grants.isEmpty())
        }
    }

    @Test
    fun receiptDuringFailingGrantOrDirectoryRefreshSettlesWithoutLockingUnavailable() = runTest {
        for (mode in listOf("legacy-404", "unified-404", "unified-refresh-failed")) {
            withFixture { fixture ->
                val gate = CompletableDeferred<Unit>()
                if (mode != "legacy-404") {
                    fixture.unifiedAccess = true
                    fixture.servicePolicies =
                        listOf(
                            RemoteDeviceDirectoryDevicesItemServicesItem(
                                RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                                RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                                null,
                            ),
                        )
                }
                when (mode) {
                    "legacy-404" -> fixture.beforeGrant = {
                            gate.await()
                            throw ApiFailure.Http(404, null, null, null)
                        }
                    "unified-404" -> fixture.beforeServiceGrant = {
                            gate.await()
                            throw ApiFailure.Http(404, null, null, null)
                        }
                    "unified-refresh-failed" -> fixture.beforeServiceGrant = {
                            fixture.readDirectory = {
                                gate.await()
                                throw ApiFailure.Network(IOException("Offline"))
                            }
                        }
                }
                fixture.model.activate(request)
                runCurrent()
                fixture.model.allow(request)
                runCurrent()
                assertEquals(Status.Approving, fixture.status(request))

                fixture.history.value =
                    historyWithInput(request.threadId, request.actionId, FollowupDelivery.Revoked)
                gate.complete(Unit)
                advanceTimeBy(10.seconds)
                runCurrent()

                assertEquals(FollowupState.Revoked, fixture.followup(request))
                val entry = checkNotNull(fixture.model.state.value.entries[request.key])
                assertEquals(ApprovalState.Idle, entry.approval)
                assertEquals(FollowupState.Revoked, entry.followup)
                assertTrue(fixture.sends.isEmpty())
            }
        }
    }

    @Test
    fun failedApprovalAndFollowupSurviveOffscreenTransitions() = runTest {
        withFixture { fixture ->
            val holdGrant = CompletableDeferred<Unit>()
            val approvalCard = request.copy(actionId = "offscreen-approval-failed")
            fixture.beforeGrant = {
                holdGrant.await()
                throw ApiFailure.Http(503, null, null, null)
            }
            fixture.model.activate(approvalCard)
            runCurrent()
            fixture.model.allow(approvalCard)
            runCurrent()
            fixture.model.deactivate(approvalCard)
            holdGrant.complete(Unit)
            runCurrent()

            fixture.model.activate(approvalCard)
            runCurrent()
            assertEquals(Status.ApprovalFailed, fixture.status(approvalCard))
            fixture.model.deactivate(approvalCard)

            val holdSend = CompletableDeferred<Unit>()
            val followupCard = request.copy(actionId = "offscreen-followup-failed")
            fixture.beforeGrant = {}
            fixture.beforeSend = {
                holdSend.await()
                throw ApiFailure.Http(503, null, null, null)
            }
            fixture.model.activate(followupCard)
            runCurrent()
            fixture.model.allow(followupCard)
            runCurrent()
            fixture.model.deactivate(followupCard)
            holdSend.complete(Unit)
            runCurrent()

            fixture.model.activate(followupCard)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(followupCard))
            assertEquals(FollowupState.Failed, fixture.followup(followupCard))

            fixture.model.deactivate(followupCard)
            fixture.model.activate(followupCard)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(followupCard))
            assertEquals(FollowupState.Failed, fixture.followup(followupCard))

            fixture.beforeSend = {}
            fixture.model.continueAccess(followupCard)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(followupCard))
            assertEquals(FollowupState.Sent, fixture.followup(followupCard))
        }
    }

    @Test
    fun initialDirectoryFailureHidesCancelUntilDirectoryLoads() = runTest {
        withFixture { fixture ->
            var failDirectory = true
            fixture.readDirectory = {
                if (failDirectory) throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                fixture.directory("Desktop", granted = false)
            }
            fixture.model.activate(request)
            advanceTimeBy(10.seconds)
            runCurrent()

            val initialFailure = fixture.model.currentState(request, fixture.clock.now())
            assertFalse(initialFailure.hasLoadedDirectory)
            assertTrue(initialFailure.directoryFailed)
            assertFalse(initialFailure.canAllow)
            assertFalse(initialFailure.canCancel)

            // Once directory loads, Cancel and Allow become available.
            failDirectory = false
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            val loaded = fixture.model.currentState(request, fixture.clock.now())
            assertTrue(loaded.hasLoadedDirectory)
            assertFalse(loaded.directoryFailed)
            assertTrue(loaded.canAllow)
            assertTrue(loaded.canCancel)

            // Subsequent refresh failure keeps Cancel available because directory was loaded.
            failDirectory = true
            fixture.directoryChanges.emit(Unit)
            advanceTimeBy(10.seconds)
            runCurrent()
            val laterFailure = fixture.model.currentState(request, fixture.clock.now())
            assertTrue(laterFailure.hasLoadedDirectory)
            assertTrue(laterFailure.directoryFailed)
            assertFalse(laterFailure.canAllow)
            assertTrue(laterFailure.canCancel)
        }
    }

    @Test
    fun concurrentWritesForSameKeySerializeViaExclusiveSlot() = runTest {
        withFixture { fixture ->
            val holdGrant = CompletableDeferred<Unit>()
            fixture.beforeGrant = { holdGrant.await() }
            fixture.model.activate(request)
            runCurrent()

            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.Approving, fixture.status(request))

            // Concurrent allow/continue on the same key are ignored while exclusive job runs.
            fixture.model.allow(request)
            fixture.model.continueAccess(request)
            runCurrent()
            assertEquals(1, fixture.grants.size)
            assertTrue(fixture.sends.isEmpty())

            holdGrant.complete(Unit)
            runCurrent()
            assertEquals(1, fixture.grants.size)
            assertEquals(1, fixture.sends.size)
            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(FollowupState.Sent, fixture.followup(request))
        }
    }

    @Test
    fun cancelledDirectoryReadFailureDoesNotClobberReactivatedRefresh() = runTest {
        withFixture { fixture ->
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
                            throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                        }
                    }
                    else -> {
                        secondStarted.complete(Unit)
                        releaseSecond.await()
                        fixture.directory("Desktop Fresh", granted = false)
                    }
                }
            }
            fixture.model.activate(request)
            runCurrent()
            assertEquals(DirectoryStatus.Ready, fixture.model.state.value.directoryStatus)

            // Start refresh #2, then deactivate before it completes.
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            firstStarted.await()
            assertEquals(DirectoryStatus.Loading, fixture.model.state.value.directoryStatus)

            fixture.model.deactivate(request)
            runCurrent()
            assertEquals(DirectoryStatus.Initial, fixture.model.state.value.directoryStatus)

            // Reactivate to start refresh #3, then let cancelled refresh #2 throw ApiFailure.
            fixture.model.activate(request)
            runCurrent()
            secondStarted.await()
            assertEquals(DirectoryStatus.Loading, fixture.model.state.value.directoryStatus)

            releaseFirst.complete(Unit)
            runCurrent()
            assertEquals(DirectoryStatus.Loading, fixture.model.state.value.directoryStatus)

            releaseSecond.complete(Unit)
            runCurrent()
            assertEquals(DirectoryStatus.Ready, fixture.model.state.value.directoryStatus)
            assertEquals(
                "Desktop Fresh",
                fixture.model.currentState(request, fixture.clock.now()).deviceName,
            )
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

    protected class Fixture(private val request: RemoteDeviceRequest, val clock: Clock) :
        RemoteDeviceActionService, ChatComposerService by TestChatComposerService(), AutoCloseable {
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

        fun status(request: RemoteDeviceRequest) = model.currentState(request, clock.now()).status

        fun followup(request: RemoteDeviceRequest) =
            model.currentState(request, clock.now()).followup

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

    protected suspend fun TestScope.withFixture(block: suspend (Fixture) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val start = Clock.System.now()
            val clock =
                object : Clock {
                    override fun now() = start + testScheduler.currentTime.milliseconds
                }
            Fixture(request, clock).use { block(it) }
        } finally {
            Dispatchers.resetMain()
        }
    }
}

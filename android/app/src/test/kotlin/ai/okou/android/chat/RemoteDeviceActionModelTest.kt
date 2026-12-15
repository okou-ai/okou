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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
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
            assertEquals(ApprovalState.Writing, model.state.value.entries[inFlight.key]?.approval)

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
            assertEquals(ApprovalState.Writing, model.state.value.entries[inFlight.key]?.approval)

            holdGrant.complete(Unit)
            runCurrent()
            assertEquals(null, model.state.value.entries[inFlight.key])
            assertEquals(64, model.state.value.entries.size)
        }
    }

    @Test
    fun oneGrantAndContinuationSurviveDuplicateTapsAndReopening() = runTest {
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

            assertEquals(Status.Continued, fixture.status(request))
            assertEquals(listOf(request.threadId to request.deviceId), fixture.grants)
            val sent = fixture.sends.single()
            assertEquals(request.threadId, sent.threadId)
            assertEquals(request.actionId, sent.clientEventId)
            assertEquals(request.actionId, sent.chatThreadSortEventId)
            assertEquals(request.callbackPrompt, sent.prompt)
            assertEquals(listOf(request.threadId), fixture.refreshedChats)

            val reopened = fixture.newOwner()
            reopened.activate(request)
            runCurrent()
            assertEquals(
                Status.Continued,
                reopened.currentState(request, fixture.clock.now()).status,
            )
            reopened.allow(request)
            runCurrent()
            assertEquals(1, fixture.grants.size)
            assertEquals(1, fixture.sends.size)
        }
    }

    @Test
    fun backoffReusesTheOriginalInputAndSettlesALostReceipt() = runTest {
        withFixture { fixture ->
            fixture.beforeSend = { throw ApiFailure.Http(503, null, null, retryAfterSeconds = 5) }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.Continuing, fixture.status(request))
            fixture.model.allow(request)
            assertEquals(1, fixture.grants.size)

            fixture.beforeSend = {
                fixture.recorded += request.actionId
                throw ApiFailure.Network(IOException("receipt lost"))
            }
            advanceTimeBy(4_999)
            runCurrent()
            assertEquals(1, fixture.sends.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(Status.Continued, fixture.status(request))
            assertEquals(1, fixture.grants.size)
            assertEquals(
                listOf(request.actionId, request.actionId),
                fixture.sends.map { it.clientEventId },
            )
            assertEquals(listOf(request.threadId), fixture.refreshedChats)
        }
    }

    @Test
    fun refusedFollowupDoesNotReplayAfterRefreshOrReactivation() = runTest {
        withFixture { fixture ->
            fixture.beforeSend = { throw ApiFailure.Http(403, null, null, null) }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.FollowupRefused, fixture.status(request))

            fixture.model.deactivate(request)
            fixture.model.activate(request)
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.FollowupRefused, fixture.status(request))
            assertEquals(1, fixture.sends.size)
            assertEquals(1, fixture.grants.size)
            assertTrue(fixture.refreshedChats.isEmpty())
        }
    }

    @Test
    fun rejectedAndRevokedReceiptsSettleWithoutGrantOrSuccess() = runTest {
        for ((status, expected) in
            listOf(
                TextDisposition.Rejected to Status.FollowupRejected,
                TextDisposition.Revoked to Status.FollowupRevoked,
            )) {
            withFixture { fixture ->
                fixture.disposition = status
                fixture.recorded += request.actionId
                fixture.model.activate(request)
                runCurrent()
                fixture.model.allow(request)
                runCurrent()
                assertEquals(expected, fixture.status(request))
                assertTrue(fixture.sends.isEmpty())
                assertTrue(fixture.grants.isEmpty())
                assertTrue(fixture.refreshedChats.isEmpty())
            }
        }
    }

    @Test
    fun repeatedUnauthorizedSendsKeepTheGrantForForegroundRecovery() = runTest {
        withFixture { fixture ->
            fixture.beforeSend = { throw ApiFailure.Http(401, null, null, null) }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()

            assertEquals(Status.FollowupUnconfirmed, fixture.status(request))
            assertEquals(1, fixture.grants.size)
            val originalSend = fixture.sends.first()
            assertEquals(request.actionId, originalSend.clientEventId)
            assertEquals(listOf(originalSend, originalSend), fixture.sends)
            assertTrue(fixture.recorded.isEmpty())

            fixture.beforeSend = {}
            fixture.model.deactivate(request)
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.Continued, fixture.status(request))
            assertEquals(1, fixture.grants.size)
            assertEquals(listOf(originalSend, originalSend, originalSend), fixture.sends)
            assertEquals(setOf(request.actionId), fixture.recorded)
        }
    }

    @Test
    fun unauthorizedStatusAfterUncertainSendReportsTheSessionFailure() = runTest {
        withFixture { fixture ->
            val unauthorized = ApiFailure.Http(401, null, null, null)
            val reported = mutableListOf<ApiFailure>()
            fixture.onSessionFailure = { reported += it }
            fixture.beforeSend = {
                fixture.beforeObservation = { throw unauthorized }
                throw ApiFailure.Network(IOException("receipt lost"))
            }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()

            assertEquals(listOf(unauthorized), reported)
            assertEquals(1, fixture.grants.size)
            assertEquals(1, fixture.sends.size)
        }
    }

    @Test
    fun reopeningAfterADeferredReceiptReconcilesWithoutGrantingOrSendingAgain() = runTest {
        withFixture { fixture ->
            fixture.beforeSend = { throw ApiFailure.Network(IOException("connection lost")) }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.Continuing, fixture.status(request))
            fixture.model.deactivate(request)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(Status.FollowupUnconfirmed, fixture.status(request))
            assertEquals(1, fixture.sends.size)

            fixture.recorded += request.actionId
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.Continued, fixture.status(request))
            assertEquals(1, fixture.grants.size)
            assertEquals(1, fixture.sends.size)
            assertEquals(listOf(request.threadId), fixture.refreshedChats)
        }
    }

    @Test
    fun revokedGrantStopsTheAutomaticResend() = runTest {
        withFixture { fixture ->
            fixture.beforeSend = { throw ApiFailure.Network(IOException("connection lost")) }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.Continuing, fixture.status(request))

            fixture.readDirectory = { fixture.directory("Desktop", granted = false) }
            advanceTimeBy(3_000)
            runCurrent()

            assertEquals(Status.Ready, fixture.status(request))
            assertEquals(1, fixture.grants.size)
            assertEquals(1, fixture.sends.size)
        }
    }

    @Test
    fun ambiguousGrantReconcilesUnchangedDirectoryToRetryableFailure() = runTest {
        withFixture { fixture ->
            fixture.beforeGrant = { throw ApiFailure.Network(IOException("grant receipt lost")) }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.ApprovalFailed, fixture.status(request))
            assertEquals(
                RemoteDeviceActionModel.DirectoryStatus.Ready,
                fixture.model.state.value.directoryStatus,
            )
            assertEquals(1, fixture.grants.size)
            assertTrue(fixture.sends.isEmpty())

            fixture.beforeGrant = {}
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.Continued, fixture.status(request))
            assertEquals(2, fixture.grants.size)
            assertEquals(request.actionId, fixture.sends.single().clientEventId)
        }
    }

    @Test
    fun ambiguousGrantReconcilesConfirmedDirectoryAndContinuesWithoutRepeatingGrant() = runTest {
        withFixture { fixture ->
            fixture.beforeGrant = {
                fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
                throw ApiFailure.Network(IOException("grant receipt lost"))
            }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.Continued, fixture.status(request))
            assertEquals(request.actionId, fixture.sends.single().clientEventId)
            assertEquals(1, fixture.grants.size)
        }
    }

    @Test
    fun ambiguousGrantReadbackFailureFallsBackToApprovalFailedAndRecoversOnDirectoryChange() =
        runTest {
            withFixture { fixture ->
                fixture.beforeGrant = {
                    fixture.readDirectory = { throw ApiFailure.Network(IOException("offline")) }
                    throw ApiFailure.Network(IOException("grant receipt lost"))
                }
                fixture.model.activate(request)
                runCurrent()
                fixture.model.allow(request)
                advanceTimeBy(60_000)
                runCurrent()
                assertEquals(Status.ApprovalFailed, fixture.status(request))
                assertEquals(
                    RemoteDeviceActionModel.DirectoryStatus.Ready,
                    fixture.model.state.value.directoryStatus,
                )
                assertTrue(fixture.sends.isEmpty())

                val reads = fixture.observations.size
                fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
                fixture.directoryChanges.emit(Unit)
                runCurrent()
                assertEquals(Status.Allowed, fixture.status(request))
                assertEquals(reads + 1, fixture.observations.size)
                assertTrue(fixture.sends.isEmpty())

                fixture.model.continueAccess(request)
                runCurrent()
                assertEquals(Status.Continued, fixture.status(request))
                assertEquals(request.actionId, fixture.sends.single().clientEventId)
                assertEquals(1, fixture.grants.size)
            }
        }

    @Test
    fun allowWaitsForTheRefreshingDirectoryAndUsesItsGrantDecision() = runTest {
        for (alreadyGranted in listOf(false, true)) {
            withFixture { fixture ->
                fixture.model.activate(request)
                runCurrent()
                val receipt = CompletableDeferred<Unit>()
                fixture.beforeObservation = { receipt.await() }
                fixture.model.allow(request)
                runCurrent()

                val directory = CompletableDeferred<Unit>()
                fixture.readDirectory = {
                    directory.await()
                    fixture.directory("Desktop", granted = alreadyGranted)
                }
                fixture.directoryChanges.emit(Unit)
                runCurrent()
                receipt.complete(Unit)
                runCurrent()
                assertEquals(Status.Approving, fixture.status(request))
                assertTrue(fixture.grants.isEmpty())

                directory.complete(Unit)
                runCurrent()
                assertEquals(Status.Continued, fixture.status(request))
                assertEquals(request.actionId, fixture.sends.single().clientEventId)
                assertEquals(if (alreadyGranted) 0 else 1, fixture.grants.size)
            }
        }
    }

    @Test
    fun continueDoesNotGrantAccessIfTheExistingGrantExpiresWhileChecking() = runTest {
        withFixture { fixture ->
            val expiry = fixture.clock.now() + 1.seconds
            fixture.readDirectory = {
                fixture.directory("Desktop", granted = true, expiry = expiry)
            }
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            val receipt = CompletableDeferred<Unit>()
            fixture.beforeObservation = { receipt.await() }
            fixture.model.continueAccess(request)
            runCurrent()
            advanceTimeBy(1_000)
            receipt.complete(Unit)
            runCurrent()

            assertEquals(Status.Ready, fixture.status(request))
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.sends.isEmpty())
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
            assertEquals(
                RemoteDeviceActionModel.DirectoryStatus.Failed,
                fixture.model.state.value.directoryStatus,
            )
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

            val currentDirectory = CompletableDeferred<RemoteDeviceDirectory>()
            fixture.readDirectory = { currentDirectory.await() }
            oldDirectory.complete(fixture.directory("Desktop"))
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(noFollowup))
            assertEquals(3, fixture.directoryReads)

            currentDirectory.complete(fixture.directory("Desktop"))
            runCurrent()
            assertEquals(Status.Ready, fixture.status(noFollowup))
            assertEquals(1, fixture.grants.size)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceReceiptTest : RemoteDeviceActionFixture() {
    @Test
    fun reopeningAFailedApprovalChecksTheReceiptWhenTheDirectoryConfirmsAccess() = runTest {
        withFixture { fixture ->
            fixture.beforeGrant = { throw ApiFailure.Network(IOException("grant receipt lost")) }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.ApprovalFailed, fixture.status(request))
            fixture.model.deactivate(request)

            val directory = CompletableDeferred<RemoteDeviceDirectory>()
            fixture.readDirectory = { directory.await() }
            fixture.recorded += request.actionId
            val reads = fixture.observations.size
            fixture.model.activate(request)
            runCurrent()
            directory.complete(fixture.directory("Desktop", granted = true))
            runCurrent()

            assertEquals(Status.Continued, fixture.status(request))
            assertEquals(reads + 1, fixture.observations.size)
            assertEquals(1, fixture.grants.size)
            assertTrue(fixture.sends.isEmpty())
        }
    }

    @Test
    fun externalConfirmationDuringAnUncertainApprovalSettlesAfterTheWriteReturns() = runTest {
        withFixture { fixture ->
            val approval = CompletableDeferred<Unit>()
            fixture.beforeGrant = {
                approval.await()
                throw ApiFailure.Network(IOException("grant receipt lost"))
            }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            val reads = fixture.observations.size

            fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
            fixture.recorded += request.actionId
            fixture.directoryChanges.emit(Unit)
            fixture.history.value = historyWithInput(request.threadId, request.actionId)
            runCurrent()
            assertEquals(Status.Approving, fixture.status(request))
            assertEquals(reads, fixture.observations.size)
            approval.complete(Unit)
            runCurrent()

            assertEquals(Status.Continued, fixture.status(request))
            assertEquals(reads + 1, fixture.observations.size)
            assertEquals(1, fixture.grants.size)
            assertTrue(fixture.sends.isEmpty())
        }
    }

    @Test
    fun sameChatReceiptSettlesBeforeOrAfterTheGrantWithoutAnotherDeviceSignal() = runTest {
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
                val reads = fixture.observations.size
                fixture.history.value = historyWithInput("other-chat", request.actionId)
                runCurrent()
                fixture.history.value = historyWithInput(request.threadId, "other-input")
                runCurrent()
                assertEquals(reads, fixture.observations.size)

                fixture.recorded += request.actionId
                fixture.history.value = historyWithInput(request.threadId, request.actionId)
                runCurrent()
                assertEquals(Status.Continued, fixture.status(request))
                if (!grantFirst) {
                    fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
                    fixture.directoryChanges.emit(Unit)
                    runCurrent()
                }
                assertEquals(Status.Continued, fixture.status(request))
                assertEquals(reads + 1, fixture.observations.size)
                assertTrue(fixture.sends.isEmpty())
                assertTrue(fixture.grants.isEmpty())
            }
        }
    }

    @Test
    fun finalStatusTakesPriorityOverAnOlderQueuedRow() = runTest {
        withFixture { fixture ->
            fixture.history.value =
                historyWithInput(request.threadId, request.actionId, FollowupDelivery.Sent)
            fixture.recorded += request.actionId
            fixture.disposition = TextDisposition.Rejected
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.FollowupRejected, fixture.status(request))
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.sends.isEmpty())
            assertTrue(fixture.refreshedChats.isEmpty())
        }
    }

    @Test
    fun receiptDuringTheGrantCheckPreventsAnotherSend() = runTest {
        withFixture { fixture ->
            fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            fixture.readDirectory = {
                fixture.history.value =
                    historyWithInput(request.threadId, request.actionId, FollowupDelivery.Rejected)
                fixture.directory("Desktop", granted = true)
            }
            fixture.model.continueAccess(request)
            runCurrent()
            assertEquals(Status.FollowupRejected, fixture.status(request))
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.sends.isEmpty())
            assertTrue(fixture.refreshedChats.isEmpty())
        }
    }

    @Test
    fun receiptWhileWaitingForTheDirectoryPreventsGrantAndSend() =
        checkDirectoryReceipt(leaveChat = false)

    @Test
    fun switchingChatsDuringTheDirectoryCheckCannotReopenAnObservedGrantRequest() =
        checkDirectoryReceipt(leaveChat = true)

    private fun checkDirectoryReceipt(leaveChat: Boolean) = runTest {
        withFixture { fixture ->
            fixture.model.activate(request)
            runCurrent()
            val observation = CompletableDeferred<Unit>()
            fixture.beforeObservation = { observation.await() }
            fixture.model.allow(request)
            runCurrent()
            val directory = CompletableDeferred<RemoteDeviceDirectory>()
            fixture.readDirectory = { directory.await() }
            fixture.directoryChanges.emit(Unit)
            observation.complete(Unit)
            runCurrent()
            assertEquals(Status.Approving, fixture.status(request))
            fixture.history.value =
                historyWithInput(request.threadId, request.actionId, FollowupDelivery.Revoked)
            if (leaveChat) {
                runCurrent()
                fixture.model.deactivate(request)
                fixture.history.value = ConversationUiState()
                runCurrent()
            }
            directory.complete(fixture.directory("Desktop", granted = false))
            runCurrent()
            assertEquals(Status.FollowupRevoked, fixture.status(request))
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.sends.isEmpty())
        }
    }

    @Test
    fun sentResponseCannotUndoARevocationReceivedDuringThePost() =
        checkRevocationDuringSend(leaveChat = false)

    @Test
    fun leavingTheChatBeforeThePostReturnsPreservesAnObservedRevocation() =
        checkRevocationDuringSend(leaveChat = true)

    private fun checkRevocationDuringSend(leaveChat: Boolean) = runTest {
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
            if (leaveChat) {
                fixture.model.deactivate(request)
                fixture.history.value =
                    historyWithInput("other-chat", request.actionId, FollowupDelivery.Sent)
                runCurrent()
            }
            response.complete(Unit)
            runCurrent()
            assertEquals(Status.FollowupRevoked, fixture.status(request))
            assertEquals(
                FollowupState.Revoked,
                fixture.model.state.value.entries[request.key]?.followup,
            )
            assertTrue(fixture.refreshedChats.isEmpty())
            assertEquals(1, fixture.grants.size)
        }
    }

    @Test
    fun recordedInputWinsEvenWhenTheGrantCheckLosesAccess() = runTest {
        withFixture { fixture ->
            fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
            fixture.model.activate(request)
            runCurrent()
            val check = CompletableDeferred<RemoteDeviceDirectory>()
            fixture.readDirectory = { check.await() }
            fixture.model.continueAccess(request)
            runCurrent()
            fixture.history.value =
                historyWithInput(request.threadId, request.actionId, FollowupDelivery.Rejected)
            runCurrent()
            check.complete(fixture.directory("Desktop", granted = false))
            runCurrent()
            assertEquals(Status.FollowupRejected, fixture.status(request))
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.sends.isEmpty())
            assertTrue(fixture.refreshedChats.isEmpty())
        }
    }

    @Test
    fun matchingRevocationDuringBackoffStopsReplayWhileStatusIsUnavailable() = runTest {
        withFixture { fixture ->
            fixture.beforeSend = { throw ApiFailure.Http(503, null, null, retryAfterSeconds = 5) }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.Continuing, fixture.status(request))
            fixture.beforeObservation = { throw ApiFailure.Http(503, null, null, null) }
            fixture.history.value =
                historyWithInput("other-chat", request.actionId, FollowupDelivery.Revoked)
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(Status.Continuing, fixture.status(request))
            fixture.history.value =
                historyWithInput(request.threadId, request.actionId, FollowupDelivery.Revoked)
            runCurrent()
            assertEquals(Status.FollowupRevoked, fixture.status(request))
            fixture.model.deactivate(request)
            fixture.beforeObservation = {}
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.FollowupRevoked, fixture.status(request))
            assertEquals(1, fixture.grants.size)
            assertEquals(request.actionId, fixture.sends.single().clientEventId)
            assertTrue(fixture.refreshedChats.isEmpty())
        }
    }

    @Test
    fun visibleCallbackRecoversFromReadFailureAndSettlesWithoutWriting() = runTest {
        withFixture { fixture ->
            fixture.model.activate(request)
            runCurrent()
            fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
            fixture.beforeObservation = { throw ApiFailure.IncompatibleResponse() }
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.CheckFailed, fixture.status(request))

            fixture.beforeObservation = {}
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            fixture.recorded += request.actionId
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Continued, fixture.status(request))
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(List(4) { request.actionId }, fixture.observations)
            assertTrue(fixture.sends.isEmpty())
            assertTrue(fixture.grants.isEmpty())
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
            assertEquals(1, fixture.observations.size)

            fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(3, fixture.directoryReads)
            assertEquals(2, fixture.observations.size)
            assertTrue(fixture.sends.isEmpty())
            assertTrue(fixture.grants.isEmpty())
        }
    }

    @Test
    fun aPendingAllowStillReceivesTheDirectoryAfterTheCardLeaves() = runTest {
        withFixture { fixture ->
            fixture.model.activate(request)
            runCurrent()
            val receipt = CompletableDeferred<Unit>()
            fixture.beforeObservation = { receipt.await() }
            fixture.model.allow(request)
            runCurrent()
            fixture.readDirectory = { throw ApiFailure.Network(IOException("Offline")) }
            fixture.directoryChanges.emit(Unit)
            receipt.complete(Unit)
            runCurrent()
            assertEquals(Status.Approving, fixture.status(request))

            fixture.model.deactivate(request)
            fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
            advanceTimeBy(10.seconds)
            runCurrent()
            assertEquals(3, fixture.directoryReads)
            assertEquals(true, fixture.model.state.value.devices[request.deviceId]?.accessAllowed)
            fixture.recorded += request.actionId
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.Continued, fixture.status(request))
            assertTrue(fixture.sends.isEmpty())
            assertTrue(fixture.grants.isEmpty())
        }
    }

    @Test
    fun hidingTheCardStopsReceiptRetriesUntilReentry() = runTest {
        withFixture { fixture ->
            fixture.model.activate(request)
            runCurrent()
            fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
            fixture.beforeObservation = { throw ApiFailure.Network(IOException("Offline")) }
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Checking, fixture.status(request))
            val reads = fixture.observations.size

            fixture.model.deactivate(request)
            advanceTimeBy(10.seconds)
            runCurrent()
            assertEquals(reads, fixture.observations.size)

            fixture.beforeObservation = {}
            fixture.recorded += request.actionId
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.Continued, fixture.status(request))
            assertEquals(reads + 1, fixture.observations.size)
            assertTrue(fixture.sends.isEmpty())
            assertTrue(fixture.grants.isEmpty())
        }
    }

    @Test
    fun deviceChangesDuringTheInitialReceiptReadCoalesceAndIgnoreHiddenCallbacks() = runTest {
        withFixture { fixture ->
            val first = CompletableDeferred<Unit>()
            fixture.beforeObservation = { first.await() }
            val hidden = request.copy(actionId = "other")
            fixture.model.activate(request)
            fixture.model.activate(hidden)
            runCurrent()
            fixture.model.deactivate(hidden)
            fixture.readDirectory = { fixture.directory("Desktop", granted = true) }
            fixture.directoryChanges.emit(Unit)
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            fixture.recorded += request.actionId
            first.complete(Unit)
            runCurrent()
            assertEquals(Status.Continued, fixture.status(request))
            assertEquals(
                listOf(request.actionId, hidden.actionId, request.actionId),
                fixture.observations,
            )
            assertTrue(fixture.sends.isEmpty())
            assertTrue(fixture.grants.isEmpty())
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
        val recorded = mutableSetOf<String>()
        val observations = mutableListOf<String>()
        val refreshedChats = mutableListOf<String>()
        var beforeGrant: suspend () -> Unit = {}
        var beforeServiceGrant: suspend (RemoteDeviceAccessTarget) -> Unit = {}
        var beforeSend: suspend () -> Unit = {}
        var disposition = TextDisposition.Queued
        var beforeObservation: suspend () -> Unit = {}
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
            if (target == RemoteDeviceAccessTarget.MAC) {
                servicePolicies = servicePolicies?.map { policy ->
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

        override suspend fun observeInput(threadId: String, eventId: String): InputObservation {
            observations += eventId
            val recordedAtRead = eventId in recorded
            beforeObservation()
            return InputObservation(
                threadId,
                eventId,
                disposition.takeIf { recordedAtRead },
            )
        }

        override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
            sends += request
            beforeSend()
            recorded += checkNotNull(request.clientEventId)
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

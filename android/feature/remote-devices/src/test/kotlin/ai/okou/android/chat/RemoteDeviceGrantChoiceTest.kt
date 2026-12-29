package ai.okou.android.chat

import ai.okou.android.SuspendGate
import ai.okou.android.api.httpError
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.remotedevices.runStep
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceGrantChoiceTest : RemoteDeviceActionFixture() {
    @Test
    fun retainedAlwaysTapCannotOverrideOneHourEvenWhenBothAreAvailable() = runFixture { fixture ->
        val card = noFollowupService()
        fixture.setExecPolicy()
        fixture.activate(card)
        fixture.model.selectDuration(card, RemoteDeviceDuration.ALWAYS)
        val old = fixture.state(card).choice
        fixture.model.selectDuration(card, RemoteDeviceDuration.HOUR_1)
        val verification = SuspendGate()
        fixture.reverify = verification::hold
        runStep { fixture.model.allow(old) }
        assertFalse(verification.started.isCompleted)
        assertTrue(fixture.state(card).canAllow)

        fixture.allow(card)
        assertTrue(verification.started.isCompleted)
        assertFalse(fixture.state(card).canAllow)
        runStep { verification.release.complete(Unit) }
        assertEquals(listOf(RemoteDeviceDuration.HOUR_1), fixture.grantDurations)
        assertEquals(Status.Allowed, fixture.status(card))
    }

    @Test
    fun decliningVerificationKeepsTheChoiceUntilTheRequestIsCancelled() = runFixture { fixture ->
        val card = serviceRequest()
        fixture.setExecPolicy()
        fixture.activate(card)
        fixture.model.selectDuration(card, RemoteDeviceDuration.HOURS_24)
        val verification = fixture.startApproval(card)
        fixture.model.selectDuration(card, RemoteDeviceDuration.ALWAYS)
        runStep { verification.release.cancel() }

        assertNoWrites(fixture)
        assertTrue(fixture.state(card).canAllow)
        assertEquals(RemoteDeviceDuration.HOURS_24, fixture.state(card).choice.duration)
        assertEquals(0, fixture.receiptCollectors)

        fixture.model.cancel(card)
        assertEquals(Status.Cancelled, fixture.status(card))
        assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).choice.duration)
    }

    @Test
    fun retryUsesTheConfirmedDurationUntilTheDeviceBecomesUnavailable() = runFixture { fixture ->
        val card = noFollowupService()
        fixture.setExecPolicy()
        fixture.activate(card)
        fixture.model.selectDuration(card, RemoteDeviceDuration.HOURS_24)
        fixture.beforeServiceGrant = { throw networkError() }
        fixture.allow(card)
        assertEquals(Status.ApprovalFailed, fixture.status(card))
        assertTrue(fixture.state(card).canAllow)

        fixture.beforeServiceGrant = { throw httpError(404) }
        fixture.allow(card)
        assertEquals(List(2) { RemoteDeviceDuration.HOURS_24 }, fixture.grantDurations)
        assertEquals(Status.Unavailable, fixture.status(card))
        assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).choice.duration)
    }

    private fun Fixture.limitToOneHour(card: RemoteDeviceRequest) {
        val device =
            RemoteDeviceDirectoryEntry(
                card.deviceId,
                "Build",
                false,
                accessDurations = listOf("1h"),
            )
        readDirectory = { directorySnapshot(device.copy(services = servicePolicies)) }
    }

    @Test
    fun withdrawnDurationRequiresAValidNewChoiceAndConfirmation() = runFixture { fixture ->
        val card = noFollowupService()
        fixture.setExecPolicy()
        fixture.activate(card)
        fixture.model.selectDuration(card, RemoteDeviceDuration.ALWAYS)
        val verification = fixture.startApproval(card)
        fixture.limitToOneHour(card)
        fixture.emitDirectoryChange()
        runStep { verification.release.complete(Unit) }
        assertNoWrites(fixture)
        assertEquals(2, fixture.directoryReads)
        assertEquals(0, fixture.directoryChangedCallbacks)
        assertEquals(Status.Ready, fixture.status(card))
        assertEquals(RemoteDeviceDuration.ALWAYS, fixture.state(card).choice.duration)
        assertFalse(fixture.state(card).canAllow)
        assertTrue(fixture.state(card).canSelectDuration)

        fixture.model.selectDuration(card, RemoteDeviceDuration.HOUR_1)
        fixture.allow(card)
        assertEquals(listOf(RemoteDeviceDuration.HOUR_1), fixture.grantDurations)
        assertEquals(Status.Allowed, fixture.status(card))
    }

    @Test
    fun rejectedDurationRequiresARefreshedChoiceAndAnotherTap() = runTest {
        val batch = batchRequest(serviceRequest(RemoteDeviceService.CONTROL))
        val rejections =
            listOf(
                serviceRequest() to httpError(403, code = "COMPUTER_ACCESS_LIMIT"),
                batch to httpError(409, code = "CONFLICT"),
            )
        for ((card, rejection) in rejections) {
            withFixture { fixture ->
                fixture.setExecPolicy()
                fixture.activate(card)
                fixture.model.selectDuration(card, RemoteDeviceDuration.ALWAYS)
                val rejected = fixture.state(card).choice
                fixture.beforeServiceGrant = { throw rejection }
                fixture.limitToOneHour(card)
                fixture.allow(card)

                val refreshed = fixture.state(card)
                assertEquals(listOf(RemoteDeviceDuration.HOUR_1), refreshed.durations)
                assertTrue(refreshed.canSelectDuration)
                assertFalse(refreshed.canAllow)
                runStep { fixture.model.allow(rejected) }
                assertEquals(listOf(RemoteDeviceDuration.ALWAYS), fixture.grantDurations)
                assertEquals(0, fixture.directoryChangedCallbacks)
                assertTrue(fixture.sends.isEmpty())

                fixture.beforeServiceGrant = {}
                runStep { fixture.model.selectDuration(card, RemoteDeviceDuration.HOUR_1) }
                assertTrue(fixture.state(card).canAllow)
                fixture.allow(card)
                assertEquals(
                    listOf(RemoteDeviceDuration.ALWAYS, RemoteDeviceDuration.HOUR_1),
                    fixture.grantDurations,
                )
                assertEquals(Status.Allowed, fixture.status(card))
                assertEquals(card.actionId, fixture.sends.single().clientEventId)
            }
        }
    }

    @Test
    fun batchConflictBlocksApprovalUntilPermissionsAreRechecked() = runFixture { fixture ->
        val batch = batchRequest(serviceRequest(RemoteDeviceService.CONTROL))
        fixture.setExecPolicy()
        fixture.activate(batch)
        val old = fixture.state(batch).choice
        val refresh = SuspendGate()
        val directory = fixture.readDirectory
        fixture.beforeServiceGrant = { throw httpError(409, code = "CONFLICT") }
        fixture.readDirectory = {
            refresh.hold()
            throw httpError(503, retryAfter = 0)
        }
        fixture.allow(batch)
        assertTrue(refresh.started.isCompleted)
        assertFalse(fixture.state(batch).canAllow)
        runStep { refresh.release.complete(Unit) }
        assertTrue(fixture.state(batch).directoryFailed)
        assertFalse(fixture.state(batch).canAllow)
        runStep { fixture.model.allow(old) }

        fixture.setExecPolicy(RemoteWireAction.DENY)
        fixture.readDirectory = directory
        fixture.emitDirectoryChange()
        assertEquals(Status.Unavailable, fixture.status(batch))
        assertEquals(1, fixture.serviceGrants.size)
        assertTrue(fixture.sends.isEmpty())
    }

    @Test
    fun ordinaryForbiddenGrantRemainsUnavailable() = runFixture { fixture ->
        val card = serviceRequest()
        fixture.setExecPolicy()
        fixture.activate(card)
        fixture.beforeServiceGrant = { throw httpError(403, code = "FORBIDDEN") }
        fixture.allow(card)
        assertEquals(Status.Unavailable, fixture.status(card))
        assertEquals(1, fixture.directoryReads)
        assertTrue(fixture.sends.isEmpty())
    }

    @Test
    fun directoryChangeWhilePausedInvalidatesApprovalWithoutAHiddenRead() = runFixture { fixture ->
        val card = noFollowupService()
        fixture.setExecPolicy()
        fixture.activate(card)
        fixture.model.selectDuration(card, RemoteDeviceDuration.ALWAYS)
        val verification = fixture.startApproval(card)
        fixture.model.deactivate(card)
        fixture.emitDirectoryChange()
        runStep { verification.release.complete(Unit) }

        assertNoWrites(fixture)
        assertEquals(1, fixture.directoryReads)
        assertEquals(Status.Ready, fixture.status(card))

        fixture.activate(card)
        assertEquals(2, fixture.directoryReads)
        assertTrue(fixture.state(card).canAllow)
        fixture.allow(card)
        assertEquals(listOf(RemoteDeviceDuration.ALWAYS), fixture.grantDurations)
    }

    @Test
    fun connectionAndUnifiedMacChoicesCannotReplaceEachOther() = runFixture { fixture ->
        fixture.activate(request)
        val connection = fixture.state(request).choice
        fixture.enableUnified()
        fixture.emitDirectoryChange()
        runStep { fixture.model.allow(connection) }
        assertNoWrites(fixture)

        val verification = fixture.startApproval(request)
        fixture.setDirectory()
        fixture.emitDirectoryChange()
        runStep { verification.release.complete(Unit) }
        assertNoWrites(fixture)
        assertTrue(fixture.state(request).canAllow)
    }

    @Test
    fun batchRejectsAClearedSelectionButKeepsAValidChoiceAcrossRefresh() = runFixture { fixture ->
        val batch = batchRequest(serviceRequest(RemoteDeviceService.CONTROL))
        fixture.setExecPolicy()
        fixture.activate(batch)
        fixture.model.selectDuration(batch, RemoteDeviceDuration.ALWAYS)
        val first = fixture.startApproval(batch)
        fixture.model.clearChosenDuration(batch)
        runStep { first.release.complete(Unit) }
        assertNoWrites(fixture)
        assertTrue(fixture.state(batch).canAllow)

        fixture.model.selectDuration(batch, RemoteDeviceDuration.HOURS_24)
        val second = fixture.startApproval(batch)
        fixture.emitDirectoryChange()
        runStep { second.release.complete(Unit) }
        assertEquals(listOf(RemoteDeviceDuration.HOURS_24), fixture.grantDurations)
        assertEquals(FollowupState.Sent, fixture.followup(batch))
    }

    @Test
    fun batchRechecksCommonDurationsWhenAPreviouslyGrantedPermissionExpires() =
        runFixture { fixture ->
            val first = batchRequest(serviceRequest(RemoteDeviceService.CONTROL))
            val item = checkNotNull(first.batch).items.single()
            val batch =
                first.copy(batch = RemoteBatch("[]", listOf(item, item.copy(deviceId = "other"))))
            val pending =
                RemoteDeviceDirectoryEntry(
                    request.deviceId,
                    "Build",
                    accessAllowed = false,
                    services = listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK)),
                    accessDurations = listOf("1h", "always"),
                )
            val expiry = (fixture.clock.now() + 1.seconds).toString()
            val granted =
                pending.copy(
                    id = "other",
                    services =
                        listOf(
                            servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ALLOW, expiry),
                        ),
                    accessDurations = listOf("1h"),
                )
            fixture.readDirectory = { directorySnapshot(pending, granted) }
            fixture.activate(batch)
            fixture.model.selectDuration(batch, RemoteDeviceDuration.ALWAYS)
            assertEquals(RemoteDeviceDuration.ALWAYS, fixture.state(batch).choice.duration)
            val verification = fixture.startApproval(batch)
            fixture.advance(1.seconds)
            runStep { verification.release.complete(Unit) }
            assertNoWrites(fixture)
            assertEquals(listOf(RemoteDeviceDuration.HOUR_1), fixture.state(batch).durations)
            assertEquals(Status.Ready, fixture.status(batch))
            assertEquals(1, fixture.directoryReads)
        }

    @Test
    fun offlinePresenceStopsAnUnsentConnectionGrant() = runFixture { fixture ->
        val verification = fixture.goOfflineDuringVerification()
        runStep { verification.release.complete(Unit) }
        assertNoWrites(fixture)
        assertEquals(setOf(request.deviceId), fixture.state(request).offlineDeviceIds)
    }

    @Test
    fun pausingAfterGoingOfflineCannotRestoreApproval() = runFixture { fixture ->
        val verification = fixture.goOfflineDuringVerification()
        fixture.model.deactivate(request)
        runStep { verification.release.complete(Unit) }
        assertNoWrites(fixture)
        assertEquals(1, fixture.directoryReads)

        fixture.readPresence = { RemoteDeviceHostLiveState.Online }
        fixture.activate(request)
        assertTrue(fixture.state(request).canAllow)
        fixture.allow(request)
        assertEquals(listOf(request.threadId to request.deviceId), fixture.grants)
    }

    @Test
    fun returningDuringVerificationRechecksOnlyTheComputerThatLeft() = runFixture { fixture ->
        val card = serviceRequest()
        val other = card.copy(actionId = "other", deviceId = "second")
        fixture.setExecPolicy()
        val device =
            RemoteDeviceDirectoryEntry(
                card.deviceId,
                "Build",
                false,
                services = fixture.servicePolicies,
                ownedDesktopHostIds = listOf("build"),
            )
        fixture.readDirectory = {
            directorySnapshot(
                device,
                device.copy(id = other.deviceId, ownedDesktopHostIds = listOf("second")),
            )
        }
        val probes = mutableListOf<String>()
        fixture.readPresence = { host ->
            probes += host
            RemoteDeviceHostLiveState.Online
        }
        fixture.activate(card, other)
        fixture.model.selectDuration(card, RemoteDeviceDuration.ALWAYS)
        val verification = fixture.startApproval(card)
        fixture.model.deactivate(card)
        fixture.run()
        assertEquals(2, probes.size)

        fixture.readPresence = { host ->
            probes += host
            RemoteDeviceHostLiveState.Offline
        }
        fixture.activate(card)
        runStep { verification.release.complete(Unit) }

        assertNoWrites(fixture)
        assertEquals(setOf(card.deviceId), fixture.state(card).offlineDeviceIds)
        assertTrue(fixture.state(other).canAllow)
        assertEquals(listOf("build"), probes.drop(2))
        assertEquals(1, fixture.directoryReads)
    }

    @Test
    fun leavingTheCardBlocksOldTapsButAllowsConfirmedGrantsToFinish() = runFixture { fixture ->
        val card = noFollowupService()
        fixture.setExecPolicy()
        fixture.activate(card)
        fixture.model.selectDuration(card, RemoteDeviceDuration.HOURS_24)
        val choice = fixture.state(card).choice
        fixture.model.deactivate(card)
        runStep { fixture.model.allow(choice) }
        assertNoWrites(fixture)

        fixture.activate(card)
        val verification = fixture.startApproval(card)
        fixture.model.deactivate(card)
        runStep { verification.release.complete(Unit) }
        assertEquals(listOf(RemoteDeviceDuration.HOURS_24), fixture.grantDurations)
        assertEquals(Status.Allowed, fixture.status(card))
    }

    @Test
    fun externalGrantDoesNotTurnAStaleApprovalIntoAContinuation() = runFixture { fixture ->
        fixture.activate(request)
        val choice = fixture.state(request).choice
        val verification = fixture.startApproval(request)
        fixture.setDirectory(granted = true)
        fixture.emitDirectoryChange()
        runStep { verification.release.complete(Unit) }
        runStep { fixture.model.allow(choice) }
        assertNoWrites(fixture)
        assertTrue(fixture.state(request).canContinue)
        fixture.continueAccess(request)
        assertEquals(request.actionId, fixture.sends.single().clientEventId)
    }

    @Test
    fun receiptDuringVerificationSettlesWithoutDispatch() = runFixture { fixture ->
        fixture.activate(request)
        val verification = fixture.startApproval(request)
        fixture.recordHistory(delivery = FollowupDelivery.Revoked)
        runStep { verification.release.complete(Unit) }
        assertNoWrites(fixture)
        assertEquals(FollowupState.Revoked, fixture.followup(request))
    }

    @Test
    fun changingChatCannotForgetAReceiptDuringVerification() = runFixture { fixture ->
        val card = serviceRequest()
        fixture.setExecPolicy()
        fixture.activate(card)
        fixture.model.selectDuration(card, RemoteDeviceDuration.ALWAYS)
        val gate = fixture.startApproval(card)
        fixture.recordHistory(delivery = FollowupDelivery.Revoked)
        fixture.leaveChat()
        assertEquals(RemoteDeviceDuration.ALWAYS, fixture.state(card).choice.duration)
        fixture.model.deactivate(card)
        runStep { gate.release.complete(Unit) }

        assertNoWrites(fixture)
        assertEquals(FollowupState.Revoked, fixture.followup(card))
        assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).choice.duration)
        assertEquals(1, fixture.directoryReads)
        assertEquals(0, fixture.receiptCollectors)
    }

    @Test
    fun changingChatAfterDispatchPreservesTheOutcomeWithoutAnotherFollowup() =
        runFixture { fixture ->
            val card = batchRequest(serviceRequest(RemoteDeviceService.CONTROL))
            fixture.setExecPolicy()
            val response = SuspendGate()
            fixture.beforeServiceGrant = { response.hold() }
            fixture.activate(card)
            fixture.allow(card)
            assertTrue(response.started.isCompleted)
            fixture.recordHistory(actionId = card.actionId)
            fixture.recordHistory(actionId = card.actionId, delivery = FollowupDelivery.Rejected)
            fixture.model.deactivate(card)
            fixture.leaveChat()
            assertEquals(Status.Approving, fixture.status(card))
            runStep { response.release.complete(Unit) }

            assertEquals(1, fixture.serviceGrants.size)
            assertEquals(2, fixture.directoryReads)
            assertTrue(fixture.sends.isEmpty())
            assertEquals(FollowupState.Rejected, fixture.followup(card))
            assertEquals(0, fixture.receiptCollectors)
        }

    @Test
    fun lateSendCannotReplaceRevocationAfterLeavingAnApprovalOrContinue() = runTest {
        for (alreadyGranted in listOf(false, true)) {
            withFixture { fixture ->
                val card = serviceRequest()
                fixture.setExecPolicy(
                    if (alreadyGranted) RemoteWireAction.ALLOW else RemoteWireAction.ASK,
                )
                val response = SuspendGate()
                fixture.beforeSend = response::hold
                fixture.activate(card)
                if (alreadyGranted) fixture.continueAccess(card) else fixture.allow(card)
                assertTrue(response.started.isCompleted)
                fixture.recordHistory(delivery = FollowupDelivery.Revoked)
                fixture.leaveChat()
                fixture.model.deactivate(card)
                runStep { response.release.complete(Unit) }

                assertEquals(if (alreadyGranted) 0 else 1, fixture.serviceGrants.size)
                assertEquals(1, fixture.sends.size)
                assertEquals(FollowupState.Revoked, fixture.followup(card))
                assertTrue(fixture.refreshedChats.isEmpty())
                assertEquals(0, fixture.receiptCollectors)
            }
        }
    }

    private fun Fixture.goOfflineDuringVerification(): SuspendGate {
        val device =
            RemoteDeviceDirectoryEntry(
                request.deviceId,
                "Build",
                false,
                ownedDesktopHostIds = listOf("host"),
            )
        val presence = CompletableDeferred<RemoteDeviceHostLiveState>()
        readDirectory = { directorySnapshot(device) }
        readPresence = { presence.await() }
        activate(request)
        val verification = startApproval(request)
        presence.complete(RemoteDeviceHostLiveState.Offline)
        run()
        return verification
    }

    private fun Fixture.startApproval(card: RemoteDeviceRequest): SuspendGate {
        val gate = SuspendGate()
        reverify = gate::hold
        allow(card)
        assertTrue(gate.started.isCompleted)
        assertEquals(Status.Approving, status(card))
        assertFalse(state(card).canSelectDuration)
        assertFalse(state(card).canAllow)
        return gate
    }
}

package ai.okou.android.chat

import ai.okou.android.SuspendGate
import ai.okou.android.api.httpError
import ai.okou.android.chat.RemoteDeviceActionModel.ApprovalState
import ai.okou.android.chat.RemoteDeviceActionModel.CardState
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.chat.RemoteDeviceService as DeviceService
import ai.okou.android.chat.RemoteWireAction as WireAction
import ai.okou.android.completeOnExit
import ai.okou.android.remotedevices.runStep
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceServiceActionModelTest : RemoteDeviceActionFixture() {
    @Test
    fun controlDoesNotApproveForwarding() = runFixture { fixture ->
        val control = noFollowupService(DeviceService.CONTROL)
        val network =
            noFollowupService(DeviceService.NETWORK, "ffffffff-ffff-4fff-8fff-ffffffffffff")
        fixture.setServicePolicies(
            RemoteWireService.EXEC to WireAction.ASK,
            RemoteWireService.FS to WireAction.ASK,
            RemoteWireService.FORWARD to WireAction.ASK,
        )
        fixture.activate(control, network)
        fixture.allow(control)
        assertEquals(Status.Allowed, fixture.status(control))
        assertEquals(Status.Ready, fixture.status(network))
        assertEquals(RemoteDeviceAccessTarget.CONTROL, fixture.serviceGrants.single().second)
        fixture.allow(network)
        assertEquals(RemoteDeviceAccessTarget.FORWARD, fixture.serviceGrants.last().second)
    }

    private fun Fixture.approveAndReconcileDirectory(
        card: RemoteDeviceRequest,
        expectedTarget: RemoteDeviceAccessTarget,
        directory: () -> RemoteDeviceDirectorySnapshot,
    ) {
        val refreshGate = CompletableDeferred<Unit>()
        beforeServiceGrant = {
            readDirectory = {
                refreshGate.await()
                directory()
            }
        }
        allow(card)
        // Stays Approving until authoritative post-204 directory truth lands.
        assertEquals(Status.Approving, status(card))
        assertEquals(listOf(Triple(card.deviceId, expectedTarget, card.threadId)), serviceGrants)
        refreshGate.complete(Unit)
        run()
        assertEquals(Status.Allowed, status(card))
    }

    @Test
    fun perServiceApprovalCallsSetServiceAccessAndReconcilesAuthoritativeExpiry() =
        runFixture { fixture ->
            val execRequest = noFollowupService()
            val fsRequest =
                noFollowupService(DeviceService.FS, "ffffffff-ffff-4fff-8fff-ffffffffffff")
            fixture.setServicePolicies(
                RemoteWireService.FS to WireAction.ALLOW,
                RemoteWireService.EXEC to WireAction.ASK,
            )
            val authoritativeExpiry = fixture.clock.now() + 20.seconds
            fixture.activate(execRequest, fsRequest)
            assertEquals(Status.Ready, fixture.status(execRequest))
            assertEquals(Status.Allowed, fixture.status(fsRequest))

            fixture.approveAndReconcileDirectory(execRequest, RemoteDeviceAccessTarget.EXEC) {
                val remoteWireServices =
                    listOf(
                        servicePolicy(RemoteWireService.FS, WireAction.ALLOW),
                        servicePolicy(
                            RemoteWireService.EXEC,
                            WireAction.ALLOW,
                            authoritativeExpiry.toString(),
                        ),
                    )
                fixture.directory("Build Mac", services = remoteWireServices)
            }
            assertEquals(2, fixture.directoryReads)

            // Reconciled server expiry (20s) expires exec without touching sibling fs.
            fixture.advance(20_000)
            assertEquals(Status.Ready, fixture.status(execRequest))
            assertEquals(Status.Allowed, fixture.status(fsRequest))
        }

    @Test
    fun deniedMissingAndMismatchedCapabilitiesAreUnavailableWithoutWriting() = runTest {
        withFixture { fixture ->
            val execReq =
                noFollowupService(DeviceService.EXEC, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
            val desktopReq =
                noFollowupService(DeviceService.DESKTOP, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
            val unscoped = noFollowupRequest("cccccccc-cccc-4ccc-8ccc-cccccccccccc")
            fixture.setExecPolicy(WireAction.DENY)
            fixture.activate(execReq, desktopReq, unscoped)
            assertEquals(Status.Unavailable, fixture.status(execReq))
            assertEquals(Status.Unavailable, fixture.status(desktopReq))
            assertEquals(Status.Unavailable, fixture.status(unscoped))

            fixture.allow(execReq, desktopReq, unscoped)
            assertNoWrites(fixture)
        }

        withFixture { fixture ->
            val execReq = noFollowupService(actionId = "exec")
            fixture.servicePolicies = null
            fixture.activate(request, execReq)
            assertEquals(Status.Unavailable, fixture.status(request))
            assertEquals(Status.Unavailable, fixture.status(execReq))
            fixture.allow(request, execReq)
            fixture.continueAccess(request)
            assertNoWrites(fixture)
        }
    }

    @Test
    fun anUnscopedLinkNeedsTheSameTargetAtConfirmation() = runFixture { fixture ->
        fixture.readDirectory = {
            directorySnapshot(
                RemoteDeviceDirectoryEntry(
                    request.deviceId,
                    "Shared computer",
                    services = listOf(servicePolicy(RemoteWireService.EXEC, WireAction.ALLOW)),
                ),
            )
        }
        fixture.activate(request)
        assertEquals(Status.Unavailable, fixture.status(request))
        fixture.allow(request)
        fixture.continueAccess(request)
        assertNoWrites(fixture)

        fixture.setDirectory()
        fixture.emitDirectoryChange()
        fixture.beforeServiceGrant = { fixture.enableUnified(unifiedPolicies(WireAction.ALLOW)) }
        fixture.allow(request)
        assertEquals(RemoteDeviceAccessTarget.CONTROL, fixture.serviceGrants.single().second)
        assertTrue(fixture.state(request).unifiedAccess)
        assertTrue(fixture.sends.isEmpty())
        assertTrue(fixture.state(request).canContinue)
        fixture.continueAccess(request)
        assertEquals(request.actionId, fixture.sends.single().clientEventId)
    }

    @Test
    fun batchCannotContinueWhenConfirmationDropsARequestedOperation() = runFixture { fixture ->
        val control = serviceRequest(DeviceService.CONTROL)
        val item =
            RemoteBatchItem(
                control.deviceId,
                DeviceService.CONTROL,
                control.reason,
                listOf(DeviceService.EXEC, DeviceService.FS),
            )
        val batch = control.copy(batch = RemoteBatch("[]", listOf(item)))
        fixture.setServicePolicies(
            RemoteWireService.EXEC to WireAction.ASK,
            RemoteWireService.FS to WireAction.ASK,
        )
        fixture.activate(batch)
        fixture.beforeServiceGrant = { fixture.setExecPolicy(WireAction.ALLOW) }
        fixture.allow(batch)

        assertEquals(1, fixture.serviceGrants.size)
        assertEquals(Status.Unavailable, fixture.status(batch))
        assertFalse(fixture.state(batch).canContinue)
        assertTrue(fixture.sends.isEmpty())
    }

    @Test
    fun deniedServiceRecoversOnRealtimePolicyChangeToAskAndAllow() = runFixture { fixture ->
        val execReq = noFollowupService()
        fixture.setExecPolicy(WireAction.DENY)
        fixture.activate(execReq)
        assertEquals(Status.Unavailable, fixture.status(execReq))

        fixture.setExecPolicy()
        fixture.emitDirectoryChange()
        assertEquals(Status.Ready, fixture.status(execReq))

        fixture.setExecPolicy(WireAction.ALLOW)
        fixture.emitDirectoryChange()
        assertEquals(Status.Allowed, fixture.status(execReq))
    }

    @Test
    fun serviceFollowupFailureRemainsRetryableUntilRequestedServiceIsRevoked() =
        runFixture { fixture ->
            val execReq = serviceRequest()
            fixture.setServicePolicies(
                RemoteWireService.FS to WireAction.ALLOW,
                RemoteWireService.EXEC to WireAction.ASK,
            )
            val policies = fixture.servicePolicies
            fixture.beforeSend = { throw networkError() }
            fixture.activate(execReq)
            fixture.allow(execReq)
            assertEquals(Status.Allowed, fixture.status(execReq))
            assertEquals(FollowupState.Failed, fixture.followup(execReq))
            assertTrue(fixture.state(execReq).canContinue)

            // Revoke EXEC while leaving FS allowed; continue is no longer available.
            fixture.servicePolicies = policies
            fixture.emitDirectoryChange()
            assertEquals(Status.Ready, fixture.status(execReq))
            assertFalse(fixture.state(execReq).canContinue)
            assertEquals(1, fixture.sends.size)
        }

    @Test
    fun resourcePolicyApprovesReconcilesAuthoritativeExpiryAndExpiresIndependently() =
        runFixture { fixture ->
            val resourcesReq = noFollowupService(DeviceService.RESOURCES)
            val execReq =
                noFollowupService(DeviceService.EXEC, "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
            fixture.setExecPolicy(WireAction.ALLOW)
            val execAllow = fixture.servicePolicies
            fixture.resourcePolicy = resourcePolicy(WireAction.ASK)
            val authoritativeExpiry = fixture.clock.now() + 15.seconds
            fixture.activate(resourcesReq, execReq)
            assertEquals(Status.Ready, fixture.status(resourcesReq))
            assertEquals(Status.Allowed, fixture.status(execReq))

            fixture.approveAndReconcileDirectory(resourcesReq, RemoteDeviceAccessTarget.RESOURCES) {
                fixture.directory(
                    "Build Mac",
                    services = execAllow,
                    resourcePolicy =
                        resourcePolicy(WireAction.ALLOW, authoritativeExpiry.toString()),
                )
            }

            fixture.advance(15_000)
            assertEquals(Status.Ready, fixture.status(resourcesReq))
            assertEquals(Status.Allowed, fixture.status(execReq))
        }

    @Test
    fun resourcesRequireAPolicyAndAnExplicitServiceList() = runTest {
        // Empty services list with resourcePolicy = DENY is unavailable, and recovers on ASK/ALLOW.
        withFixture { fixture ->
            val resourcesReq = noFollowupService(DeviceService.RESOURCES)
            fixture.servicePolicies = emptyList()
            fixture.resourcePolicy = resourcePolicy(WireAction.DENY)
            fixture.activate(resourcesReq)
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))

            fixture.resourcePolicy = resourcePolicy(WireAction.ASK)
            fixture.emitDirectoryChange()
            assertEquals(Status.Ready, fixture.status(resourcesReq))
        }

        // Missing resourcePolicy on service-scoped device is unavailable.
        withFixture { fixture ->
            val resourcesReq = noFollowupService(DeviceService.RESOURCES)
            fixture.servicePolicies = emptyList()
            fixture.resourcePolicy = null
            fixture.activate(resourcesReq)
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))
        }

        // An omitted services list gives no authority, even with a resource policy.
        withFixture { fixture ->
            val resourcesReq = noFollowupService(DeviceService.RESOURCES)
            fixture.servicePolicies = null
            fixture.resourcePolicy = resourcePolicy(WireAction.ASK)
            fixture.activate(resourcesReq)
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))
            fixture.allow(resourcesReq)
            assertNoWrites(fixture)
        }
    }

    @Test
    fun cancelledServiceApprovalReturnsCardToReadyAndAllowsRetry() = runFixture { fixture ->
        val execReq = noFollowupService()
        fixture.setExecPolicy()
        fixture.beforeServiceGrant = {
            throw CancellationException("Session reverification cancelled")
        }
        fixture.activate(execReq)
        fixture.allow(execReq)
        assertEquals(Status.Ready, fixture.status(execReq))
        assertEquals(ApprovalState.Idle, fixture.entry(execReq)?.approval)
        assertEquals(1, fixture.serviceGrants.size)

        fixture.beforeServiceGrant = {}
        fixture.allow(execReq)
        assertEquals(Status.Allowed, fixture.status(execReq))
        assertEquals(2, fixture.serviceGrants.size)
        assertEquals(1, fixture.directoryChangedCallbacks)
    }

    @Test
    fun committedServiceApprovalNotifiesDirectoryChangedEvenWhenFollowupReadFails() =
        runFixture { fixture ->
            val execReq = noFollowupService()
            fixture.setExecPolicy()
            fixture.activate(execReq)
            assertEquals(0, fixture.directoryChangedCallbacks)

            fixture.readDirectory = { throw httpError(503, retryAfter = 0) }
            fixture.allow(execReq)
            assertEquals(1, fixture.serviceGrants.size)
            assertEquals(1, fixture.directoryChangedCallbacks)
            assertEquals(DirectoryStatus.Failed, fixture.directoryStatus)
        }

    private fun Fixture.unifiedDirectory(
        services: List<RemoteDeviceServicePolicy>? = servicePolicies,
        resourcePolicy: RemoteDeviceResourcePolicy? = null,
    ) =
        directory(
            "Build Mac",
            services = services,
            resourcePolicy = resourcePolicy,
            unifiedAccess = true,
        )

    @Test
    fun unifiedMacApprovesWithMacTargetReconcilesAuthoritativeExpiryAndExpiresLive() =
        runFixture { fixture ->
            val macReq = noFollowupRequest()
            fixture.enableUnified(resource = resourcePolicy(WireAction.ASK))
            val serviceExpiry = fixture.clock.now() + 30.seconds
            val resourceExpiry = fixture.clock.now() + 15.seconds
            fixture.activate(macReq)
            val initial = fixture.state(macReq)
            assertEquals(Status.Ready, initial.status)
            assertTrue(initial.unifiedAccess)

            fixture.approveAndReconcileDirectory(macReq, RemoteDeviceAccessTarget.MAC) {
                fixture.unifiedDirectory(
                    services = unifiedPolicies(WireAction.ALLOW, serviceExpiry.toString()),
                    resourcePolicy = resourcePolicy(WireAction.ALLOW, resourceExpiry.toString()),
                )
            }

            // Earliest effective policy expiry (15s on resourcePolicy) expires the unified grant.
            fixture.advance(14_999)
            assertEquals(Status.Allowed, fixture.status(macReq))
            fixture.advance(1)
            assertEquals(Status.Ready, fixture.status(macReq))
        }

    @Test
    fun unifiedMacRejectsServiceScopedRequestsAndEmptyServicesWithoutWriting() = runTest {
        withFixture { fixture ->
            fixture.enableUnified(resource = resourcePolicy(WireAction.ASK))
            val execReq =
                noFollowupService(DeviceService.EXEC, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
            val resourcesReq =
                noFollowupService(DeviceService.RESOURCES, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
            fixture.activate(execReq, resourcesReq)
            assertEquals(Status.Unavailable, fixture.status(execReq))
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))

            fixture.allow(execReq, resourcesReq)
            assertNoWrites(fixture)
        }

        withFixture { fixture ->
            val macReq = noFollowupRequest()
            fixture.enableUnified(emptyList(), resourcePolicy(WireAction.ASK))
            fixture.activate(macReq)
            val emptyState = fixture.state(macReq)
            assertEquals(Status.Unavailable, emptyState.status)
            assertFalse(emptyState.unifiedAccess)
            fixture.allow(macReq)
            assertNoWrites(fixture)
        }
    }

    @Test
    fun unifiedMacDenyInServiceOrResourcePolicyIsUnavailableAndRecoversLive() =
        runFixture { fixture ->
            val macReq = noFollowupRequest()
            fixture.enableUnified(
                services =
                    listOf(
                        servicePolicy(RemoteWireService.EXEC, WireAction.ALLOW),
                        servicePolicy(RemoteWireService.FS, WireAction.DENY),
                    ),
                resource = resourcePolicy(WireAction.ALLOW),
            )
            fixture.activate(macReq)
            assertEquals(Status.Unavailable, fixture.status(macReq))

            // Resource policy DENY also blocks unified access even if services are ALLOW.
            fixture.servicePolicies = unifiedPolicies(WireAction.ALLOW)
            fixture.resourcePolicy = resourcePolicy(WireAction.DENY)
            fixture.emitDirectoryChange()
            assertEquals(Status.Unavailable, fixture.status(macReq))

            // Changing back to ASK recovers live, and all ALLOW becomes Allowed.
            fixture.resourcePolicy = resourcePolicy(WireAction.ASK)
            fixture.emitDirectoryChange()
            assertEquals(Status.Ready, fixture.status(macReq))

            fixture.resourcePolicy = resourcePolicy(WireAction.ALLOW)
            fixture.emitDirectoryChange()
            assertEquals(Status.Allowed, fixture.status(macReq))
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceDirectoryOrderingTest : RemoteDeviceActionFixture() {
    private fun execDevice(id: String, name: String, action: WireAction) =
        RemoteDeviceDirectoryEntry(
            id = id,
            displayName = name,
            services = listOf(servicePolicy(RemoteWireService.EXEC, action)),
        )

    private val deviceB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

    private val cardA = serviceRequest(actionId = "card-a")
    private val cardB = serviceRequest(actionId = "card-b").copy(deviceId = deviceB)

    private fun pendingDirectory() =
        directorySnapshot(
            execDevice(request.deviceId, "Device A", WireAction.ASK),
            execDevice(deviceB, "Device B", WireAction.ASK),
        )

    private fun afterFirstApproval(second: WireAction) =
        directorySnapshot(
            execDevice(request.deviceId, "Device A", WireAction.ALLOW),
            execDevice(deviceB, "B2", second),
        )

    @Test
    fun olderPostGrantReadCannotReenableAPausedApprovalAfterInvalidation() = runFixture { fixture ->
        val postGrant = SuspendGate()
        fixture.readDirectory = {
            if (fixture.directoryReads == 1) pendingDirectory()
            else {
                postGrant.hold()
                afterFirstApproval(WireAction.ASK)
            }
        }
        fixture.activate(cardA, cardB)
        fixture.allow(cardA)
        assertTrue(postGrant.started.isCompleted)
        val verification = SuspendGate()
        fixture.reverify = verification::hold
        fixture.allow(cardB)
        assertTrue(verification.started.isCompleted)
        fixture.model.deactivate(cardA)
        fixture.model.deactivate(cardB)
        fixture.emitDirectoryChange()
        runStep { postGrant.release.complete(Unit) }
        runStep { verification.release.complete(Unit) }

        assertEquals(listOf(cardA.deviceId), fixture.serviceGrants.map { it.first })
        assertEquals(listOf(cardA.actionId), fixture.sends.map { it.clientEventId })
        assertEquals(Status.Ready, fixture.status(cardB))
        assertEquals(2, fixture.directoryReads)
    }

    private suspend fun Fixture.retryPostApprovalReadAfterBackgroundRefresh(
        retry: () -> RemoteDeviceDirectorySnapshot,
    ) {
        readDirectory = {
            when (directoryReads) {
                1 -> pendingDirectory()
                2 -> throw httpError(503)
                3 -> afterFirstApproval(WireAction.ASK)
                else -> retry()
            }
        }
        activate(cardA, cardB)
        allow(cardA)
        advance(1_000L)
        emitDirectoryChange()
        assertEquals("B2", state(cardB).deviceName)
        assertTrue(state(cardB).canAllow)
        advance(2_000L)
        assertEquals(4, directoryReads)
        assertEquals(1, serviceGrants.size)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun postApprovalRetrySeesRevokedGrantBeforeSendingFollowup() = runFixture { fixture ->
        fixture.retryPostApprovalReadAfterBackgroundRefresh { pendingDirectory() }
        assertEquals(Status.Ready, fixture.status(cardA))
        assertTrue(fixture.state(cardA).canAllow)
    }

    @Test
    fun postApprovalRetryDenialEvictsDirectoryLoadedDuringBackoff() = runFixture { fixture ->
        fixture.retryPostApprovalReadAfterBackgroundRefresh { throw httpError(403) }
        assertEquals(DirectoryStatus.Failed, fixture.directoryStatus)
        assertFalse(fixture.state(cardA).hasLoadedDirectory)
        assertFalse(fixture.state(cardB).canAllow)
    }

    @Test
    fun failedSecondReadbackStaysVisibleWhenTheLastBackgroundAttemptFails() =
        runFixture { fixture ->
            val grantA = SuspendGate()
            val grantB = SuspendGate()
            val last = SuspendGate()
            // Hold the last background attempt while A confirms and B exhausts its readback.
            fixture.readDirectory = {
                when (fixture.directoryReads) {
                    1 -> pendingDirectory()
                    4 -> {
                        last.hold()
                        throw httpError(429, retryAfter = 0)
                    }
                    5 -> afterFirstApproval(WireAction.ASK)
                    else -> throw httpError(429, retryAfter = 0)
                }
            }
            completeOnExit(grantA.release, grantB.release, last.release) {
                fixture.activate(cardA, cardB)
                fixture.beforeServiceGrant = { grantA.hold() }
                fixture.allow(cardA)
                fixture.beforeServiceGrant = { grantB.hold() }
                fixture.allow(cardB)
                fixture.emitDirectoryChange()
                assertTrue(last.started.isCompleted)
                runStep { grantA.release.complete(Unit) }
                assertEquals(Status.Allowed, fixture.status(cardA))
                runStep { grantB.release.complete(Unit) }
            }
            runCurrent()

            assertEquals(8, fixture.directoryReads)
            assertTrue(fixture.state(cardB).directoryFailed)
            assertFalse(fixture.state(cardB).canAllow)
            fixture.allow(cardB)
            assertEquals(2, fixture.serviceGrants.size)
            assertEquals(listOf(cardA.actionId), fixture.sends.map { it.clientEventId })

            fixture.readDirectory = { afterFirstApproval(WireAction.ALLOW) }
            fixture.emitDirectoryChange()
            assertTrue(fixture.state(cardB).canContinue)
        }

    @Test
    fun queuedRefreshRemovesASiblingWhileAnOlderServiceReadbackIsPending() = runFixture { fixture ->
        val readback = SuspendGate()
        val last = SuspendGate()
        fixture.readDirectory = {
            when (fixture.directoryReads) {
                1 -> pendingDirectory()
                2 -> {
                    readback.hold()
                    afterFirstApproval(WireAction.ASK)
                }
                3,
                4 -> throw httpError(429, retryAfter = 0)
                5 -> {
                    last.hold()
                    afterFirstApproval(WireAction.ASK)
                }
                else -> directorySnapshot(execDevice(cardA.deviceId, "Device A", WireAction.ALLOW))
            }
        }
        completeOnExit(readback.release, last.release) {
            fixture.activate(cardA, cardB)
            fixture.allow(cardA)
            assertTrue(readback.started.isCompleted)
            fixture.emitDirectoryChange()
            assertTrue(last.started.isCompleted)
            fixture.emitDirectoryChange()
            runStep { last.release.complete(Unit) }
            assertEquals(Status.Unavailable, fixture.status(cardB))
        }
        runCurrent()

        assertEquals(6, fixture.directoryReads)
        assertEquals(Status.Unavailable, fixture.status(cardB))
        assertFalse(fixture.state(cardB).canAllow)
        assertEquals(listOf(cardA.actionId), fixture.sends.map { it.clientEventId })
    }

    @Test
    fun olderServiceReadbackCannotReviveAPausedApprovalAfterReentry() = runTest {
        for (cancel in listOf(false, true)) {
            withFixture { fixture ->
                val readback = SuspendGate()
                val verification = SuspendGate()
                val last = SuspendGate()
                fixture.readDirectory = {
                    when (fixture.directoryReads) {
                        1 -> pendingDirectory()
                        2 -> {
                            readback.hold()
                            afterFirstApproval(WireAction.ASK)
                        }
                        else -> {
                            if (fixture.directoryReads == 5) last.hold()
                            throw httpError(429, retryAfter = 0)
                        }
                    }
                }
                completeOnExit(readback.release, verification.release, last.release) {
                    fixture.activate(cardA, cardB)
                    fixture.allow(cardA)
                    assertTrue(readback.started.isCompleted)
                    fixture.reverify = verification::hold
                    fixture.allow(cardB)
                    assertTrue(verification.started.isCompleted)
                    fixture.model.deactivate(cardA)
                    fixture.model.deactivate(cardB)
                    fixture.activate(cardB)
                    assertTrue(last.started.isCompleted)
                    if (cancel) fixture.model.deactivate(cardB)
                    runStep { last.release.complete(Unit) }
                    runStep { readback.release.complete(Unit) }
                    runStep { verification.release.complete(Unit) }
                }
                runCurrent()

                assertEquals(listOf(cardA.deviceId), fixture.serviceGrants.map { it.first })
                assertEquals(5, fixture.directoryReads)
                assertEquals(!cancel, fixture.state(cardB).directoryFailed)
                assertFalse(fixture.state(cardB).canAllow)

                fixture.readDirectory = { afterFirstApproval(WireAction.ASK) }
                if (cancel) fixture.activate(cardB) else fixture.emitDirectoryChange()
                assertTrue(fixture.state(cardB).canAllow)
                assertEquals(1, fixture.serviceGrants.size)
            }
        }
    }

    @Test
    fun postGrantReadStartedAfterTheChangeCoversTheLastFailure() =
        checkPostGrantRead(changeFirst = true)

    @Test
    fun postGrantReadStartedBeforeTheChangeKeepsTheLastFailureVisible() =
        checkPostGrantRead(changeFirst = false)

    private fun checkPostGrantRead(changeFirst: Boolean) = runTest {
        for (failureFirst in listOf(true, false)) {
            withFixture { fixture ->
                val grant = SuspendGate()
                val last = SuspendGate()
                val readback = SuspendGate()
                fixture.beforeServiceGrant = { grant.hold() }
                fixture.readDirectory = {
                    when (fixture.directoryReads) {
                        1 -> pendingDirectory()
                        2,
                        3 -> throw httpError(429, retryAfter = 0)
                        4 -> {
                            last.hold()
                            throw httpError(429, retryAfter = 0)
                        }
                        else -> {
                            readback.hold()
                            afterFirstApproval(WireAction.ASK)
                        }
                    }
                }
                completeOnExit(grant.release, last.release, readback.release) {
                    fixture.activate(cardA, cardB)
                    fixture.allow(cardA)
                    fixture.emitDirectoryChange()
                    assertTrue(last.started.isCompleted)
                    if (changeFirst) fixture.emitDirectoryChange()
                    runStep { grant.release.complete(Unit) }
                    assertTrue(readback.started.isCompleted)
                    if (!changeFirst) fixture.emitDirectoryChange()
                    if (failureFirst) {
                        runStep { last.release.complete(Unit) }
                        assertTrue(fixture.state(cardB).directoryFailed)
                    } else {
                        runStep { readback.release.complete(Unit) }
                        assertFalse(fixture.state(cardB).canAllow)
                    }
                }
                runCurrent()

                assertEquals(5, fixture.directoryReads)
                assertEquals(listOf(cardA.actionId), fixture.sends.map { it.clientEventId })
                assertEquals("B2", fixture.state(cardB).deviceName)
                assertEquals(changeFirst, fixture.state(cardB).canAllow)
                assertEquals(!changeFirst, fixture.state(cardB).directoryFailed)
            }
        }
    }

    @Test
    fun supersededDirectoryDenialDoesNotDropAChangeAfterGrant() = runFixture { fixture ->
        val grant = SuspendGate()
        val background = SuspendGate()
        fixture.beforeServiceGrant = { grant.hold() }
        fixture.readDirectory = {
            when (fixture.directoryReads) {
                1 -> pendingDirectory()
                2 -> {
                    background.hold()
                    throw httpError(403)
                }
                3 -> afterFirstApproval(WireAction.ASK)
                else -> afterFirstApproval(WireAction.DENY)
            }
        }
        completeOnExit(grant.release, background.release) {
            fixture.activate(cardA, cardB)
            fixture.allow(cardA)
            fixture.emitDirectoryChange()
            assertTrue(background.started.isCompleted)
            runStep { grant.release.complete(Unit) }
            assertEquals("B2", fixture.state(cardB).deviceName)
            assertEquals(DirectoryStatus.Loading, fixture.directoryStatus)
            // The next policy change is newer than both the held read and the grant.
            repeat(2) { fixture.emitDirectoryChange() }
        }
        runCurrent()
        assertEquals(Status.Unavailable, fixture.status(cardB))
        assertFalse(fixture.state(cardB).canAllow)
        assertEquals(4, fixture.directoryReads)
        assertEquals(1, fixture.serviceGrants.size)
    }

    @Test
    fun postApprovalAccessLossEvictsAndOlderBackgroundReadCannotRestoreReady() = runTest {
        // Current post-approval 403 evicts cached devices and stays Failed after an older read.
        withFixture { fixture ->
            val writeGate = CompletableDeferred<Unit>()
            val backgroundGate = SuspendGate()
            fixture.beforeServiceGrant = { writeGate.await() }
            fixture.readDirectory = {
                when (fixture.directoryReads) {
                    1 -> pendingDirectory()
                    2 -> {
                        backgroundGate.hold()
                        pendingDirectory()
                    }
                    else -> throw httpError(403)
                }
            }
            fixture.activate(cardA, cardB)
            fixture.allow(cardA)
            assertEquals(Status.Approving, fixture.status(cardA))

            fixture.emitDirectoryChange()
            assertTrue(backgroundGate.started.isCompleted)
            assertEquals(DirectoryStatus.Loading, fixture.directoryStatus)

            fun assertEvicted() {
                assertEquals(DirectoryStatus.Failed, fixture.directoryStatus)
                assertFalse(fixture.state(cardA).hasLoadedDirectory)
                assertFalse(fixture.state(cardB).hasLoadedDirectory)
                assertFalse(fixture.state(cardB).canAllow)
                assertTrue(fixture.sends.isEmpty())
            }
            runStep { writeGate.complete(Unit) }
            assertEvicted()

            runStep { backgroundGate.release.complete(Unit) }
            assertEvicted()
            assertEquals(1, fixture.serviceGrants.size)
        }

        // Superseded post-approval 403 after a newer Ready read leaves the newer directory intact.
        withFixture { fixture ->
            val postGrantGate = SuspendGate()
            fixture.readDirectory = {
                when (fixture.directoryReads) {
                    1 -> pendingDirectory()
                    2 -> {
                        postGrantGate.hold()
                        throw httpError(403)
                    }
                    else -> afterFirstApproval(WireAction.ASK)
                }
            }
            fixture.activate(cardA, cardB)
            fixture.allow(cardA)
            assertTrue(postGrantGate.started.isCompleted)

            fixture.emitDirectoryChange()
            assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
            assertEquals("B2", fixture.state(cardB).deviceName)

            runStep { postGrantGate.release.complete(Unit) }
            assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
            assertEquals(Status.Allowed, fixture.status(cardA))
            assertTrue(fixture.state(cardA).canContinue)
            assertEquals("B2", fixture.state(cardB).deviceName)
            assertTrue(fixture.state(cardB).canAllow)
            assertFalse(fixture.state(cardB).directoryFailed)
            assertEquals(1, fixture.serviceGrants.size)
            assertTrue(fixture.sends.isEmpty())
        }
    }

    @Test
    fun observeIsolatesSiblingUpdatesAndReconcilesHistoryReceiptsInModel() = runFixture { fixture ->
        val cardA = request
        val cardB = noFollowupRequest("44444444-4444-4444-8444-444444444444")
        fixture.activate(cardA)

        val emissions = mutableListOf<CardState>()
        val collector = launch { fixture.model.observe(cardA).toList(emissions) }
        runCurrent()
        val baselineCount = emissions.size
        assertEquals(Status.Ready, emissions.last().status)

        // Activating and cancelling sibling cardB must emit zero updates to cardA.
        fixture.model.activate(cardB)
        fixture.model.cancel(cardB)
        runStep { fixture.model.deactivate(cardB) }
        assertEquals(baselineCount, emissions.size)

        // Failing cardA's follow-up then receiving an authoritative history receipt reconciles
        // directly in observe(cardA) without Compose locals.
        fixture.beforeSend = { throw httpError(403) }
        fixture.allow(cardA)
        assertEquals(Status.Allowed, emissions.last().status)
        assertEquals(FollowupState.Failed, emissions.last().followup)

        fixture.recordHistory(cardA.threadId, cardA.actionId, FollowupDelivery.Sent)
        assertEquals(FollowupState.Sent, emissions.last().followup)

        fixture.recordHistory(cardA.threadId, cardA.actionId, FollowupDelivery.Rejected)
        assertEquals(FollowupState.Rejected, emissions.last().followup)

        collector.cancel()
    }

    @Test
    fun observeEvaluatesExpiredGrantAtCurrentClockBeforeActivation() = runFixture { fixture ->
        val macReq = noFollowupRequest()
        fixture.enableUnified(
            services =
                unifiedPolicies(WireAction.ALLOW, (fixture.clock.now() + 10.seconds).toString()),
        )
        fixture.activate(macReq)
        assertEquals(Status.Allowed, fixture.status(macReq))

        // Deactivating stops the expiry timer; advancing time past expiry must not emit a
        // stale Allowed frame when observe() subscribes before activate().
        fixture.model.deactivate(macReq)
        fixture.advance(15.seconds)

        val emissions = mutableListOf<CardState>()
        val collector = launch { fixture.model.observe(macReq).toList(emissions) }
        runCurrent()
        assertEquals(listOf(Status.Ready), emissions.map { it.status })
        collector.cancel()
    }
}

package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RemoteDeviceAccessTarget
import ai.okou.android.api.RemoteDeviceService
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicy
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicyAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItem
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemService
import ai.okou.android.chat.RemoteDeviceActionModel.ApprovalState
import ai.okou.android.chat.RemoteDeviceActionModel.CardState
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceUnifiedAccessModelTest : RemoteDeviceActionFixture() {
    private fun servicePolicy(
        service: RemoteDeviceDirectoryDevicesItemServicesItemService,
        action: RemoteDeviceDirectoryDevicesItemServicesItemAction,
        expiresAt: String? = null,
    ) = RemoteDeviceDirectoryDevicesItemServicesItem(service, action, expiresAt)

    private fun resourcePolicy(
        action: RemoteDeviceDirectoryDevicesItemResourcePolicyAction,
        expiresAt: String? = null,
    ) = RemoteDeviceDirectoryDevicesItemResourcePolicy(action, expiresAt)

    private fun unifiedPolicies(
        action: RemoteDeviceDirectoryDevicesItemServicesItemAction =
            RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
        expiresAt: String? = null,
    ) =
        listOf(
            servicePolicy(
                RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                action,
                expiresAt,
            ),
            servicePolicy(
                RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                action,
                expiresAt,
            ),
            servicePolicy(
                RemoteDeviceDirectoryDevicesItemServicesItemService.FORWARD,
                action,
                expiresAt,
            ),
            servicePolicy(
                RemoteDeviceDirectoryDevicesItemServicesItemService.DESKTOP,
                action,
                expiresAt,
            ),
        )

    @Test
    fun unifiedMacApprovesWithMacTargetReconcilesAuthoritativeExpiryAndExpiresLive() = runTest {
        withFixture { fixture ->
            val macReq = request.copy(callbackPrompt = null)
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()
            fixture.resourcePolicy =
                resourcePolicy(RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK)
            val serviceExpiry = fixture.clock.now() + 30.seconds
            val resourceExpiry = fixture.clock.now() + 15.seconds
            val refreshGate = CompletableDeferred<Unit>()
            fixture.beforeServiceGrant = {
                fixture.readDirectory = {
                    refreshGate.await()
                    fixture.directory(
                        "Build Mac",
                        granted = true,
                        services =
                            unifiedPolicies(
                                RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                                serviceExpiry.toString(),
                            ),
                        resourcePolicy =
                            resourcePolicy(
                                RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW,
                                resourceExpiry.toString(),
                            ),
                        unifiedAccess = true,
                    )
                }
            }
            fixture.model.activate(macReq)
            runCurrent()
            val initial = fixture.model.currentState(macReq, fixture.clock.now())
            assertEquals(Status.Ready, initial.status)
            assertTrue(initial.unifiedAccess)

            fixture.model.allow(macReq)
            runCurrent()
            assertEquals(Status.Approving, fixture.status(macReq))
            assertTrue(fixture.grants.isEmpty())
            assertEquals(
                listOf(Triple(macReq.deviceId, RemoteDeviceAccessTarget.MAC, macReq.threadId)),
                fixture.serviceGrants,
            )

            refreshGate.complete(Unit)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(macReq))

            // Earliest effective policy expiry (15s on resourcePolicy) expires the unified grant.
            advanceTimeBy(14_999)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(macReq))
            advanceTimeBy(1)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(macReq))
        }
    }

    @Test
    fun unifiedMacRejectsServiceScopedRequestsAndEmptyServicesWithoutWriting() = runTest {
        withFixture { fixture ->
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()
            fixture.resourcePolicy =
                resourcePolicy(RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK)
            val execReq =
                request.copy(
                    actionId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    callbackPrompt = null,
                    service = RemoteDeviceService.EXEC,
                )
            val resourcesReq =
                request.copy(
                    actionId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                    callbackPrompt = null,
                    service = RemoteDeviceService.RESOURCES,
                )
            fixture.model.activate(execReq)
            fixture.model.activate(resourcesReq)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(execReq))
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))

            fixture.model.allow(execReq)
            fixture.model.allow(resourcesReq)
            runCurrent()
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.serviceGrants.isEmpty())
        }

        withFixture { fixture ->
            val macReq = request.copy(callbackPrompt = null)
            fixture.unifiedAccess = true
            fixture.servicePolicies = emptyList()
            fixture.resourcePolicy =
                resourcePolicy(RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK)
            fixture.model.activate(macReq)
            runCurrent()
            val emptyState = fixture.model.currentState(macReq, fixture.clock.now())
            assertEquals(Status.Unavailable, emptyState.status)
            assertFalse(emptyState.unifiedAccess)
            fixture.model.allow(macReq)
            runCurrent()
            assertTrue(fixture.serviceGrants.isEmpty())
        }
    }

    @Test
    fun unifiedMacDenyInServiceOrResourcePolicyIsUnavailableAndRecoversLive() = runTest {
        withFixture { fixture ->
            val macReq = request.copy(callbackPrompt = null)
            fixture.unifiedAccess = true
            fixture.servicePolicies =
                listOf(
                    servicePolicy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                    ),
                    servicePolicy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.DENY,
                    ),
                )
            fixture.resourcePolicy =
                resourcePolicy(RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW)
            fixture.model.activate(macReq)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(macReq))

            // Resource policy DENY also blocks unified access even if services are ALLOW.
            fixture.servicePolicies =
                unifiedPolicies(RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW)
            fixture.resourcePolicy =
                resourcePolicy(RemoteDeviceDirectoryDevicesItemResourcePolicyAction.DENY)
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(macReq))

            // Changing back to ASK recovers live, and all ALLOW becomes Allowed.
            fixture.resourcePolicy =
                resourcePolicy(RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK)
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(macReq))

            fixture.resourcePolicy =
                resourcePolicy(RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW)
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(macReq))
        }
    }

    @Test
    fun unifiedMac404MarksUnavailableAndTransientErrorStaysRetryable() = runTest {
        withFixture { fixture ->
            val macReq = request.copy(callbackPrompt = null)
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()
            fixture.beforeServiceGrant = { throw ApiFailure.Http(404, null, "Not found", null) }
            fixture.model.activate(macReq)
            runCurrent()
            fixture.model.allow(macReq)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(macReq))
            assertEquals(
                ApprovalState.Unavailable,
                fixture.model.state.value.entries[macReq.key]?.approval,
            )
        }

        withFixture { fixture ->
            val macReq = request.copy(callbackPrompt = null)
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()
            fixture.beforeServiceGrant = { throw ApiFailure.Http(500, null, "Server error", null) }
            fixture.model.activate(macReq)
            runCurrent()
            fixture.model.allow(macReq)
            runCurrent()
            assertEquals(Status.ApprovalFailed, fixture.status(macReq))
            assertTrue(fixture.model.currentState(macReq, fixture.clock.now()).canAllow)
        }
    }

    @Test
    fun post204DirectoryReadFailureWithCallbackRecoversWithoutReapproving() = runTest {
        withFixture { fixture ->
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()
            fixture.beforeServiceGrant = {
                fixture.servicePolicies =
                    unifiedPolicies(
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                        (fixture.clock.now() + 10.minutes).toString(),
                    )
                fixture.readDirectory = { throw ApiFailure.Network(IOException("offline")) }
            }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            advanceTimeBy(60_000)
            runCurrent()

            val failed = fixture.model.currentState(request, fixture.clock.now())
            assertTrue(failed.directoryFailed)
            assertFalse(failed.canAllow)
            assertFalse(failed.canContinue)
            assertEquals(DirectoryStatus.Failed, fixture.model.state.value.directoryStatus)
            val entry = checkNotNull(fixture.model.state.value.entries[request.key])
            assertEquals(ApprovalState.Idle, entry.approval)
            assertEquals(FollowupState.Idle, entry.followup)
            assertTrue(fixture.sends.isEmpty())

            // Re-entering after connectivity returns refreshes the grant and enables Continue.
            fixture.readDirectory = {
                fixture.directory(
                    "Build Mac",
                    granted = true,
                    services = fixture.servicePolicies,
                    unifiedAccess = true,
                )
            }
            fixture.model.deactivate(request)
            fixture.model.activate(request)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            assertTrue(fixture.model.currentState(request, fixture.clock.now()).canContinue)
            fixture.model.continueAccess(request)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(FollowupState.Sent, fixture.followup(request))
            assertEquals(1, fixture.serviceGrants.size)
            assertEquals(listOf(request.actionId), fixture.sends.map { it.clientEventId })
        }
    }

    @Test
    fun post204DirectoryReadFailureWithoutCallbackBlocksReapprovalAndRecovers() = runTest {
        withFixture { fixture ->
            val macReq = request.copy(callbackPrompt = null)
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()
            fixture.beforeServiceGrant = {
                fixture.servicePolicies =
                    unifiedPolicies(
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                        (fixture.clock.now() + 10.minutes).toString(),
                    )
                fixture.readDirectory = { throw ApiFailure.Network(IOException("offline")) }
            }
            fixture.model.activate(macReq)
            runCurrent()
            fixture.model.allow(macReq)
            advanceTimeBy(60_000)
            runCurrent()

            val failed = fixture.model.currentState(macReq, fixture.clock.now())
            assertTrue(failed.directoryFailed)
            assertFalse(failed.canAllow)
            fixture.model.allow(macReq)
            runCurrent()
            assertEquals(1, fixture.serviceGrants.size)

            fixture.readDirectory = {
                fixture.directory(
                    "Build Mac",
                    granted = true,
                    services = fixture.servicePolicies,
                    unifiedAccess = true,
                )
            }
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(macReq))
            assertEquals(1, fixture.serviceGrants.size)
        }
    }

    @Test
    fun post204DirectoryReadFailureDuringBackgroundRefreshTriggersFreshRead() = runTest {
        withFixture { fixture ->
            val macReq = request.copy(callbackPrompt = null)
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()
            fixture.model.activate(macReq)
            runCurrent()

            val writeGate = CompletableDeferred<Unit>()
            val staleBgRead = CompletableDeferred<Unit>()
            var failNowRead = true
            fixture.beforeServiceGrant = {
                writeGate.await()
                fixture.servicePolicies =
                    unifiedPolicies(
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                        (fixture.clock.now() + 10.minutes).toString(),
                    )
            }
            fixture.model.allow(macReq)
            runCurrent()

            // Start a background directory read that will return stale pre-204 ASK.
            var readCount = 0
            fixture.readDirectory = {
                val n = ++readCount
                when {
                    n == 1 -> {
                        staleBgRead.await()
                        fixture.directory(
                            "Build Mac",
                            granted = false,
                            services = unifiedPolicies(),
                            unifiedAccess = true,
                        )
                    }
                    failNowRead -> throw ApiFailure.Http(400, null, "Bad request", null)
                    else ->
                        fixture.directory(
                            "Build Mac",
                            granted = true,
                            services = fixture.servicePolicies,
                            unifiedAccess = true,
                        )
                }
            }
            fixture.directoryChanges.emit(Unit)
            runCurrent()

            // Complete the 204 write; its immediate refresh fails with 400 while bg read is
            // Loading.
            writeGate.complete(Unit)
            runCurrent()

            // Now complete the stale bg read; because directoryInvalidated was set, a fresh read
            // runs immediately and resolves Allowed.
            failNowRead = false
            staleBgRead.complete(Unit)
            runCurrent()

            assertEquals(Status.Allowed, fixture.status(macReq))
            assertEquals(1, fixture.serviceGrants.size)
        }
    }

    @Test
    fun observeIsolatesSiblingUpdatesAndReconcilesHistoryReceiptsInModel() = runTest {
        withFixture { fixture ->
            val cardA = request
            val cardB =
                request.copy(
                    actionId = "44444444-4444-4444-8444-444444444444",
                    callbackPrompt = null,
                )
            fixture.model.activate(cardA)
            runCurrent()

            val emissions = mutableListOf<CardState>()
            val collector = launch { fixture.model.observe(cardA).toList(emissions) }
            runCurrent()
            val baselineCount = emissions.size
            assertEquals(Status.Ready, emissions.last().status)

            // Activating and cancelling sibling cardB must emit zero updates to cardA.
            fixture.model.activate(cardB)
            fixture.model.cancel(cardB)
            fixture.model.deactivate(cardB)
            runCurrent()
            assertEquals(baselineCount, emissions.size)

            // Failing cardA's follow-up then receiving an authoritative history receipt reconciles
            // directly in observe(cardA) without Compose locals.
            fixture.beforeSend = { throw ApiFailure.Http(403, null, null, null) }
            fixture.model.allow(cardA)
            runCurrent()
            assertEquals(Status.Allowed, emissions.last().status)
            assertEquals(FollowupState.Failed, emissions.last().followup)

            fixture.history.value =
                historyWithInput(cardA.threadId, cardA.actionId, FollowupDelivery.Sent)
            runCurrent()
            assertEquals(FollowupState.Sent, emissions.last().followup)

            fixture.history.value =
                historyWithInput(cardA.threadId, cardA.actionId, FollowupDelivery.Rejected)
            runCurrent()
            assertEquals(FollowupState.Rejected, emissions.last().followup)

            collector.cancel()
        }
    }

    @Test
    fun observeEvaluatesExpiredGrantAtCurrentClockBeforeActivation() = runTest {
        withFixture { fixture ->
            val macReq = request.copy(callbackPrompt = null)
            fixture.unifiedAccess = true
            fixture.servicePolicies =
                unifiedPolicies(
                    RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                    (fixture.clock.now() + 10.seconds).toString(),
                )
            fixture.model.activate(macReq)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(macReq))

            // Deactivating stops the expiry timer; advancing time past expiry must not emit a
            // stale Allowed frame when observe() subscribes before activate().
            fixture.model.deactivate(macReq)
            advanceTimeBy(15.seconds)
            runCurrent()

            val emissions = mutableListOf<CardState>()
            val collector = launch { fixture.model.observe(macReq).toList(emissions) }
            runCurrent()
            assertEquals(listOf(Status.Ready), emissions.map { it.status })
            collector.cancel()
        }
    }

    @Test
    fun skippedDirectoryRefreshAfterDeactivationDoesNotReportDirectoryFailure() = runTest {
        withFixture { fixture ->
            val macReq = request.copy(callbackPrompt = null)
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()
            fixture.model.activate(macReq)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(macReq))

            // Emit a directory change while offline, then leave before retry executes.
            fixture.readDirectory = { throw ApiFailure.Network(IOException("offline")) }
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            fixture.model.deactivate(macReq)
            advanceTimeBy(10.seconds)
            runCurrent()

            val idleState = fixture.model.currentState(macReq, fixture.clock.now())
            assertEquals(DirectoryStatus.Initial, idleState.directoryStatus)
            assertFalse(idleState.directoryFailed)
            assertFalse(idleState.canAllow)

            // Re-entering refreshes cleanly without flashing a failure state.
            fixture.readDirectory = {
                fixture.directory(
                    "Build Mac",
                    granted = false,
                    services = unifiedPolicies(),
                    unifiedAccess = true,
                )
            }
            fixture.model.activate(macReq)
            runCurrent()
            val resumed = fixture.model.currentState(macReq, fixture.clock.now())
            assertEquals(DirectoryStatus.Ready, resumed.directoryStatus)
            assertTrue(resumed.canAllow)
        }
    }

    @Test
    fun deactivationBeforeQueuedDirectoryRefreshNeverSticksLoadingAndCoalescesSiblings() = runTest {
        withFixture { fixture ->
            val macReq = request.copy(callbackPrompt = null)
            val siblingReq = macReq.copy(actionId = "55555555-5555-4555-8555-555555555555")
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()

            // Activating and immediately deactivating before the queued refresh starts must not
            // stick directoryStatus at Loading or issue a directory read.
            fixture.model.activate(macReq)
            fixture.model.deactivate(macReq)
            runCurrent()
            assertEquals(DirectoryStatus.Initial, fixture.model.state.value.directoryStatus)
            assertEquals(0, fixture.directoryReads)

            // Activating two cards in the same frame coalesces into a single directory read.
            fixture.model.activate(macReq)
            fixture.model.activate(siblingReq)
            runCurrent()
            assertEquals(DirectoryStatus.Ready, fixture.model.state.value.directoryStatus)
            assertEquals(1, fixture.directoryReads)
            fixture.model.deactivate(siblingReq)

            // Invalidation queued right before deactivating while a 204 approval finishes must let
            // refreshDirectoryNow() settle to Ready instead of sticking at Loading.
            val grantGate = CompletableDeferred<Unit>()
            fixture.beforeServiceGrant = { grantGate.await() }
            fixture.model.allow(macReq)
            runCurrent()
            assertEquals(Status.Approving, fixture.status(macReq))

            fixture.directoryChanges.emit(Unit)
            fixture.model.deactivate(macReq)
            grantGate.complete(Unit)
            runCurrent()

            assertEquals(DirectoryStatus.Ready, fixture.model.state.value.directoryStatus)
            assertEquals(Status.Allowed, fixture.status(macReq))
            assertEquals(2, fixture.directoryReads)
        }
    }
}

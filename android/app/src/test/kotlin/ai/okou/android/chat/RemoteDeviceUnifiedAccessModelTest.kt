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
    fun unifiedMac404ReconcilesExternalAllowDenyPermanentRejectionAndReadFailure() = runTest {
        // Case 1: concurrent external ALLOW -> Continued with 1 follow-up.
        withFixture { fixture ->
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()
            fixture.beforeServiceGrant = {
                fixture.servicePolicies =
                    unifiedPolicies(
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                        (fixture.clock.now() + 10.minutes).toString(),
                    )
                throw ApiFailure.Http(404, null, "Not found", null)
            }
            fixture.model.activate(request)
            runCurrent()
            fixture.model.allow(request)
            runCurrent()
            assertEquals(Status.Continued, fixture.status(request))
            assertEquals(listOf(request.actionId), fixture.sends.map { it.clientEventId })
            assertEquals(
                listOf(Triple(request.deviceId, RemoteDeviceAccessTarget.MAC, request.threadId)),
                fixture.serviceGrants,
            )
        }

        // Case 2: concurrent external DENY -> recoverable Unavailable -> Ready on ASK.
        withFixture { fixture ->
            val macReq = request.copy(callbackPrompt = null)
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()
            fixture.beforeServiceGrant = {
                fixture.servicePolicies =
                    unifiedPolicies(RemoteDeviceDirectoryDevicesItemServicesItemAction.DENY)
                throw ApiFailure.Http(404, null, "Not found", null)
            }
            fixture.model.activate(macReq)
            runCurrent()
            fixture.model.allow(macReq)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(macReq))

            fixture.servicePolicies = unifiedPolicies()
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(macReq))
        }

        // Case 3: still ASK after 404 -> permanent ApprovalState.Unavailable.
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

        // Case 4: directory read fails during 404 reconciliation -> ApprovalFailed & empty
        // recovery.
        withFixture { fixture ->
            val macReq = request.copy(callbackPrompt = null)
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()
            fixture.beforeServiceGrant = {
                fixture.readDirectory = { throw ApiFailure.Http(500, null, "Server error", null) }
                throw ApiFailure.Http(404, null, "Not found", null)
            }
            fixture.model.activate(macReq)
            runCurrent()
            fixture.model.allow(macReq)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(Status.ApprovalFailed, fixture.status(macReq))
            assertTrue(fixture.model.recoveryEntries().isEmpty())
        }
    }

    @Test
    fun unifiedMac404SettlesCapturedReceiptEvenIfGrantWasRevokedBeforeDirectoryRefresh() = runTest {
        withFixture { fixture ->
            val grantGate = CompletableDeferred<Unit>()
            fixture.unifiedAccess = true
            fixture.servicePolicies = unifiedPolicies()
            fixture.beforeServiceGrant = {
                grantGate.await()
                throw ApiFailure.Http(404, null, "Not found", null)
            }
            fixture.model.activate(request)
            runCurrent()

            fixture.model.allow(request)
            runCurrent()
            fixture.history.value =
                historyWithInput(request.threadId, request.actionId, FollowupDelivery.Sent)
            runCurrent()
            fixture.history.value = ConversationUiState()
            runCurrent()
            grantGate.complete(Unit)
            runCurrent()

            assertEquals(Status.Continued, fixture.status(request))
            assertEquals(
                ApprovalState.Idle,
                fixture.model.state.value.entries[request.key]?.approval,
            )
            assertEquals(
                FollowupState.Sent,
                fixture.model.state.value.entries[request.key]?.followup,
            )
            assertTrue(fixture.sends.isEmpty())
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

            assertEquals(Status.FollowupUnconfirmed, fixture.status(request))
            assertEquals(DirectoryStatus.Failed, fixture.model.state.value.directoryStatus)
            val recovered = fixture.model.recoveryEntries().single()
            assertEquals(ApprovalState.Idle, recovered.approval)
            assertEquals(FollowupState.Unconfirmed, recovered.followup)
            assertTrue(fixture.sends.isEmpty())

            // Re-entering after connectivity returns verifies grant and sends follow-up once.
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
            assertEquals(Status.Continued, fixture.status(request))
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

            // Refusing cardA's follow-up then receiving an authoritative history receipt reconciles
            // directly in observe(cardA) without Compose locals.
            fixture.beforeSend = { throw ApiFailure.Http(403, null, null, null) }
            fixture.model.allow(cardA)
            runCurrent()
            assertEquals(Status.FollowupRefused, emissions.last().status)

            fixture.history.value =
                historyWithInput(cardA.threadId, cardA.actionId, FollowupDelivery.Sent)
            runCurrent()
            assertEquals(Status.Continued, emissions.last().status)

            fixture.history.value =
                historyWithInput(cardA.threadId, cardA.actionId, FollowupDelivery.Rejected)
            runCurrent()
            assertEquals(Status.FollowupRejected, emissions.last().status)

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
    fun serviceReconciliationReadFailureStillSettlesCapturedReceipt() = runTest {
        for (notFound in listOf(false, true)) {
            withFixture { fixture ->
                val writeGate = CompletableDeferred<Unit>()
                fixture.unifiedAccess = true
                fixture.servicePolicies = unifiedPolicies()
                fixture.beforeServiceGrant = {
                    writeGate.await()
                    fixture.readDirectory = { throw ApiFailure.Http(500, null, "error", null) }
                    if (notFound) throw ApiFailure.Http(404, null, "Not found", null)
                }
                fixture.model.activate(request)
                runCurrent()

                fixture.model.allow(request)
                runCurrent()
                fixture.history.value =
                    historyWithInput(request.threadId, request.actionId, FollowupDelivery.Revoked)
                runCurrent()
                fixture.model.deactivate(request)
                fixture.history.value = ConversationUiState()
                runCurrent()
                writeGate.complete(Unit)
                advanceTimeBy(60_000)
                runCurrent()

                assertEquals(Status.FollowupRevoked, fixture.status(request))
                assertEquals(
                    ApprovalState.Idle,
                    fixture.model.state.value.entries[request.key]?.approval,
                )
                assertEquals(
                    FollowupState.Revoked,
                    fixture.model.state.value.entries[request.key]?.followup,
                )
                assertTrue(fixture.sends.isEmpty())
            }
        }
    }
}

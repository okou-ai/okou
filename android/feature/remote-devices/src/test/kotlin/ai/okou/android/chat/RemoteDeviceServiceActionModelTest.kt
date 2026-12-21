package ai.okou.android.chat

import ai.okou.android.chat.RemoteDeviceActionModel.ApprovalState
import ai.okou.android.chat.RemoteDeviceActionModel.CardState
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceServiceActionModelTest : RemoteDeviceActionFixture() {
    @Test
    fun controlDoesNotApproveForwarding() = runFixture { fixture ->
        val control = serviceRequest(RemoteDeviceService.CONTROL, callbackPrompt = null)
        val network =
            serviceRequest(
                RemoteDeviceService.NETWORK,
                callbackPrompt = null,
                actionId = "ffffffff-ffff-4fff-8fff-ffffffffffff",
            )
        fixture.servicePolicies =
            listOf(
                servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK),
                servicePolicy(RemoteWireService.FS, RemoteWireAction.ASK),
                servicePolicy(RemoteWireService.FORWARD, RemoteWireAction.ASK),
            )
        fixture.activate(control, network)
        fixture.allow(control)
        assertEquals(Status.Allowed, fixture.status(control))
        assertEquals(Status.Ready, fixture.status(network))
        assertEquals(RemoteDeviceAccessTarget.CONTROL, fixture.serviceGrants.single().second)
        fixture.allow(network)
        assertEquals(RemoteDeviceAccessTarget.FORWARD, fixture.serviceGrants.last().second)
    }

    @Test
    fun perServiceApprovalCallsSetServiceAccessAndReconcilesAuthoritativeExpiry() =
        runFixture { fixture ->
            val execRequest = serviceRequest(callbackPrompt = null)
            val fsRequest =
                serviceRequest(
                    RemoteDeviceService.FS,
                    callbackPrompt = null,
                    actionId = "ffffffff-ffff-4fff-8fff-ffffffffffff",
                )
            fixture.servicePolicies =
                listOf(
                    servicePolicy(RemoteWireService.FS, RemoteWireAction.ALLOW),
                    servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK),
                )
            val authoritativeExpiry = fixture.clock.now() + 20.seconds
            val refreshGate = CompletableDeferred<Unit>()
            fixture.beforeServiceGrant = {
                fixture.readDirectory = {
                    refreshGate.await()
                    fixture.directory(
                        "Build Mac",
                        granted = true,
                        services =
                            listOf(
                                servicePolicy(RemoteWireService.FS, RemoteWireAction.ALLOW),
                                servicePolicy(
                                    RemoteWireService.EXEC,
                                    RemoteWireAction.ALLOW,
                                    authoritativeExpiry.toString(),
                                ),
                            ),
                    )
                }
            }
            fixture.activate(execRequest, fsRequest)
            assertEquals(Status.Ready, fixture.status(execRequest))
            assertEquals(Status.Allowed, fixture.status(fsRequest))

            fixture.allow(execRequest)
            // Stays Approving until authoritative post-204 directory truth lands.
            assertEquals(Status.Approving, fixture.status(execRequest))
            assertTrue(fixture.grants.isEmpty())
            assertEquals(
                listOf(
                    Triple(
                        execRequest.deviceId,
                        RemoteDeviceAccessTarget.EXEC,
                        execRequest.threadId,
                    ),
                ),
                fixture.serviceGrants,
            )

            refreshGate.complete(Unit)
            fixture.run()
            assertEquals(Status.Allowed, fixture.status(execRequest))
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
                serviceRequest(
                    RemoteDeviceService.EXEC,
                    callbackPrompt = null,
                    actionId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                )
            val desktopReq =
                serviceRequest(
                    RemoteDeviceService.DESKTOP,
                    callbackPrompt = null,
                    actionId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                )
            val legacyReq = noFollowupRequest("cccccccc-cccc-4ccc-8ccc-cccccccccccc")
            fixture.servicePolicies =
                listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.DENY))
            fixture.activate(execReq, desktopReq, legacyReq)
            assertEquals(Status.Unavailable, fixture.status(execReq))
            assertEquals(Status.Unavailable, fixture.status(desktopReq))
            assertEquals(Status.Unavailable, fixture.status(legacyReq))

            fixture.allow(execReq, desktopReq, legacyReq)
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.serviceGrants.isEmpty())
        }

        // Service-scoped request on a legacy device without services list is also unavailable.
        withFixture { fixture ->
            val execReq = serviceRequest(callbackPrompt = null)
            fixture.servicePolicies = null
            fixture.activate(execReq)
            assertEquals(Status.Unavailable, fixture.status(execReq))
            fixture.allow(execReq)
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.serviceGrants.isEmpty())
        }
    }

    @Test
    fun deniedServiceRecoversOnRealtimePolicyChangeToAskAndAllow() = runFixture { fixture ->
        val execReq = serviceRequest(callbackPrompt = null)
        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.DENY))
        fixture.activate(execReq)
        assertEquals(Status.Unavailable, fixture.status(execReq))

        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
        fixture.emitDirectoryChange()
        assertEquals(Status.Ready, fixture.status(execReq))

        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ALLOW))
        fixture.emitDirectoryChange()
        assertEquals(Status.Allowed, fixture.status(execReq))
    }

    @Test
    fun service404MarksCardUnavailableAndNetworkFailureStaysRetryable() = runTest {
        withFixture { fixture ->
            val execReq = serviceRequest(callbackPrompt = null)
            fixture.servicePolicies =
                listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
            fixture.beforeServiceGrant = { throw httpError(404, "Not found") }
            fixture.activate(execReq)
            fixture.allow(execReq)
            assertEquals(Status.Unavailable, fixture.status(execReq))
            assertEquals(ApprovalState.Unavailable, fixture.entry(execReq)?.approval)
        }

        withFixture { fixture ->
            val execReq = serviceRequest()
            fixture.servicePolicies =
                listOf(
                    servicePolicy(RemoteWireService.FS, RemoteWireAction.ASK),
                    servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK),
                )
            fixture.beforeServiceGrant = { throw networkError("service grant lost") }
            fixture.activate(execReq)
            fixture.allow(execReq)
            assertEquals(Status.ApprovalFailed, fixture.status(execReq))
            assertTrue(fixture.sends.isEmpty())

            // Target EXEC becoming ALLOW externally resolves to Allowed without auto-sending.
            fixture.servicePolicies =
                listOf(
                    servicePolicy(RemoteWireService.FS, RemoteWireAction.ALLOW),
                    servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ALLOW),
                )
            fixture.emitDirectoryChange()
            assertEquals(Status.Allowed, fixture.status(execReq))
            assertTrue(fixture.sends.isEmpty())
        }
    }

    @Test
    fun serviceFollowupFailureRemainsRetryableUntilRequestedServiceIsRevoked() =
        runFixture { fixture ->
            val execReq = serviceRequest()
            val policies =
                listOf(
                    servicePolicy(RemoteWireService.FS, RemoteWireAction.ALLOW),
                    servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK),
                )
            fixture.servicePolicies = policies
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
            val resourcesReq = serviceRequest(RemoteDeviceService.RESOURCES, callbackPrompt = null)
            val execReq =
                serviceRequest(
                    RemoteDeviceService.EXEC,
                    callbackPrompt = null,
                    actionId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                )
            val execAllow = listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ALLOW))
            fixture.servicePolicies = execAllow
            fixture.resourcePolicy = resourcePolicy(RemoteWireAction.ASK)
            val authoritativeExpiry = fixture.clock.now() + 15.seconds
            val refreshGate = CompletableDeferred<Unit>()
            fixture.beforeServiceGrant = {
                fixture.readDirectory = {
                    refreshGate.await()
                    fixture.directory(
                        "Build Mac",
                        granted = true,
                        services = execAllow,
                        resourcePolicy =
                            resourcePolicy(
                                RemoteWireAction.ALLOW,
                                authoritativeExpiry.toString(),
                            ),
                    )
                }
            }
            fixture.activate(resourcesReq, execReq)
            assertEquals(Status.Ready, fixture.status(resourcesReq))
            assertEquals(Status.Allowed, fixture.status(execReq))

            fixture.allow(resourcesReq)
            assertEquals(Status.Approving, fixture.status(resourcesReq))
            assertTrue(fixture.grants.isEmpty())
            assertEquals(
                listOf(
                    Triple(
                        resourcesReq.deviceId,
                        RemoteDeviceAccessTarget.RESOURCES,
                        resourcesReq.threadId,
                    ),
                ),
                fixture.serviceGrants,
            )

            refreshGate.complete(Unit)
            fixture.run()
            assertEquals(Status.Allowed, fixture.status(resourcesReq))

            fixture.advance(15_000)
            assertEquals(Status.Ready, fixture.status(resourcesReq))
            assertEquals(Status.Allowed, fixture.status(execReq))
        }

    @Test
    fun resourcePolicyRespectsDenyMissingEmptyServicesAndLegacyDevices() = runTest {
        // Empty services list with resourcePolicy = DENY is unavailable, and recovers on ASK/ALLOW.
        withFixture { fixture ->
            val resourcesReq = serviceRequest(RemoteDeviceService.RESOURCES, callbackPrompt = null)
            fixture.servicePolicies = emptyList()
            fixture.resourcePolicy = resourcePolicy(RemoteWireAction.DENY)
            fixture.activate(resourcesReq)
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))

            fixture.resourcePolicy = resourcePolicy(RemoteWireAction.ASK)
            fixture.emitDirectoryChange()
            assertEquals(Status.Ready, fixture.status(resourcesReq))
        }

        // Missing resourcePolicy on service-scoped device is unavailable.
        withFixture { fixture ->
            val resourcesReq = serviceRequest(RemoteDeviceService.RESOURCES, callbackPrompt = null)
            fixture.servicePolicies = emptyList()
            fixture.resourcePolicy = null
            fixture.activate(resourcesReq)
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))
        }

        // Legacy device without services list ignores resourcePolicy (matches Web
        // readDirectoryItem).
        withFixture { fixture ->
            val resourcesReq = serviceRequest(RemoteDeviceService.RESOURCES, callbackPrompt = null)
            fixture.servicePolicies = null
            fixture.resourcePolicy = resourcePolicy(RemoteWireAction.ASK)
            fixture.activate(resourcesReq)
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))
            fixture.allow(resourcesReq)
            assertTrue(fixture.serviceGrants.isEmpty())
        }
    }

    @Test
    fun cancelledServiceApprovalReturnsCardToReadyAndAllowsRetry() = runFixture { fixture ->
        val execReq = serviceRequest(callbackPrompt = null)
        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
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
            val execReq = serviceRequest(callbackPrompt = null)
            fixture.servicePolicies =
                listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
            fixture.activate(execReq)
            assertEquals(0, fixture.directoryChangedCallbacks)

            fixture.readDirectory = { throw httpError(503, retryAfterSeconds = 0) }
            fixture.allow(execReq)
            assertEquals(1, fixture.serviceGrants.size)
            assertEquals(1, fixture.directoryChangedCallbacks)
            assertEquals(DirectoryStatus.Failed, fixture.directoryStatus)
        }

    private fun Fixture.setUnifiedDirectory(
        granted: Boolean,
        services: List<RemoteDeviceServicePolicy>? = servicePolicies,
    ) {
        readDirectory = {
            directory("Build Mac", granted = granted, services = services, unifiedAccess = true)
        }
    }

    private fun Fixture.failPost204DirectoryRead() {
        beforeServiceGrant = {
            servicePolicies =
                unifiedPolicies(
                    RemoteWireAction.ALLOW,
                    (clock.now() + 10.minutes).toString(),
                )
            readDirectory = { throw networkError() }
        }
    }

    @Test
    fun unifiedMacApprovesWithMacTargetReconcilesAuthoritativeExpiryAndExpiresLive() =
        runFixture { fixture ->
            val macReq = noFollowupRequest()
            fixture.enableUnified(resource = resourcePolicy(RemoteWireAction.ASK))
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
                            unifiedPolicies(RemoteWireAction.ALLOW, serviceExpiry.toString()),
                        resourcePolicy =
                            resourcePolicy(
                                RemoteWireAction.ALLOW,
                                resourceExpiry.toString(),
                            ),
                        unifiedAccess = true,
                    )
                }
            }
            fixture.activate(macReq)
            val initial = fixture.state(macReq)
            assertEquals(Status.Ready, initial.status)
            assertTrue(initial.unifiedAccess)

            fixture.allow(macReq)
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
            fixture.advance(14_999)
            assertEquals(Status.Allowed, fixture.status(macReq))
            fixture.advance(1)
            assertEquals(Status.Ready, fixture.status(macReq))
        }

    @Test
    fun unifiedMacRejectsServiceScopedRequestsAndEmptyServicesWithoutWriting() = runTest {
        withFixture { fixture ->
            fixture.enableUnified(resource = resourcePolicy(RemoteWireAction.ASK))
            val execReq =
                serviceRequest(
                    RemoteDeviceService.EXEC,
                    callbackPrompt = null,
                    actionId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                )
            val resourcesReq =
                serviceRequest(
                    RemoteDeviceService.RESOURCES,
                    callbackPrompt = null,
                    actionId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                )
            fixture.activate(execReq, resourcesReq)
            assertEquals(Status.Unavailable, fixture.status(execReq))
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))

            fixture.allow(execReq, resourcesReq)
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.serviceGrants.isEmpty())
        }

        withFixture { fixture ->
            val macReq = noFollowupRequest()
            fixture.enableUnified(
                services = emptyList(),
                resource = resourcePolicy(RemoteWireAction.ASK),
            )
            fixture.activate(macReq)
            val emptyState = fixture.state(macReq)
            assertEquals(Status.Unavailable, emptyState.status)
            assertFalse(emptyState.unifiedAccess)
            fixture.allow(macReq)
            assertTrue(fixture.serviceGrants.isEmpty())
        }
    }

    @Test
    fun unifiedMacDenyInServiceOrResourcePolicyIsUnavailableAndRecoversLive() =
        runFixture { fixture ->
            val macReq = noFollowupRequest()
            fixture.enableUnified(
                services =
                    listOf(
                        servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ALLOW),
                        servicePolicy(RemoteWireService.FS, RemoteWireAction.DENY),
                    ),
                resource = resourcePolicy(RemoteWireAction.ALLOW),
            )
            fixture.activate(macReq)
            assertEquals(Status.Unavailable, fixture.status(macReq))

            // Resource policy DENY also blocks unified access even if services are ALLOW.
            fixture.servicePolicies = unifiedPolicies(RemoteWireAction.ALLOW)
            fixture.resourcePolicy = resourcePolicy(RemoteWireAction.DENY)
            fixture.emitDirectoryChange()
            assertEquals(Status.Unavailable, fixture.status(macReq))

            // Changing back to ASK recovers live, and all ALLOW becomes Allowed.
            fixture.resourcePolicy = resourcePolicy(RemoteWireAction.ASK)
            fixture.emitDirectoryChange()
            assertEquals(Status.Ready, fixture.status(macReq))

            fixture.resourcePolicy = resourcePolicy(RemoteWireAction.ALLOW)
            fixture.emitDirectoryChange()
            assertEquals(Status.Allowed, fixture.status(macReq))
        }

    @Test
    fun post204DirectoryReadFailureWithCallbackRecoversWithoutReapproving() =
        runFixture { fixture ->
            fixture.enableUnified()
            fixture.failPost204DirectoryRead()
            fixture.activate(request)
            fixture.model.allow(request)
            fixture.advance(60_000)

            val failed = fixture.state(request)
            assertTrue(failed.directoryFailed)
            assertFalse(failed.canAllow)
            assertFalse(failed.canContinue)
            assertEquals(DirectoryStatus.Failed, fixture.directoryStatus)
            val entry = checkNotNull(fixture.entry(request))
            assertEquals(ApprovalState.Idle, entry.approval)
            assertEquals(FollowupState.Idle, entry.followup)
            assertTrue(fixture.sends.isEmpty())
            fixture.allow(request)
            assertEquals(1, fixture.serviceGrants.size)

            // Re-entering after connectivity returns refreshes the grant and enables Continue.
            fixture.setUnifiedDirectory(granted = true)
            fixture.model.deactivate(request)
            fixture.activate(request)
            assertEquals(Status.Allowed, fixture.status(request))
            assertTrue(fixture.state(request).canContinue)
            fixture.continueAccess(request)
            assertEquals(Status.Allowed, fixture.status(request))
            assertEquals(FollowupState.Sent, fixture.followup(request))
            assertEquals(1, fixture.serviceGrants.size)
            assertEquals(listOf(request.actionId), fixture.sends.map { it.clientEventId })
        }

    @Test
    fun post204DirectoryReadFailureDuringBackgroundRefreshTriggersFreshRead() =
        runFixture { fixture ->
            val macReq = noFollowupRequest()
            fixture.enableUnified()
            fixture.activate(macReq)

            val writeGate = CompletableDeferred<Unit>()
            val staleBgRead = CompletableDeferred<Unit>()
            var failNowRead = true
            fixture.beforeServiceGrant = {
                writeGate.await()
                fixture.servicePolicies =
                    unifiedPolicies(
                        RemoteWireAction.ALLOW,
                        (fixture.clock.now() + 10.minutes).toString(),
                    )
            }
            fixture.allow(macReq)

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
                    failNowRead -> throw httpError(400, "Bad request")
                    else ->
                        fixture.directory(
                            "Build Mac",
                            granted = true,
                            services = fixture.servicePolicies,
                            unifiedAccess = true,
                        )
                }
            }
            fixture.emitDirectoryChange()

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
        fixture.model.deactivate(cardB)
        runCurrent()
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
                unifiedPolicies(
                    RemoteWireAction.ALLOW,
                    (fixture.clock.now() + 10.seconds).toString(),
                ),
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

    @Test
    fun deactivationBeforeQueuedDirectoryRefreshNeverSticksLoadingAndCoalescesSiblings() =
        runFixture { fixture ->
            val macReq = noFollowupRequest()
            val siblingReq = macReq.copy(actionId = "55555555-5555-4555-8555-555555555555")
            fixture.enableUnified()

            // Activating and immediately deactivating before the queued refresh starts must not
            // stick directoryStatus at Loading or issue a directory read.
            fixture.model.activate(macReq)
            fixture.model.deactivate(macReq)
            runCurrent()
            assertEquals(DirectoryStatus.Initial, fixture.directoryStatus)
            assertEquals(0, fixture.directoryReads)

            // Activating two cards in the same frame coalesces into a single directory read.
            fixture.activate(macReq, siblingReq)
            assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
            assertEquals(1, fixture.directoryReads)
            fixture.model.deactivate(siblingReq)

            // Invalidation queued right before deactivating while a 204 approval finishes must let
            // refreshDirectoryNow() settle to Ready instead of sticking at Loading.
            val grantGate = CompletableDeferred<Unit>()
            fixture.beforeServiceGrant = { grantGate.await() }
            fixture.allow(macReq)
            assertEquals(Status.Approving, fixture.status(macReq))

            fixture.directoryChanges.emit(Unit)
            fixture.model.deactivate(macReq)
            grantGate.complete(Unit)
            runCurrent()

            assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
            assertEquals(Status.Allowed, fixture.status(macReq))
            assertEquals(2, fixture.directoryReads)
        }
}

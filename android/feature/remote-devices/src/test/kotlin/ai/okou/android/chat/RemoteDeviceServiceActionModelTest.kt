package ai.okou.android.chat

import ai.okou.android.chat.RemoteDeviceActionModel.ApprovalState
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
    fun independentServicePoliciesIgnoreSiblingAllowAndExpireSeparately() = runFixture { fixture ->
        val execReq =
            serviceRequest(
                RemoteDeviceService.EXEC,
                callbackPrompt = null,
                actionId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            )
        val fsReq =
            serviceRequest(
                RemoteDeviceService.FS,
                callbackPrompt = null,
                actionId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
            )
        fixture.servicePolicies =
            listOf(
                servicePolicy(
                    RemoteWireService.EXEC,
                    RemoteWireAction.ALLOW,
                    (fixture.clock.now() + 5.seconds).toString(),
                ),
                servicePolicy(
                    RemoteWireService.FS,
                    RemoteWireAction.ALLOW,
                    (fixture.clock.now() + 10.minutes).toString(),
                ),
            )
        fixture.activate(execReq, fsReq)
        assertEquals(Status.Allowed, fixture.status(execReq))
        assertEquals(Status.Allowed, fixture.status(fsReq))

        fixture.advance(5_000)
        assertEquals(Status.Ready, fixture.status(execReq))
        assertEquals(Status.Allowed, fixture.status(fsReq))

        fixture.advance(10.minutes.inWholeMilliseconds - 5_000)
        assertEquals(Status.Ready, fixture.status(fsReq))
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
    fun conflictingServiceForSameActionIdBecomesUnavailable() = runFixture { fixture ->
        val execReq = serviceRequest(RemoteDeviceService.EXEC, callbackPrompt = null)
        val fsReq = serviceRequest(RemoteDeviceService.FS, callbackPrompt = null)
        fixture.servicePolicies =
            listOf(
                servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK),
                servicePolicy(RemoteWireService.FS, RemoteWireAction.ASK),
            )
        fixture.activate(execReq, fsReq)
        assertEquals(Status.Ready, fixture.status(execReq))
        assertEquals(Status.Unavailable, fixture.status(fsReq))

        fixture.allow(fsReq)
        assertTrue(fixture.serviceGrants.isEmpty())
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
            fixture.resourcePolicy = resourcePolicy(RemoteWireResourceAction.ASK)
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
                                RemoteWireResourceAction.ALLOW,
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
            fixture.resourcePolicy = resourcePolicy(RemoteWireResourceAction.DENY)
            fixture.activate(resourcesReq)
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))

            fixture.resourcePolicy = resourcePolicy(RemoteWireResourceAction.ASK)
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
            fixture.resourcePolicy = resourcePolicy(RemoteWireResourceAction.ASK)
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
}

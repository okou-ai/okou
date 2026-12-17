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
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceServiceActionModelTest : RemoteDeviceActionFixture() {
    private fun serviceRequest(
        service: RemoteDeviceService = RemoteDeviceService.EXEC,
        callbackPrompt: String? = request.callbackPrompt,
        actionId: String = request.actionId,
    ) = request.copy(actionId = actionId, callbackPrompt = callbackPrompt, service = service)

    private fun policy(
        service: RemoteDeviceDirectoryDevicesItemServicesItemService,
        action: RemoteDeviceDirectoryDevicesItemServicesItemAction,
        expiresAt: String? = null,
    ) = RemoteDeviceDirectoryDevicesItemServicesItem(service, action, expiresAt)

    @Test
    fun controlDoesNotApproveForwarding() = runTest {
        withFixture { fixture ->
            val control = serviceRequest(RemoteDeviceService.CONTROL, callbackPrompt = null)
            val network =
                serviceRequest(
                    RemoteDeviceService.NETWORK,
                    callbackPrompt = null,
                    actionId = "ffffffff-ffff-4fff-8fff-ffffffffffff",
                )
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.FORWARD,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            fixture.model.activate(control)
            fixture.model.activate(network)
            runCurrent()
            fixture.model.allow(control)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(control))
            assertEquals(Status.Ready, fixture.status(network))
            assertEquals(RemoteDeviceAccessTarget.CONTROL, fixture.serviceGrants.single().second)
            fixture.model.allow(network)
            runCurrent()
            assertEquals(RemoteDeviceAccessTarget.FORWARD, fixture.serviceGrants.last().second)
        }
    }

    @Test
    fun perServiceApprovalCallsSetServiceAccessAndReconcilesAuthoritativeExpiry() = runTest {
        withFixture { fixture ->
            val execRequest = serviceRequest(callbackPrompt = null)
            val fsRequest =
                serviceRequest(
                    RemoteDeviceService.FS,
                    callbackPrompt = null,
                    actionId = "ffffffff-ffff-4fff-8fff-ffffffffffff",
                )
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                    ),
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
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
                                policy(
                                    RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                                    RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                                ),
                                policy(
                                    RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                                    RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                                    authoritativeExpiry.toString(),
                                ),
                            ),
                    )
                }
            }
            fixture.model.activate(execRequest)
            fixture.model.activate(fsRequest)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(execRequest))
            assertEquals(Status.Allowed, fixture.status(fsRequest))

            fixture.model.allow(execRequest)
            runCurrent()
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
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(execRequest))
            assertEquals(2, fixture.directoryReads)

            // Reconciled server expiry (20s) expires exec without touching sibling fs.
            advanceTimeBy(20_000)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(execRequest))
            assertEquals(Status.Allowed, fixture.status(fsRequest))
        }
    }

    @Test
    fun independentServicePoliciesIgnoreSiblingAllowAndExpireSeparately() = runTest {
        withFixture { fixture ->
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
            val execExpiry = fixture.clock.now() + 5.seconds
            val fsExpiry = fixture.clock.now() + 10.minutes
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                        execExpiry.toString(),
                    ),
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                        fsExpiry.toString(),
                    ),
                )
            fixture.model.activate(execReq)
            fixture.model.activate(fsReq)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(execReq))
            assertEquals(Status.Allowed, fixture.status(fsReq))

            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(execReq))
            assertEquals(Status.Allowed, fixture.status(fsReq))

            advanceTimeBy(10.minutes.inWholeMilliseconds - 5_000)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(fsReq))
        }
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
            val legacyReq =
                request.copy(
                    actionId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
                    callbackPrompt = null,
                )
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.DENY,
                    ),
                )
            fixture.model.activate(execReq)
            fixture.model.activate(desktopReq)
            fixture.model.activate(legacyReq)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(execReq))
            assertEquals(Status.Unavailable, fixture.status(desktopReq))
            assertEquals(Status.Unavailable, fixture.status(legacyReq))

            fixture.model.allow(execReq)
            fixture.model.allow(desktopReq)
            fixture.model.allow(legacyReq)
            runCurrent()
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.serviceGrants.isEmpty())
        }

        // Service-scoped request on a legacy device without services list is also unavailable.
        withFixture { fixture ->
            val execReq = serviceRequest(callbackPrompt = null)
            fixture.servicePolicies = null
            fixture.model.activate(execReq)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(execReq))
            fixture.model.allow(execReq)
            runCurrent()
            assertTrue(fixture.grants.isEmpty())
            assertTrue(fixture.serviceGrants.isEmpty())
        }
    }

    @Test
    fun deniedServiceRecoversOnRealtimePolicyChangeToAskAndAllow() = runTest {
        withFixture { fixture ->
            val execReq = serviceRequest(callbackPrompt = null)
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.DENY,
                    ),
                )
            fixture.model.activate(execReq)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(execReq))

            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(execReq))

            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                    ),
                )
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(execReq))
        }
    }

    @Test
    fun service404MarksCardUnavailableAndNetworkFailureStaysRetryable() = runTest {
        withFixture { fixture ->
            val execReq = serviceRequest(callbackPrompt = null)
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            fixture.beforeServiceGrant = { throw ApiFailure.Http(404, null, "Not found", null) }
            fixture.model.activate(execReq)
            runCurrent()
            fixture.model.allow(execReq)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(execReq))
            assertEquals(
                ApprovalState.Unavailable,
                fixture.model.state.value.entries[execReq.key]?.approval,
            )
        }

        withFixture { fixture ->
            val execReq = serviceRequest()
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            fixture.beforeServiceGrant = {
                throw ApiFailure.Network(IOException("service grant lost"))
            }
            fixture.model.activate(execReq)
            runCurrent()
            fixture.model.allow(execReq)
            runCurrent()
            assertEquals(Status.ApprovalFailed, fixture.status(execReq))
            assertTrue(fixture.sends.isEmpty())

            // Target EXEC becoming ALLOW externally resolves to Allowed without auto-sending.
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                    ),
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                    ),
                )
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(execReq))
            assertTrue(fixture.sends.isEmpty())
        }
    }

    @Test
    fun serviceFollowupFailureRemainsRetryableUntilRequestedServiceIsRevoked() = runTest {
        withFixture { fixture ->
            val execReq = serviceRequest()
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                    ),
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            fixture.beforeSend = { throw ApiFailure.Network(IOException("offline")) }
            fixture.model.activate(execReq)
            runCurrent()
            fixture.model.allow(execReq)
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(execReq))
            assertEquals(FollowupState.Failed, fixture.followup(execReq))
            assertTrue(fixture.model.currentState(execReq, fixture.clock.now()).canContinue)

            // Revoke EXEC while leaving FS allowed; continue is no longer available.
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                    ),
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(execReq))
            assertFalse(fixture.model.currentState(execReq, fixture.clock.now()).canContinue)
            assertEquals(1, fixture.sends.size)
        }
    }

    @Test
    fun conflictingServiceForSameActionIdBecomesUnavailable() = runTest {
        withFixture { fixture ->
            val execReq = serviceRequest(RemoteDeviceService.EXEC, callbackPrompt = null)
            val fsReq = serviceRequest(RemoteDeviceService.FS, callbackPrompt = null)
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            fixture.model.activate(execReq)
            fixture.model.activate(fsReq)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(execReq))
            assertEquals(Status.Unavailable, fixture.status(fsReq))

            fixture.model.allow(fsReq)
            runCurrent()
            assertTrue(fixture.serviceGrants.isEmpty())
        }
    }

    @Test
    fun resourcePolicyApprovesReconcilesAuthoritativeExpiryAndExpiresIndependently() = runTest {
        withFixture { fixture ->
            val resourcesReq = serviceRequest(RemoteDeviceService.RESOURCES, callbackPrompt = null)
            val execReq =
                serviceRequest(
                    RemoteDeviceService.EXEC,
                    callbackPrompt = null,
                    actionId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                )
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                    ),
                )
            fixture.resourcePolicy =
                RemoteDeviceDirectoryDevicesItemResourcePolicy(
                    RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK,
                    null,
                )
            val authoritativeExpiry = fixture.clock.now() + 15.seconds
            val refreshGate = CompletableDeferred<Unit>()
            fixture.beforeServiceGrant = {
                fixture.readDirectory = {
                    refreshGate.await()
                    fixture.directory(
                        "Build Mac",
                        granted = true,
                        services =
                            listOf(
                                policy(
                                    RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                                    RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                                ),
                            ),
                        resourcePolicy =
                            RemoteDeviceDirectoryDevicesItemResourcePolicy(
                                RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW,
                                authoritativeExpiry.toString(),
                            ),
                    )
                }
            }
            fixture.model.activate(resourcesReq)
            fixture.model.activate(execReq)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(resourcesReq))
            assertEquals(Status.Allowed, fixture.status(execReq))

            fixture.model.allow(resourcesReq)
            runCurrent()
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
            runCurrent()
            assertEquals(Status.Allowed, fixture.status(resourcesReq))

            advanceTimeBy(15_000)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(resourcesReq))
            assertEquals(Status.Allowed, fixture.status(execReq))
        }
    }

    @Test
    fun resourcePolicyRespectsDenyMissingEmptyServicesAndLegacyDevices() = runTest {
        // Empty services list with resourcePolicy = DENY is unavailable, and recovers on ASK/ALLOW.
        withFixture { fixture ->
            val resourcesReq = serviceRequest(RemoteDeviceService.RESOURCES, callbackPrompt = null)
            fixture.servicePolicies = emptyList()
            fixture.resourcePolicy =
                RemoteDeviceDirectoryDevicesItemResourcePolicy(
                    RemoteDeviceDirectoryDevicesItemResourcePolicyAction.DENY,
                    null,
                )
            fixture.model.activate(resourcesReq)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))

            fixture.resourcePolicy =
                RemoteDeviceDirectoryDevicesItemResourcePolicy(
                    RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK,
                    null,
                )
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Status.Ready, fixture.status(resourcesReq))
        }

        // Missing resourcePolicy on service-scoped device is unavailable.
        withFixture { fixture ->
            val resourcesReq = serviceRequest(RemoteDeviceService.RESOURCES, callbackPrompt = null)
            fixture.servicePolicies = emptyList()
            fixture.resourcePolicy = null
            fixture.model.activate(resourcesReq)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))
        }

        // Legacy device without services list ignores resourcePolicy (matches Web
        // readDirectoryItem).
        withFixture { fixture ->
            val resourcesReq = serviceRequest(RemoteDeviceService.RESOURCES, callbackPrompt = null)
            fixture.servicePolicies = null
            fixture.resourcePolicy =
                RemoteDeviceDirectoryDevicesItemResourcePolicy(
                    RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK,
                    null,
                )
            fixture.model.activate(resourcesReq)
            runCurrent()
            assertEquals(Status.Unavailable, fixture.status(resourcesReq))
            fixture.model.allow(resourcesReq)
            runCurrent()
            assertTrue(fixture.serviceGrants.isEmpty())
        }
    }
}

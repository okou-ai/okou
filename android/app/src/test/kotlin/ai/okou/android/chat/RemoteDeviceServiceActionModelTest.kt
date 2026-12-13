package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RemoteDeviceService
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicy
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicyAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItem
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemService
import ai.okou.android.chat.RemoteDeviceActionModel.Phase
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
    fun perServiceApprovalCallsSetServiceAccessAndReconcilesAuthoritativeExpiry() = runTest {
        withFixture { fixture ->
            val execRequest = serviceRequest(callbackPrompt = null)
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
            runCurrent()
            assertEquals(Phase.Ready, fixture.phase(execRequest))

            fixture.model.allow(execRequest)
            runCurrent()
            // Optimistic grant transitions immediately before authoritative directory refresh
            // lands.
            assertEquals(Phase.Allowed, fixture.phase(execRequest))
            assertTrue(fixture.grants.isEmpty())
            assertEquals(
                listOf(
                    Triple(execRequest.deviceId, RemoteDeviceService.EXEC, execRequest.threadId),
                ),
                fixture.serviceGrants,
            )

            refreshGate.complete(Unit)
            runCurrent()
            assertEquals(Phase.Allowed, fixture.phase(execRequest))
            assertEquals(2, fixture.directoryReads)

            // Reconciled server expiry (20s) expires exec without touching sibling fs.
            advanceTimeBy(20_000)
            runCurrent()
            assertEquals(Phase.Ready, fixture.phase(execRequest))
            val services =
                checkNotNull(fixture.model.state.value.devices[execRequest.deviceId]?.services)
            assertEquals(
                RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                services
                    .single {
                        it.service == RemoteDeviceDirectoryDevicesItemServicesItemService.FS
                    }
                    .action,
            )
            assertEquals(
                RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                services
                    .single {
                        it.service == RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC
                    }
                    .action,
            )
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
            assertEquals(Phase.Allowed, fixture.phase(execReq))
            assertEquals(Phase.Allowed, fixture.phase(fsReq))

            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(Phase.Ready, fixture.phase(execReq))
            assertEquals(Phase.Allowed, fixture.phase(fsReq))

            advanceTimeBy(10.minutes.inWholeMilliseconds - 5_000)
            runCurrent()
            assertEquals(Phase.Ready, fixture.phase(fsReq))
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
            assertEquals(Phase.Unavailable, fixture.phase(execReq))
            assertEquals(Phase.Unavailable, fixture.phase(desktopReq))
            assertEquals(Phase.Unavailable, fixture.phase(legacyReq))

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
            assertEquals(Phase.Unavailable, fixture.phase(execReq))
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
            assertEquals(Phase.Unavailable, fixture.phase(execReq))

            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Phase.Ready, fixture.phase(execReq))

            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                    ),
                )
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Phase.Allowed, fixture.phase(execReq))
        }
    }

    @Test
    fun service404ReconcilesConcurrentExternalAllowAndSendsFollowupOnce() = runTest {
        withFixture { fixture ->
            val execReq = serviceRequest()
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            fixture.beforeServiceGrant = {
                fixture.servicePolicies =
                    listOf(
                        policy(
                            RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                            RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                            (fixture.clock.now() + 10.minutes).toString(),
                        ),
                    )
                throw ApiFailure.Http(404, null, "Not found", null)
            }
            fixture.model.activate(execReq)
            runCurrent()
            fixture.model.allow(execReq)
            runCurrent()

            assertEquals(Phase.Continued, fixture.phase(execReq))
            assertEquals(1, fixture.serviceGrants.size)
            assertEquals(listOf(execReq.actionId), fixture.sends.map { it.clientEventId })
            assertEquals(listOf(execReq.threadId), fixture.refreshedChats)
        }
    }

    @Test
    fun service404ReconcilesExternalDenyAndPermanentRejection() = runTest {
        // Case 1: service changed to DENY externally -> derived Unavailable (recoverable later).
        withFixture { fixture ->
            val execReq = serviceRequest(callbackPrompt = null)
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            fixture.beforeServiceGrant = {
                fixture.servicePolicies =
                    listOf(
                        policy(
                            RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                            RemoteDeviceDirectoryDevicesItemServicesItemAction.DENY,
                        ),
                    )
                throw ApiFailure.Http(404, null, "Not found", null)
            }
            fixture.model.activate(execReq)
            runCurrent()
            fixture.model.allow(execReq)
            runCurrent()
            assertEquals(Phase.Unavailable, fixture.phase(execReq))

            // Later owner changes back to ASK -> recovers live.
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Phase.Ready, fixture.phase(execReq))
        }

        // Case 2: directory still reports ASK after 404 -> permanent Phase.Unavailable.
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
            assertEquals(Phase.Unavailable, fixture.phase(execReq))
            assertEquals(Phase.Unavailable, fixture.model.state.value.requestPhase(execReq))
        }
    }

    @Test
    fun service404DirectoryReadFailureStaysRetryableAndRecoversOnRefresh() = runTest {
        withFixture { fixture ->
            val execReq = serviceRequest(callbackPrompt = null)
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            fixture.beforeServiceGrant = {
                fixture.readDirectory = { throw ApiFailure.Http(500, null, "Server error", null) }
                throw ApiFailure.Http(404, null, "Not found", null)
            }
            fixture.model.activate(execReq)
            runCurrent()
            fixture.model.allow(execReq)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(Phase.ApprovalFailed, fixture.phase(execReq))

            // Later directory refresh revealing external ALLOW recovers cleanly.
            fixture.readDirectory = {
                fixture.directory(
                    "Desktop",
                    granted = true,
                    services =
                        listOf(
                            policy(
                                RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                                RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                            ),
                        ),
                )
            }
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Phase.Allowed, fixture.phase(execReq))
        }
    }

    @Test
    fun service404DirectoryReconciliationNeverPersistsApprovalUnconfirmed() = runTest {
        // Case 1: directory read suspended after 404 (definitive non-execution) must not recover
        // as ApprovalUnconfirmed if session reauthorization interrupts mid-read.
        withFixture { fixture ->
            val execReq = serviceRequest(callbackPrompt = null)
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            val readGate = CompletableDeferred<Unit>()
            fixture.beforeServiceGrant = {
                fixture.readDirectory = {
                    readGate.await()
                    fixture.directory(
                        "Desktop",
                        granted = false,
                        services =
                            listOf(
                                policy(
                                    RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                                    RemoteDeviceDirectoryDevicesItemServicesItemAction.DENY,
                                ),
                            ),
                    )
                }
                throw ApiFailure.Http(404, null, "Not found", null)
            }
            fixture.model.activate(execReq)
            runCurrent()
            fixture.model.allow(execReq)
            runCurrent()

            assertEquals(Phase.CheckingBeforeApproval, fixture.phase(execReq))
            assertTrue(fixture.model.recoveryEntries().isEmpty())

            readGate.complete(Unit)
            runCurrent()
            assertEquals(Phase.Unavailable, fixture.phase(execReq))
        }

        // Case 2: 401 session failure during 404 reconciliation must set ApprovalFailed before
        // notifying onSessionFailure so synchronous recoveryEntries() stays empty.
        withFixture { fixture ->
            val execReq = serviceRequest(callbackPrompt = null)
            fixture.servicePolicies =
                listOf(
                    policy(
                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                    ),
                )
            val observedDuringFailure = mutableListOf<Pair<Phase, Int>>()
            fixture.onSessionFailure = {
                observedDuringFailure +=
                    fixture.model.state.value.requestPhase(execReq) to
                        fixture.model.recoveryEntries().size
            }
            fixture.beforeServiceGrant = {
                fixture.readDirectory = { throw ApiFailure.Http(401, null, "Unauthorized", null) }
                throw ApiFailure.Http(404, null, "Not found", null)
            }
            fixture.model.activate(execReq)
            runCurrent()
            fixture.model.allow(execReq)
            runCurrent()

            assertEquals(listOf(Phase.ApprovalFailed to 0), observedDuringFailure)
            assertEquals(Phase.ApprovalFailed, fixture.phase(execReq))
            assertTrue(fixture.model.recoveryEntries().isEmpty())
        }
    }

    @Test
    fun serviceUncertainApprovalRecoversOnlyWhenTargetServiceIsConfirmed() = runTest {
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
            assertEquals(Phase.ApprovalUnconfirmed, fixture.phase(execReq))

            // Sibling FS becoming ALLOW does not resolve EXEC.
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
            assertEquals(Phase.ApprovalUnconfirmed, fixture.phase(execReq))

            // Target EXEC becoming ALLOW resolves to Allowed without auto-sending.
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
            assertEquals(Phase.Allowed, fixture.phase(execReq))
            assertTrue(fixture.sends.isEmpty())
        }
    }

    @Test
    fun continueChatRechecksOnlyRequestedServiceAndStopsWhenRevoked() = runTest {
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
            assertEquals(Phase.Continuing, fixture.phase(execReq))

            // Revoke EXEC while leaving FS allowed; backoff recheck must halt automatic resend.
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
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(Phase.Ready, fixture.phase(execReq))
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
            assertEquals(Phase.Ready, fixture.phase(execReq))
            assertEquals(Phase.Unavailable, fixture.phase(fsReq))

            fixture.model.allow(fsReq)
            runCurrent()
            assertTrue(fixture.serviceGrants.isEmpty())
        }
    }

    @Test
    fun resourcePolicyApprovesReconcilesAuthoritativeExpiryAndExpiresIndependently() = runTest {
        withFixture { fixture ->
            val resourcesReq = serviceRequest(RemoteDeviceService.RESOURCES, callbackPrompt = null)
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
            runCurrent()
            assertEquals(Phase.Ready, fixture.phase(resourcesReq))

            fixture.model.allow(resourcesReq)
            runCurrent()
            assertEquals(Phase.Allowed, fixture.phase(resourcesReq))
            assertTrue(fixture.grants.isEmpty())
            assertEquals(
                listOf(
                    Triple(
                        resourcesReq.deviceId,
                        RemoteDeviceService.RESOURCES,
                        resourcesReq.threadId,
                    ),
                ),
                fixture.serviceGrants,
            )

            refreshGate.complete(Unit)
            runCurrent()
            assertEquals(Phase.Allowed, fixture.phase(resourcesReq))

            advanceTimeBy(15_000)
            runCurrent()
            assertEquals(Phase.Ready, fixture.phase(resourcesReq))
            val device = checkNotNull(fixture.model.state.value.devices[resourcesReq.deviceId])
            assertEquals(
                RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK,
                device.resourcePolicy?.action,
            )
            assertEquals(
                RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                device.services
                    ?.single {
                        it.service == RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC
                    }
                    ?.action,
            )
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
            assertEquals(Phase.Unavailable, fixture.phase(resourcesReq))

            fixture.resourcePolicy =
                RemoteDeviceDirectoryDevicesItemResourcePolicy(
                    RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK,
                    null,
                )
            fixture.directoryChanges.emit(Unit)
            runCurrent()
            assertEquals(Phase.Ready, fixture.phase(resourcesReq))

            // 404 race when externally allowed reconciles cleanly and sends follow-up once.
            val callbackReq =
                serviceRequest(
                    RemoteDeviceService.RESOURCES,
                    actionId = "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
                )
            fixture.beforeServiceGrant = {
                fixture.resourcePolicy =
                    RemoteDeviceDirectoryDevicesItemResourcePolicy(
                        RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW,
                        (fixture.clock.now() + 10.minutes).toString(),
                    )
                throw ApiFailure.Http(404, null, "Not found", null)
            }
            fixture.model.activate(callbackReq)
            runCurrent()
            fixture.model.allow(callbackReq)
            runCurrent()
            assertEquals(Phase.Continued, fixture.phase(callbackReq))
            assertEquals(listOf(callbackReq.actionId), fixture.sends.map { it.clientEventId })
        }

        // Missing resourcePolicy on service-scoped device is unavailable.
        withFixture { fixture ->
            val resourcesReq = serviceRequest(RemoteDeviceService.RESOURCES, callbackPrompt = null)
            fixture.servicePolicies = emptyList()
            fixture.resourcePolicy = null
            fixture.model.activate(resourcesReq)
            runCurrent()
            assertEquals(Phase.Unavailable, fixture.phase(resourcesReq))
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
            assertEquals(Phase.Unavailable, fixture.phase(resourcesReq))
            fixture.model.allow(resourcesReq)
            runCurrent()
            assertTrue(fixture.serviceGrants.isEmpty())
        }
    }
}

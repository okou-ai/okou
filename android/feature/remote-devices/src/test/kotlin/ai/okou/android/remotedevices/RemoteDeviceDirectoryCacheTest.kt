package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceResourcePolicy
import ai.okou.android.chat.RemoteDeviceServicePolicy
import androidx.lifecycle.viewModelScope
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceDirectoryCacheTest : RemoteDeviceDirectoryFixture() {
    @Test
    fun freshMemoryCacheSurvivesCloseAndReopenWhileStaleSnapshotExpires() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertEquals(listOf(device), h.model.uiState.value.devices)
        assertEquals(1, h.service.listCalls)

        h.model.setOpen(open = false)
        h.clock += 5.minutes
        val gate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { gate.await() }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertEquals(listOf(device), h.model.uiState.value.devices)
        assertTrue(h.model.uiState.value.directoryRefreshing)
        gate.complete(listOf(device))
        runCurrent()

        h.model.setOpen(open = false)
        h.clock += 11.minutes
        val staleGate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { staleGate.await() }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertNull(h.model.uiState.value.devices)
        assertTrue(h.model.uiState.value.directoryRefreshing)
        staleGate.complete(listOf(device))
        runCurrent()
        assertEquals(listOf(device), h.model.uiState.value.devices)
    }

    @Test
    fun staleSnapshotExpiresOnReentryWhenLifecyclePausesOnClose() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        h.model.foregroundChanged(true)
        runCurrent()
        assertEquals(listOf(device), h.model.uiState.value.devices)
        assertNotNull(h.model.uiState.value.cloudUsage)

        // Mirrors ComputersVisibilityLifecycle disposing on exit before setOpen(false).
        h.model.foregroundChanged(false)
        h.model.setOpen(open = false)
        h.clock += 11.minutes

        val devicesGate = CompletableDeferred<List<RemoteDeviceItem>>()
        val cloudGate = CompletableDeferred<CloudComputersUsage>()
        h.service.listDevicesHandler = { devicesGate.await() }
        h.service.cloudUsageHandler = { cloudGate.await() }

        // Mirrors WorkspaceRoutingEffects calling setOpen(true) before LifecycleResumeEffect
        // resumes.
        h.model.setOpen(open = true, catalogOpen = true)
        assertNull(h.model.uiState.value.devices)
        assertNull(h.model.uiState.value.cloudUsage)

        h.model.foregroundChanged(true)
        runCurrent()
        assertNull(h.model.uiState.value.devices)
        assertNull(h.model.uiState.value.cloudUsage)
        assertTrue(h.model.uiState.value.directoryRefreshing)
        assertTrue(h.model.uiState.value.cloudRefreshing)

        devicesGate.complete(listOf(device))
        cloudGate.complete(CloudComputersUsage(limit = 4, active = 0, available = 4))
        runCurrent()
        assertEquals(listOf(device), h.model.uiState.value.devices)
        assertNotNull(h.model.uiState.value.cloudUsage)
    }

    @Test
    fun foregroundReturnRefreshesOnceAndPauseCancelsInFlightRead() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertEquals(1, h.service.listCalls)

        val gate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { gate.await() }
        h.model.foregroundChanged(false)
        h.model.foregroundChanged(true)
        runCurrent()
        assertEquals(2, h.service.listCalls)
        assertTrue(h.model.uiState.value.directoryRefreshing)

        gate.complete(listOf(device))
        runCurrent()
        assertEquals(listOf("host-1", "host-1"), h.service.hostCalls)

        val pauseGate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { pauseGate.await() }
        h.model.foregroundChanged(false)
        h.model.foregroundChanged(true)
        runCurrent()
        assertTrue(h.model.uiState.value.directoryRefreshing)

        h.model.foregroundChanged(false)
        runCurrent()
        assertFalse(h.model.uiState.value.directoryRefreshing)
    }

    @Test
    fun freshCacheReentryProbesEachOwnedHostOnceAfterDirectoryRefresh() = runHarness { h ->
        val device = ownedDevice(hostIds = listOf("host-1"))
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertEquals(listOf("host-1"), h.service.hostCalls)

        h.model.setOpen(open = false)
        h.clock += 2.minutes
        val gate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { gate.await() }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertEquals(listOf("host-1"), h.service.hostCalls)

        gate.complete(listOf(device))
        runCurrent()
        assertEquals(listOf("host-1", "host-1"), h.service.hostCalls)
    }

    @Test
    fun realtimeInvalidationsRefreshMatchingSlicesOnly() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertEquals(1, h.service.listCalls)
        assertEquals(1, h.service.cloudUsageCalls)
        assertEquals(1, h.service.hostCalls.size)

        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(cloudUsage = true))
        runCurrent()
        assertEquals(1, h.service.listCalls)
        assertEquals(2, h.service.cloudUsageCalls)
        assertEquals(1, h.service.hostCalls.size)

        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(remoteDevices = true))
        runCurrent()
        assertEquals(2, h.service.listCalls)
        assertEquals(2, h.service.hostCalls.size)
        assertEquals(2, h.service.cloudUsageCalls)

        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(resync = true))
        runCurrent()
        assertEquals(3, h.service.listCalls)
        assertEquals(3, h.service.cloudUsageCalls)
        assertEquals(3, h.service.hostCalls.size)

        // When closed, cloud/resync invalidations preserve fresh memory snapshots for silent
        // refresh on reentry without background reads, while remoteDevices permission updates
        // invalidate directoryConfirmedAt.
        h.model.setOpen(open = false)
        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(cloudUsage = true, resync = true))
        runCurrent()
        assertNotNull(h.model.uiState.value.directoryConfirmedAt)
        assertNotNull(h.model.uiState.value.cloudConfirmedAt)
        assertEquals(3, h.service.listCalls)
        assertEquals(3, h.service.cloudUsageCalls)

        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(remoteDevices = true))
        runCurrent()
        assertNull(h.model.uiState.value.directoryConfirmedAt)
        assertNotNull(h.model.uiState.value.cloudConfirmedAt)
        assertEquals(3, h.service.listCalls)
        assertEquals(3, h.service.cloudUsageCalls)
    }

    @Test
    fun releasesExpireAndRefetchAfterTenMinuteDirectoryTtl() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        var releaseVersion = "1.5.0"
        h.service.releasesHandler = { RemoteDeviceReleasesInfo(desktop = releaseVersion) }

        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertEquals("1.5.0", h.model.uiState.value.releases?.desktop)
        assertEquals(1, h.service.releaseCalls)

        // Fresh reentry within 10m reuses cached releases without refetching.
        h.model.setOpen(open = false)
        h.clock += 5.minutes
        releaseVersion = "2.0.0"
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertEquals("1.5.0", h.model.uiState.value.releases?.desktop)
        assertEquals(1, h.service.releaseCalls)

        // After 10m expiry, releases clears and refetches on reentry.
        h.model.setOpen(open = false)
        h.clock += 11.minutes
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertEquals("2.0.0", h.model.uiState.value.releases?.desktop)
        assertEquals(2, h.service.releaseCalls)
    }

    @Test
    fun orgMembersExpireWithDirectoryTtlAndSupersededReadsCannotPublishStaleState() =
        runHarness { h ->
            val device = ownedDevice()
            h.service.listDevicesHandler = { listOf(device) }
            h.model.setOpen(open = true, catalogOpen = true)
            runCurrent()

            // First orgMembers call stays in flight; a forced refresh supersedes it. Even if the
            // cancelled call surfaces a non-cancellation error, it must not clobber the newer read.
            val firstMembers = CompletableDeferred<List<WorkspaceMemberSummary>>()
            val secondMembers = CompletableDeferred<List<WorkspaceMemberSummary>>()
            var memberAttempts = 0
            h.service.orgMembersHandler = {
                memberAttempts++
                if (memberAttempts == 1) {
                    try {
                        firstMembers.await()
                    } catch (_: CancellationException) {
                        throw ApiFailure.Http(400, "BAD", "Stale", null)
                    }
                } else {
                    secondMembers.await()
                }
            }
            h.model.loadOrgMembers(force = true)
            runCurrent()
            h.model.loadOrgMembers(force = true)
            runCurrent()

            assertTrue(h.model.uiState.value.orgMembersLoading)
            assertNotNull(h.model.uiState.value.orgMembersStartedAt)
            assertFalse(h.model.uiState.value.orgMembersFailed)

            val freshMembers =
                listOf(WorkspaceMemberSummary("u2", "bob@example.com", "Bob", null, "", false))
            secondMembers.complete(freshMembers)
            runCurrent()
            assertEquals(freshMembers, h.model.uiState.value.orgMembers)
            assertFalse(h.model.uiState.value.orgMembersLoading)
            assertNull(h.model.uiState.value.orgMembersStartedAt)

            // Expiring the directory after 10m also clears cached orgMembers.
            h.model.setOpen(open = false)
            h.clock += 11.minutes
            h.model.setOpen(open = true, catalogOpen = true)
            runCurrent()
            assertNull(h.model.uiState.value.orgMembers)
            assertFalse(h.model.uiState.value.orgMembersFailed)

            // Deleting a device cancels an in-flight directory read; even if that stale read
            // finishes with the pre-delete snapshot, it must not resurrect the deleted device.
            val staleListGate = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = {
                try {
                    staleListGate.await()
                } catch (_: CancellationException) {
                    listOf(device)
                }
            }
            h.model.foregroundChanged(false)
            h.model.foregroundChanged(true)
            runCurrent()
            var deleteResult: RemoteDeviceMutationResult? = null
            h.model.deleteDevice(device.id) { deleteResult = it }
            runCurrent()
            assertEquals(RemoteDeviceMutationResult.Succeeded, deleteResult)
            assertEquals(emptyList<RemoteDeviceItem>(), h.model.uiState.value.devices)
            assertNotNull(h.model.uiState.value.directoryConfirmedAt)

            // Closing cancels an in-flight cloud read; a late non-cancellation failure must not
            // publish stale cloudFailed state.
            val cloudGate = CompletableDeferred<CloudComputersUsage>()
            h.service.cloudUsageHandler = {
                try {
                    cloudGate.await()
                } catch (_: CancellationException) {
                    throw ApiFailure.Http(400, "BAD", "Stale", null)
                }
            }
            h.model.foregroundChanged(false)
            h.model.foregroundChanged(true)
            runCurrent()
            h.model.setOpen(open = false)
            runCurrent()

            assertNull(h.model.uiState.value.directoryFailure)
            assertFalse(h.model.uiState.value.cloudFailed)
        }

    @Test
    fun externalChangeInvalidatesCacheAndRefreshesWhenOpen() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertNotNull(h.model.uiState.value.directoryConfirmedAt)

        h.model.onExternalChange()
        runCurrent()
        assertEquals(2, h.service.listCalls)

        h.model.setOpen(open = false)
        h.model.onExternalChange()
        assertNull(h.model.uiState.value.directoryConfirmedAt)
        assertEquals(2, h.service.listCalls)
    }

    @Test
    fun hasComputerUpdateComparesStrictSemverOnly() {
        assertTrue(hasComputerUpdate("1.2.3", "1.2.4"))
        assertTrue(hasComputerUpdate("1.2.3", "1.10.0"))
        assertTrue(hasComputerUpdate("1.9.9", "2.0.0"))
        assertFalse(hasComputerUpdate("1.2.3", "1.2.3"))
        assertFalse(hasComputerUpdate("1.2.4", "1.2.3"))
        assertFalse(hasComputerUpdate("1.2.3-beta.1", "1.2.4"))
        assertFalse(hasComputerUpdate("1.2.3", "v1.2.4"))
        assertFalse(hasComputerUpdate("1.2.3", null))
    }

    @Test
    fun controlPolicyAggregatesControlServicesAndResourcePolicy() {
        val now = Instant.parse("2026-12-18T12:00:00Z")
        val futureEarly = "2026-12-18T13:00:00Z"
        val futureLate = "2026-12-18T15:00:00Z"
        val past = "2026-12-18T11:00:00Z"

        val allAllowed =
            ownedDevice(
                services =
                    listOf(
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.EXEC,
                            RemoteDevicePolicyAction.ALLOW,
                            futureLate,
                        ),
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.FS,
                            RemoteDevicePolicyAction.ALLOW,
                            futureEarly,
                        ),
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.FORWARD,
                            RemoteDevicePolicyAction.DENY,
                        ),
                    ),
                resourcePolicy = RemoteDeviceResourcePolicy(RemoteDevicePolicyAction.ALLOW, null),
            )
        assertEquals(
            RemoteDeviceControlPolicy.Allow(Instant.parse(futureEarly)),
            allAllowed.controlPolicy(now),
        )

        val partialExpired =
            ownedDevice(
                services =
                    listOf(
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.EXEC,
                            RemoteDevicePolicyAction.ALLOW,
                            past,
                        ),
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.FS,
                            RemoteDevicePolicyAction.ALLOW,
                            futureEarly,
                        ),
                    ),
                resourcePolicy = null,
            )
        assertEquals(RemoteDeviceControlPolicy.Partial, partialExpired.controlPolicy(now))

        val denied =
            ownedDevice(
                services =
                    listOf(
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.EXEC,
                            RemoteDevicePolicyAction.DENY,
                        ),
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.FS,
                            RemoteDevicePolicyAction.ASK,
                        ),
                    ),
                resourcePolicy = null,
            )
        assertEquals(RemoteDeviceControlPolicy.Deny, denied.controlPolicy(now))
    }

    @Test
    fun forwardAccessDurationsAndUnifiedAccessFlagsRespectServerSemantics() {
        val now = Instant.parse("2026-12-18T12:00:00Z")
        val device =
            ownedDevice(
                accessDurations = listOf("1h", "14d", "always"),
                unifiedAccess = true,
                batchAccess = true,
                services =
                    listOf(
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.FORWARD,
                            RemoteDevicePolicyAction.ALLOW,
                            "2026-12-18T13:00:00Z",
                        ),
                    ),
            )
        assertTrue(device.isForwardAccessAllowed(now))
        assertEquals(
            listOf(
                RemoteDeviceDuration.HOUR_1,
                RemoteDeviceDuration.DAYS_14,
                RemoteDeviceDuration.ALWAYS,
            ),
            device.availableDurations,
        )
        assertFalse(device.effectiveUnifiedAccess)

        val defaultDurations = ownedDevice(accessDurations = null, unifiedAccess = true)
        assertEquals(RemoteDeviceDuration.defaultChoices, defaultDurations.availableDurations)
        assertTrue(defaultDurations.effectiveUnifiedAccess)
    }

    @Test
    fun directory403StopsQueuedRealtimeRefreshAndEvictsCachedData() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertEquals(1, h.service.listCalls)

        val gate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { gate.await() }
        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(remoteDevices = true))
        runCurrent()
        assertEquals(2, h.service.listCalls)

        // Overlapping invalidation queues a trailing refresh that must be dropped on 403.
        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(remoteDevices = true))
        runCurrent()
        gate.completeExceptionally(ApiFailure.Http(403, "FORBIDDEN", "Access denied", null))
        runCurrent()

        assertEquals(2, h.service.listCalls)
        assertNull(h.model.uiState.value.devices)
        assertEquals(RemoteDeviceReadFailure.Unavailable, h.model.uiState.value.directoryFailure)
        assertFalse(h.model.uiState.value.directoryRefreshing)
    }

    @Test
    fun cloud403StopsQueuedRealtimeRefreshAndEvictsCachedUsage() = runHarness { h ->
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertEquals(1, h.service.cloudUsageCalls)
        assertNotNull(h.model.uiState.value.cloudUsage)

        val gate = CompletableDeferred<CloudComputersUsage>()
        h.service.cloudUsageHandler = { gate.await() }
        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(cloudUsage = true))
        runCurrent()
        assertEquals(2, h.service.cloudUsageCalls)

        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(cloudUsage = true))
        runCurrent()
        gate.completeExceptionally(ApiFailure.Http(403, "FORBIDDEN", "Access denied", null))
        runCurrent()

        assertEquals(2, h.service.cloudUsageCalls)
        assertNull(h.model.uiState.value.cloudUsage)
        assertTrue(h.model.uiState.value.cloudFailed)
        assertFalse(h.model.uiState.value.cloudRefreshing)
    }

    @Test
    fun orgMembersExpireAfterTenMinutesEvenWhileDirectoryStaysFresh() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        val firstMembers =
            listOf(WorkspaceMemberSummary("u1", "alice@example.com", "Alice", null, "", false))
        val secondMembers =
            listOf(WorkspaceMemberSummary("u2", "bob@example.com", "Bob", null, "", false))
        var members = firstMembers
        h.service.orgMembersHandler = { members }

        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        h.model.loadOrgMembers()
        runCurrent()
        assertEquals(firstMembers, h.model.uiState.value.orgMembers)
        assertEquals(1, h.service.orgMemberCalls)

        // Refresh directory at 6 minutes so directory stays fresh when orgMembers hits 11 minutes.
        h.clock += 6.minutes
        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(remoteDevices = true))
        runCurrent()

        h.clock += 5.minutes
        members = secondMembers
        h.model.loadOrgMembers(force = false)
        runCurrent()
        assertEquals(2, h.service.orgMemberCalls)
        assertEquals(secondMembers, h.model.uiState.value.orgMembers)
    }

    @Test
    fun unauthenticated401EvictsAllSnapshotsWhenSessionRevokesAuthorization() = runHarness { h ->
        var authorized = true
        val failures = mutableListOf<Exception>()
        val model =
            RemoteDeviceDirectoryModel(
                service = h.service,
                featureSwitches = WorkspaceFeatureSwitches(readEnabled = { setOf("computers") }),
                authorized = { authorized },
                snapshotClock = h.clock,
                onSessionFailure = { error ->
                    failures += error
                    authorized = false
                },
            )
        try {
            val device = ownedDevice()
            h.service.listDevicesHandler = { listOf(device) }
            h.service.orgMembersHandler = {
                listOf(WorkspaceMemberSummary("u1", "alice@example.com", "Alice", null, "", false))
            }

            model.setOpen(open = true, catalogOpen = true)
            runCurrent()
            model.loadOrgMembers()
            runCurrent()
            assertEquals(listOf(device), model.uiState.value.devices)
            assertNotNull(model.uiState.value.cloudUsage)
            assertNotNull(model.uiState.value.orgMembers)

            val transientError = ApiFailure.Http(400, "BAD_REQUEST", "Transient", null)
            h.service.listDevicesHandler = { throw transientError }
            h.service.cloudUsageHandler = { throw transientError }
            h.service.orgMembersHandler = { throw transientError }
            model.foregroundChanged(false)
            model.foregroundChanged(true)
            model.loadOrgMembers(force = true)
            runCurrent()
            assertEquals(RemoteDeviceReadFailure.Transient, model.uiState.value.directoryFailure)
            assertNotNull(model.uiState.value.directoryFailureRound)
            assertTrue(model.uiState.value.cloudFailed)
            assertNotNull(model.uiState.value.cloudFailureRound)
            assertTrue(model.uiState.value.orgMembersFailed)

            model.refreshSessionSwitches()
            h.service.listDevicesHandler = {
                throw ApiFailure.Http(401, "UNAUTHORIZED", "Expired", null)
            }
            model.openComputerSetup()
            assertNotNull(model.uiState.value.setup)
            runCurrent()

            assertFalse(authorized)
            assertEquals(1, failures.size)
            assertNull(model.uiState.value.devices)
            assertNull(model.uiState.value.setup)
            assertNull(model.uiState.value.directoryFailure)
            assertNull(model.uiState.value.directoryFailureRound)
            assertNull(model.uiState.value.cloudUsage)
            assertFalse(model.uiState.value.cloudFailed)
            assertNull(model.uiState.value.cloudFailureRound)
            assertNull(model.uiState.value.orgMembers)
            assertFalse(model.uiState.value.orgMembersFailed)
            assertNull(model.uiState.value.releases)
            assertFalse(model.uiState.value.directoryRefreshing)
            assertNull(model.uiState.value.directoryStartedAt)
        } finally {
            model.viewModelScope.cancel()
        }
    }
}

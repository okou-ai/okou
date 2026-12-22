package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceResourcePolicy
import ai.okou.android.chat.RemoteDeviceServicePolicy
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
    fun forbiddenDirectoryAndCloudRefreshesStopQueuedTrailingReruns() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertEquals(1, h.service.listCalls)
        assertEquals(1, h.service.cloudUsageCalls)

        val directoryGate = CompletableDeferred<List<RemoteDeviceItem>>()
        val cloudGate = CompletableDeferred<CloudComputersUsage>()
        h.service.listDevicesHandler = { directoryGate.await() }
        h.service.cloudUsageHandler = { cloudGate.await() }

        h.invalidations.emit(
            RemoteDeviceRealtimeInvalidation(remoteDevices = true, cloudUsage = true),
        )
        runCurrent()
        assertEquals(2, h.service.listCalls)
        assertEquals(2, h.service.cloudUsageCalls)

        // Queue overlapping trailing refreshes while both reads are in flight.
        h.invalidations.emit(
            RemoteDeviceRealtimeInvalidation(remoteDevices = true, cloudUsage = true),
        )
        runCurrent()

        val forbidden = ApiFailure.Http(403, "FORBIDDEN", "Denied", null)
        directoryGate.completeExceptionally(forbidden)
        cloudGate.completeExceptionally(forbidden)
        runCurrent()

        val state = h.model.uiState.value
        assertEquals(2, h.service.listCalls)
        assertEquals(2, h.service.cloudUsageCalls)
        assertNull(state.devices)
        assertNull(state.cloudUsage)
        assertEquals(RemoteDeviceReadFailure.Unavailable, state.directoryFailure)
        assertTrue(state.cloudFailed)
        assertFalse(state.directoryRefreshing)
        assertFalse(state.cloudRefreshing)
    }

    @Test
    fun unauthenticatedReadEvictsAllSnapshotsFailuresAndSetup() = runHarness { h ->
        h.model.refreshSessionSwitches()
        val device = ownedDevice()
        val member =
            WorkspaceMemberSummary("u-2", "bob@example.com", "Bob", null, "", isAdmin = false)
        h.service.listDevicesHandler = { listOf(device) }
        h.service.releasesHandler = { RemoteDeviceReleasesInfo(desktop = "1.5.0") }
        h.service.orgMembersHandler = { listOf(member) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        h.model.loadOrgMembers()
        h.model.openComputerSetup()
        runCurrent()

        // Populate transient cloud failure and detail feedback before 401 arrives.
        h.service.cloudUsageHandler = { throw ApiFailure.Http(400, null, "Bad request", null) }
        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(cloudUsage = true))
        h.service.updateHandler = { _, _ -> throw ApiFailure.Http(409, null, "Offline", null) }
        h.model.requestRemoteUpdate(device.id)
        runCurrent()

        val before = h.model.uiState.value
        assertNotNull(before.devices)
        assertNotNull(before.setup)
        assertNotNull(before.releases)
        assertNotNull(before.orgMembers)
        assertNotNull(before.orgMembersConfirmedAt)
        assertTrue(before.cloudFailed)
        assertTrue(before.detailFeedback.isNotEmpty())

        // Hold a sibling cloud read in flight while directory read fails with 401.
        val siblingCloudGate = CompletableDeferred<CloudComputersUsage>()
        h.service.cloudUsageHandler = { siblingCloudGate.await() }
        h.service.listDevicesHandler = { throw ApiFailure.Http(401, null, "Unauthorized", null) }
        h.invalidations.emit(
            RemoteDeviceRealtimeInvalidation(remoteDevices = true, cloudUsage = true),
        )
        runCurrent()

        siblingCloudGate.complete(CloudComputersUsage(limit = 4, active = 0, available = 4))
        runCurrent()

        assertEquals(1, h.sessionFailures.size)
        assertEquals(401, (h.sessionFailures.single() as? ApiFailure.Http)?.status)
        val after = h.model.uiState.value
        assertNull(after.devices)
        assertNull(after.setup)
        assertNull(after.directoryConfirmedAt)
        assertFalse(after.directoryRefreshing)
        assertNull(after.directoryStartedAt)
        assertNull(after.directoryFailure)
        assertNull(after.directoryFailureRound)
        assertTrue(after.presenceByHostId.isEmpty())
        assertNull(after.releases)
        assertTrue(after.updatingDeviceVersions.isEmpty())
        assertNull(after.orgMembers)
        assertNull(after.orgMembersConfirmedAt)
        assertFalse(after.orgMembersLoading)
        assertNull(after.orgMembersStartedAt)
        assertFalse(after.orgMembersFailed)
        assertNull(after.cloudUsage)
        assertNull(after.cloudConfirmedAt)
        assertFalse(after.cloudRefreshing)
        assertNull(after.cloudStartedAt)
        assertFalse(after.cloudFailed)
        assertNull(after.cloudFailureRound)
        assertTrue(after.detailFeedback.isEmpty())
    }

    @Test
    fun orgMembersUsesIndependentTenMinuteTtlAndJoinDeduplicatesConcurrentReads() =
        runHarness { h ->
            val device = ownedDevice()
            val firstMember =
                WorkspaceMemberSummary("u-1", "alice@example.com", "Alice", null, "", false)
            val refreshedMember =
                WorkspaceMemberSummary("u-2", "bob@example.com", "Bob", null, "", false)
            h.service.listDevicesHandler = { listOf(device) }
            h.service.orgMembersHandler = { listOf(firstMember) }

            h.model.setOpen(open = true, catalogOpen = true)
            h.model.loadOrgMembers()
            runCurrent()
            assertEquals(1, h.service.orgMemberCalls)
            assertEquals(listOf(firstMember), h.model.uiState.value.orgMembers)
            assertNotNull(h.model.uiState.value.orgMembersConfirmedAt)

            // Refresh directory at +5m (directory confirmedAt = 5m, orgMembers confirmedAt = 0m).
            h.clock += 5.minutes
            h.model.onExternalChange()
            runCurrent()

            // Reopen at +11m: directory is 6m old (fresh), orgMembers is 11m old (stale).
            h.model.setOpen(open = false)
            h.clock += 6.minutes
            val listGate = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = { listGate.await() }
            h.model.setOpen(open = true, catalogOpen = true)
            runCurrent()
            assertEquals(listOf(device), h.model.uiState.value.devices)
            assertNull(h.model.uiState.value.orgMembers)
            assertNull(h.model.uiState.value.orgMembersConfirmedAt)

            // Reload orgMembers at +11m while directory stays at +5m, then reopen at +16m:
            // directory is 11m old (stale), orgMembers is 5m old (fresh).
            h.model.loadOrgMembers()
            runCurrent()
            assertEquals(2, h.service.orgMemberCalls)
            assertEquals(listOf(firstMember), h.model.uiState.value.orgMembers)
            h.model.setOpen(open = false)
            h.clock += 5.minutes
            val staleDirectoryGate = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = { staleDirectoryGate.await() }
            h.model.setOpen(open = true, catalogOpen = true)
            runCurrent()
            assertNull(h.model.uiState.value.devices)
            assertEquals(listOf(firstMember), h.model.uiState.value.orgMembers)
            assertNotNull(h.model.uiState.value.orgMembersConfirmedAt)
            staleDirectoryGate.complete(listOf(device))
            runCurrent()

            // After orgMembers ages past 10m while open, non-forced loadOrgMembers refreshes and
            // overlapping calls join without queueing a duplicate read.
            h.clock += 11.minutes
            val membersGate = CompletableDeferred<List<WorkspaceMemberSummary>>()
            h.service.orgMembersHandler = { membersGate.await() }
            h.model.loadOrgMembers()
            h.model.loadOrgMembers()
            runCurrent()
            assertEquals(3, h.service.orgMemberCalls)
            assertTrue(h.model.uiState.value.orgMembersLoading)

            membersGate.complete(listOf(refreshedMember))
            runCurrent()
            assertEquals(3, h.service.orgMemberCalls)
            assertEquals(listOf(refreshedMember), h.model.uiState.value.orgMembers)
            assertFalse(h.model.uiState.value.orgMembersLoading)
        }
}

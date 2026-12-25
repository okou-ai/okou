package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.httpError
import ai.okou.android.chat.RemoteDevicePolicyAction.ALLOW
import ai.okou.android.chat.RemoteDevicePolicyAction.ASK
import ai.okou.android.chat.RemoteDevicePolicyAction.DENY
import ai.okou.android.chat.RemoteDevicePolicyService.EXEC
import ai.okou.android.chat.RemoteDevicePolicyService.FORWARD
import ai.okou.android.chat.RemoteDevicePolicyService.FS
import ai.okou.android.chat.RemoteDeviceResourcePolicy
import ai.okou.android.chat.RemoteDeviceServicePolicy as ServicePolicy
import ai.okou.android.remotedevices.RemoteDeviceRealtimeInvalidation as Invalidation
import ai.okou.android.remotedevices.WorkspaceMemberSummary as MemberSummary
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceDirectoryCacheTest : RemoteDeviceDirectoryFixture() {
    @Test
    fun freshMemoryCacheSurvivesCloseAndReopenWhileStaleSnapshotExpires() = runHarness { h ->
        val device = ownedDevice()
        openCatalog(h, listOf(device))
        assertEquals(listOf(device), h.ui.devices)
        assertEquals(1, h.service.listCalls)
        assertEquals(listOf("host-1"), h.service.hostCalls)

        h.model.setOpen(open = false)
        h.clock += 5.minutes
        val gate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { gate.await() }
        openCatalog(h)
        assertEquals(listOf(device), h.ui.devices)
        assertTrue(h.ui.directoryRefreshing)
        assertEquals(listOf("host-1"), h.service.hostCalls)
        runStep { gate.complete(listOf(device)) }
        assertEquals(listOf("host-1", "host-1"), h.service.hostCalls)

        h.model.setOpen(open = false)
        h.clock += 11.minutes
        val staleGate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { staleGate.await() }
        openCatalog(h)
        assertNull(h.ui.devices)
        assertTrue(h.ui.directoryRefreshing)
        runStep { staleGate.complete(listOf(device)) }
        assertEquals(listOf(device), h.ui.devices)
    }

    @Test
    fun staleSnapshotExpiresOnReentryWhenLifecyclePausesOnClose() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runStep { h.model.foregroundChanged(true) }
        assertEquals(listOf(device), h.ui.devices)
        assertNotNull(h.ui.cloudUsage)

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
        assertNull(h.ui.devices)
        assertNull(h.ui.cloudUsage)

        runStep { h.model.foregroundChanged(true) }
        assertNull(h.ui.devices)
        assertNull(h.ui.cloudUsage)
        assertTrue(h.ui.directoryRefreshing)
        assertTrue(h.ui.cloudRefreshing)

        devicesGate.complete(listOf(device))
        cloudGate.complete(CloudComputersUsage(limit = 4, active = 0, available = 4))
        runCurrent()
        assertEquals(listOf(device), h.ui.devices)
        assertNotNull(h.ui.cloudUsage)
    }

    @Test
    fun foregroundReturnRefreshesOnceAndPauseCancelsInFlightRead() = runHarness { h ->
        val device = ownedDevice()
        openCatalog(h, listOf(device))
        assertEquals(1, h.service.listCalls)

        val gate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { gate.await() }
        bounceForeground(h)
        assertEquals(2, h.service.listCalls)
        assertTrue(h.ui.directoryRefreshing)

        runStep { gate.complete(listOf(device)) }
        assertEquals(listOf("host-1", "host-1"), h.service.hostCalls)

        val pauseGate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { pauseGate.await() }
        bounceForeground(h)
        assertTrue(h.ui.directoryRefreshing)

        runStep { h.model.foregroundChanged(false) }
        assertFalse(h.ui.directoryRefreshing)
    }

    @Test
    fun realtimeInvalidationsRefreshMatchingSlicesOnly() = runHarness { h ->
        val device = ownedDevice()
        openCatalog(h, listOf(device))
        assertEquals(1, h.service.listCalls)
        assertEquals(1, h.service.cloudUsageCalls)
        assertEquals(1, h.service.hostCalls.size)

        runStep { h.invalidations.emit(Invalidation(cloudUsage = true)) }
        assertEquals(1, h.service.listCalls)
        assertEquals(2, h.service.cloudUsageCalls)
        assertEquals(1, h.service.hostCalls.size)

        invalidateDevices(h)
        assertEquals(2, h.service.listCalls)
        assertEquals(2, h.service.hostCalls.size)
        assertEquals(2, h.service.cloudUsageCalls)

        runStep { h.invalidations.emit(Invalidation(resync = true)) }
        assertEquals(3, h.service.listCalls)
        assertEquals(3, h.service.cloudUsageCalls)
        assertEquals(3, h.service.hostCalls.size)

        // When closed, cloud/resync invalidations preserve fresh memory snapshots for silent
        // refresh on reentry without background reads, while remoteDevices permission updates
        // invalidate directoryConfirmedAt.
        h.model.setOpen(open = false)
        h.invalidations.emit(Invalidation(cloudUsage = true, resync = true))
        runCurrent()
        assertNotNull(h.ui.directoryConfirmedAt)
        assertNotNull(h.ui.cloudConfirmedAt)
        assertEquals(3, h.service.listCalls)
        assertEquals(3, h.service.cloudUsageCalls)

        invalidateDevices(h)
        assertNull(h.ui.directoryConfirmedAt)
        assertNotNull(h.ui.cloudConfirmedAt)
        assertEquals(3, h.service.listCalls)
        assertEquals(3, h.service.cloudUsageCalls)
    }

    @Test
    fun midReadInvalidationKeepsDirectoryUnconfirmedThroughTrailingReadCloseAndDelete() =
        runHarness { h ->
            val owned = ownedDevice(id = "dev-a", displayName = "Mac A")
            val shared = sharedDevice(id = "dev-b", displayName = "Shared B")
            openCatalog(h, listOf(owned, shared))
            assertEquals(1, h.service.listCalls)

            val firstStaleRead = CompletableDeferred<List<RemoteDeviceItem>>()
            val firstTrailingRead = CompletableDeferred<List<RemoteDeviceItem>>()
            val reentryRead = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = {
                when (h.service.listCalls) {
                    2 -> firstStaleRead.await()
                    3 -> firstTrailingRead.await()
                    else -> reentryRead.await()
                }
            }
            bounceForeground(h)
            assertEquals(2, h.service.listCalls)

            // An invalidation during an in-flight read prevents that earlier read from restoring
            // freshness; closing while the trailing read is pending still expires the list on
            // reentry.
            invalidateDevices(h)
            assertNull(h.ui.directoryConfirmedAt)
            runStep { firstStaleRead.complete(listOf(owned, shared)) }
            assertEquals(3, h.service.listCalls)
            assertNull(h.ui.directoryConfirmedAt)
            assertTrue(h.ui.directoryRefreshing)

            runStep { h.model.setOpen(open = false) }
            assertNull(h.ui.directoryConfirmedAt)
            openCatalog(h)
            assertNull(h.ui.devices)
            assertTrue(h.ui.directoryRefreshing)
            assertEquals(4, h.service.listCalls)
            runStep { reentryRead.complete(listOf(owned, shared)) }
            assertNotNull(h.ui.directoryConfirmedAt)

            // Same mid-read invalidation followed by a visible delete during the trailing read
            // must coalesce a post-delete replacement read and ignore the superseded read.
            val secondStaleRead = CompletableDeferred<List<RemoteDeviceItem>>()
            val secondTrailingRead = CompletableDeferred<List<RemoteDeviceItem>>()
            val replacementRead = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = {
                when (h.service.listCalls) {
                    5 -> secondStaleRead.await()
                    6 -> secondTrailingRead.await()
                    else -> replacementRead.await()
                }
            }
            bounceForeground(h)
            assertEquals(5, h.service.listCalls)

            invalidateDevices(h)
            runStep { secondStaleRead.complete(listOf(owned, shared)) }
            assertEquals(6, h.service.listCalls)
            assertNull(h.ui.directoryConfirmedAt)
            assertTrue(h.ui.directoryRefreshing)

            var deleteResult: RemoteDeviceMutationResult? = null
            runStep { h.model.deleteDevice(owned.id) { deleteResult = it } }
            assertEquals(RemoteDeviceMutationResult.Succeeded, deleteResult)
            assertEquals(listOf(shared), h.ui.devices)
            assertNull(h.ui.directoryConfirmedAt)
            assertTrue(h.ui.directoryRefreshing)
            assertEquals(7, h.service.listCalls)

            runStep { secondTrailingRead.complete(listOf(owned, shared)) }
            assertEquals(listOf(shared), h.ui.devices)
            assertNull(h.ui.directoryConfirmedAt)

            runStep { replacementRead.complete(emptyList()) }
            assertEquals(emptyList<RemoteDeviceItem>(), h.ui.devices)
            assertNotNull(h.ui.directoryConfirmedAt)
            assertFalse(h.ui.directoryRefreshing)
        }

    @Test
    fun releasesExpireAndRefetchAfterTenMinuteDirectoryTtl() = runHarness { h ->
        val device = ownedDevice()
        var releaseVersion = "1.5.0"
        h.service.releasesHandler = { RemoteDeviceReleasesInfo(desktop = releaseVersion) }

        openCatalog(h, listOf(device))
        assertEquals("1.5.0", h.ui.releases?.desktop)
        assertEquals(1, h.service.releaseCalls)

        // Fresh reentry within 10m reuses cached releases without refetching.
        h.model.setOpen(open = false)
        h.clock += 5.minutes
        releaseVersion = "2.0.0"
        openCatalog(h)
        assertEquals("1.5.0", h.ui.releases?.desktop)
        assertEquals(1, h.service.releaseCalls)

        // After 10m expiry, releases clears and refetches on reentry.
        h.model.setOpen(open = false)
        h.clock += 11.minutes
        openCatalog(h)
        assertEquals("2.0.0", h.ui.releases?.desktop)
        assertEquals(2, h.service.releaseCalls)
    }

    @Test
    fun supersededAndCancelledReadsCannotPublishStaleState() = runHarness { h ->
        val device = ownedDevice()
        openCatalog(h, listOf(device))

        // First orgMembers call stays in flight; a forced refresh supersedes it. Even if the
        // cancelled call surfaces a non-cancellation error, it must not clobber the newer read.
        val secondMembers = CompletableDeferred<List<MemberSummary>>()
        var memberAttempts = 0
        h.service.orgMembersHandler = {
            if (++memberAttempts == 1) holdUntilCancelledThrowStale() else secondMembers.await()
        }
        runStep { h.model.loadOrgMembers(force = true) }
        runStep { h.model.loadOrgMembers(force = true) }

        assertTrue(h.ui.orgMembersLoading)
        assertNotNull(h.ui.orgMembersStartedAt)
        assertFalse(h.ui.orgMembersFailed)

        val freshMembers = listOf(MemberSummary("u2", "bob@example.com", "Bob", null, "", false))
        runStep { secondMembers.complete(freshMembers) }
        assertEquals(freshMembers, h.ui.orgMembers)
        assertFalse(h.ui.orgMembersLoading)
        assertNull(h.ui.orgMembersStartedAt)

        // Deleting a device cancels an in-flight directory read; even if that stale read
        // finishes with the pre-delete snapshot, it must not resurrect the deleted device.
        h.service.listDevicesHandler = {
            try {
                awaitCancellation()
            } catch (_: CancellationException) {
                listOf(device)
            }
        }
        bounceForeground(h)
        var deleteResult: RemoteDeviceMutationResult? = null
        h.model.deleteDevice(device.id) { deleteResult = it }
        runCurrent()
        assertEquals(RemoteDeviceMutationResult.Succeeded, deleteResult)
        assertEquals(emptyList<RemoteDeviceItem>(), h.ui.devices)
        assertNotNull(h.ui.directoryConfirmedAt)

        // Closing cancels an in-flight directory and cloud read; late non-cancellation failures
        // must not publish stale directoryFailure or cloudFailed state.
        h.service.listDevicesHandler = { holdUntilCancelledThrowStale() }
        h.service.cloudUsageHandler = { holdUntilCancelledThrowStale() }
        bounceForeground(h)
        runStep { h.model.setOpen(open = false) }

        assertNull(h.ui.directoryFailure)
        assertFalse(h.ui.cloudFailed)
    }

    @Test
    fun externalChangeInvalidatesCacheAndRefreshesWhenOpen() = runHarness { h ->
        val device = ownedDevice()
        openCatalog(h, listOf(device))
        assertNotNull(h.ui.directoryConfirmedAt)

        runStep { h.model.onExternalChange() }
        assertEquals(2, h.service.listCalls)

        h.model.setOpen(open = false)
        h.model.onExternalChange()
        assertNull(h.ui.directoryConfirmedAt)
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
                        ServicePolicy(EXEC, ALLOW, futureLate),
                        ServicePolicy(FS, ALLOW, futureEarly),
                        ServicePolicy(FORWARD, DENY),
                    ),
                resourcePolicy = RemoteDeviceResourcePolicy(ALLOW),
            )
        val expected = RemoteDeviceControlPolicy.Allow(Instant.parse(futureEarly))
        assertEquals(expected, allAllowed.controlPolicy(now))

        val partialExpired =
            ownedDevice(
                services =
                    listOf(ServicePolicy(EXEC, ALLOW, past), ServicePolicy(FS, ALLOW, futureEarly)),
                resourcePolicy = null,
            )
        assertEquals(RemoteDeviceControlPolicy.Partial, partialExpired.controlPolicy(now))

        val denied =
            ownedDevice(
                services = listOf(ServicePolicy(EXEC, DENY), ServicePolicy(FS, ASK)),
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
                services = listOf(ServicePolicy(FORWARD, ALLOW, "2026-12-18T13:00:00Z")),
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

        val defaultDurations = ownedDevice(unifiedAccess = true)
        assertEquals(RemoteDeviceDuration.defaultChoices, defaultDurations.availableDurations)
        assertTrue(defaultDurations.effectiveUnifiedAccess)
    }

    @Test
    fun forbiddenDirectoryAndCloudRefreshesStopQueuedTrailingReruns() = runHarness { h ->
        val device = ownedDevice()
        openCatalog(h, listOf(device))
        assertEquals(1, h.service.listCalls)
        assertEquals(1, h.service.cloudUsageCalls)

        val directoryGate = CompletableDeferred<List<RemoteDeviceItem>>()
        val cloudGate = CompletableDeferred<CloudComputersUsage>()
        h.service.listDevicesHandler = { directoryGate.await() }
        h.service.cloudUsageHandler = { cloudGate.await() }

        h.invalidations.emit(Invalidation(remoteDevices = true, cloudUsage = true))
        runCurrent()
        assertEquals(2, h.service.listCalls)
        assertEquals(2, h.service.cloudUsageCalls)

        // Queue overlapping trailing refreshes while both reads are in flight.
        h.invalidations.emit(Invalidation(remoteDevices = true, cloudUsage = true))
        runCurrent()

        val forbidden = httpError(403, "FORBIDDEN", message = "Denied")
        directoryGate.completeExceptionally(forbidden)
        runStep { cloudGate.completeExceptionally(forbidden) }

        val state = h.ui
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
        val device = ownedDevice()
        val member = MemberSummary("u-2", "bob@example.com", "Bob", null, "", isAdmin = false)
        h.service.releasesHandler = { RemoteDeviceReleasesInfo(desktop = "1.5.0") }
        h.service.orgMembersHandler = { listOf(member) }
        openCatalog(h, listOf(device))
        h.model.loadOrgMembers()
        openComputerSetup(h)

        // Populate transient cloud failure and detail feedback before 401 arrives.
        h.service.cloudUsageHandler = { throw httpError(400, message = "Bad request") }
        h.invalidations.emit(Invalidation(cloudUsage = true))
        h.service.updateHandler = { _, _ -> throw httpError(409, message = "Offline") }
        runStep { h.model.requestRemoteUpdate(device.id) }

        val before = h.ui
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
        h.service.listDevicesHandler = { throw httpError(401, message = "Unauthorized") }
        h.invalidations.emit(Invalidation(remoteDevices = true, cloudUsage = true))
        runCurrent()

        siblingCloudGate.complete(CloudComputersUsage(limit = 4, active = 0, available = 4))
        runCurrent()

        assertEquals(401, (h.sessionFailures.single() as? ApiFailure.Http)?.status)
        assertEquals(RemoteDeviceDirectoryUiState(), h.ui)
    }

    @Test
    fun orgMembersUsesIndependentTenMinuteTtlAndJoinDeduplicatesConcurrentReads() =
        runHarness { h ->
            val device = ownedDevice()
            val firstMember = MemberSummary("u-1", "alice@example.com", "Alice", null, "", false)
            val refreshedMember = MemberSummary("u-2", "bob@example.com", "Bob", null, "", false)
            h.service.listDevicesHandler = { listOf(device) }
            h.service.orgMembersHandler = { listOf(firstMember) }

            h.model.setOpen(open = true, catalogOpen = true)
            loadMembers(h)
            assertEquals(1, h.service.orgMemberCalls)
            assertEquals(listOf(firstMember), h.ui.orgMembers)
            assertNotNull(h.ui.orgMembersConfirmedAt)

            // Refresh directory at +5m (directory confirmedAt = 5m, orgMembers confirmedAt = 0m).
            h.clock += 5.minutes
            runStep { h.model.onExternalChange() }

            // Reopen at +11m: directory is 6m old (fresh), orgMembers is 11m old (stale).
            h.model.setOpen(open = false)
            h.clock += 6.minutes
            val listGate = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = { listGate.await() }
            openCatalog(h)
            assertEquals(listOf(device), h.ui.devices)
            assertNull(h.ui.orgMembers)
            assertNull(h.ui.orgMembersConfirmedAt)

            // Reload orgMembers at +11m while directory stays at +5m, then reopen at +16m:
            // directory is 11m old (stale), orgMembers is 5m old (fresh).
            loadMembers(h)
            assertEquals(2, h.service.orgMemberCalls)
            assertEquals(listOf(firstMember), h.ui.orgMembers)
            h.model.setOpen(open = false)
            h.clock += 5.minutes
            val staleDirectoryGate = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = { staleDirectoryGate.await() }
            openCatalog(h)
            assertNull(h.ui.devices)
            assertEquals(listOf(firstMember), h.ui.orgMembers)
            assertNotNull(h.ui.orgMembersConfirmedAt)
            runStep { staleDirectoryGate.complete(listOf(device)) }

            // After orgMembers ages past 10m while open, non-forced loadOrgMembers refreshes and
            // overlapping calls join without queueing a duplicate read.
            h.clock += 11.minutes
            val membersGate = CompletableDeferred<List<MemberSummary>>()
            h.service.orgMembersHandler = { membersGate.await() }
            h.model.loadOrgMembers()
            loadMembers(h)
            assertEquals(3, h.service.orgMemberCalls)
            assertTrue(h.ui.orgMembersLoading)

            runStep { membersGate.complete(listOf(refreshedMember)) }
            assertEquals(3, h.service.orgMemberCalls)
            assertEquals(listOf(refreshedMember), h.ui.orgMembers)
            assertFalse(h.ui.orgMembersLoading)
        }

    private suspend fun holdUntilCancelledThrowStale(): Nothing {
        try {
            awaitCancellation()
        } catch (_: CancellationException) {
            throw httpError(400, "BAD", message = "Stale")
        }
    }

    private fun TestScope.openCatalog(h: Harness, devices: List<RemoteDeviceItem>? = null) {
        if (devices != null) h.service.listDevicesHandler = { devices }
        runStep { h.model.setOpen(open = true, catalogOpen = true) }
    }

    private fun TestScope.bounceForeground(h: Harness) {
        h.model.foregroundChanged(false)
        runStep { h.model.foregroundChanged(true) }
    }
}

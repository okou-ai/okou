package ai.okou.android.remotedevices

import ai.okou.android.api.*
import ai.okou.android.chat.RemoteDevicePolicyAction.ALLOW
import ai.okou.android.chat.RemoteDevicePolicyService.EXEC
import ai.okou.android.chat.RemoteDevicePolicyService.FORWARD
import ai.okou.android.chat.RemoteDevicePolicyService.FS
import ai.okou.android.chat.RemoteDeviceResourcePolicy
import ai.okou.android.chat.RemoteDeviceServicePolicy as ServicePolicy
import ai.okou.android.remotedevices.RemoteDeviceRealtimeInvalidation as Invalidation
import ai.okou.android.remotedevices.WorkspaceMemberSummary as MemberSummary
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceDirectoryCacheTest : RemoteDeviceDirectoryFixture() {
    private val device = ownedDevice()

    private fun Harness.assertReads(directory: Int, cloud: Int = directory) {
        assertEquals("Directory reads", directory, service.listCalls)
        assertEquals("Cloud usage reads", cloud, service.cloudUsageCalls)
    }

    @Test
    fun projectPickerChecksPresenceWithoutLoadingSetupOrCloudUsage() = runHarness { h ->
        h.service.listDevicesHandler = { listOf(device) }
        runStep { h.model.setOpen(open = true, catalogOpen = false, folderPickerOnly = true) }
        h.assertReads(1, cloud = 0)
        assertEquals(listOf("host-1"), h.service.hostCalls)
        assertEquals(0, h.service.releaseCalls)
    }

    @Test
    fun freshMemoryCacheSurvivesCloseAndReopenWhileStaleSnapshotExpires() = runHarness { h ->
        openWith(h, device)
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
    fun resyncWhileClosedRefreshesComputerMentionsOnlyOnDemand() = runHarness { h ->
        val shared = sharedDevice()
        openWith(h, shared)
        h.model.setOpen(false)
        h.service.listDevicesHandler = { listOf(device) }

        assertEquals(listOf(shared), h.model.listForMentions())
        h.assertReads(1)

        resync(h)
        h.assertReads(1)
        assertEquals(listOf(device), h.model.listForMentions())
        h.assertReads(2, cloud = 1)
    }

    @Test
    fun foregroundReturnRefreshesOnceAndPauseCancelsInFlightRead() = runHarness { h ->
        openWith(h, device)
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
    fun midReadInvalidationKeepsDirectoryUnconfirmedThroughTrailingReadCloseAndDelete() =
        runHarness { h ->
            val owned = ownedDevice(id = "dev-a", displayName = "Mac A")
            val shared = sharedDevice(id = "dev-b", displayName = "Shared B")
            openWith(h, owned, shared)
            assertEquals(1, h.service.listCalls)

            val devices = listOf(owned, shared)
            suspend fun startInvalidatedRead(firstCall: Int) = run {
                val stale = CompletableDeferred<List<RemoteDeviceItem>>()
                val trailing = CompletableDeferred<List<RemoteDeviceItem>>()
                val replacement = CompletableDeferred<List<RemoteDeviceItem>>()
                h.service.listDevicesHandler = {
                    when (h.service.listCalls) {
                        firstCall -> stale.await()
                        firstCall + 1 -> trailing.await()
                        else -> replacement.await()
                    }
                }
                bounceForeground(h)
                assertEquals(firstCall, h.service.listCalls)
                invalidateDevices(h)
                assertNull(h.ui.directoryConfirmedAt)
                runStep { stale.complete(devices) }
                assertEquals(firstCall + 1, h.service.listCalls)
                assertNull(h.ui.directoryConfirmedAt)
                assertTrue(h.ui.directoryRefreshing)
                trailing to replacement
            }

            // Closing during the trailing read must force a fresh read on reentry.
            val (_, reentryRead) = startInvalidatedRead(firstCall = 2)
            runStep { h.model.setOpen(open = false) }
            assertNull(h.ui.directoryConfirmedAt)
            openCatalog(h)
            assertNull(h.ui.devices)
            assertTrue(h.ui.directoryRefreshing)
            assertEquals(4, h.service.listCalls)
            runStep { reentryRead.complete(devices) }
            assertNotNull(h.ui.directoryConfirmedAt)

            // Same mid-read invalidation followed by a visible delete during the trailing read
            // must coalesce a post-delete replacement read and ignore the superseded read.
            val (secondTrailingRead, replacementRead) = startInvalidatedRead(firstCall = 5)

            h.model.select(owned.id)
            val deleteResult = deleteAndRun(h)
            assertEquals(RemoteDeviceMutationResult.Succeeded, deleteResult)
            assertEquals(listOf(shared), h.ui.devices)
            assertNull(h.ui.directoryConfirmedAt)
            assertTrue(h.ui.directoryRefreshing)
            assertEquals(7, h.service.listCalls)

            runStep { secondTrailingRead.complete(devices) }
            assertEquals(listOf(shared), h.ui.devices)
            assertNull(h.ui.directoryConfirmedAt)

            runStep { replacementRead.complete(emptyList()) }
            assertEquals(emptyList<RemoteDeviceItem>(), h.ui.devices)
            assertNotNull(h.ui.directoryConfirmedAt)
            assertFalse(h.ui.directoryRefreshing)
        }

    @Test
    fun supersededAndCancelledReadsCannotPublishStaleState() = runHarness { h ->
        openWith(h, device)

        // The replacement panel supersedes the first member read. Even if the
        // cancelled call surfaces a non-cancellation error, it must not clobber the newer read.
        val secondMembers = CompletableDeferred<List<MemberSummary>>()
        var memberAttempts = 0
        h.service.orgMembersHandler = {
            if (++memberAttempts == 1) holdUntilCancelledThrowStale() else secondMembers.await()
        }
        val previous = openSharingPanel(h, device)
        openSharingPanel(h, device)
        h.model.closeEditor(previous)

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
        runStep { h.model.deleteDevice(checkNotNull(h.ui.deleteTarget)) { deleteResult = it } }
        assertEquals(RemoteDeviceMutationResult.Succeeded, deleteResult)
        assertEquals(emptyList<RemoteDeviceItem>(), h.ui.devices)
        assertNotNull(h.ui.directoryConfirmedAt)
        assertFalse(h.ui.directoryRefreshing)
        assertEquals(2, h.service.listCalls)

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
        openWith(h, device)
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
        val expected =
            listOf(
                RemoteDeviceDuration.HOUR_1,
                RemoteDeviceDuration.DAYS_14,
                RemoteDeviceDuration.ALWAYS,
            )
        assertEquals(expected, device.availableDurations)
        assertFalse(device.effectiveUnifiedAccess)

        val defaultDurations = ownedDevice(unifiedAccess = true)
        assertEquals(RemoteDeviceDuration.defaultChoices, defaultDurations.availableDurations)
        assertTrue(defaultDurations.effectiveUnifiedAccess)
    }

    @Test
    fun forbiddenDirectoryAndCloudRefreshesStopQueuedTrailingReruns() = runHarness { h ->
        openWith(h, device)
        h.assertReads(1)

        val directoryGate = CompletableDeferred<List<RemoteDeviceItem>>()
        val cloudGate = CompletableDeferred<CloudComputersUsage>()
        h.service.listDevicesHandler = { directoryGate.await() }
        h.service.cloudUsageHandler = { cloudGate.await() }

        runStep { h.invalidations.emit(Invalidation(remoteDevices = true, cloudUsage = true)) }
        h.assertReads(2)

        // Queue overlapping trailing refreshes while both reads are in flight.
        runStep { h.invalidations.emit(Invalidation(remoteDevices = true, cloudUsage = true)) }

        val forbidden = httpError(403, "FORBIDDEN", message = "Denied")
        directoryGate.completeExceptionally(forbidden)
        runStep { cloudGate.completeExceptionally(forbidden) }

        val state = h.ui
        h.assertReads(2)
        assertNull(state.devices)
        assertNull(state.cloudUsage)
        assertEquals(RemoteDeviceReadFailure.Unavailable, state.directoryFailure)
        assertTrue(state.cloudFailed)
        assertFalse(state.directoryRefreshing)
        assertFalse(state.cloudRefreshing)
    }

    @Test
    fun unauthenticatedReadEvictsAllSnapshotsFailuresAndSetup() = runHarness { h ->
        val member = MemberSummary("u-2", "bob@example.com", "Bob", null, "", isAdmin = false)
        h.service.releasesHandler = { RemoteDeviceReleasesInfo(desktop = "1.5.0") }
        h.service.orgMembersHandler = { listOf(member) }
        openWith(h, device)
        openSharingPanel(h, device)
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
        runStep { h.invalidations.emit(Invalidation(remoteDevices = true, cloudUsage = true)) }

        siblingCloudGate.complete(CloudComputersUsage(limit = 4, active = 0, available = 4))
        runCurrent()

        assertEquals(401, (h.sessionFailures.single() as? ApiFailure.Http)?.status)
        assertEquals(RemoteDeviceDirectoryUiState(), h.ui)
    }

    private suspend fun holdUntilCancelledThrowStale(): Nothing {
        try {
            awaitCancellation()
        } catch (_: CancellationException) {
            throw httpError(400, "BAD", message = "Stale")
        }
    }

    private fun TestScope.openCatalog(h: Harness) = runStep {
        h.model.setOpen(open = true, catalogOpen = true)
    }

    private fun TestScope.bounceForeground(h: Harness) {
        h.model.foregroundChanged(false)
        runStep { h.model.foregroundChanged(true) }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceDirectoryRetryTest : RemoteDeviceDirectoryFixture() {
    private val device = ownedDevice()
    private val now = Instant.parse("2026-12-18T12:00:00Z")
    private val allowed =
        device.copy(
            services = listOf(ServicePolicy(EXEC, ALLOW), ServicePolicy(FS, ALLOW)),
            resourcePolicy = RemoteDeviceResourcePolicy(ALLOW),
        )

    private fun RemoteDeviceDirectoryUiState.policy() =
        checkNotNull(deviceById(device.id)).displayedPolicy(now)

    @Test
    fun accessLimitShowsFeedbackImmediatelyAndRefreshesDurationsOnScheduledRetry() =
        runHarness { h ->
            openWith(h, device)
            val attempts = mutableListOf<Long>()
            h.service.listDevicesHandler = {
                attempts += currentTime
                if (attempts.size == 1) throw httpError(429, retryAfter = 9)
                listOf(device.copy(accessDurations = listOf("1h")))
            }
            h.model.foregroundChanged(false)
            runStep { h.model.foregroundChanged(true) }
            advanceTimeBy(1_000)
            assertNotNull(h.ui.directoryConfirmedAt)

            h.service.setServiceAccessHandler = { _, _, _ ->
                throw httpError(403, "COMPUTER_ACCESS_LIMIT")
            }
            val grant = RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.ALWAYS)
            runStep { h.model.changePolicy(device.id, grant) }
            assertEquals(
                RemoteDeviceFeedbackKind.AccessLimit,
                h.ui.detailFeedback.single().value.kind,
            )
            assertNull(h.ui.directoryConfirmedAt)
            assertEquals(RemoteDeviceControlPolicy.Ask, h.ui.policy())

            advanceUntilIdle()
            assertEquals(listOf(0L, 9_000L), attempts)
            assertEquals(
                listOf(RemoteDeviceDuration.HOUR_1),
                h.ui.deviceById(device.id)?.availableDurations,
            )
        }

    @Test
    fun savedGrantReplacesTheOldPolicyUntilTheScheduledReadConfirmsIt() = runHarness { h ->
        val other = ownedDevice(id = "other")
        openWith(h, device, other)
        val attempts = mutableListOf<Long>()
        h.service.listDevicesHandler = {
            attempts += currentTime
            if (attempts.size == 1) throw httpError(429, retryAfter = 9)
            listOf(allowed, other)
        }
        invalidateDevices(h)
        advanceTimeBy(1_000)
        runStep {
            h.model.changePolicy(
                device.id,
                RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.ALWAYS),
            )
        }
        val saved = h.ui
        advanceUntilIdle()
        assertEquals(RemoteDeviceControlPolicy.Saved.Syncing, saved.policy())
        assertEquals(
            RemoteDeviceControlPolicy.Ask,
            saved.deviceById(other.id)?.displayedPolicy(now),
        )
        assertTrue(saved.pendingPolicyDeviceIds.isEmpty())
        assertNull(saved.directoryConfirmedAt)
        assertEquals(listOf(0L, 9_000L), attempts)
        assertEquals(RemoteDeviceControlPolicy.Allow(null), h.ui.policy())
    }

    @Test
    fun savedBlockStaysUnconfirmedAfterExhaustionUntilTheNextSuccessfulRead() = runHarness { h ->
        openWith(h, allowed)
        val attempts = mutableListOf<Long>()
        h.service.listDevicesHandler = {
            attempts += currentTime
            throw httpError(429, retryAfter = 9)
        }
        invalidateDevices(h)
        advanceTimeBy(1_000)
        runStep { h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Deny) }
        val saved = h.ui
        advanceUntilIdle()
        assertEquals(RemoteDeviceControlPolicy.Saved.Syncing, saved.policy())
        assertEquals(listOf(0L, 9_000L, 18_000L), attempts)
        assertEquals(RemoteDeviceControlPolicy.Saved.Unconfirmed, h.ui.policy())
        assertTrue(h.ui.pendingPolicyDeviceIds.isEmpty())

        val refreshed = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { refreshed.await() }
        invalidateDevices(h)
        val retrying = h.ui
        runStep { refreshed.complete(listOf(device)) }
        assertEquals(RemoteDeviceControlPolicy.Saved.Syncing, retrying.policy())
        assertEquals(RemoteDeviceControlPolicy.Ask, h.ui.policy())
    }

    @Test
    fun stoppingNetworkAccessDoesNotEnableControlOnAForwardOnlyComputer() = runHarness { h ->
        val networkOnly =
            ownedDevice(services = listOf(ServicePolicy(FORWARD, ALLOW)), resourcePolicy = null)
        openWith(h, networkOnly)
        val refresh = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { refresh.await() }
        runStep { h.model.changePolicy(networkOnly.id, RemoteDevicePolicyChoice.StopNetwork) }
        val saved = h.ui
        runStep { refresh.completeExceptionally(httpError(403)) }
        assertEquals(RemoteDeviceControlPolicy.Saved.Syncing, saved.policy())
        assertNull(saved.deviceById(networkOnly.id)?.controlPolicy(now))
        assertNull(h.ui.devices)
    }

    @Test
    fun renameSupersedesInFlightReadBeforeItCanRestoreTheOldName() = runHarness { h ->
        openWith(h, device)
        val stale = CompletableDeferred<List<RemoteDeviceItem>>()
        val replacement = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { withContext(NonCancellable) { stale.await() } }
        invalidateDevices(h)

        h.service.listDevicesHandler = { replacement.await() }
        val result = renameAndRun(h, device.id, "Studio Pro")
        runStep { stale.complete(listOf(device)) }
        assertEquals(RemoteDeviceMutationResult.Succeeded, result)
        assertEquals(3, h.service.listCalls)
        assertEquals("Studio Pro", h.ui.deviceById(device.id)?.displayName)
        assertTrue(h.ui.directoryRefreshing)

        runStep { replacement.complete(listOf(device.copy(displayName = "Work Mac"))) }
        assertEquals("Work Mac", h.ui.deviceById(device.id)?.displayName)
        assertFalse(h.ui.directoryRefreshing)
    }

    @Test
    fun reopeningAfterRenameDoesNotInheritThePreviousRetry() = runHarness { h ->
        openWith(h, device)
        h.service.listDevicesHandler = { throw httpError(429, retryAfter = 9) }
        invalidateDevices(h)
        advanceTimeBy(1_000)
        assertEquals(RemoteDeviceMutationResult.Succeeded, renameAndRun(h, device.id, "Studio Pro"))
        runStep { h.model.setOpen(open = false) }

        val current = device.copy(displayName = "Work Mac")
        openWith(h, current)
        assertEquals(listOf(current), h.ui.devices)
        advanceUntilIdle()
        assertEquals(3, h.service.listCalls)
    }
}

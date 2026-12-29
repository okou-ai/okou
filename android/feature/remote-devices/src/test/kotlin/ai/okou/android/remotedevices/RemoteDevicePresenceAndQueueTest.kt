package ai.okou.android.remotedevices

import ai.okou.android.api.httpError
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState as DirectoryState
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState as HostState
import ai.okou.android.state.ComputersDirectoryScope
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDevicePresenceAndQueueTest : RemoteDeviceDirectoryFixture() {
    @Test
    fun ownedDevicesAreProbedWhileSharedWithMeDevicesAreNeverProbed() = runHarness { h ->
        val mine = ownedDevice(id = "dev-mine", hostIds = listOf("host-mine"))
        val shared = sharedDevice()
        openWith(h, mine, shared)

        assertEquals(listOf("host-mine"), h.service.hostCalls)
        assertEquals(HostState.Online, h.ui.presenceFor(mine)?.state)
        assertNull(h.ui.presenceFor(shared))

        runStep { h.model.select(shared.id) }
        assertEquals(listOf("host-mine"), h.service.hostCalls)
    }

    @Test
    fun isolatedHost503FailureDegradesSingleHostWithoutFailingDirectory() = runHarness { h ->
        val healthy = ownedDevice(hostIds = listOf("host-ok"))
        val broken = ownedDevice(id = "dev-2", hostIds = listOf("host-503"))
        h.service.hostStatusHandler = { hostId ->
            if (hostId == "host-503") throw httpError(503, message = "Host offline")
            presence(HostState.Online)
        }
        openWith(h, healthy, broken)

        assertNull(h.ui.directoryFailure)
        assertEquals(HostState.Online, h.ui.presenceFor(healthy)?.state)
        val degraded = h.ui.presenceFor(broken)
        assertEquals(HostState.Unavailable, degraded?.state)
        assertEquals("2026-12-18T11:00:00Z", degraded?.lastSeenAt)
    }

    @Test
    fun multiConnectionDeviceResolvesOnlineWhenAnyHostOnline() = runHarness { h ->
        val device = ownedDevice(id = "dev-multi", hostIds = listOf("host-a", "host-b"))
        h.service.hostStatusHandler = { hostId ->
            if (hostId == "host-a") presence(HostState.Offline)
            else presence(HostState.Online, "2026-12-18T12:00:00.500Z")
        }
        openWith(h, device)

        assertTrue(h.ui.isOnline(device))
        assertEquals("2026-12-18T12:00:00.500Z", h.ui.presenceFor(device)?.lastSeenAt)
    }

    @Test
    fun multiConnectionDeviceRequiresAllHostsOfflineBeforeReportingOffline() {
        val device = ownedDevice(id = "dev-multi", hostIds = listOf("host-a", "host-b"))
        val offline = presence(HostState.Offline, null)
        val unavailable = presence(HostState.Unavailable, null)

        val partiallyProbed = DirectoryState(presenceByHostId = mapOf("host-a" to offline))
        assertEquals(HostState.Checking, partiallyProbed.presenceFor(device)?.state)

        val mixedUnavailable =
            DirectoryState(presenceByHostId = mapOf("host-a" to offline, "host-b" to unavailable))
        assertEquals(HostState.Unavailable, mixedUnavailable.presenceFor(device)?.state)

        val allOffline =
            DirectoryState(presenceByHostId = mapOf("host-a" to offline, "host-b" to offline))
        assertEquals(HostState.Offline, allOffline.presenceFor(device)?.state)
    }

    @Test
    fun cloudUsageComputesActiveForCurrentUserAndOthersIndependently() = runHarness { h ->
        h.service.cloudUsageHandler = {
            CloudComputersUsage(
                limit = 5,
                active = 3,
                available = 2,
                memberUsage =
                    listOf(
                        CloudComputersMemberUsage("user-1", "Alice", 2),
                        CloudComputersMemberUsage("user-2", "Bob", 1),
                    ),
            )
        }
        openWith(h, ownedDevice())

        val usage = h.ui.cloudUsage!!
        assertEquals(2, usage.activeFor("user-1"))
        assertEquals(1, usage.othersActiveFor("user-1"))
        assertEquals(0, usage.activeFor("user-99"))
        assertEquals(3, usage.othersActiveFor("user-99"))
    }

    @Test
    fun cloudUsageFailureDegradesIndependentlyWhileDevicesStayUsable() = runHarness { h ->
        val device = ownedDevice()
        h.service.cloudUsageHandler = { throw IOException("network down") }
        openWith(h, device)

        assertEquals(listOf(device), h.ui.devices)
        assertNull(h.ui.directoryFailure)
        assertNull(h.ui.cloudUsage)
        assertTrue(h.ui.cloudFailed)
    }

    @Test
    fun staleCloudSnapshotClearsOnCatalogReentryWithoutDroppingFreshDevices() = runHarness { h ->
        val device = ownedDevice()
        openWith(h, device)
        assertEquals(4, h.ui.cloudUsage?.limit)

        // Close catalog only (keep open for detail/search) while cloud snapshot ages past 10m.
        h.model.setOpen(open = true, catalogOpen = false)
        h.clock += 11.minutes
        val cloudGate = CompletableDeferred<CloudComputersUsage>()
        h.service.cloudUsageHandler = { cloudGate.await() }
        runStep { h.model.setOpen(open = true, catalogOpen = true) }

        assertNull(h.ui.cloudUsage)
        assertEquals(listOf(device), h.ui.devices)
        cloudGate.complete(CloudComputersUsage(limit = 6, active = 0, available = 6))
        runCurrent()
        assertEquals(6, h.ui.cloudUsage?.limit)
    }

    @Test
    fun catalogSectionsFilterByScopeAndSearchDisplayOrConnectionNames() {
        val mine =
            ownedDevice(hostIds = listOf("h-1"))
                .copy(
                    connections =
                        listOf(
                            RemoteDeviceConnectionInfo(
                                id = "h-1",
                                displayName = "Thunderbolt Bridge",
                                lastSeenAt = "2026-12-18T11:00:00Z",
                            ),
                        ),
                )
        val shared = sharedDevice(id = "dev-2", displayName = "Linux Box")
        val state = DirectoryState(devices = listOf(mine, shared))

        val all = computersCatalogSections(state, ComputersDirectoryScope.All, "")!!
        assertEquals(listOf(mine), all.mine)
        assertEquals(listOf(shared), all.shared)

        val onlyMine = computersCatalogSections(state, ComputersDirectoryScope.Mine, "")!!
        assertEquals(listOf(mine), onlyMine.mine)
        assertTrue(onlyMine.shared.isEmpty())

        val onlyShared = computersCatalogSections(state, ComputersDirectoryScope.SharedWithMe, "")!!
        assertTrue(onlyShared.mine.isEmpty())
        assertEquals(listOf(shared), onlyShared.shared)

        val byConnection =
            computersCatalogSections(state, ComputersDirectoryScope.All, "thunderbolt")!!
        assertEquals(listOf(mine), byConnection.mine)
        assertTrue(byConnection.shared.isEmpty())

        assertFalse(byConnection.containsId("dev-2"))
        assertTrue(byConnection.containsId("dev-1"))
    }

    @Test
    fun cancelledProbeAndStalePresenceReprobeOnAllSearchDetailSelection() = runHarness { h ->
        val first = ownedDevice()
        val other = ownedDevice(id = "dev-2", hostIds = listOf("host-2"))
        val firstProbeGate = CompletableDeferred<RemoteDeviceHostPresence>()
        h.service.hostStatusHandler = { hostId ->
            if (hostId == "host-1") firstProbeGate.await() else presence(HostState.Online)
        }
        openWith(h, first, other)
        assertEquals(HostState.Checking, h.ui.presenceByHostId["host-1"]?.state)

        // Closing cancels the in-flight probe and must not leave an orphaned Checking entry.
        runStep { h.model.setOpen(open = false) }
        assertNull(h.ui.presenceByHostId["host-1"])

        // Reopen into All search (fresh cache, catalog closed) -> select dev-1 -> probes host-1.
        h.service.hostCalls.clear()
        h.service.hostStatusHandler = { presence(HostState.Offline, "2026-12-18T12:01:00Z") }
        runStep { h.model.setOpen(open = true, catalogOpen = false) }
        assertTrue(h.service.hostCalls.isEmpty())

        runStep { h.model.select(first.id) }
        assertEquals(listOf("host-1"), h.service.hostCalls)
        assertEquals(HostState.Offline, h.ui.presenceFor(first)?.state)

        // Foreground return while viewing dev-1 from All search probes only dev-1, not dev-2.
        h.service.hostCalls.clear()
        h.service.hostStatusHandler = { presence(HostState.Online, "2026-12-18T12:02:00Z") }
        h.model.foregroundChanged(false)
        runStep { h.model.foregroundChanged(true) }
        assertEquals(listOf("host-1"), h.service.hostCalls)
        assertEquals(HostState.Online, h.ui.presenceFor(first)?.state)

        // Leaving and reopening via All search must re-probe stale cached presence on select.
        h.model.select(null)
        h.model.setOpen(open = false)
        h.service.hostCalls.clear()
        h.service.hostStatusHandler = { presence(HostState.Offline, "2026-12-18T12:03:00Z") }
        runStep { h.model.setOpen(open = true, catalogOpen = false) }
        runStep { h.model.select(first.id) }
        assertEquals(listOf("host-1"), h.service.hostCalls)
        assertEquals(HostState.Offline, h.ui.presenceFor(first)?.state)
    }

    @Test
    fun unavailableDirectoryRefreshCancelsProbesAndClearsPresenceAndUpdatingState() =
        runHarness { h ->
            val remoteDeviceSoftwareInfo =
                RemoteDeviceSoftwareInfo(
                    product = RemoteDeviceSoftwareProduct.DESKTOP,
                    version = "1.0.0",
                    supportsRemoteUpdate = true,
                )
            val device = ownedDevice(software = remoteDeviceSoftwareInfo)
            var listAttempts = 0
            h.service.listDevicesHandler = {
                listAttempts++
                if (listAttempts == 1) listOf(device)
                else throw httpError(403, "FORBIDDEN", message = "Access denied")
            }
            val pendingProbe = CompletableDeferred<RemoteDeviceHostPresence>()
            h.service.hostStatusHandler = { pendingProbe.await() }
            h.service.orgMembersHandler = {
                listOf(WorkspaceMemberSummary("u2", "bob@example.com", "Bob", null, "", false))
            }

            runStep { h.model.setOpen(open = true, catalogOpen = true) }
            openSharingPanel(h, device)
            assertTrue(h.ui.orgMembers?.isNotEmpty() == true)
            runStep { h.model.requestRemoteUpdate(device.id) }
            assertEquals(HostState.Checking, h.ui.presenceByHostId["host-1"]?.state)
            assertTrue(h.ui.isUpdating(device))

            invalidateDevices(h)
            runStep { pendingProbe.complete(presence(HostState.Online)) }

            val state = h.ui
            assertNull(state.devices)
            assertNull(state.orgMembers)
            assertNull(state.releases)
            assertEquals(RemoteDeviceReadFailure.Unavailable, state.directoryFailure)
            assertTrue(state.presenceByHostId.isEmpty())
            assertTrue(state.updatingDeviceVersions.isEmpty())
        }

    @Test
    fun cloudConcurrencyBarLayoutMirrorsSegmentsInRtl() {
        fun assertLayout(rtl: Boolean, vararg offsets: Float) {
            val segments = layoutCloudConcurrencySegments(100f, 2f, listOf(1, 1, 2), rtl)
            assertEquals(3, segments.size)
            val widths = listOf(24f, 24f, 48f)
            segments.forEachIndexed { index, segment ->
                assertEquals("left of segment $index", offsets[index], segment.left, 0.01f)
                assertEquals("width of segment $index", widths[index], segment.width, 0.01f)
            }
        }

        assertLayout(false, 0f, 26f, 52f)
        assertLayout(true, 76f, 50f, 0f)
        assertTrue(layoutCloudConcurrencySegments(0f, 2f, listOf(1), rtl = true).isEmpty())
    }

    @Test
    fun hostPresence403EvictsStaleLastSeenAtAndInvalidatesDirectorySnapshot() = runHarness { h ->
        val healthy = ownedDevice(id = "dev-ok", hostIds = listOf("host-ok"))
        val denied = ownedDevice(id = "dev-403", hostIds = listOf("host-403"))
        h.service.hostStatusHandler = { hostId ->
            if (hostId == "host-403") throw httpError(403, message = "Forbidden")
            presence(HostState.Online)
        }
        openWith(h, healthy, denied)

        val state = h.ui
        assertNull(state.directoryConfirmedAt)
        assertEquals(HostState.Online, state.presenceFor(healthy)?.state)
        val deniedDevice = checkNotNull(state.deviceById("dev-403"))
        val deniedPresence = checkNotNull(state.presenceFor(deniedDevice))
        assertEquals(HostState.Unavailable, deniedPresence.state)
        assertNull(deniedPresence.lastSeenAt)
        assertNull(state.presenceByHostId["host-403"]?.lastSeenAt)
    }

    @Test
    fun checkConnectionProbesEachUnchangedHostOnceInCatalogOpenMode() = runHarness { h ->
        verifyCheckConnectionSingleProbePerHost(h, catalogOpen = true)
    }

    @Test
    fun checkConnectionProbesEachUnchangedHostOnceInDetailOnlyMode() = runHarness { h ->
        verifyCheckConnectionSingleProbePerHost(h, catalogOpen = false)
    }

    @Test
    fun checkConnectionPreservesPromptFeedbackOnDirectoryFailureAndRefreshesFresh() =
        runHarness { h ->
            val owned = ownedDevice()
            val shared = sharedDevice()
            h.service.listDevicesHandler = { listOf(owned, shared) }
            h.service.hostStatusHandler = { presence(HostState.Offline) }
            runStep { h.model.setOpen(open = true, catalogOpen = false) }
            runStep { h.model.select(owned.id) }
            assertEquals(HostState.Offline, h.ui.presenceFor(owned)?.state)

            h.service.hostCalls.clear()
            val listBeforeFailure = h.service.listCalls
            val hostGate = CompletableDeferred<RemoteDeviceHostPresence>()
            var hostCancelled = false
            h.service.listDevicesHandler = { throw httpError(400, message = "Bad request") }
            h.service.hostStatusHandler = {
                try {
                    hostGate.await()
                } catch (error: CancellationException) {
                    hostCancelled = true
                    throw error
                }
            }
            runStep { h.model.checkConnection(owned.id) }
            assertEquals(listBeforeFailure + 1, h.service.listCalls)
            assertEquals(RemoteDeviceReadFailure.Transient, h.ui.directoryFailure)
            assertEquals(listOf("host-1"), h.service.hostCalls)
            assertFalse(hostCancelled)

            // Transient directory failure must not cancel or drop prompt host feedback.
            runStep { hostGate.complete(presence(HostState.Online, "2026-12-18T12:05:00Z")) }
            assertEquals(HostState.Online, h.ui.presenceFor(owned)?.state)

            // A subsequent resync refresh (without bumping invalidation version) must probe fresh.
            h.service.listDevicesHandler = { listOf(owned, shared) }
            h.service.hostStatusHandler = { presence(HostState.Offline, "2026-12-18T12:06:00Z") }
            h.service.hostCalls.clear()
            runStep { h.invalidations.emit(RemoteDeviceRealtimeInvalidation(resync = true)) }
            assertEquals(listOf("host-1"), h.service.hostCalls)
            assertEquals(HostState.Offline, h.ui.presenceFor(owned)?.state)

            // After a successful checkConnection, resync, foreground return, and external changes
            // all probe fresh.
            h.service.hostCalls.clear()
            runStep { h.model.checkConnection(owned.id) }
            assertEquals(listOf("host-1"), h.service.hostCalls)

            h.service.hostCalls.clear()
            runStep { h.invalidations.emit(RemoteDeviceRealtimeInvalidation(resync = true)) }
            assertEquals(listOf("host-1"), h.service.hostCalls)

            h.service.hostCalls.clear()
            h.model.foregroundChanged(false)
            runStep { h.model.foregroundChanged(true) }
            assertEquals(listOf("host-1"), h.service.hostCalls)

            h.service.hostCalls.clear()
            runStep { h.model.onExternalChange() }
            assertEquals(listOf("host-1"), h.service.hostCalls)

            // Shared devices refresh the directory without launching owner host probes.
            h.model.select(shared.id)
            h.service.hostCalls.clear()
            val listBeforeShared = h.service.listCalls
            runStep { h.model.checkConnection(shared.id) }
            assertEquals(listBeforeShared + 1, h.service.listCalls)
            assertTrue(h.service.hostCalls.isEmpty())
            assertNull(h.ui.presenceFor(shared))
        }

    @Test
    fun checkConnectionProbesNewConnectionsAndDiscardsStaleOrRevokedHosts() = runHarness { h ->
        val device = ownedDevice(id = "dev-1", hostIds = listOf("host-keep", "host-removed"))
        val revoked = ownedDevice(id = "dev-revoked", hostIds = listOf("host-revoked"))
        h.service.listDevicesHandler = { listOf(device, revoked) }
        h.service.hostStatusHandler = { presence(HostState.Offline) }
        runStep { h.model.setOpen(open = true, catalogOpen = false) }
        runStep { h.model.select(device.id) }

        // Detail-only: unchanged host continues once, removed host probe is cancelled and
        // discarded even if it catches cancellation, and newly added host is probed.
        h.service.hostCalls.clear()
        val detailDirGate = CompletableDeferred<List<RemoteDeviceItem>>()
        val keepGate = CompletableDeferred<RemoteDeviceHostPresence>()
        var removedCancelled = false
        h.service.listDevicesHandler = { detailDirGate.await() }
        h.service.hostStatusHandler = { hostId ->
            when (hostId) {
                "host-keep" -> keepGate.await()
                "host-removed" ->
                    try {
                        awaitCancellation()
                    } catch (_: CancellationException) {
                        removedCancelled = true
                        presence(HostState.Online)
                    }
                else -> presence(HostState.Online, "2026-12-18T12:15:00Z")
            }
        }
        runStep { h.model.checkConnection(device.id) }
        assertEquals(listOf("host-keep", "host-removed"), h.service.hostCalls)

        val updated = ownedDevice(id = "dev-1", hostIds = listOf("host-keep", "host-new"))
        runStep { detailDirGate.complete(listOf(updated, revoked)) }
        assertTrue(removedCancelled)
        assertNull(h.ui.presenceByHostId["host-removed"])
        assertEquals(listOf("host-keep", "host-removed", "host-new"), h.service.hostCalls)
        assertEquals(HostState.Online, h.ui.presenceByHostId["host-new"]?.state)

        runStep { keepGate.complete(presence(HostState.Offline)) }
        assertEquals(HostState.Offline, h.ui.presenceByHostId["host-keep"]?.state)
        assertNull(h.ui.presenceByHostId["host-removed"])

        // Detail-only: owned device becoming sharedWithMe cancels and discards its in-flight
        // probe.
        h.service.listDevicesHandler = { listOf(updated, revoked) }
        h.service.hostStatusHandler = { presence(HostState.Offline) }
        runStep { h.model.select(revoked.id) }
        h.service.hostCalls.clear()
        val sharedDirGate = CompletableDeferred<List<RemoteDeviceItem>>()
        var revokedCancelled = false
        h.service.listDevicesHandler = { sharedDirGate.await() }
        h.service.hostStatusHandler = {
            try {
                awaitCancellation()
            } catch (_: CancellationException) {
                revokedCancelled = true
                presence(HostState.Online)
            }
        }
        runStep { h.model.checkConnection(revoked.id) }
        assertEquals(listOf("host-revoked"), h.service.hostCalls)

        val nowShared = revoked.copy(sharedWithMe = true)
        runStep { sharedDirGate.complete(listOf(updated, nowShared)) }
        assertTrue(revokedCancelled)
        assertNull(h.ui.presenceByHostId["host-revoked"])
        assertNull(h.ui.presenceFor(nowShared))
        assertEquals(listOf("host-revoked"), h.service.hostCalls)

        // Catalog-open: removed host is cancelled, unchanged host is probed once, new host is
        // probed.
        h.service.listDevicesHandler = { listOf(updated, nowShared) }
        h.service.hostStatusHandler = { presence(HostState.Offline) }
        runStep { h.model.setOpen(open = true, catalogOpen = true) }
        h.service.hostCalls.clear()
        val catalogDirGate = CompletableDeferred<List<RemoteDeviceItem>>()
        val keepCatalogGate = CompletableDeferred<RemoteDeviceHostPresence>()
        var newRemovedCancelled = false
        h.service.listDevicesHandler = { catalogDirGate.await() }
        h.service.hostStatusHandler = { hostId ->
            when (hostId) {
                "host-keep" -> keepCatalogGate.await()
                "host-new" ->
                    try {
                        awaitCancellation()
                    } catch (_: CancellationException) {
                        newRemovedCancelled = true
                        presence(HostState.Online)
                    }
                else -> presence(HostState.Online, "2026-12-18T12:20:00Z")
            }
        }
        runStep { h.model.checkConnection(updated.id) }
        val replaced = ownedDevice(id = "dev-1", hostIds = listOf("host-keep", "host-added"))
        runStep { catalogDirGate.complete(listOf(replaced, nowShared)) }
        assertTrue(newRemovedCancelled)
        assertNull(h.ui.presenceByHostId["host-new"])
        assertEquals(listOf("host-keep", "host-new", "host-added"), h.service.hostCalls)

        runStep { keepCatalogGate.complete(presence(HostState.Online)) }
        assertEquals(HostState.Online, h.ui.presenceByHostId["host-keep"]?.state)
        assertEquals(listOf("host-keep", "host-new", "host-added"), h.service.hostCalls)
    }

    @Test
    fun checkConnectionHandlesOverlapsInvalidationsAndForegroundCancel() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.service.hostStatusHandler = { presence(HostState.Offline) }
        runStep { h.model.setOpen(open = true, catalogOpen = false) }
        runStep { h.model.select(device.id) }

        // Pre-existing in-flight directory read + checkConnection: neither the stale first read
        // nor the trailing check read re-probes the checked host, while a later resync probes
        // fresh.
        val staleReadGate = CompletableDeferred<List<RemoteDeviceItem>>()
        val trailingCheckGate = CompletableDeferred<List<RemoteDeviceItem>>()
        var overlapReads = 0
        h.service.listDevicesHandler = {
            if (++overlapReads == 1) staleReadGate.await() else trailingCheckGate.await()
        }
        runStep { h.model.onExternalChange() }

        h.service.hostCalls.clear()
        val overlapHostGate = CompletableDeferred<RemoteDeviceHostPresence>()
        var overlapCancelled = false
        h.service.hostStatusHandler = {
            try {
                overlapHostGate.await()
            } catch (error: CancellationException) {
                overlapCancelled = true
                throw error
            }
        }
        runStep { h.model.checkConnection(device.id) }
        assertEquals(listOf("host-1"), h.service.hostCalls)

        runStep { staleReadGate.complete(listOf(device)) }
        assertFalse(overlapCancelled)
        assertEquals(listOf("host-1"), h.service.hostCalls)
        assertTrue(h.ui.directoryRefreshing)

        runStep { trailingCheckGate.complete(listOf(device)) }
        assertFalse(overlapCancelled)
        assertEquals(listOf("host-1"), h.service.hostCalls)
        assertFalse(h.ui.directoryRefreshing)

        runStep { overlapHostGate.complete(presence(HostState.Online)) }
        assertEquals(HostState.Online, h.ui.presenceFor(device)?.state)

        h.service.listDevicesHandler = { listOf(device) }
        h.service.hostStatusHandler = { presence(HostState.Offline) }
        h.service.hostCalls.clear()
        runStep { h.invalidations.emit(RemoteDeviceRealtimeInvalidation(resync = true)) }
        assertEquals(listOf("host-1"), h.service.hostCalls)

        // Failed check directory read with a queued trailing resync clears checkedHosts when the
        // resync iteration starts, so the trailing resync still probes fresh.
        val failedCheckDirGate = CompletableDeferred<List<RemoteDeviceItem>>()
        val resyncDirGate = CompletableDeferred<List<RemoteDeviceItem>>()
        var failedResyncReads = 0
        h.service.listDevicesHandler = {
            if (++failedResyncReads == 1) failedCheckDirGate.await() else resyncDirGate.await()
        }
        h.service.hostStatusHandler = { presence(HostState.Offline) }
        h.service.hostCalls.clear()
        runStep { h.model.checkConnection(device.id) }
        assertEquals(listOf("host-1"), h.service.hostCalls)

        runStep { h.invalidations.emit(RemoteDeviceRealtimeInvalidation(resync = true)) }
        h.service.hostStatusHandler = { presence(HostState.Online, "2026-12-18T12:22:00Z") }
        val badRequest = httpError(400, message = "Bad request")
        runStep { failedCheckDirGate.completeExceptionally(badRequest) }
        assertTrue(h.ui.directoryRefreshing)
        runStep { resyncDirGate.complete(listOf(device)) }
        assertEquals(listOf("host-1", "host-1"), h.service.hostCalls)
        assertEquals(HostState.Online, h.ui.presenceFor(device)?.state)

        // Independent remoteDevices invalidation during a check triggers fresh probes.
        val checkDirGate = CompletableDeferred<List<RemoteDeviceItem>>()
        val invalidationDirGate = CompletableDeferred<List<RemoteDeviceItem>>()
        var invalidationReads = 0
        h.service.listDevicesHandler = {
            if (++invalidationReads == 1) checkDirGate.await() else invalidationDirGate.await()
        }
        h.service.hostStatusHandler = { presence(HostState.Offline) }
        h.service.hostCalls.clear()
        runStep { h.model.checkConnection(device.id) }
        assertEquals(listOf("host-1"), h.service.hostCalls)

        invalidateDevices(h)
        h.service.hostStatusHandler = { presence(HostState.Online) }
        runStep { checkDirGate.complete(listOf(device)) }
        runStep { invalidationDirGate.complete(listOf(device)) }
        assertEquals(listOf("host-1", "host-1", "host-1"), h.service.hostCalls)
        assertEquals(HostState.Online, h.ui.presenceFor(device)?.state)

        // Host 403 before directory completes invalidates the check so stale lastSeenAt stays
        // evicted after the in-flight directory response arrives.
        val dir403Gate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { dir403Gate.await() }
        h.service.hostStatusHandler = { throw httpError(403, message = "Forbidden") }
        h.service.hostCalls.clear()
        runStep { h.model.checkConnection(device.id) }
        runStep { dir403Gate.complete(listOf(device)) }
        assertEquals(listOf("host-1", "host-1"), h.service.hostCalls)
        assertNull(h.ui.directoryConfirmedAt)
        val deniedDevice = checkNotNull(h.ui.deviceById(device.id))
        val deniedPresence = checkNotNull(h.ui.presenceFor(deniedDevice))
        assertEquals(HostState.Unavailable, deniedPresence.state)
        assertNull(deniedPresence.lastSeenAt)

        // Backgrounding cancels an in-flight check; returning to foreground probes fresh.
        val fgDirGate = CompletableDeferred<List<RemoteDeviceItem>>()
        val fgHostGate = CompletableDeferred<RemoteDeviceHostPresence>()
        var fgCancelled = false
        h.service.listDevicesHandler = { fgDirGate.await() }
        h.service.hostStatusHandler = {
            try {
                fgHostGate.await()
            } catch (error: CancellationException) {
                fgCancelled = true
                throw error
            }
        }
        h.service.hostCalls.clear()
        runStep { h.model.checkConnection(device.id) }
        assertEquals(listOf("host-1"), h.service.hostCalls)

        runStep { h.model.foregroundChanged(false) }
        assertTrue(fgCancelled)
        assertFalse(h.ui.directoryRefreshing)

        h.service.listDevicesHandler = { listOf(device) }
        h.service.hostStatusHandler = { presence(HostState.Online, "2026-12-18T12:25:00Z") }
        h.service.hostCalls.clear()
        runStep { h.model.foregroundChanged(true) }
        assertEquals(listOf("host-1"), h.service.hostCalls)
        assertEquals(HostState.Online, h.ui.presenceFor(device)?.state)
    }

    private fun TestScope.verifyCheckConnectionSingleProbePerHost(
        h: Harness,
        catalogOpen: Boolean,
    ) {
        val checkedHostIds = listOf("host-a", "host-b", "host-c")
        val checked = ownedDevice(id = "dev-checked", hostIds = checkedHostIds)
        val other = ownedDevice(id = "dev-other", hostIds = listOf("host-other"))
        val shared = sharedDevice()
        val all = listOf(checked, other, shared)
        val expectedCalls = if (catalogOpen) checkedHostIds + "host-other" else checkedHostIds

        h.service.listDevicesHandler = { all }
        h.service.hostStatusHandler = { presence(HostState.Offline) }
        runStep { h.model.setOpen(open = true, catalogOpen = catalogOpen) }
        runStep { h.model.select(checked.id) }
        assertEquals(HostState.Offline, h.ui.presenceFor(checked)?.state)
        assertNull(h.ui.presenceFor(shared))

        // Host finishes before directory: prompt host feedback while directory is in flight,
        // no second probe on directory completion, other catalog hosts stay fresh.
        h.service.hostCalls.clear()
        val listBeforeHostFirst = h.service.listCalls
        val cancelled = mutableListOf<String>()
        val firstDirGate = CompletableDeferred<List<RemoteDeviceItem>>()
        val firstHostGates = checkedHostIds.associateWith {
            CompletableDeferred<RemoteDeviceHostPresence>()
        }
        h.service.listDevicesHandler = { firstDirGate.await() }
        h.service.hostStatusHandler = { hostId ->
            val gate = firstHostGates[hostId]
            if (gate != null) {
                try {
                    gate.await()
                } catch (error: CancellationException) {
                    cancelled += hostId
                    throw error
                }
            } else {
                presence(HostState.Online, "2026-12-18T12:10:00Z")
            }
        }

        runStep { h.model.checkConnection(checked.id) }
        assertEquals(listBeforeHostFirst + 1, h.service.listCalls)
        assertTrue(h.ui.directoryRefreshing)
        assertEquals(checkedHostIds, h.service.hostCalls)

        firstHostGates.getValue("host-a").complete(presence(HostState.Online))
        firstHostGates.getValue("host-b").complete(presence(HostState.Offline))
        runStep { firstHostGates.getValue("host-c").complete(presence(HostState.Offline)) }
        assertTrue(h.ui.directoryRefreshing)
        assertTrue(h.ui.isOnline(checked))

        runStep { firstDirGate.complete(all) }
        assertFalse(h.ui.directoryRefreshing)
        assertTrue(cancelled.isEmpty())
        assertEquals(expectedCalls, h.service.hostCalls)
        if (catalogOpen) assertEquals(HostState.Online, h.ui.presenceFor(other)?.state)
        assertNull(h.ui.presenceFor(shared))

        // Directory finishes before slower hosts (with mixed per-host order) on a second explicit
        // check: in-flight probes are neither cancelled nor duplicated, and their results publish.
        h.service.hostCalls.clear()
        val listBeforeDirFirst = h.service.listCalls
        val secondDirGate = CompletableDeferred<List<RemoteDeviceItem>>()
        val secondHostGates = checkedHostIds.associateWith {
            CompletableDeferred<RemoteDeviceHostPresence>()
        }
        h.service.listDevicesHandler = { secondDirGate.await() }
        h.service.hostStatusHandler = { hostId ->
            val gate = secondHostGates[hostId]
            if (gate != null) {
                try {
                    gate.await()
                } catch (error: CancellationException) {
                    cancelled += hostId
                    throw error
                }
            } else {
                presence(HostState.Offline, "2026-12-18T12:12:00Z")
            }
        }

        runStep { h.model.checkConnection(checked.id) }
        assertEquals(listBeforeDirFirst + 1, h.service.listCalls)
        assertEquals(checkedHostIds, h.service.hostCalls)

        runStep { secondHostGates.getValue("host-a").complete(presence(HostState.Offline)) }
        assertEquals(HostState.Offline, h.ui.presenceFor(checked)?.state)

        runStep { secondDirGate.complete(all) }
        assertFalse(h.ui.directoryRefreshing)
        assertTrue(cancelled.isEmpty())
        assertEquals(expectedCalls, h.service.hostCalls)
        if (catalogOpen) assertEquals(HostState.Offline, h.ui.presenceFor(other)?.state)

        secondHostGates.getValue("host-b").complete(presence(HostState.Online))
        runStep { secondHostGates.getValue("host-c").complete(presence(HostState.Offline)) }
        assertTrue(cancelled.isEmpty())
        assertEquals(expectedCalls, h.service.hostCalls)
        assertEquals(HostState.Online, h.ui.presenceFor(checked)?.state)
        assertNull(h.ui.presenceFor(shared))
    }
}

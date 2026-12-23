package ai.okou.android.remotedevices

import ai.okou.android.api.httpError
import ai.okou.android.state.ComputersDirectoryScope
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDevicePresenceAndQueueTest : RemoteDeviceDirectoryFixture() {
    @Test
    fun ownedDevicesAreProbedWhileSharedWithMeDevicesAreNeverProbed() = runHarness { h ->
        val mine = ownedDevice(id = "dev-mine", hostIds = listOf("host-mine"))
        val shared = sharedDevice(id = "dev-shared")
        openWith(h, mine, shared)

        assertEquals(listOf("host-mine"), h.service.hostCalls)
        assertEquals(RemoteDeviceHostLiveState.Online, h.ui.presenceFor(mine)?.state)
        assertNull(h.ui.presenceFor(shared))

        runStep { h.model.select(shared.id) }
        assertEquals(listOf("host-mine"), h.service.hostCalls)
    }

    @Test
    fun isolatedHost503FailureDegradesSingleHostWithoutFailingDirectory() = runHarness { h ->
        val healthy = ownedDevice(id = "dev-1", hostIds = listOf("host-ok"))
        val broken = ownedDevice(id = "dev-2", hostIds = listOf("host-503"))
        h.service.hostStatusHandler = { hostId ->
            if (hostId == "host-503") throw httpError(503, message = "Host offline")
            presence(RemoteDeviceHostLiveState.Online)
        }
        openWith(h, healthy, broken)

        assertNull(h.ui.directoryFailure)
        assertEquals(RemoteDeviceHostLiveState.Online, h.ui.presenceFor(healthy)?.state)
        val degraded = h.ui.presenceFor(broken)
        assertEquals(RemoteDeviceHostLiveState.Unavailable, degraded?.state)
        assertEquals("2026-12-18T11:00:00Z", degraded?.lastSeenAt)
    }

    @Test
    fun multiConnectionDeviceResolvesOnlineWhenAnyHostOnline() = runHarness { h ->
        val device = ownedDevice(id = "dev-multi", hostIds = listOf("host-a", "host-b"))
        h.service.hostStatusHandler = { hostId ->
            if (hostId == "host-a") presence(RemoteDeviceHostLiveState.Offline)
            else presence(RemoteDeviceHostLiveState.Online, "2026-12-18T12:00:00.500Z")
        }
        openWith(h, device)

        assertTrue(h.ui.isOnline(device))
        assertEquals("2026-12-18T12:00:00.500Z", h.ui.presenceFor(device)?.lastSeenAt)
    }

    @Test
    fun multiConnectionDeviceRequiresAllHostsOfflineBeforeReportingOffline() {
        val device = ownedDevice(id = "dev-multi", hostIds = listOf("host-a", "host-b"))
        val offline = presence(RemoteDeviceHostLiveState.Offline, null)
        val unavailable = presence(RemoteDeviceHostLiveState.Unavailable, null)

        val partiallyProbed =
            RemoteDeviceDirectoryUiState(presenceByHostId = mapOf("host-a" to offline))
        assertEquals(
            RemoteDeviceHostLiveState.Checking,
            partiallyProbed.presenceFor(device)?.state,
        )

        val mixedUnavailable =
            RemoteDeviceDirectoryUiState(
                presenceByHostId = mapOf("host-a" to offline, "host-b" to unavailable),
            )
        assertEquals(
            RemoteDeviceHostLiveState.Unavailable,
            mixedUnavailable.presenceFor(device)?.state,
        )

        val allOffline =
            RemoteDeviceDirectoryUiState(
                presenceByHostId = mapOf("host-a" to offline, "host-b" to offline),
            )
        assertEquals(
            RemoteDeviceHostLiveState.Offline,
            allOffline.presenceFor(device)?.state,
        )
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
            ownedDevice(id = "dev-1", displayName = "Mac Studio", hostIds = listOf("h-1"))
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
        val state = RemoteDeviceDirectoryUiState(devices = listOf(mine, shared))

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
        val first = ownedDevice(id = "dev-1", hostIds = listOf("host-1"))
        val other = ownedDevice(id = "dev-2", hostIds = listOf("host-2"))
        val firstProbeGate = CompletableDeferred<RemoteDeviceHostPresence>()
        h.service.hostStatusHandler = { hostId ->
            if (hostId == "host-1") firstProbeGate.await()
            else presence(RemoteDeviceHostLiveState.Online)
        }
        openWith(h, first, other)
        assertEquals(RemoteDeviceHostLiveState.Checking, h.ui.presenceByHostId["host-1"]?.state)

        // Closing cancels the in-flight probe and must not leave an orphaned Checking entry.
        runStep { h.model.setOpen(open = false) }
        assertNull(h.ui.presenceByHostId["host-1"])

        // Reopen into All search (fresh cache, catalog closed) -> select dev-1 -> probes host-1.
        h.service.hostCalls.clear()
        h.service.hostStatusHandler = {
            presence(RemoteDeviceHostLiveState.Offline, "2026-12-18T12:01:00Z")
        }
        runStep { h.model.setOpen(open = true, catalogOpen = false) }
        assertTrue(h.service.hostCalls.isEmpty())

        runStep { h.model.select(first.id) }
        assertEquals(listOf("host-1"), h.service.hostCalls)
        assertEquals(RemoteDeviceHostLiveState.Offline, h.ui.presenceFor(first)?.state)

        // Foreground return while viewing dev-1 from All search probes only dev-1, not dev-2.
        h.service.hostCalls.clear()
        h.service.hostStatusHandler = {
            presence(RemoteDeviceHostLiveState.Online, "2026-12-18T12:02:00Z")
        }
        h.model.foregroundChanged(false)
        runStep { h.model.foregroundChanged(true) }
        assertEquals(listOf("host-1"), h.service.hostCalls)
        assertEquals(RemoteDeviceHostLiveState.Online, h.ui.presenceFor(first)?.state)

        // Leaving and reopening via All search must re-probe stale cached presence on select.
        h.model.select(null)
        h.model.setOpen(open = false)
        h.service.hostCalls.clear()
        h.service.hostStatusHandler = {
            presence(RemoteDeviceHostLiveState.Offline, "2026-12-18T12:03:00Z")
        }
        runStep { h.model.setOpen(open = true, catalogOpen = false) }
        runStep { h.model.select(first.id) }
        assertEquals(listOf("host-1"), h.service.hostCalls)
        assertEquals(RemoteDeviceHostLiveState.Offline, h.ui.presenceFor(first)?.state)
    }

    @Test
    fun unavailableDirectoryRefreshCancelsProbesAndClearsPresenceAndUpdatingState() =
        runHarness { h ->
            val device =
                ownedDevice(
                    id = "dev-1",
                    hostIds = listOf("host-1"),
                    software =
                        RemoteDeviceSoftwareInfo(
                            product = RemoteDeviceSoftwareProduct.DESKTOP,
                            version = "1.0.0",
                            supportsRemoteUpdate = true,
                        ),
                )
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
            loadMembers(h)
            assertTrue(h.ui.orgMembers?.isNotEmpty() == true)
            runStep { h.model.requestRemoteUpdate(device.id) }
            assertEquals(
                RemoteDeviceHostLiveState.Checking,
                h.ui.presenceByHostId["host-1"]?.state,
            )
            assertTrue(h.ui.isUpdating(device))

            invalidateDevices(h)
            runStep { pendingProbe.complete(presence(RemoteDeviceHostLiveState.Online)) }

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
        val ltr =
            layoutCloudConcurrencySegments(
                totalWidth = 100f,
                gapPx = 2f,
                counts = listOf(1, 1, 2),
                rtl = false,
            )
        assertEquals(3, ltr.size)
        assertEquals(0f, ltr[0].left, 0.01f)
        assertEquals(24f, ltr[0].width, 0.01f)
        assertEquals(26f, ltr[1].left, 0.01f)
        assertEquals(24f, ltr[1].width, 0.01f)
        assertEquals(52f, ltr[2].left, 0.01f)
        assertEquals(48f, ltr[2].width, 0.01f)

        val rtl =
            layoutCloudConcurrencySegments(
                totalWidth = 100f,
                gapPx = 2f,
                counts = listOf(1, 1, 2),
                rtl = true,
            )
        assertEquals(3, rtl.size)
        assertEquals(76f, rtl[0].left, 0.01f)
        assertEquals(24f, rtl[0].width, 0.01f)
        assertEquals(50f, rtl[1].left, 0.01f)
        assertEquals(24f, rtl[1].width, 0.01f)
        assertEquals(0f, rtl[2].left, 0.01f)
        assertEquals(48f, rtl[2].width, 0.01f)

        assertTrue(
            layoutCloudConcurrencySegments(0f, 2f, listOf(1), rtl = true).isEmpty(),
        )
    }

    @Test
    fun hostPresence403EvictsStaleLastSeenAtAndInvalidatesDirectorySnapshot() = runHarness { h ->
        val healthy = ownedDevice(id = "dev-ok", hostIds = listOf("host-ok"))
        val denied = ownedDevice(id = "dev-403", hostIds = listOf("host-403"))
        h.service.hostStatusHandler = { hostId ->
            if (hostId == "host-403") throw httpError(403, message = "Forbidden")
            presence(RemoteDeviceHostLiveState.Online)
        }
        openWith(h, healthy, denied)

        val state = h.ui
        assertNull(state.directoryConfirmedAt)
        assertEquals(RemoteDeviceHostLiveState.Online, state.presenceFor(healthy)?.state)
        val deniedDevice = checkNotNull(state.deviceById("dev-403"))
        val deniedPresence = checkNotNull(state.presenceFor(deniedDevice))
        assertEquals(RemoteDeviceHostLiveState.Unavailable, deniedPresence.state)
        assertNull(deniedPresence.lastSeenAt)
        assertNull(state.presenceByHostId["host-403"]?.lastSeenAt)
    }
}

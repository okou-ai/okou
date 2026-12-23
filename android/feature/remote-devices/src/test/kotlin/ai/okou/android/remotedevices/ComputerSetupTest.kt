package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.feature.remotedevices.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComputerSetupTest : RemoteDeviceDirectoryFixture() {
    @Test
    fun setupRequiresTheWorkspaceSwitchAndEndsWhenItIsRevoked() = runHarness { h ->
        h.model.setOpen(true)
        runCurrent()
        h.model.openComputerSetup()
        assertNull(h.model.uiState.value.setup)
        h.model.refreshSessionSwitches()
        h.model.openComputerSetup()
        runCurrent()
        assertTrue(h.model.uiState.value.setup != null)
        h.switches.markDisabled("computers")
        runCurrent()
        assertNull(h.model.uiState.value.setup)
        h.model.openComputerSetup()
        assertNull(h.model.uiState.value.setup)
    }

    @Test
    fun setupWaitsForLiveDirectoryAndMatchesEveryOwnedConnectionAcrossRefreshes() =
        runHarness { h ->
            h.model.refreshSessionSwitches()
            val existing = ownedDevice(hostIds = listOf("first", "second"))
            val empty = ownedDevice(id = "unlinked", hostIds = emptyList())
            val other = ownedDevice(id = "linux", hostIds = listOf("node"))
            h.service.listDevicesHandler = { listOf(empty) }
            h.model.setOpen(true)
            runCurrent()
            h.model.setOpen(false)

            val baseline = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = { baseline.await() }
            h.model.setOpen(true)
            h.model.openComputerSetup()
            runCurrent()
            val state = h.model.uiState
            assertTrue(state.value.directoryRefreshing)
            assertNull(state.value.setup?.initialHostIds)
            baseline.complete(listOf(existing, empty))
            runCurrent()
            assertEquals(1, state.value.linkedComputerCount)
            assertTrue(state.value.newComputers.isEmpty())

            val reordered = existing.copy(connections = existing.connections.reversed())
            h.service.listDevicesHandler = { listOf(sharedDevice(), reordered, empty) }
            h.model.checkComputerConnection()
            runCurrent()
            assertTrue(state.value.setup?.checked == true)
            assertTrue(state.value.newComputers.isEmpty())

            h.model.selectSetupSystem(linux = true)
            val expanded = ownedDevice(hostIds = listOf("first", "second", "third", "fourth"))
            h.service.listDevicesHandler = { listOf(expanded, other, sharedDevice(), empty) }
            h.invalidations.emit(RemoteDeviceRealtimeInvalidation(remoteDevices = true))
            runCurrent()
            assertEquals(listOf(expanded, other), state.value.newComputers)
            assertEquals(2, state.value.linkedComputerCount)
            assertFalse("host-shared" in h.service.hostCalls)

            h.model.foregroundChanged(false)
            h.service.listDevicesHandler = { listOf(existing, other) }
            h.model.foregroundChanged(true)
            runCurrent()
            assertTrue(state.value.setup?.linux == true)
            assertEquals(listOf(other), state.value.newComputers)

            h.model.dismissComputerSetup()
            h.model.openComputerSetup()
            runCurrent()
            assertTrue(state.value.newComputers.isEmpty())
            assertTrue(state.value.setup?.linux == false)
        }

    @Test
    fun failedBaselineAndCheckCanRetryWithoutLosingTheVisitAndDeniedAccessClearsIt() =
        runHarness { h ->
            h.model.refreshSessionSwitches()
            val existing = ownedDevice()
            val added = ownedDevice(id = "new", hostIds = listOf("new-host"))
            h.service.listDevicesHandler = { listOf(existing) }
            h.model.setOpen(true)
            runCurrent()
            val failure = ApiFailure.Http(400, null, "Read failed", null)
            h.service.listDevicesHandler = { throw failure }
            h.model.openComputerSetup()
            runCurrent()
            val state = h.model.uiState
            assertEquals(RemoteDeviceReadFailure.Transient, state.value.directoryFailure)
            assertNull(state.value.setup?.initialHostIds)
            h.service.listDevicesHandler = { listOf(existing) }
            h.model.checkComputerConnection()
            runCurrent()
            assertFalse(requireNotNull(state.value.setup).checked)
            assertNull(state.value.directoryFailure)

            h.service.listDevicesHandler = { throw failure }
            h.model.checkComputerConnection()
            runCurrent()
            assertEquals(RemoteDeviceReadFailure.Transient, state.value.directoryFailure)
            assertEquals(listOf(existing), state.value.devices)
            h.service.listDevicesHandler = { listOf(existing, added) }
            h.model.checkComputerConnection()
            runCurrent()
            assertEquals(listOf(added), state.value.newComputers)
            assertNull(state.value.directoryFailure)

            h.service.listDevicesHandler = { throw ApiFailure.Http(403, null, "Forbidden", null) }
            h.model.checkComputerConnection()
            runCurrent()
            assertNull(state.value.setup)
            assertNull(state.value.devices)
            assertTrue(state.value.newComputers.isEmpty())
        }

    @Test
    fun leavingCatalogDuringCheckRetiresSetupEvenIfDetailKeepsDirectoryOpen() = runHarness { h ->
        h.model.refreshSessionSwitches()
        h.model.setOpen(true)
        h.model.openComputerSetup()
        runCurrent()
        val check = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { check.await() }
        h.model.checkComputerConnection()
        runCurrent()
        assertTrue(h.model.uiState.value.directoryRefreshing)
        h.model.setOpen(open = true, catalogOpen = false)
        check.complete(listOf(ownedDevice()))
        runCurrent()
        assertNull(h.model.uiState.value.setup)
        assertTrue(h.model.uiState.value.newComputers.isEmpty())
        assertEquals(listOf(ownedDevice()), h.model.uiState.value.devices)
    }

    @Test
    fun openSetupAndRepeatedChecksJoinPendingDirectoryReadBeforeDispatch() = runHarness { h ->
        h.model.refreshSessionSwitches()
        val existing = ownedDevice(hostIds = listOf("host-1"))
        val firstGate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { firstGate.await() }

        // Calling openComputerSetup() right after setOpen(true) before coroutine dispatch must
        // join the pending directory read rather than queueing a duplicate listDevices() call.
        h.model.setOpen(true)
        h.model.openComputerSetup()
        runCurrent()
        assertEquals(1, h.service.listCalls)
        assertTrue(h.model.uiState.value.directoryRefreshing)
        assertNull(h.model.uiState.value.setup?.initialHostIds)

        firstGate.complete(listOf(existing))
        runCurrent()
        assertEquals(1, h.service.listCalls)
        assertEquals(setOf("host-1"), h.model.uiState.value.setup?.initialHostIds)

        // Repeated checkComputerConnection() taps before coroutine dispatch must be gated by
        // directoryRead.running and join without queueing a trailing rerun.
        val secondGate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { secondGate.await() }
        h.model.checkComputerConnection()
        h.model.checkComputerConnection()
        runCurrent()
        assertEquals(2, h.service.listCalls)
        assertTrue(h.model.uiState.value.setup?.checked == true)

        secondGate.complete(listOf(existing))
        runCurrent()
        assertEquals(2, h.service.listCalls)
    }

    @Test
    fun computerPictureShowsWhatTheComputerIsAsOnIos() {
        fun software(product: RemoteDeviceSoftwareProduct) =
            RemoteDeviceSoftwareInfo(product, "1.2.0", supportsRemoteUpdate = false)
        val desktop = software(RemoteDeviceSoftwareProduct.DESKTOP)
        assertEquals(R.drawable.computer_mac, ownedDevice(software = desktop).picture())
        assertEquals(
            R.drawable.computer_mini,
            ownedDevice(displayName = "Office Mac Mini", software = desktop).picture(),
        )
        assertEquals(
            R.drawable.computer_server,
            ownedDevice(software = software(RemoteDeviceSoftwareProduct.NODE)).picture(),
        )
        assertEquals(R.drawable.computer_display, ownedDevice(software = null).picture())
        assertEquals(R.drawable.computer_display, sharedDevice().picture())
    }
}

package ai.okou.android.remotedevices

import ai.okou.android.api.httpError
import ai.okou.android.feature.remotedevices.R
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComputerSetupTest : RemoteDeviceDirectoryFixture() {
    private fun TestScope.checkComputerConnection(h: Harness) = runStep {
        h.model.checkComputerConnection()
    }

    @Test
    fun losingWorkspaceAccessPreventsCheckingAndReopeningSetup() = runHarness { h ->
        h.model.setOpen(true)
        openComputerSetup(h)
        val state = h.model.uiState
        assertEquals(emptySet<String>(), state.value.setup?.initialHostIds)
        h.authorized = false
        h.model.checkComputerConnection()
        assertFalse(state.value.setup?.checked == true)
        h.model.dismissComputerSetup()
        h.model.openComputerSetup()
        assertNull(state.value.setup)
    }

    @Test
    fun setupWaitsForLiveDirectoryAndMatchesEveryOwnedConnectionAcrossRefreshes() =
        runHarness { h ->
            val existing = ownedDevice(hostIds = listOf("first", "second"))
            val empty = ownedDevice(id = "unlinked", hostIds = emptyList())
            val other = ownedDevice(id = "linux", hostIds = listOf("node"))
            h.service.listDevicesHandler = { listOf(empty) }
            runStep { h.model.setOpen(true) }
            h.model.setOpen(false)
            val baseline = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = { baseline.await() }
            h.model.setOpen(true)
            openComputerSetup(h)
            val state = h.model.uiState
            assertTrue(state.value.directoryRefreshing)
            assertNull(state.value.setup?.initialHostIds)
            runStep { baseline.complete(listOf(existing, empty)) }
            assertEquals(1, state.value.linkedComputerCount)
            assertTrue(state.value.newComputers.isEmpty())
            val reordered = existing.copy(connections = existing.connections.reversed())
            h.service.listDevicesHandler = { listOf(sharedDevice(), reordered, empty) }
            checkComputerConnection(h)
            assertTrue(state.value.setup?.checked == true)
            assertTrue(state.value.newComputers.isEmpty())
            h.model.selectSetupSystem(linux = true)
            val expanded = ownedDevice(hostIds = listOf("first", "second", "third", "fourth"))
            h.service.listDevicesHandler = { listOf(expanded, other, sharedDevice(), empty) }
            invalidateDevices(h)
            assertEquals(listOf(expanded, other), state.value.newComputers)
            assertEquals(2, state.value.linkedComputerCount)
            assertFalse("host-shared" in h.service.hostCalls)
            h.model.foregroundChanged(false)
            h.service.listDevicesHandler = { listOf(existing, other) }
            runStep { h.model.foregroundChanged(true) }
            assertTrue(state.value.setup?.linux == true)
            assertEquals(listOf(other), state.value.newComputers)
            h.model.dismissComputerSetup()
            openComputerSetup(h)
            assertTrue(state.value.newComputers.isEmpty())
            assertTrue(state.value.setup?.linux == false)
        }

    @Test
    fun failedBaselineAndCheckCanRetryWithoutLosingTheVisitAndDeniedAccessClearsIt() =
        runHarness { h ->
            val existing = ownedDevice()
            val added = ownedDevice(id = "new", hostIds = listOf("new-host"))
            h.service.listDevicesHandler = { listOf(existing) }
            runStep { h.model.setOpen(true) }
            val failure = httpError(400, message = "Read failed")
            h.service.listDevicesHandler = { throw failure }
            openComputerSetup(h)
            val state = h.model.uiState
            assertEquals(RemoteDeviceReadFailure.Transient, state.value.directoryFailure)
            assertNull(state.value.setup?.initialHostIds)
            h.service.listDevicesHandler = { listOf(existing) }
            checkComputerConnection(h)
            assertFalse(requireNotNull(state.value.setup).checked)
            assertNull(state.value.directoryFailure)
            h.service.listDevicesHandler = { throw failure }
            checkComputerConnection(h)
            assertEquals(RemoteDeviceReadFailure.Transient, state.value.directoryFailure)
            assertEquals(listOf(existing), state.value.devices)
            h.service.listDevicesHandler = { listOf(existing, added) }
            checkComputerConnection(h)
            assertEquals(listOf(added), state.value.newComputers)
            assertNull(state.value.directoryFailure)
            h.service.listDevicesHandler = { throw httpError(403, message = "Forbidden") }
            checkComputerConnection(h)
            assertNull(state.value.setup)
            assertNull(state.value.devices)
            assertTrue(state.value.newComputers.isEmpty())
        }

    @Test
    fun leavingCatalogDuringCheckRetiresSetupEvenIfDetailKeepsDirectoryOpen() = runHarness { h ->
        h.model.setOpen(true)
        openComputerSetup(h)
        val check = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { check.await() }
        checkComputerConnection(h)
        assertTrue(h.ui.directoryRefreshing)
        h.model.setOpen(open = true, catalogOpen = false)
        check.complete(listOf(ownedDevice()))
        runCurrent()
        assertNull(h.ui.setup)
        assertTrue(h.ui.newComputers.isEmpty())
        assertEquals(listOf(ownedDevice()), h.ui.devices)
    }

    @Test
    fun openSetupAndRepeatedChecksJoinPendingDirectoryReadBeforeDispatch() = runHarness { h ->
        val existing = ownedDevice()
        val firstGate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { firstGate.await() }
        // Calling openComputerSetup() right after setOpen(true) before coroutine dispatch must
        // join the pending directory read rather than queueing a duplicate listDevices() call.
        h.model.setOpen(true)
        openComputerSetup(h)
        assertEquals(1, h.service.listCalls)
        assertTrue(h.ui.directoryRefreshing)
        assertNull(h.ui.setup?.initialHostIds)
        runStep { firstGate.complete(listOf(existing)) }
        assertEquals(1, h.service.listCalls)
        assertEquals(setOf("host-1"), h.ui.setup?.initialHostIds)
        // Repeated checkComputerConnection() taps before coroutine dispatch must be gated by
        // directoryRead.running and join without queueing a trailing rerun.
        val secondGate = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { secondGate.await() }
        h.model.checkComputerConnection()
        checkComputerConnection(h)
        assertEquals(2, h.service.listCalls)
        assertTrue(h.ui.setup?.checked == true)
        runStep { secondGate.complete(listOf(existing)) }
        assertEquals(2, h.service.listCalls)
    }

    @Test
    fun computerPictureShowsWhatTheComputerIsAsOnIos() {
        fun software(product: RemoteDeviceSoftwareProduct) =
            RemoteDeviceSoftwareInfo(product, "1.2.0", supportsRemoteUpdate = false)
        val desktop = software(RemoteDeviceSoftwareProduct.DESKTOP)
        assertEquals(R.drawable.okou_computer_mac, ownedDevice(software = desktop).picture())
        val actual = ownedDevice(displayName = "Office Mac Mini", software = desktop).picture()
        assertEquals(R.drawable.okou_computer_mini, actual)
        assertEquals(
            R.drawable.okou_computer_server,
            ownedDevice(software = software(RemoteDeviceSoftwareProduct.NODE)).picture(),
        )
        assertEquals(
            R.drawable.okou_computer_phone,
            ownedDevice(software = null).copy(isAndroidHost = true).picture(),
        )
        assertEquals(
            R.drawable.okou_computer_phone,
            sharedDevice().copy(isAndroidHost = true).picture(),
        )
        assertEquals(R.drawable.okou_computer_display, ownedDevice(software = null).picture())
        assertEquals(R.drawable.okou_computer_display, sharedDevice().picture())
    }
}

package ai.okou.android.remotedevices

import ai.okou.android.api.httpError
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
}

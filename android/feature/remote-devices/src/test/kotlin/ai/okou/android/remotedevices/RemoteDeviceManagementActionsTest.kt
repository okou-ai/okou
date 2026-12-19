package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import java.io.IOException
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
internal class RemoteDeviceManagementActionsTest : RemoteDeviceDirectoryFixture() {
    @Test
    fun renameDeviceTrimsValidatesUpdatesOptimisticallyAndRefreshes() = runHarness { h ->
        val device = ownedDevice(displayName = "Old Mac")
        h.service.listDevicesHandler = { listOf(device) }
        h.service.renameHandler = { _, name ->
            h.service.listDevicesHandler = { listOf(device.copy(displayName = name)) }
            name
        }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        var blankResult = true
        h.model.renameDevice(device.id, "   ") { blankResult = it }
        var tooLongResult = true
        h.model.renameDevice(device.id, "a".repeat(RemoteDeviceNameMaxLength + 1)) {
            tooLongResult = it
        }
        assertFalse(blankResult)
        assertFalse(tooLongResult)
        assertTrue(h.service.renameCalls.isEmpty())

        var okResult = false
        h.model.renameDevice(device.id, "  Studio Pro  ") { okResult = it }
        runCurrent()

        assertTrue(okResult)
        assertEquals(listOf(device.id to "Studio Pro"), h.service.renameCalls)
        assertEquals("Studio Pro", h.model.uiState.value.deviceById(device.id)?.displayName)
        assertEquals(1, h.mutations)
    }

    @Test
    fun renameDeviceRejectsSharedDevicesAndSurfacesFailure() = runHarness { h ->
        val mine = ownedDevice(id = "dev-mine")
        val shared = sharedDevice(id = "dev-shared")
        h.service.listDevicesHandler = { listOf(mine, shared) }
        h.service.renameHandler = { _, _ -> throw ApiFailure.Http(500, null, "boom", null) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        var sharedResult = true
        h.model.renameDevice(shared.id, "New Name") { sharedResult = it }
        assertFalse(sharedResult)
        assertTrue(h.service.renameCalls.isEmpty())

        var mineResult = true
        h.model.renameDevice(mine.id, "Renamed") { mineResult = it }
        runCurrent()
        assertFalse(mineResult)
        assertEquals(
            listOf(RemoteDeviceDetailFeedback(mine.id, RemoteDeviceFeedbackKind.RenameFailed)),
            h.model.uiState.value.detailFeedback.map { it.value },
        )
    }

    @Test
    fun deleteDeviceRemovesItemClearsPresenceAndCancelsStaleInFlightRefresh() = runHarness { h ->
        val device = ownedDevice(id = "dev-1", hostIds = listOf("host-1"))
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertTrue(h.model.uiState.value.presenceByHostId.containsKey("host-1"))

        val staleRead = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { staleRead.await() }
        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(remoteDevices = true))
        runCurrent()
        assertTrue(h.model.uiState.value.directoryRefreshing)

        var deleted = false
        h.model.deleteDevice(device.id) { deleted = it }
        runCurrent()

        // Complete the stale pre-delete read after deletion finishes; it must not resurrect dev-1.
        staleRead.complete(listOf(device))
        runCurrent()

        assertTrue(deleted)
        assertEquals(listOf("dev-1"), h.service.deleteCalls)
        assertNull(h.model.uiState.value.deviceById("dev-1"))
        assertFalse(h.model.uiState.value.directoryRefreshing)
        assertFalse(h.model.uiState.value.presenceByHostId.containsKey("host-1"))
        assertEquals(1, h.mutations)
    }

    @Test
    fun deleteDeviceHandles409RevocationPendingWithoutRemovingDevice() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.service.deleteHandler = {
            throw ApiFailure.Http(409, "REVOCATION_PENDING", "Revocation pending", null)
        }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        var deleted = true
        h.model.deleteDevice(device.id) { deleted = it }
        runCurrent()

        assertFalse(deleted)
        assertEquals(device, h.model.uiState.value.deviceById(device.id))
        assertEquals(
            listOf(
                RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.RevocationPending),
            ),
            h.model.uiState.value.detailFeedback.map { it.value },
        )
    }

    @Test
    fun requestRemoteUpdateLocksUntilDeviceReregistersOnNewVersion() = runHarness { h ->
        val v1 =
            ownedDevice(
                software =
                    RemoteDeviceSoftwareInfo(
                        RemoteDeviceSoftwareProduct.DESKTOP,
                        version = "1.2.0",
                        supportsRemoteUpdate = true,
                    ),
            )
        h.service.listDevicesHandler = { listOf(v1) }
        h.service.releasesHandler = { RemoteDeviceReleasesInfo(desktop = "1.3.0") }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        assertTrue(h.model.uiState.value.hasAvailableUpdate(v1))
        assertFalse(h.model.uiState.value.isUpdating(v1))

        h.model.requestRemoteUpdate(v1.id)
        runCurrent()
        assertEquals(listOf(v1.id to "1.2.0"), h.service.updateCalls)
        assertTrue(h.model.uiState.value.isUpdating(v1))

        // Device re-registers on 1.3.0 -> lock clears automatically
        val v2 = v1.copy(software = v1.software?.copy(version = "1.3.0"))
        h.service.listDevicesHandler = { listOf(v2) }
        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(remoteDevices = true))
        runCurrent()
        assertFalse(h.model.uiState.value.isUpdating(v2))
        assertFalse(h.model.uiState.value.hasAvailableUpdate(v2))
    }

    @Test
    fun requestRemoteUpdateMaps409OfflineAnd503UnconfirmedErrors() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        h.service.updateHandler = { _, _ -> throw ApiFailure.Http(409, null, "Offline", null) }
        h.model.requestRemoteUpdate(device.id)
        runCurrent()
        assertEquals(2, h.service.listCalls)
        val first = h.model.uiState.value.detailFeedback.single()
        assertEquals(
            RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.UpdateOffline),
            first.value,
        )
        h.model.dismissFeedback(first)

        h.service.updateHandler = { _, _ -> throw ApiFailure.Http(503, null, "Unconfirmed", null) }
        h.model.requestRemoteUpdate(device.id)
        runCurrent()
        assertEquals(
            listOf(
                RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.UpdateUnconfirmed),
            ),
            h.model.uiState.value.detailFeedback.map { it.value },
        )
    }

    @Test
    fun loadOrgMembersCachesSuccessAndRecoversAfterFailure() = runHarness { h ->
        val members =
            listOf(
                WorkspaceMemberSummary(
                    userId = "u-1",
                    email = "alice@okou.ai",
                    firstName = "Alice",
                    lastName = "Chen",
                    imageUrl = "",
                    isAdmin = true,
                ),
            )
        h.service.orgMembersHandler = { throw IOException("offline") }
        h.model.loadOrgMembers()
        runCurrent()
        assertTrue(h.model.uiState.value.orgMembersFailed)
        assertNull(h.model.uiState.value.orgMembers)

        h.service.orgMembersHandler = { members }
        h.model.loadOrgMembers()
        runCurrent()
        assertFalse(h.model.uiState.value.orgMembersFailed)
        assertEquals(members, h.model.uiState.value.orgMembers)
        val callsAfterLoad = h.service.orgMemberCalls

        // Cached -> subsequent call without force is a no-op
        h.model.loadOrgMembers()
        runCurrent()
        assertEquals(callsAfterLoad, h.service.orgMemberCalls)

        // Forced reload refreshes cached members and clears cache on access loss
        val refreshed =
            members +
                WorkspaceMemberSummary(
                    userId = "u-2",
                    email = "bob@okou.ai",
                    firstName = "Bob",
                    lastName = "Lin",
                    imageUrl = "",
                    isAdmin = false,
                )
        h.service.orgMembersHandler = { refreshed }
        h.model.loadOrgMembers(force = true)
        runCurrent()
        assertEquals(callsAfterLoad + 1, h.service.orgMemberCalls)
        assertEquals(refreshed, h.model.uiState.value.orgMembers)

        h.service.orgMembersHandler = { throw ApiFailure.Http(403, null, "Forbidden", null) }
        h.model.loadOrgMembers(force = true)
        runCurrent()
        assertNull(h.model.uiState.value.orgMembers)
        assertTrue(h.model.uiState.value.orgMembersFailed)
    }

    @Test
    fun confirmedRenameAfterCloseKeepsFreshSnapshotWithoutBackgroundListRead() = runHarness { h ->
        val device = ownedDevice(displayName = "Old Mac")
        h.service.listDevicesHandler = { listOf(device) }
        val renameGate = CompletableDeferred<String>()
        h.service.renameHandler = { _, _ -> renameGate.await() }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()
        val callsBeforeMutation = h.service.listCalls

        var renamed = false
        h.model.renameDevice(device.id, "New Mac") { renamed = it }
        runCurrent()

        // User leaves Computers while the rename request is still in flight.
        h.model.setOpen(open = false)
        renameGate.complete("New Mac")
        runCurrent()

        assertTrue(renamed)
        assertEquals("New Mac", h.model.uiState.value.deviceById(device.id)?.displayName)
        assertNotNull(h.model.uiState.value.directoryConfirmedAt)
        assertEquals(callsBeforeMutation, h.service.listCalls)
    }

    @Test
    fun detailFeedbackClearsOnSelectionChangeAndDropsStaleOtherDeviceOrClosedFailures() =
        runHarness { h ->
            val devA = ownedDevice(id = "dev-a", displayName = "Mac A")
            val devB = ownedDevice(id = "dev-b", displayName = "Mac B")
            h.service.listDevicesHandler = { listOf(devA, devB) }
            h.model.setOpen(open = true, catalogOpen = true)
            runCurrent()

            // Failure while devA is selected emits feedback for devA, then switching to devB clears
            // it.
            h.model.select(devA.id)
            h.service.updateHandler = { _, _ -> throw ApiFailure.Http(409, null, "Offline", null) }
            h.model.requestRemoteUpdate(devA.id)
            runCurrent()
            assertEquals(
                listOf(RemoteDeviceDetailFeedback(devA.id, RemoteDeviceFeedbackKind.UpdateOffline)),
                h.model.uiState.value.detailFeedback.map { it.value },
            )
            h.model.select(devB.id)
            assertTrue(h.model.uiState.value.detailFeedback.isEmpty())

            // In-flight failure for devA completing after switching selection to devB is dropped.
            val gateB = CompletableDeferred<Unit>()
            h.model.select(devA.id)
            h.service.updateHandler = { _, _ -> gateB.await() }
            h.model.requestRemoteUpdate(devA.id)
            runCurrent()
            h.model.select(devB.id)
            gateB.completeExceptionally(ApiFailure.Http(409, null, "Offline", null))
            runCurrent()
            assertTrue(h.model.uiState.value.detailFeedback.isEmpty())

            // In-flight failure completing after leaving detail to catalog clears when opening a
            // detail screen again.
            val gateCatalog = CompletableDeferred<Unit>()
            h.model.select(devA.id)
            h.service.updateHandler = { _, _ -> gateCatalog.await() }
            h.model.requestRemoteUpdate(devA.id)
            runCurrent()
            h.model.select(null)
            gateCatalog.completeExceptionally(ApiFailure.Http(409, null, "Offline", null))
            runCurrent()
            h.model.select(devB.id)
            assertTrue(h.model.uiState.value.detailFeedback.isEmpty())

            // In-flight failure completing after closing Computers emits no zombie feedback.
            val gateClosed = CompletableDeferred<Unit>()
            h.model.select(devA.id)
            h.service.updateHandler = { _, _ -> gateClosed.await() }
            h.model.requestRemoteUpdate(devA.id)
            runCurrent()
            h.model.setOpen(open = false)
            gateClosed.completeExceptionally(ApiFailure.Http(503, null, "Unconfirmed", null))
            runCurrent()
            assertTrue(h.model.uiState.value.detailFeedback.isEmpty())
        }
}

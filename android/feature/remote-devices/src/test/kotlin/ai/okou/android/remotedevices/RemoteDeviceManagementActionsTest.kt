package ai.okou.android.remotedevices

import ai.okou.android.api.*
import ai.okou.android.remotedevices.RemoteDeviceDetailFeedback as DetailFeedback
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.DeleteFailed
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.RenameFailed
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.RevocationPending
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Cancelled
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Failed
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Succeeded
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceManagementActionsTest : RemoteDeviceDirectoryFixture() {
    @Test
    fun changingComputerOrLosingManagementAccessRetiresTheOpenEditor() = runHarness { h ->
        val first = ownedDevice(id = "first")
        val second = ownedDevice(id = "second")
        openWith(h, first, second)
        h.model.select(first.id)
        val initial = ComputerEditor.Rename(first.id, first.displayName)
        h.model.openEditor(initial)
        assertEquals(initial, h.model.editor)
        h.model.select(second.id)
        assertNull(h.model.editor)
        val current = ComputerEditor.Rename(second.id, second.displayName)
        h.model.openEditor(current)
        h.model.closeEditor(initial)
        assertEquals(current, h.model.editor)
        h.service.listDevicesHandler = { listOf(first, sharedDevice(id = second.id)) }
        runStep { h.model.onExternalChange() }
        assertNull(h.model.editor)
    }

    @Test
    fun renameDeviceRejectsSharedDevicesAndReturnsInlineFailureWithoutPaneFeedback() =
        runHarness { h ->
            val mine = ownedDevice(id = "dev-mine")
            val shared = sharedDevice()
            h.service.renameHandler = { _, _ -> throw httpError(500, message = "boom") }
            openWith(h, mine, shared)

            assertEquals(Cancelled, renameAndRun(h, shared.id, "New Name"))
            assertTrue(h.service.renameCalls.isEmpty())

            assertEquals(Failed(RenameFailed), renameAndRun(h, mine.id, "Renamed"))
            assertTrue(h.ui.detailFeedback.isEmpty())
        }

    @Test
    fun deleteDeviceRemovesItemClearsPresenceAndCancelsStaleInFlightRefresh() = runHarness { h ->
        val device = ownedDevice()
        openWith(h, device)
        assertTrue(h.ui.presenceByHostId.containsKey("host-1"))

        val (staleRead, replacementRead) = startInvalidatedRead(h)

        h.model.select(device.id)
        val deleteResult = deleteAndRun(h)

        // Complete the stale pre-delete read after deletion finishes; it must not resurrect dev-1.
        runStep { staleRead.complete(listOf(device)) }

        assertEquals(Succeeded, deleteResult)
        assertEquals(listOf("dev-1"), h.service.deleteCalls)
        assertNull(h.ui.deviceById("dev-1"))
        assertNull(h.ui.directoryConfirmedAt)
        assertTrue(h.ui.directoryRefreshing)
        assertEquals(3, h.service.listCalls)
        assertFalse(h.ui.presenceByHostId.containsKey("host-1"))
        assertEquals(1, h.mutations)

        runStep { replacementRead.complete(emptyList()) }
        assertNull(h.ui.deviceById("dev-1"))
        assertFalse(h.ui.directoryRefreshing)
        assertNotNull(h.ui.directoryConfirmedAt)
    }

    private suspend fun TestScope.startInvalidatedRead(h: Harness) = run {
        val stale = CompletableDeferred<List<RemoteDeviceItem>>()
        val replacement = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = {
            if (h.service.listCalls == 2) stale.await() else replacement.await()
        }
        invalidateDevices(h)
        assertTrue(h.ui.directoryRefreshing)
        stale to replacement
    }

    @Test
    fun deleteRequiresTheReviewedComputerNameAndCurrentManagementRights() = runHarness { h ->
        val device = ownedDevice()
        openWith(h, device)
        h.model.select(device.id)
        val reviewed = checkNotNull(h.ui.deleteTarget)
        val renamed = device.copy(displayName = "Build Mac")
        h.service.listDevicesHandler = { listOf(renamed) }
        invalidateDevices(h)
        assertEquals(Cancelled, deleteAndRun(h, reviewed))

        val beforeRevocation = checkNotNull(h.ui.deleteTarget)
        h.service.listDevicesHandler = { listOf(renamed.copy(sharedWithMe = true)) }
        invalidateDevices(h)
        assertEquals(Cancelled, deleteAndRun(h, beforeRevocation))

        h.service.listDevicesHandler = { listOf(renamed) }
        invalidateDevices(h)
        assertEquals(Cancelled, deleteAndRun(h, beforeRevocation))
        assertTrue(h.service.deleteCalls.isEmpty())
        val fresh = checkNotNull(h.ui.deleteTarget)
        h.service.listDevicesHandler = { listOf(renamed.copy(connections = emptyList())) }
        invalidateDevices(h)
        assertEquals(Succeeded, deleteAndRun(h, fresh))
        assertEquals(listOf(device.id), h.service.deleteCalls)
    }

    @Test
    fun switchingBetweenSameNamedComputersInvalidatesThePreviousDelete() = runHarness { h ->
        val first = ownedDevice(id = "first", hostIds = emptyList())
        val second = first.copy(id = "second")
        openWith(h, first, second)
        h.model.select(first.id)
        val reviewed = checkNotNull(h.ui.deleteTarget)
        h.model.select(second.id)
        assertEquals(Cancelled, deleteAndRun(h, reviewed))
        assertTrue(h.service.deleteCalls.isEmpty())

        assertDeleteRetryCancelled(h, second) {
            h.model.select(first.id)
            h.model.select(second.id)
        }
    }

    @Test
    fun renameDuringASafeDeleteRetryCancelsTheNextAttempt() = runHarness { h ->
        val device = ownedDevice()
        openWith(h, device)
        h.model.select(device.id)
        assertDeleteRetryCancelled(h, device) {
            h.service.listDevicesHandler = { listOf(device.copy(displayName = "Build Mac")) }
            invalidateDevices(h)
        }
        assertEquals("Build Mac", h.ui.deviceById(device.id)?.displayName)
    }

    @Test
    fun restoringTheComputerNameCannotResumeARateLimitedDelete() = runHarness { h ->
        val device = ownedDevice()
        openWith(h, device)
        h.model.select(device.id)
        val original = checkNotNull(h.ui.deleteTarget)
        assertDeleteRetryCancelled(h, device) {
            h.service.listDevicesHandler = { listOf(device.copy(displayName = "Build Mac")) }
            invalidateDevices(h)
            assertEquals("Build Mac", h.ui.deviceById(device.id)?.displayName)
            h.service.listDevicesHandler = { listOf(device) }
            invalidateDevices(h)
            assertEquals(device.displayName, h.ui.deviceById(device.id)?.displayName)
        }
        h.service.deleteHandler = {}
        assertEquals(Cancelled, deleteAndRun(h, original))
        assertEquals(Succeeded, deleteAndRun(h))
        assertEquals(listOf(device.id, device.id), h.service.deleteCalls)
    }

    @Test
    fun unrelatedUpdatesAllowARetryAndARenameAfterDispatchKeepsTheResult() = runHarness { h ->
        val device = ownedDevice()
        openWith(h, device)
        h.model.select(device.id)
        val response = CompletableDeferred<Unit>()
        h.service.deleteHandler = {
            if (h.service.deleteCalls.size == 1) throw httpError(429, retryAfter = 9)
            response.await()
        }
        var result: RemoteDeviceMutationResult? = null
        runStep { h.model.deleteDevice(checkNotNull(h.ui.deleteTarget)) { result = it } }
        h.service.listDevicesHandler = { listOf(device.copy(connections = emptyList())) }
        invalidateDevices(h)
        assertTrue(device.id in h.ui.pendingDeleteDeviceIds)
        advanceTimeBy(9_000)
        runCurrent()
        assertEquals(listOf(device.id, device.id), h.service.deleteCalls)

        h.service.listDevicesHandler = { listOf(device.copy(displayName = "Build Mac")) }
        invalidateDevices(h)
        assertEquals("Build Mac", h.ui.deviceById(device.id)?.displayName)
        runStep { response.complete(Unit) }
        assertEquals(Succeeded, result)
        assertNull(h.ui.deviceById(device.id))
        assertTrue(h.ui.pendingDeleteDeviceIds.isEmpty())
    }

    private suspend fun TestScope.assertDeleteRetryCancelled(
        h: Harness,
        device: RemoteDeviceItem,
        invalidateReview: suspend () -> Unit,
    ) {
        h.service.deleteHandler = { throw httpError(429, retryAfter = 9) }
        var result: RemoteDeviceMutationResult? = null
        runStep { h.model.deleteDevice(checkNotNull(h.ui.deleteTarget)) { result = it } }
        assertTrue(device.id in h.ui.pendingDeleteDeviceIds)
        invalidateReview()
        runCurrent()
        assertEquals(Cancelled, result)
        assertTrue(h.ui.pendingDeleteDeviceIds.isEmpty())
        advanceTimeBy(9_000)
        runCurrent()
        assertEquals(listOf(device.id), h.service.deleteCalls)
    }

    @Test
    fun deleteDeviceHandles409RevocationPendingInlineWithoutRemovingDevice() = runHarness { h ->
        val device = ownedDevice()
        h.service.deleteHandler = {
            throw httpError(409, "REVOCATION_PENDING", message = "Revocation pending")
        }
        openWith(h, device)

        h.model.select(device.id)
        assertEquals(Failed(RevocationPending), deleteAndRun(h))
        assertEquals(device, h.ui.deviceById(device.id))
        assertTrue(h.ui.detailFeedback.isEmpty())
    }

    @Test
    fun requestRemoteUpdateMaps409OfflineAnd503UnconfirmedErrors() = runHarness { h ->
        val device = ownedDevice()
        openWith(h, device)

        h.service.updateHandler = { _, _ -> throw httpError(409, message = "Offline") }
        runStep { h.model.requestRemoteUpdate(device.id) }
        assertEquals(2, h.service.listCalls)
        val first = h.ui.detailFeedback.single()
        assertEquals(DetailFeedback(device.id, RemoteDeviceFeedbackKind.UpdateOffline), first.value)
        h.model.dismissFeedback(first)

        h.service.updateHandler = { _, _ -> throw httpError(503, message = "Unconfirmed") }
        runStep { h.model.requestRemoteUpdate(device.id) }
        assertEquals(3, h.service.listCalls)
        val expectedValue =
            listOf(DetailFeedback(device.id, RemoteDeviceFeedbackKind.UpdateUnconfirmed))
        assertEquals(expectedValue, h.ui.detailFeedback.map { it.value })
    }

    @Test
    fun sharingReopensWithCachedMembersAndClearsThemOnAccessLoss() = runHarness { h ->
        val device = ownedDevice()
        openWith(h, device)
        val workspaceMemberSummary =
            WorkspaceMemberSummary("u-1", "alice@okou.ai", "Alice", "Chen", "", isAdmin = true)
        val members = listOf(workspaceMemberSummary)
        h.service.orgMembersHandler = { members }
        val first = openSharingPanel(h, device)
        h.model.closeEditor(first)

        val refresh = CompletableDeferred<List<WorkspaceMemberSummary>>()
        h.service.orgMembersHandler = { refresh.await() }
        openSharingPanel(h, device)
        assertTrue(h.ui.orgMembersLoading)
        assertEquals(members, h.ui.orgMembers)

        runStep { refresh.completeExceptionally(httpError(403)) }
        assertNull(h.ui.orgMembers)
        assertNull(h.ui.orgMembersConfirmedAt)
        assertTrue(h.ui.orgMembersFailed)
    }

    @Test
    fun confirmedRenameAfterCloseKeepsFreshSnapshotWithoutBackgroundListRead() = runHarness { h ->
        val device = ownedDevice(displayName = "Old Mac")
        val renameGate = CompletableDeferred<String>()
        h.service.renameHandler = { _, _ -> renameGate.await() }
        openWith(h, device)
        val callsBeforeMutation = h.service.listCalls

        var renameResult: RemoteDeviceMutationResult? = null
        h.model.renameDevice(device.id, "New Mac") { renameResult = it }
        runCurrent()

        // User leaves Computers while the rename request is still in flight.
        h.model.setOpen(open = false)
        runStep { renameGate.complete("New Mac") }

        assertEquals(Succeeded, renameResult)
        assertEquals("New Mac", h.ui.deviceById(device.id)?.displayName)
        assertNotNull(h.ui.directoryConfirmedAt)
        assertEquals(callsBeforeMutation, h.service.listCalls)
    }

    @Test
    fun notFoundManagementMutationsRefreshDirectoryForConvergence() = runHarness { h ->
        val device = ownedDevice()
        openWith(h, device)
        assertEquals(1, h.service.listCalls)

        h.service.renameHandler = { _, _ -> throw httpError(404, message = "Not found") }
        assertEquals(Failed(RenameFailed), renameAndRun(h, device.id, "Missing Mac"))
        assertEquals(2, h.service.listCalls)

        h.model.select(device.id)
        h.service.deleteHandler = { throw httpError(404, message = "Not found") }
        assertEquals(Failed(DeleteFailed), deleteAndRun(h))
        assertEquals(3, h.service.listCalls)

        h.service.updateHandler = { _, _ -> throw httpError(404, message = "Not found") }
        runStep { h.model.requestRemoteUpdate(device.id) }
        assertEquals(4, h.service.listCalls)
    }

    @Test
    fun cancelledManagementMutationReturnsCancelledWithoutEmittingError() = runHarness { h ->
        val device = ownedDevice()
        h.service.renameHandler = { _, _ -> throw CancellationException("reverify cancelled") }
        openWith(h, device)

        assertEquals(Cancelled, renameAndRun(h, device.id, "Cancelled Mac"))
        assertTrue(h.ui.detailFeedback.isEmpty())
    }
}

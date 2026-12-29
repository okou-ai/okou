package ai.okou.android.remotedevices

import ai.okou.android.api.*
import ai.okou.android.remotedevices.RemoteDeviceDetailFeedback as DetailFeedback
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.DeleteFailed
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.RenameFailed
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.RevocationPending
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Cancelled
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Failed
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Succeeded
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Organization
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Private
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.text.TextRange
import kotlin.time.Duration.Companion.minutes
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
    fun renameRequiresTheDisplayedNameInTheSameOpenEditor() = runHarness { h ->
        val device = ownedDevice(displayName = "Alpha")
        openWith(h, device)
        h.model.select(device.id)
        fun edit() =
            ComputerEditor.Rename(device.id, device.displayName).also {
                h.model.openEditor(it)
                it.draft.input.setTextAndPlaceCursorAtEnd("Beta")
            }
        val first = edit()
        val rendered = first.draft.form(device.displayName, true, RemoteDeviceNameMaxLength)
        assertTrue(rendered.canSave)
        val submit = { h.model.saveRename(first, rendered) }

        first.draft.input.setTextAndPlaceCursorAtEnd("Alpha")
        runStep(submit)
        first.draft.input.edit {
            replace(0, length, "Gamma")
            selection = TextRange(1, 3)
        }
        runStep(submit)
        assertEquals("Gamma", first.draft.input.text.toString())
        assertEquals(TextRange(1, 3), first.draft.input.selection)

        first.draft.input.setTextAndPlaceCursorAtEnd("Beta")
        h.model.closeEditor(first)
        val current = edit()
        runStep(submit)
        assertTrue(h.service.renameCalls.isEmpty())
        assertNull(first.result)

        val form = current.draft.form(device.displayName, true, RemoteDeviceNameMaxLength)
        h.service.listDevicesHandler = { listOf(device.copy(displayName = "Beta")) }
        runStep { h.model.onExternalChange() }
        runStep { h.model.saveRename(current, form) }
        assertTrue(h.service.renameCalls.isEmpty())
        assertNull(current.result)

        h.service.listDevicesHandler = { listOf(device) }
        runStep { h.model.onExternalChange() }
        current.draft.input.setTextAndPlaceCursorAtEnd("\uFEFFBeta ")
        runStep {
            h.model.saveRename(current, form)
            h.model.saveRename(current, form)
        }
        assertEquals(listOf(device.id to "Beta"), h.service.renameCalls)
        assertEquals(Succeeded, current.result)
    }

    @Test
    fun renameDeviceTrimsValidatesUpdatesOptimisticallyAndRefreshes() = runHarness { h ->
        val device = ownedDevice(displayName = "Old Mac")
        h.service.renameHandler = { _, name ->
            h.service.listDevicesHandler = { listOf(device.copy(displayName = name)) }
            name
        }
        openWith(h, device)

        val limitName = "a".repeat(119) + "🚀"
        assertEquals(Cancelled, renameAndRun(h, device.id, "   "))
        assertEquals(Cancelled, renameAndRun(h, device.id, "\uFEFF"))
        assertEquals(Cancelled, renameAndRun(h, device.id, "\uFEFFOld Mac\u3000"))
        assertEquals(Cancelled, renameAndRun(h, device.id, limitName + "x"))
        assertTrue(h.service.renameCalls.isEmpty())

        assertEquals(Succeeded, renameAndRun(h, device.id, " \uFEFF$limitName\u00A0 "))
        assertEquals(limitName, h.ui.deviceById(device.id)?.displayName)
        assertEquals(Cancelled, renameAndRun(h, device.id, " $limitName "))
        assertEquals(listOf(device.id to limitName), h.service.renameCalls)
        assertEquals(1, h.mutations)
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

        val deleteResult = deleteAndRun(h, device.id)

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

    @Test
    fun visibleDeleteSupersedingInvalidatedReadCoalescesReplacementWithoutResurrectingDevice() =
        runHarness { h ->
            val owned = ownedDevice(id = "dev-a", displayName = "Mac A")
            val shared = sharedDevice(id = "dev-b", displayName = "Shared B")
            openWith(h, owned, shared)
            h.model.setOpen(open = true, catalogOpen = false)
            h.model.select(owned.id)

            val finishDelete = startDelete(h, owned.id)
            val (invalidatedRead, replacementRead) = startInvalidatedRead(h)
            assertNull(h.ui.directoryConfirmedAt)
            assertEquals(2, h.service.listCalls)

            finishDelete()
            assertEquals(listOf(shared), h.ui.devices)
            assertNull(h.ui.directoryConfirmedAt)
            assertTrue(h.ui.directoryRefreshing)
            assertEquals(3, h.service.listCalls)

            // Releasing the superseded pre-delete read must neither restore A nor end refresh.
            runStep { invalidatedRead.complete(listOf(owned, shared)) }
            assertEquals(listOf(shared), h.ui.devices)
            assertNull(h.ui.directoryConfirmedAt)
            assertTrue(h.ui.directoryRefreshing)

            // Returning from detail to catalog keeps the single coalesced replacement read active.
            h.model.select(null)
            runStep { h.model.setOpen(open = true, catalogOpen = true) }
            assertEquals(3, h.service.listCalls)
            assertTrue(h.ui.directoryRefreshing)

            runStep { replacementRead.complete(emptyList()) }
            assertEquals(emptyList<RemoteDeviceItem>(), h.ui.devices)
            assertNotNull(h.ui.directoryConfirmedAt)
            assertFalse(h.ui.directoryRefreshing)
        }

    private fun TestScope.startDelete(h: Harness, id: String): () -> Unit {
        val gate = CompletableDeferred<Unit>()
        h.service.deleteHandler = { gate.await() }
        var result: RemoteDeviceMutationResult? = null
        runStep { h.model.deleteDevice(id) { result = it } }
        return {
            runStep { gate.complete(Unit) }
            assertEquals(Succeeded, result)
        }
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

    private suspend fun TestScope.invalidateWhileClosed(h: Harness, previousCalls: Int) {
        h.model.setOpen(open = false)
        invalidateDevices(h)
        assertNull(h.ui.directoryConfirmedAt)
        assertEquals(previousCalls, h.service.listCalls)
    }

    private fun TestScope.assertFreshOnReentry(
        h: Harness,
        previousCalls: Int,
        vararg updated: RemoteDeviceItem,
    ) {
        val pending = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { pending.await() }
        runStep { h.model.setOpen(open = true, catalogOpen = true) }
        assertNull(h.ui.devices)
        assertNull(h.ui.directoryConfirmedAt)
        assertTrue(h.ui.directoryRefreshing)
        assertEquals(previousCalls + 1, h.service.listCalls)

        val devices = updated.toList()
        runStep { pending.complete(devices) }
        assertEquals(devices, h.ui.devices)
        assertNotNull(h.ui.directoryConfirmedAt)
        assertFalse(h.ui.directoryRefreshing)
    }

    @Test
    fun resyncOnlyRefreshSurvivesDeleteInBothOrdersWithoutAddingOrdinaryDeleteRead() =
        runHarness { h ->
            val owned = ownedDevice(id = "dev-a", displayName = "Mac A")
            val shared = sharedDevice(id = "dev-b", displayName = "Shared B")
            openWith(h, owned, shared)
            h.model.setOpen(open = true, catalogOpen = false)
            h.model.select(owned.id)

            // Resync-only refresh where delete finishes first: coalesce a post-delete replacement
            // read across the detail-to-catalog transition and ignore the superseded pre-delete
            // response so A is never restored and stale B disappears.
            val deleteGate = CompletableDeferred<Unit>()
            h.service.deleteHandler = { deleteGate.await() }
            var deleteResult: RemoteDeviceMutationResult? = null
            runStep { h.model.deleteDevice(owned.id) { deleteResult = it } }

            val resyncRead = CompletableDeferred<List<RemoteDeviceItem>>()
            val replacementRead = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = {
                if (h.service.listCalls == 2) resyncRead.await() else replacementRead.await()
            }
            runStep { h.invalidations.emit(RemoteDeviceRealtimeInvalidation(resync = true)) }
            assertEquals(2, h.service.listCalls)
            assertTrue(h.ui.directoryRefreshing)
            assertNull(h.ui.directoryConfirmedAt)

            runStep { deleteGate.complete(Unit) }
            assertEquals(Succeeded, deleteResult)
            assertEquals(listOf(shared), h.ui.devices)
            assertNull(h.ui.directoryConfirmedAt)
            assertTrue(h.ui.directoryRefreshing)
            assertEquals(3, h.service.listCalls)

            h.model.select(null)
            runStep { h.model.setOpen(open = true, catalogOpen = true) }
            assertEquals(3, h.service.listCalls)
            assertTrue(h.ui.directoryRefreshing)

            runStep { resyncRead.complete(listOf(owned, shared)) }
            assertEquals(listOf(shared), h.ui.devices)
            assertNull(h.ui.directoryConfirmedAt)
            assertTrue(h.ui.directoryRefreshing)

            runStep { replacementRead.complete(emptyList()) }
            assertEquals(emptyList<RemoteDeviceItem>(), h.ui.devices)
            assertNotNull(h.ui.directoryConfirmedAt)
            assertFalse(h.ui.directoryRefreshing)
            assertEquals(3, h.service.listCalls)

            // Resync-only refresh where list finishes before delete: list clears B and restores
            // freshness, then delete removes A locally without starting an extra read.
            val ownedTwo = ownedDevice(id = "dev-a2", displayName = "Mac A2")
            val sharedTwo = sharedDevice(id = "dev-b2", displayName = "Shared B2")
            h.service.listDevicesHandler = { listOf(ownedTwo, sharedTwo) }
            invalidateDevices(h)
            val callsBeforeListFirst = h.service.listCalls
            h.model.setOpen(open = true, catalogOpen = false)
            h.model.select(ownedTwo.id)

            val listFirstDeleteGate = CompletableDeferred<Unit>()
            h.service.deleteHandler = { listFirstDeleteGate.await() }
            var listFirstResult: RemoteDeviceMutationResult? = null
            runStep { h.model.deleteDevice(ownedTwo.id) { listFirstResult = it } }

            val listFirstRead = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = { listFirstRead.await() }
            runStep { h.invalidations.emit(RemoteDeviceRealtimeInvalidation(resync = true)) }
            assertEquals(callsBeforeListFirst + 1, h.service.listCalls)

            runStep { listFirstRead.complete(listOf(ownedTwo)) }
            assertEquals(listOf(ownedTwo), h.ui.devices)
            assertNotNull(h.ui.directoryConfirmedAt)
            assertFalse(h.ui.directoryRefreshing)

            runStep { listFirstDeleteGate.complete(Unit) }
            assertEquals(Succeeded, listFirstResult)
            assertEquals(emptyList<RemoteDeviceItem>(), h.ui.devices)
            assertNotNull(h.ui.directoryConfirmedAt)
            assertFalse(h.ui.directoryRefreshing)
            assertEquals(callsBeforeListFirst + 1, h.service.listCalls)

            // Ordinary delete with no outstanding invalidation removes A locally without a read.
            val ownedThree = ownedDevice(id = "dev-a3", displayName = "Mac A3")
            val sharedThree = sharedDevice(id = "dev-b3", displayName = "Shared B3")
            h.service.listDevicesHandler = { listOf(ownedThree, sharedThree) }
            invalidateDevices(h)
            val callsBeforeOrdinary = h.service.listCalls
            h.service.deleteHandler = {}

            h.clock += 9.minutes
            assertEquals(Succeeded, deleteAndRun(h, ownedThree.id))
            assertEquals(listOf(sharedThree), h.ui.devices)
            assertEquals(0.minutes, checkNotNull(h.ui.directoryConfirmedAt).elapsedNow())
            assertFalse(h.ui.directoryRefreshing)
            assertEquals(callsBeforeOrdinary, h.service.listCalls)
        }

    @Test
    fun repeatedResyncsWhileDeleteIsPendingPreserveRefreshInBothOrders() = runHarness { h ->
        val owned = ownedDevice(id = "dev-a", displayName = "Mac A")
        val shared = sharedDevice(id = "dev-b", displayName = "Shared B")
        openWith(h, owned, shared)
        h.model.setOpen(open = true, catalogOpen = false)
        h.model.select(owned.id)

        // Two resyncs arrive while read #2 is held, then delete completes during read #2:
        // replacement coalesces both resyncs and the delete into one read #3.
        val firstDeleteGate = CompletableDeferred<Unit>()
        h.service.deleteHandler = { firstDeleteGate.await() }
        var firstDeleteResult: RemoteDeviceMutationResult? = null
        runStep { h.model.deleteDevice(owned.id) { firstDeleteResult = it } }

        val firstResyncRead = CompletableDeferred<List<RemoteDeviceItem>>()
        val firstReplacementRead = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = {
            if (h.service.listCalls == 2) firstResyncRead.await() else firstReplacementRead.await()
        }
        runStep { h.invalidations.emit(RemoteDeviceRealtimeInvalidation(resync = true)) }
        runStep { h.invalidations.emit(RemoteDeviceRealtimeInvalidation(resync = true)) }
        assertEquals(2, h.service.listCalls)

        runStep { firstDeleteGate.complete(Unit) }
        assertEquals(Succeeded, firstDeleteResult)
        assertEquals(listOf(shared), h.ui.devices)
        assertNull(h.ui.directoryConfirmedAt)
        assertTrue(h.ui.directoryRefreshing)
        assertEquals(3, h.service.listCalls)

        runStep { firstResyncRead.complete(listOf(owned, shared)) }
        assertEquals(listOf(shared), h.ui.devices)
        assertNull(h.ui.directoryConfirmedAt)

        runStep { firstReplacementRead.complete(emptyList()) }
        assertEquals(emptyList<RemoteDeviceItem>(), h.ui.devices)
        assertNotNull(h.ui.directoryConfirmedAt)
        assertFalse(h.ui.directoryRefreshing)
        assertEquals(3, h.service.listCalls)

        // Resync #2 arrives mid-read #1; read #1 completes first (staying unconfirmed) and starts
        // trailing read #2, then delete completes during trailing read #2 and replaces it.
        val ownedTwo = ownedDevice(id = "dev-a2", displayName = "Mac A2")
        val sharedTwo = sharedDevice(id = "dev-b2", displayName = "Shared B2")
        h.service.listDevicesHandler = { listOf(ownedTwo, sharedTwo) }
        invalidateDevices(h)
        val baseCalls = h.service.listCalls
        h.model.select(ownedTwo.id)

        val secondDeleteGate = CompletableDeferred<Unit>()
        h.service.deleteHandler = { secondDeleteGate.await() }
        var secondDeleteResult: RemoteDeviceMutationResult? = null
        runStep { h.model.deleteDevice(ownedTwo.id) { secondDeleteResult = it } }

        val initialRead = CompletableDeferred<List<RemoteDeviceItem>>()
        val trailingRead = CompletableDeferred<List<RemoteDeviceItem>>()
        val postDeleteRead = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = {
            when (h.service.listCalls) {
                baseCalls + 1 -> initialRead.await()
                baseCalls + 2 -> trailingRead.await()
                else -> postDeleteRead.await()
            }
        }
        runStep { h.invalidations.emit(RemoteDeviceRealtimeInvalidation(resync = true)) }
        runStep { h.invalidations.emit(RemoteDeviceRealtimeInvalidation(resync = true)) }
        assertEquals(baseCalls + 1, h.service.listCalls)

        runStep { initialRead.complete(listOf(ownedTwo, sharedTwo)) }
        assertEquals(baseCalls + 2, h.service.listCalls)
        assertNull(h.ui.directoryConfirmedAt)
        assertTrue(h.ui.directoryRefreshing)

        runStep { secondDeleteGate.complete(Unit) }
        assertEquals(Succeeded, secondDeleteResult)
        assertEquals(listOf(sharedTwo), h.ui.devices)
        assertNull(h.ui.directoryConfirmedAt)
        assertTrue(h.ui.directoryRefreshing)
        assertEquals(baseCalls + 3, h.service.listCalls)

        runStep { trailingRead.complete(listOf(ownedTwo, sharedTwo)) }
        assertEquals(listOf(sharedTwo), h.ui.devices)
        assertNull(h.ui.directoryConfirmedAt)

        runStep { postDeleteRead.complete(emptyList()) }
        assertEquals(emptyList<RemoteDeviceItem>(), h.ui.devices)
        assertNotNull(h.ui.directoryConfirmedAt)
        assertFalse(h.ui.directoryRefreshing)
        assertEquals(baseCalls + 3, h.service.listCalls)
    }

    @Test
    fun closedDeleteAfterInvalidationPreservesInvalidationUntilReentryWithoutBackgroundRead() =
        runHarness { h ->
            val owned = ownedDevice(id = "dev-a", displayName = "Mac A")
            val shared = sharedDevice(id = "dev-b", displayName = "Shared B")
            openWith(h, owned, shared)
            val callsBeforeMutation = h.service.listCalls

            val finishDelete = startDelete(h, owned.id)
            invalidateWhileClosed(h, callsBeforeMutation)
            finishDelete()
            assertEquals(listOf(shared), h.ui.devices)
            assertNull(h.ui.directoryConfirmedAt)
            assertFalse(h.ui.directoryRefreshing)
            assertEquals(callsBeforeMutation, h.service.listCalls)

            assertFreshOnReentry(h, callsBeforeMutation)
        }

    @Test
    fun deleteDeviceHandles409RevocationPendingInlineWithoutRemovingDevice() = runHarness { h ->
        val device = ownedDevice()
        h.service.deleteHandler = {
            throw httpError(409, "REVOCATION_PENDING", message = "Revocation pending")
        }
        openWith(h, device)

        assertEquals(Failed(RevocationPending), deleteAndRun(h, device.id))
        assertEquals(device, h.ui.deviceById(device.id))
        assertTrue(h.ui.detailFeedback.isEmpty())
    }

    @Test
    fun requestRemoteUpdateLocksUntilDeviceReregistersOnNewVersion() = runHarness { h ->
        val remoteDeviceSoftwareInfo =
            RemoteDeviceSoftwareInfo(
                RemoteDeviceSoftwareProduct.DESKTOP,
                version = "1.2.0",
                supportsRemoteUpdate = true,
            )
        val v1 = ownedDevice(software = remoteDeviceSoftwareInfo)
        h.service.releasesHandler = { RemoteDeviceReleasesInfo(desktop = "1.3.0") }
        openWith(h, v1)
        assertTrue(h.ui.hasAvailableUpdate(v1))
        assertFalse(h.ui.isUpdating(v1))

        runStep { h.model.requestRemoteUpdate(v1.id) }
        assertEquals(listOf(v1.id to "1.2.0"), h.service.updateCalls)
        assertTrue(h.ui.isUpdating(v1))

        // Device re-registers on 1.3.0 -> lock clears automatically
        val v2 = v1.copy(software = v1.software?.copy(version = "1.3.0"))
        h.service.listDevicesHandler = { listOf(v2) }
        invalidateDevices(h)
        assertFalse(h.ui.isUpdating(v2))
        assertFalse(h.ui.hasAvailableUpdate(v2))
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
    fun closedRenameAfterInvalidationPreservesLocalChangeAndExpiresStaleListOnReentry() =
        runHarness { h ->
            val owned = ownedDevice(id = "dev-a", displayName = "Old Mac")
            openWith(h, owned, sharedDevice(id = "dev-b", displayName = "Shared B"))
            val callsBeforeMutation = h.service.listCalls

            val renameGate = CompletableDeferred<String>()
            h.service.renameHandler = { _, _ -> renameGate.await() }
            var renameResult: RemoteDeviceMutationResult? = null
            runStep { h.model.renameDevice(owned.id, "New Mac") { renameResult = it } }

            invalidateWhileClosed(h, callsBeforeMutation)

            runStep { renameGate.complete("New Mac") }
            assertEquals(Succeeded, renameResult)
            assertEquals("New Mac", h.ui.deviceById(owned.id)?.displayName)
            assertNull(h.ui.directoryConfirmedAt)
            assertEquals(callsBeforeMutation, h.service.listCalls)

            assertFreshOnReentry(h, callsBeforeMutation, owned.copy(displayName = "New Mac"))
        }

    @Test
    fun closedSharingChangePreservesFreshFastPathAndRespectsInvalidationOnReentry() =
        runHarness { h ->
            val owned = ownedDevice(id = "dev-a", displayName = "Mac A")
            val shared = sharedDevice(id = "dev-b", displayName = "Shared B")
            openWith(h, owned, shared)
            val callsBeforeFastPath = h.service.listCalls

            // Without invalidation, a closed sharing confirmation keeps the fresh fast path.
            val fastGate = CompletableDeferred<Unit>()
            h.service.setSharingHandler = { _, _ -> fastGate.await() }
            val fastEditor = h.startSharing(owned.id, SharingAudienceMode.Organization)
            runCurrent()
            h.model.setOpen(open = false)
            runStep { fastGate.complete(Unit) }

            assertEquals(Succeeded, fastEditor.result)
            assertEquals(Organization, h.ui.deviceById(owned.id)?.sharing)
            assertNotNull(h.ui.directoryConfirmedAt)
            assertEquals(callsBeforeFastPath, h.service.listCalls)

            val fastReentryRead = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = { fastReentryRead.await() }
            runStep { h.model.setOpen(open = true, catalogOpen = true) }
            val updatedOwned = owned.copy(sharing = Organization)
            assertEquals(listOf(updatedOwned, shared), h.ui.devices)
            assertNotNull(h.ui.directoryConfirmedAt)
            runStep { fastReentryRead.complete(listOf(updatedOwned, shared)) }

            // With an independent invalidation while closed, sharing confirmation cannot restore
            // freshness and stale B must not reappear on reentry while the next read is pending.
            val callsBeforeInvalidated = h.service.listCalls
            val invalidatedGate = CompletableDeferred<Unit>()
            h.service.setSharingHandler = { _, _ -> invalidatedGate.await() }
            val invalidatedEditor = h.startSharing(owned.id, SharingAudienceMode.Private)
            runCurrent()
            invalidateWhileClosed(h, callsBeforeInvalidated)

            runStep { invalidatedGate.complete(Unit) }
            assertEquals(Succeeded, invalidatedEditor.result)
            assertEquals(Private, h.ui.deviceById(owned.id)?.sharing)
            assertNull(h.ui.directoryConfirmedAt)
            assertEquals(callsBeforeInvalidated, h.service.listCalls)

            assertFreshOnReentry(h, callsBeforeInvalidated, owned.copy(sharing = Private))
        }

    @Test
    fun detailFeedbackClearsOnSelectionChangeAndDropsStaleOtherDeviceOrClosedFailures() =
        runHarness { h ->
            val devA = ownedDevice(id = "dev-a", displayName = "Mac A")
            val devB = ownedDevice(id = "dev-b", displayName = "Mac B")
            openWith(h, devA, devB)

            // Failure while devA is selected emits feedback for devA, then switching to devB clears
            // it.
            h.model.select(devA.id)
            h.service.updateHandler = { _, _ -> throw httpError(409, message = "Offline") }
            runStep { h.model.requestRemoteUpdate(devA.id) }
            val expected = listOf(DetailFeedback(devA.id, RemoteDeviceFeedbackKind.UpdateOffline))
            assertEquals(expected, h.ui.detailFeedback.map { it.value })
            h.model.select(devB.id)
            assertTrue(h.ui.detailFeedback.isEmpty())

            // In-flight failure for devA completing after switching selection to devB is dropped.
            assertDetailFeedbackDropsOn(h, devA.id, httpError(409, message = "Offline")) {
                h.model.select(devB.id)
            }
            // In-flight failure completing after leaving detail to catalog clears when opening a
            // detail screen again.
            assertDetailFeedbackDropsOn(
                h,
                devA.id,
                httpError(409, message = "Offline"),
                afterComplete = { h.model.select(devB.id) },
            ) {
                h.model.select(null)
            }
            // In-flight failure completing after closing Computers emits no zombie feedback.
            assertDetailFeedbackDropsOn(h, devA.id, httpError(503, message = "Unconfirmed")) {
                h.model.setOpen(open = false)
            }
        }

    private fun TestScope.assertDetailFeedbackDropsOn(
        h: Harness,
        deviceId: String,
        failure: ApiFailure,
        afterComplete: () -> Unit = {},
        transition: () -> Unit,
    ) {
        val gate = CompletableDeferred<Unit>()
        h.model.select(deviceId)
        h.service.updateHandler = { _, _ -> gate.await() }
        runStep { h.model.requestRemoteUpdate(deviceId) }
        transition()
        runStep { gate.completeExceptionally(failure) }
        afterComplete()
        assertTrue(h.ui.detailFeedback.isEmpty())
    }

    @Test
    fun unexecutedManagementWritesRetryOnceOn429AndConnectionFailure() = runHarness { h ->
        val device = ownedDevice(displayName = "Old Mac")
        openWith(h, device)

        var renameAttempts = 0
        h.service.renameHandler = { _, name ->
            if (++renameAttempts == 1)
                throw httpError(429, message = "Rate limited", retryAfter = 1L)
            name
        }
        var renameResult: RemoteDeviceMutationResult? = null
        assert429RetriesOnce({ renameAttempts }) {
            h.model.renameDevice(device.id, "Retried Mac") { renameResult = it }
        }
        assertEquals(Succeeded, renameResult)

        var updateAttempts = 0
        h.service.updateHandler = { _, _ ->
            if (++updateAttempts == 1)
                throw httpError(429, message = "Rate limited", retryAfter = 1L)
        }
        assert429RetriesOnce({ updateAttempts }) { h.model.requestRemoteUpdate(device.id) }
        assertTrue(h.ui.isUpdating(device))

        var deleteAttempts = 0
        h.service.deleteHandler = {
            if (++deleteAttempts == 1)
                throw httpError(429, message = "Rate limited", retryAfter = 1L)
        }
        var deleteResult: RemoteDeviceMutationResult? = null
        assert429RetriesOnce({ deleteAttempts }) {
            h.model.deleteDevice(device.id) { deleteResult = it }
        }
        assertEquals(Succeeded, deleteResult)
    }

    @Test
    fun notFoundManagementMutationsRefreshDirectoryForConvergence() = runHarness { h ->
        val device = ownedDevice()
        openWith(h, device)
        assertEquals(1, h.service.listCalls)

        h.service.renameHandler = { _, _ -> throw httpError(404, message = "Not found") }
        assertEquals(Failed(RenameFailed), renameAndRun(h, device.id, "Missing Mac"))
        assertEquals(2, h.service.listCalls)

        h.service.deleteHandler = { throw httpError(404, message = "Not found") }
        assertEquals(Failed(DeleteFailed), deleteAndRun(h, device.id))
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

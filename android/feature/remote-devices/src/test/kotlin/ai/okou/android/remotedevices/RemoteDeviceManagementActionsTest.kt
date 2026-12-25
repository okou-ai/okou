package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.httpError
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.DeleteFailed
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.RenameFailed
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.RevocationPending
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Cancelled
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Failed
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Succeeded
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Organization
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Private
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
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
    fun renameDeviceTrimsValidatesUpdatesOptimisticallyAndRefreshes() = runHarness { h ->
        val device = ownedDevice(displayName = "Old Mac")
        h.service.renameHandler = { _, name ->
            h.service.listDevicesHandler = { listOf(device.copy(displayName = name)) }
            name
        }
        openWith(h, device)

        assertEquals(Cancelled, renameAndRun(h, device.id, "   "))
        val actual = renameAndRun(h, device.id, "a".repeat(RemoteDeviceNameMaxLength + 1))
        assertEquals(Cancelled, actual)
        assertTrue(h.service.renameCalls.isEmpty())

        assertEquals(Succeeded, renameAndRun(h, device.id, "  Studio Pro  "))
        assertEquals(listOf(device.id to "Studio Pro"), h.service.renameCalls)
        assertEquals("Studio Pro", h.ui.deviceById(device.id)?.displayName)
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

        val staleRead = CompletableDeferred<List<RemoteDeviceItem>>()
        val replacementRead = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = {
            if (h.service.listCalls == 2) staleRead.await() else replacementRead.await()
        }
        invalidateDevices(h)
        assertTrue(h.ui.directoryRefreshing)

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

            val deleteGate = CompletableDeferred<Unit>()
            h.service.deleteHandler = { deleteGate.await() }
            var deleteResult: RemoteDeviceMutationResult? = null
            runStep { h.model.deleteDevice(owned.id) { deleteResult = it } }

            val invalidatedRead = CompletableDeferred<List<RemoteDeviceItem>>()
            val replacementRead = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = {
                if (h.service.listCalls == 2) invalidatedRead.await() else replacementRead.await()
            }
            invalidateDevices(h)
            assertTrue(h.ui.directoryRefreshing)
            assertNull(h.ui.directoryConfirmedAt)
            assertEquals(2, h.service.listCalls)

            runStep { deleteGate.complete(Unit) }
            assertEquals(Succeeded, deleteResult)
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

    @Test
    fun closedDeleteAfterInvalidationPreservesInvalidationUntilReentryWithoutBackgroundRead() =
        runHarness { h ->
            val owned = ownedDevice(id = "dev-a", displayName = "Mac A")
            val shared = sharedDevice(id = "dev-b", displayName = "Shared B")
            openWith(h, owned, shared)
            val callsBeforeMutation = h.service.listCalls

            val deleteGate = CompletableDeferred<Unit>()
            h.service.deleteHandler = { deleteGate.await() }
            var deleteResult: RemoteDeviceMutationResult? = null
            runStep { h.model.deleteDevice(owned.id) { deleteResult = it } }

            h.model.setOpen(open = false)
            invalidateDevices(h)
            assertNull(h.ui.directoryConfirmedAt)
            assertEquals(callsBeforeMutation, h.service.listCalls)

            runStep { deleteGate.complete(Unit) }
            assertEquals(Succeeded, deleteResult)
            assertEquals(listOf(shared), h.ui.devices)
            assertNull(h.ui.directoryConfirmedAt)
            assertFalse(h.ui.directoryRefreshing)
            assertEquals(callsBeforeMutation, h.service.listCalls)

            val reentryRead = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = { reentryRead.await() }
            runStep { h.model.setOpen(open = true, catalogOpen = true) }
            assertNull(h.ui.devices)
            assertTrue(h.ui.directoryRefreshing)
            assertEquals(callsBeforeMutation + 1, h.service.listCalls)

            runStep { reentryRead.complete(emptyList()) }
            assertEquals(emptyList<RemoteDeviceItem>(), h.ui.devices)
            assertNotNull(h.ui.directoryConfirmedAt)
            assertFalse(h.ui.directoryRefreshing)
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
        val v1 =
            ownedDevice(
                software =
                    RemoteDeviceSoftwareInfo(
                        RemoteDeviceSoftwareProduct.DESKTOP,
                        version = "1.2.0",
                        supportsRemoteUpdate = true,
                    ),
            )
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
        val expected = RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.UpdateOffline)
        assertEquals(expected, first.value)
        h.model.dismissFeedback(first)

        h.service.updateHandler = { _, _ -> throw httpError(503, message = "Unconfirmed") }
        runStep { h.model.requestRemoteUpdate(device.id) }
        assertEquals(3, h.service.listCalls)
        assertEquals(
            listOf(
                RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.UpdateUnconfirmed),
            ),
            h.ui.detailFeedback.map { it.value },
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
        loadMembers(h)
        assertTrue(h.ui.orgMembersFailed)
        assertNull(h.ui.orgMembers)

        h.service.orgMembersHandler = { members }
        loadMembers(h)
        assertFalse(h.ui.orgMembersFailed)
        assertEquals(members, h.ui.orgMembers)
        val callsAfterLoad = h.service.orgMemberCalls

        // Cached -> subsequent call without force is a no-op
        loadMembers(h)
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
        runStep { h.model.loadOrgMembers(force = true) }
        assertEquals(callsAfterLoad + 1, h.service.orgMemberCalls)
        assertEquals(refreshed, h.ui.orgMembers)

        h.service.orgMembersHandler = { throw httpError(403, message = "Forbidden") }
        runStep { h.model.loadOrgMembers(force = true) }
        assertNull(h.ui.orgMembers)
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
            val shared = sharedDevice(id = "dev-b", displayName = "Shared B")
            openWith(h, owned, shared)
            val callsBeforeMutation = h.service.listCalls

            val renameGate = CompletableDeferred<String>()
            h.service.renameHandler = { _, _ -> renameGate.await() }
            var renameResult: RemoteDeviceMutationResult? = null
            runStep { h.model.renameDevice(owned.id, "New Mac") { renameResult = it } }

            h.model.setOpen(open = false)
            invalidateDevices(h)
            assertNull(h.ui.directoryConfirmedAt)
            assertEquals(callsBeforeMutation, h.service.listCalls)

            runStep { renameGate.complete("New Mac") }
            assertEquals(Succeeded, renameResult)
            assertEquals("New Mac", h.ui.deviceById(owned.id)?.displayName)
            assertNull(h.ui.directoryConfirmedAt)
            assertEquals(callsBeforeMutation, h.service.listCalls)

            val reentryRead = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = { reentryRead.await() }
            runStep { h.model.setOpen(open = true, catalogOpen = true) }
            assertNull(h.ui.devices)
            assertNull(h.ui.directoryConfirmedAt)
            assertTrue(h.ui.directoryRefreshing)
            assertEquals(callsBeforeMutation + 1, h.service.listCalls)

            val renamed = owned.copy(displayName = "New Mac")
            runStep { reentryRead.complete(listOf(renamed)) }
            assertEquals(listOf(renamed), h.ui.devices)
            assertNotNull(h.ui.directoryConfirmedAt)
            assertFalse(h.ui.directoryRefreshing)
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
            var fastResult: RemoteDeviceMutationResult? = null
            runStep { h.model.saveSharing(owned.id, Organization) { fastResult = it } }
            h.model.setOpen(open = false)
            runStep { fastGate.complete(Unit) }

            assertEquals(Succeeded, fastResult)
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
            var invalidatedResult: RemoteDeviceMutationResult? = null
            runStep { h.model.saveSharing(owned.id, Private) { invalidatedResult = it } }
            h.model.setOpen(open = false)
            invalidateDevices(h)
            assertNull(h.ui.directoryConfirmedAt)
            assertEquals(callsBeforeInvalidated, h.service.listCalls)

            runStep { invalidatedGate.complete(Unit) }
            assertEquals(Succeeded, invalidatedResult)
            assertEquals(Private, h.ui.deviceById(owned.id)?.sharing)
            assertNull(h.ui.directoryConfirmedAt)
            assertEquals(callsBeforeInvalidated, h.service.listCalls)

            val invalidatedReentryRead = CompletableDeferred<List<RemoteDeviceItem>>()
            h.service.listDevicesHandler = { invalidatedReentryRead.await() }
            runStep { h.model.setOpen(open = true, catalogOpen = true) }
            assertNull(h.ui.devices)
            assertNull(h.ui.directoryConfirmedAt)
            assertTrue(h.ui.directoryRefreshing)
            assertEquals(callsBeforeInvalidated + 1, h.service.listCalls)

            val privateOwned = owned.copy(sharing = Private)
            runStep { invalidatedReentryRead.complete(listOf(privateOwned)) }
            assertEquals(listOf(privateOwned), h.ui.devices)
            assertNotNull(h.ui.directoryConfirmedAt)
            assertFalse(h.ui.directoryRefreshing)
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
            assertEquals(
                listOf(RemoteDeviceDetailFeedback(devA.id, RemoteDeviceFeedbackKind.UpdateOffline)),
                h.ui.detailFeedback.map { it.value },
            )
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

package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.RemoteDeviceAccessTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDevicePolicyMutationTest : RemoteDeviceDirectoryFixture() {
    @Test
    fun changePolicyUsesControlOrMacTargetAndRefreshesDirectory() = runHarness { h ->
        val controlDevice = ownedDevice(id = "dev-control", unifiedAccess = false)
        val macDevice = ownedDevice(id = "dev-mac", unifiedAccess = true, batchAccess = false)
        h.service.listDevicesHandler = { listOf(controlDevice, macDevice) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        h.model.changePolicy(
            controlDevice.id,
            RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.HOURS_24),
        )
        runCurrent()
        h.model.changePolicy(macDevice.id, RemoteDevicePolicyChoice.StopNetwork)
        runCurrent()

        assertEquals(
            listOf(
                Triple(
                    controlDevice.id,
                    RemoteDeviceAccessTarget.CONTROL,
                    RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.HOURS_24),
                ),
                Triple(
                    macDevice.id,
                    RemoteDeviceAccessTarget.MAC,
                    RemoteDevicePolicyChoice.StopNetwork,
                ),
            ),
            h.service.policyCalls,
        )
        assertEquals(2, h.mutations)
        assertEquals(3, h.service.listCalls)
    }

    @Test
    fun policyLimitRejectionRefreshesDirectoryAndEmitsAccessLimitFeedback() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.service.setServiceAccessHandler = { _, _, _ ->
            throw ApiFailure.Http(403, "COMPUTER_ACCESS_LIMIT", "Too long", null)
        }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.ALWAYS))
        runCurrent()

        assertEquals(2, h.service.listCalls)
        assertEquals(
            listOf(RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.AccessLimit)),
            h.model.uiState.value.detailFeedback.map { it.value },
        )
    }

    @Test
    fun policyRevocationPendingAndGenericFailureEmitDistinctFeedback() = runHarness { h ->
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        h.service.setServiceAccessHandler = { _, _, _ ->
            throw ApiFailure.Http(503, "REVOCATION_PENDING", "Pending", null)
        }
        h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Ask)
        runCurrent()
        val firstReceipt = h.model.uiState.value.detailFeedback.single()
        assertEquals(
            RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.RevocationPending),
            firstReceipt.value,
        )
        h.model.dismissFeedback(firstReceipt)

        h.service.setServiceAccessHandler = { _, _, _ ->
            throw ApiFailure.Http(500, null, "Server error", null)
        }
        h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Deny)
        runCurrent()
        assertEquals(
            listOf(
                RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.PolicySaveFailed),
            ),
            h.model.uiState.value.detailFeedback.map { it.value },
        )
    }

    @Test
    fun sharingExpansionRequiresReverificationWhileNarrowingDoesNot() = runHarness { h ->
        val device = ownedDevice(sharing = RemoteDeviceSharingAudience.Private)
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        // Expand Private -> Members (reverify = true)
        val membersA = RemoteDeviceSharingAudience.Members(listOf("u-1"))
        h.service.listDevicesHandler = { listOf(device.copy(sharing = membersA)) }
        var result = false
        h.model.saveSharing(device.id, membersA) { result = it }
        runCurrent()
        assertTrue(result)

        // Expand Members(u-1) -> Members(u-1, u-2) (reverify = true)
        val membersAB = RemoteDeviceSharingAudience.Members(listOf("u-1", "u-2"))
        h.service.listDevicesHandler = { listOf(device.copy(sharing = membersAB)) }
        h.model.saveSharing(device.id, membersAB)
        runCurrent()

        // Narrow Members(u-1, u-2) -> Members(u-1) (reverify = false)
        h.service.listDevicesHandler = { listOf(device.copy(sharing = membersA)) }
        h.model.saveSharing(device.id, membersA)
        runCurrent()

        // Expand Members -> Organization (reverify = true)
        h.service.listDevicesHandler = {
            listOf(device.copy(sharing = RemoteDeviceSharingAudience.Organization))
        }
        h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Organization)
        runCurrent()

        // Narrow Organization -> Private (reverify = false)
        h.service.listDevicesHandler = {
            listOf(device.copy(sharing = RemoteDeviceSharingAudience.Private))
        }
        h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Private)
        runCurrent()

        assertEquals(
            listOf(true, true, false, true, false),
            h.service.sharingCalls.map { it.third },
        )
    }

    @Test
    fun saveSharingRejectsEmptyMembersAndSharedWithMeDevices() = runHarness { h ->
        val mine = ownedDevice(id = "dev-mine", sharing = RemoteDeviceSharingAudience.Private)
        val shared = sharedDevice(id = "dev-shared")
        h.service.listDevicesHandler = { listOf(mine, shared) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        var emptyMembersResult = true
        h.model.saveSharing(mine.id, RemoteDeviceSharingAudience.Members(emptyList())) {
            emptyMembersResult = it
        }
        var tooManyMembersResult = true
        val overLimit = (1..(RemoteDeviceSharingMaxMembers + 1)).map { "u-$it" }
        h.model.saveSharing(mine.id, RemoteDeviceSharingAudience.Members(overLimit)) {
            tooManyMembersResult = it
        }
        var sharedDeviceResult = true
        h.model.saveSharing(shared.id, RemoteDeviceSharingAudience.Private) {
            sharedDeviceResult = it
        }
        runCurrent()

        assertFalse(emptyMembersResult)
        assertFalse(tooManyMembersResult)
        assertFalse(sharedDeviceResult)
        assertTrue(h.service.sharingCalls.isEmpty())
    }

    @Test
    fun saveSharingFailureSurfacesRevocationPendingOrGenericFeedback() = runHarness { h ->
        val device = ownedDevice(sharing = RemoteDeviceSharingAudience.Private)
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        h.service.setSharingHandler = { _, _, _ ->
            throw ApiFailure.Http(503, "REVOCATION_PENDING", "Pending", null)
        }
        var succeeded = true
        h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Organization) { succeeded = it }
        runCurrent()
        assertFalse(succeeded)
        val first = h.model.uiState.value.detailFeedback.single()
        assertEquals(
            RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.RevocationPending),
            first.value,
        )
        h.model.dismissFeedback(first)

        h.service.setSharingHandler = { _, _, _ ->
            throw ApiFailure.Http(500, null, "Failed", null)
        }
        h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Organization)
        runCurrent()
        assertEquals(
            listOf(
                RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.SharingSaveFailed),
            ),
            h.model.uiState.value.detailFeedback.map { it.value },
        )
    }

    @Test
    fun isSharingAudienceExpandedCoversAllTransitions() {
        val p = RemoteDeviceSharingAudience.Private
        val o = RemoteDeviceSharingAudience.Organization
        val m1 = RemoteDeviceSharingAudience.Members(listOf("a"))
        val m12 = RemoteDeviceSharingAudience.Members(listOf("a", "b"))
        val m2 = RemoteDeviceSharingAudience.Members(listOf("b"))

        assertFalse(isSharingAudienceExpanded(p, p))
        assertTrue(isSharingAudienceExpanded(p, m1))
        assertTrue(isSharingAudienceExpanded(p, o))
        assertFalse(isSharingAudienceExpanded(o, p))
        assertFalse(isSharingAudienceExpanded(o, m12))
        assertFalse(isSharingAudienceExpanded(o, o))
        assertFalse(isSharingAudienceExpanded(m12, m1))
        assertFalse(isSharingAudienceExpanded(m12, p))
        assertTrue(isSharingAudienceExpanded(m1, m12))
        assertTrue(isSharingAudienceExpanded(m1, m2))
        assertTrue(isSharingAudienceExpanded(m1, o))
    }

    @Test
    fun policyMutationAfterCloseInvalidatesDirectorySnapshotWithoutBackgroundRead() =
        runHarness { h ->
            val device = ownedDevice()
            h.service.listDevicesHandler = { listOf(device) }
            val policyGate = CompletableDeferred<Unit>()
            h.service.setServiceAccessHandler = { _, _, _ -> policyGate.await() }
            h.model.setOpen(open = true, catalogOpen = true)
            runCurrent()
            val listCallsBefore = h.service.listCalls

            h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Deny)
            runCurrent()
            h.model.setOpen(open = false)
            policyGate.complete(Unit)
            runCurrent()

            assertNull(h.model.uiState.value.directoryConfirmedAt)
            assertEquals(listCallsBefore, h.service.listCalls)
        }
}

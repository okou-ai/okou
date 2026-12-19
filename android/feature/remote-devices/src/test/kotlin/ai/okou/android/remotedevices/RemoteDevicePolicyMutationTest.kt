package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.RemoteDeviceAccessTarget
import java.net.ConnectException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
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
        assertEquals(1, h.service.reverifyCalls)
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
        var result: RemoteDeviceMutationResult? = null
        h.model.saveSharing(device.id, membersA) { result = it }
        runCurrent()
        assertEquals(RemoteDeviceMutationResult.Succeeded, result)
        assertEquals(1, h.service.reverifyCalls)

        // Expand Members(u-1) -> Members(u-1, u-2) (reverify = true)
        val membersAB = RemoteDeviceSharingAudience.Members(listOf("u-1", "u-2"))
        h.service.listDevicesHandler = { listOf(device.copy(sharing = membersAB)) }
        h.model.saveSharing(device.id, membersAB)
        runCurrent()
        assertEquals(2, h.service.reverifyCalls)

        // Narrow Members(u-1, u-2) -> Members(u-1) (reverify = false)
        h.service.listDevicesHandler = { listOf(device.copy(sharing = membersA)) }
        h.model.saveSharing(device.id, membersA)
        runCurrent()
        assertEquals(2, h.service.reverifyCalls)

        // Expand Members -> Organization (reverify = true)
        h.service.listDevicesHandler = {
            listOf(device.copy(sharing = RemoteDeviceSharingAudience.Organization))
        }
        h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Organization)
        runCurrent()
        assertEquals(3, h.service.reverifyCalls)

        // Narrow Organization -> Private (reverify = false)
        h.service.listDevicesHandler = {
            listOf(device.copy(sharing = RemoteDeviceSharingAudience.Private))
        }
        h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Private)
        runCurrent()
        assertEquals(3, h.service.reverifyCalls)

        assertEquals(
            listOf(
                membersA,
                membersAB,
                membersA,
                RemoteDeviceSharingAudience.Organization,
                RemoteDeviceSharingAudience.Private,
            ),
            h.service.sharingCalls.map { it.second },
        )
    }

    @Test
    fun saveSharingRejectsEmptyMembersAndSharedWithMeDevices() = runHarness { h ->
        val mine = ownedDevice(id = "dev-mine", sharing = RemoteDeviceSharingAudience.Private)
        val shared = sharedDevice(id = "dev-shared")
        h.service.listDevicesHandler = { listOf(mine, shared) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        var emptyMembersResult: RemoteDeviceMutationResult? = null
        h.model.saveSharing(mine.id, RemoteDeviceSharingAudience.Members(emptyList())) {
            emptyMembersResult = it
        }
        var tooManyMembersResult: RemoteDeviceMutationResult? = null
        val overLimit = (1..(RemoteDeviceSharingMaxMembers + 1)).map { "u-$it" }
        h.model.saveSharing(mine.id, RemoteDeviceSharingAudience.Members(overLimit)) {
            tooManyMembersResult = it
        }
        var sharedDeviceResult: RemoteDeviceMutationResult? = null
        h.model.saveSharing(shared.id, RemoteDeviceSharingAudience.Private) {
            sharedDeviceResult = it
        }
        runCurrent()

        assertEquals(RemoteDeviceMutationResult.Cancelled, emptyMembersResult)
        assertEquals(RemoteDeviceMutationResult.Cancelled, tooManyMembersResult)
        assertEquals(RemoteDeviceMutationResult.Cancelled, sharedDeviceResult)
        assertTrue(h.service.sharingCalls.isEmpty())
    }

    @Test
    fun saveSharingFailureReturnsInlineRevocationPendingOrGenericFailureWithoutPaneFeedback() =
        runHarness { h ->
            val device = ownedDevice(sharing = RemoteDeviceSharingAudience.Private)
            h.service.listDevicesHandler = { listOf(device) }
            h.model.setOpen(open = true, catalogOpen = true)
            runCurrent()

            h.service.setSharingHandler = { _, _ ->
                throw ApiFailure.Http(503, "REVOCATION_PENDING", "Pending", null)
            }
            var firstResult: RemoteDeviceMutationResult? = null
            h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Organization) {
                firstResult = it
            }
            runCurrent()
            assertEquals(
                RemoteDeviceMutationResult.Failed(RemoteDeviceFeedbackKind.RevocationPending),
                firstResult,
            )
            assertTrue(h.model.uiState.value.detailFeedback.isEmpty())

            h.service.setSharingHandler = { _, _ ->
                throw ApiFailure.Http(500, null, "Failed", null)
            }
            var secondResult: RemoteDeviceMutationResult? = null
            h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Organization) {
                secondResult = it
            }
            runCurrent()
            assertEquals(
                RemoteDeviceMutationResult.Failed(RemoteDeviceFeedbackKind.SharingSaveFailed),
                secondResult,
            )
            assertTrue(h.model.uiState.value.detailFeedback.isEmpty())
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

    @Test
    fun policyAndSharingRetryUnexecuted429WithoutRepeatingReverificationAndRefreshOn404() =
        runHarness { h ->
            val device = ownedDevice(sharing = RemoteDeviceSharingAudience.Private)
            h.service.listDevicesHandler = { listOf(device) }
            h.model.setOpen(open = true, catalogOpen = true)
            runCurrent()
            assertEquals(1, h.service.listCalls)

            var policyAttempts = 0
            h.service.setServiceAccessHandler = { _, _, _ ->
                if (++policyAttempts == 1) throw ApiFailure.Http(429, null, "Rate limited", 1L)
            }
            h.model.changePolicy(
                device.id,
                RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.HOUR_1),
            )
            runCurrent()
            assertEquals(1, h.service.reverifyCalls)
            assertEquals(1, policyAttempts)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(1, h.service.reverifyCalls)
            assertEquals(2, policyAttempts)
            assertEquals(2, h.service.listCalls)

            h.service.setServiceAccessHandler = { _, _, _ ->
                throw ApiFailure.Http(404, null, "Missing", null)
            }
            h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Ask)
            runCurrent()
            assertEquals(1, h.service.reverifyCalls)
            assertEquals(3, h.service.listCalls)

            var sharingAttempts = 0
            h.service.setSharingHandler = { _, _ ->
                if (++sharingAttempts == 1) throw ApiFailure.Http(429, null, "Rate limited", 1L)
            }
            var sharingResult: RemoteDeviceMutationResult? = null
            h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Organization) {
                sharingResult = it
            }
            runCurrent()
            assertEquals(2, h.service.reverifyCalls)
            assertEquals(1, sharingAttempts)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(2, h.service.reverifyCalls)
            assertEquals(2, sharingAttempts)
            assertEquals(RemoteDeviceMutationResult.Succeeded, sharingResult)
            assertEquals(4, h.service.listCalls)

            h.service.setSharingHandler = { _, _ ->
                throw ApiFailure.Http(404, null, "Missing", null)
            }
            var missingResult: RemoteDeviceMutationResult? = null
            h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Private) {
                missingResult = it
            }
            runCurrent()
            assertEquals(2, h.service.reverifyCalls)
            assertEquals(
                RemoteDeviceMutationResult.Failed(RemoteDeviceFeedbackKind.SharingSaveFailed),
                missingResult,
            )
            assertEquals(5, h.service.listCalls)
        }

    @Test
    fun reverificationConnectionFailureDoesNotRetryPromptOrExecuteWrite() = runHarness { h ->
        val device = ownedDevice(sharing = RemoteDeviceSharingAudience.Private)
        h.service.listDevicesHandler = { listOf(device) }
        h.service.reverifyHandler = { throw ApiFailure.Network(ConnectException("offline")) }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        h.model.changePolicy(device.id, RemoteDevicePolicyChoice.Allow(RemoteDeviceDuration.HOUR_1))
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, h.service.reverifyCalls)
        assertTrue(h.service.policyCalls.isEmpty())
        assertEquals(
            listOf(
                RemoteDeviceDetailFeedback(device.id, RemoteDeviceFeedbackKind.PolicySaveFailed),
            ),
            h.model.uiState.value.detailFeedback.map { it.value },
        )

        var sharingResult: RemoteDeviceMutationResult? = null
        h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Organization) {
            sharingResult = it
        }
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(2, h.service.reverifyCalls)
        assertTrue(h.service.sharingCalls.isEmpty())
        assertEquals(
            RemoteDeviceMutationResult.Failed(RemoteDeviceFeedbackKind.SharingSaveFailed),
            sharingResult,
        )
    }

    @Test
    fun saveSharingReverificationCancellationReturnsCancelledSilently() = runHarness { h ->
        val device = ownedDevice(sharing = RemoteDeviceSharingAudience.Private)
        h.service.listDevicesHandler = { listOf(device) }
        h.service.reverifyHandler = { throw CancellationException("reverify cancelled") }
        h.model.setOpen(open = true, catalogOpen = true)
        runCurrent()

        var result: RemoteDeviceMutationResult? = null
        h.model.saveSharing(device.id, RemoteDeviceSharingAudience.Organization) { result = it }
        runCurrent()

        assertEquals(RemoteDeviceMutationResult.Cancelled, result)
        assertTrue(h.service.sharingCalls.isEmpty())
        assertTrue(h.model.uiState.value.detailFeedback.isEmpty())
    }
}

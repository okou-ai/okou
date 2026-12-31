package ai.okou.android.remotedevices

import ai.okou.android.api.httpError
import ai.okou.android.chat.RemoteDeviceAccessTarget
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceServicePolicy
import ai.okou.android.remotedevices.RemoteDevicePolicyChoice.Allow
import ai.okou.android.remotedevices.RemoteDevicePolicyChoice.Ask
import ai.okou.android.remotedevices.RemoteDevicePolicyChoice.Deny
import ai.okou.android.remotedevices.RemoteDevicePolicyChoice.StopNetwork
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceDispatchTest : RemoteDeviceDirectoryFixture() {
    private val grant = Allow(RemoteDeviceDuration.ALWAYS)
    private val forwarding =
        RemoteDeviceServicePolicy(RemoteDevicePolicyService.FORWARD, RemoteDevicePolicyAction.ALLOW)

    private fun TestScope.refresh(h: Harness, devices: List<RemoteDeviceItem>) {
        h.service.listDevicesHandler = { devices }
        runStep { h.model.onExternalChange() }
        assertEquals(devices, h.ui.devices)
    }

    @Test
    fun grantIsCancelledWhenTheOriginalChoiceDisappearsDuringReverification() {
        val device = ownedDevice()
        val replacements =
            listOf(
                null,
                sharedDevice(id = device.id),
                device.copy(services = null),
                device.copy(services = listOf(forwarding), resourcePolicy = null),
                device.copy(unifiedAccess = true),
                device.copy(accessDurations = listOf("1h")),
            )
        for (replacement in replacements) {
            runHarness { h ->
                val prompt = CompletableDeferred<Unit>()
                h.service.reverifyHandler = { prompt.await() }
                openWith(h, device)
                runStep { h.model.changePolicy(device.id, grant) }
                assertEquals(1, h.service.reverifyCalls)
                refresh(h, listOfNotNull(replacement))
                runStep { prompt.complete(Unit) }
                assertTrue(h.service.policyCalls.isEmpty())
                assertTrue(h.ui.pendingPolicyDeviceIds.isEmpty())
                assertTrue(h.ui.detailFeedback.isEmpty())
                assertEquals(0, h.mutations)
            }
        }
    }

    @Test
    fun grantSurvivesRenamesButStopsWhenTheDurationChangesDuringBackoff() = runHarness { h ->
        val device = ownedDevice()
        val prompt = CompletableDeferred<Unit>()
        h.service.reverifyHandler = { prompt.await() }
        h.service.setServiceAccessHandler = { _, _, _ -> throw httpError(429, retryAfter = 9) }
        openWith(h, device)
        runStep { h.model.changePolicy(device.id, grant) }
        refresh(h, listOf(device.copy(displayName = "Studio")))
        runStep { prompt.complete(Unit) }
        val request = Triple(device.id, RemoteDeviceAccessTarget.CONTROL, grant)
        assertEquals(listOf(request), h.service.policyCalls)
        advanceTimeBy(1_000)
        refresh(h, listOf(device.copy(displayName = "Office")))
        advanceTimeBy(8_000)
        runCurrent()
        assertEquals(listOf(request, request), h.service.policyCalls)
        advanceTimeBy(1_000)
        refresh(h, listOf(device.copy(accessDurations = listOf("1h"))))
        advanceTimeBy(8_000)
        runCurrent()
        assertEquals(listOf(request, request), h.service.policyCalls)
        assertEquals(1, h.service.reverifyCalls)
        assertTrue(h.ui.pendingPolicyDeviceIds.isEmpty())
    }

    @Test
    fun losingGrantPermissionAfterDispatchDoesNotHideTheResponse() = runHarness { h ->
        val device = ownedDevice()
        val response = CompletableDeferred<Unit>()
        h.service.setServiceAccessHandler = { _, _, _ -> response.await() }
        openWith(h, device)
        runStep { h.model.changePolicy(device.id, grant) }
        assertEquals(1, h.service.policyCalls.size)
        refresh(h, listOf(sharedDevice(id = device.id)))
        runStep { response.completeExceptionally(httpError(500)) }
        assertEquals(
            RemoteDeviceFeedbackKind.PolicySaveFailed,
            h.ui.detailFeedback.single().value.kind,
        )
        assertTrue(h.ui.pendingPolicyDeviceIds.isEmpty())
    }

    @Test
    fun revocationAndStoppingForwardingDoNotRequireGrantPermission() = runHarness { h ->
        val shared = sharedDevice().copy(accessDurations = emptyList())
        val network =
            shared.copy(id = "network", services = listOf(forwarding), resourcePolicy = null)
        openWith(h, shared, network)
        runStep { h.model.changePolicy(shared.id, Ask) }
        runStep { h.model.changePolicy(shared.id, Deny) }
        runStep { h.model.changePolicy(network.id, StopNetwork) }
        assertEquals(listOf(Ask, Deny, StopNetwork), h.service.policyCalls.map { it.third })
        assertEquals(0, h.service.reverifyCalls)
    }

    @Test
    fun stopNetworkDoesNotRetryOverANewerBlock() = runHarness { h ->
        val first = ownedDevice(id = "first", services = listOf(forwarding))
        val second = first.copy(id = "second")
        openWith(h, first, second)
        h.service.setServiceAccessHandler = { _, _, _ -> throw httpError(429, retryAfter = 9) }
        runStep {
            h.model.changePolicy(first.id, StopNetwork)
            h.model.changePolicy(second.id, StopNetwork)
        }
        assertEquals(listOf(first.id, second.id), h.service.policyCalls.map { it.first })
        val blocked = forwarding.copy(action = RemoteDevicePolicyAction.DENY)
        refresh(
            h,
            listOf(first.copy(services = listOf(blocked)), second.copy(unifiedAccess = true)),
        )
        h.service.setServiceAccessHandler = { _, _, _ -> }
        advanceTimeBy(9_000)
        runCurrent()
        assertEquals(listOf(first.id, second.id, second.id), h.service.policyCalls.map { it.first })
        assertEquals(0, h.service.reverifyCalls)
        assertTrue(h.ui.pendingPolicyDeviceIds.isEmpty())
    }
}

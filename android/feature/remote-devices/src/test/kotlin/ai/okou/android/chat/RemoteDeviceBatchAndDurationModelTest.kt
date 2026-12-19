package ai.okou.android.chat

import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceBatchAndDurationModelTest : RemoteDeviceActionFixture() {
    @Test
    fun batchCapabilitySurvivesUnrelatedSingleCardAndFailedRefreshes() = runFixture { fixture ->
        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
        val single = serviceRequest(RemoteDeviceService.CONTROL)
        val batch = batchRequest(single)

        fixture.activate(single, batch)
        assertTrue(fixture.state(batch).canAllow)

        // Deactivating the batch card while the single card refreshes must not clobber
        // batchesEnabled.
        fixture.model.deactivate(batch)
        fixture.emitDirectoryChange()
        fixture.activate(batch)
        assertTrue(fixture.state(batch).canAllow)

        // A failing refresh must also retain the last confirmed batch capability.
        var failRead = true
        val original = fixture.readDirectory
        fixture.readDirectory = {
            if (failRead) throw httpError(503, retryAfterSeconds = 0)
            original()
        }
        fixture.emitDirectoryChange()
        fixture.advance(10.seconds)
        assertEquals(DirectoryStatus.Failed, fixture.directoryStatus)
        assertEquals(Status.Ready, fixture.status(batch))
        assertTrue(fixture.state(batch).hasLoadedDirectory)

        failRead = false
        fixture.emitDirectoryChange()
        assertTrue(fixture.state(batch).canAllow)
    }

    @Test
    fun batchSwitchCheckUsesBoundedRetryOnTransientFailure() = runFixture { fixture ->
        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
        val batch = batchRequest(serviceRequest(RemoteDeviceService.CONTROL))
        var attempts = 0
        fixture.readBatchesEnabled = {
            attempts++
            if (attempts < 3) throw httpError(503, retryAfterSeconds = 0)
            true
        }

        fixture.model.activate(batch)
        fixture.advance(10.seconds)

        assertEquals(3, attempts)
        assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
        assertTrue(fixture.state(batch).canAllow)
    }

    @Test
    fun batchCardAfterSingleCardLoadWaitsForBatchSwitchBeforeProjectingAvailability() =
        runFixture { fixture ->
            fixture.servicePolicies =
                listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
            val single = serviceRequest(RemoteDeviceService.CONTROL)
            val batch = batchRequest(single)
            val switchGate = CompletableDeferred<Boolean>()
            fixture.readBatchesEnabled = { switchGate.await() }

            fixture.activate(single)
            assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
            assertTrue(fixture.state(single).canAllow)

            // Even before activate(batch) completes, an unresolved batch switch does not flash
            // Unavailable.
            val beforeSwitch = fixture.state(batch)
            assertEquals(Status.Ready, beforeSwitch.status)
            assertFalse(beforeSwitch.hasLoadedDirectory)

            fixture.model.activate(batch)
            fixture.run()
            assertEquals(Status.Ready, fixture.status(batch))
            assertFalse(fixture.state(batch).hasLoadedDirectory)

            switchGate.complete(true)
            fixture.run()
            assertTrue(fixture.state(batch).hasLoadedDirectory)
            assertTrue(fixture.state(batch).canAllow)
        }

    @Test
    fun batchCardWithAlreadyActiveGrantWaitsForBatchSwitchBeforeProjectingAllowed() =
        runFixture { fixture ->
            fixture.servicePolicies =
                listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ALLOW))
            val single = serviceRequest(RemoteDeviceService.CONTROL)
            val batch = batchRequest(single)
            val switchGate = CompletableDeferred<Boolean>()
            fixture.readBatchesEnabled = { switchGate.await() }

            fixture.activate(single)
            assertEquals(Status.Allowed, fixture.status(single))

            val beforeSwitch = fixture.state(batch)
            assertEquals(Status.Ready, beforeSwitch.status)
            assertFalse(beforeSwitch.canContinue)

            fixture.model.activate(batch)
            fixture.run()
            assertEquals(Status.Ready, fixture.status(batch))

            switchGate.complete(false)
            fixture.run()
            assertEquals(Status.Unavailable, fixture.status(batch))
        }

    @Test
    fun selectedDurationPersistsAcrossOffscreenDeactivateAndResetsOnClearOrGrant() =
        runFixture { fixture ->
            fixture.servicePolicies =
                listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
            val card = serviceRequest(RemoteDeviceService.EXEC, callbackPrompt = null)

            fixture.activate(card)
            assertEquals("1h", fixture.state(card).selectedDuration)

            fixture.model.selectDuration(card, "24h")
            assertEquals("24h", fixture.state(card).selectedDuration)

            fixture.model.deactivate(card)
            fixture.activate(card)
            assertEquals("24h", fixture.state(card).selectedDuration)

            fixture.model.clearChosenDuration(card)
            assertEquals("1h", fixture.state(card).selectedDuration)

            fixture.model.selectDuration(card, "7d")
            assertEquals("7d", fixture.state(card).selectedDuration)
            fixture.model.allow(card, "7d")
            fixture.run()
            assertEquals(Status.Allowed, fixture.status(card))
            assertEquals("1h", fixture.state(card).selectedDuration)
        }

    private fun batchRequest(single: RemoteDeviceRequest): RemoteDeviceRequest {
        val item =
            RemoteBatchItem(
                single.deviceId,
                RemoteDeviceService.CONTROL,
                single.reason,
                listOf(RemoteDeviceService.EXEC),
            )
        return single.copy(actionId = "batch-action", batch = RemoteBatch("[]", listOf(item)))
    }
}

package ai.okou.android.chat

import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.remotedevices.RemoteDeviceDuration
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
            assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).selectedDuration)

            fixture.model.selectDuration(card, RemoteDeviceDuration.HOURS_24)
            assertEquals(RemoteDeviceDuration.HOURS_24, fixture.state(card).selectedDuration)

            fixture.model.deactivate(card)
            fixture.activate(card)
            assertEquals(RemoteDeviceDuration.HOURS_24, fixture.state(card).selectedDuration)

            fixture.model.clearChosenDuration(card)
            assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).selectedDuration)

            fixture.model.selectDuration(card, RemoteDeviceDuration.DAYS_7)
            assertEquals(RemoteDeviceDuration.DAYS_7, fixture.state(card).selectedDuration)
            fixture.model.allow(card, RemoteDeviceDuration.DAYS_7)
            fixture.run()
            assertEquals(Status.Allowed, fixture.status(card))
            assertFalse(fixture.state(card).canContinue)
            assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).selectedDuration)
        }

    @Test
    fun permanentlyUnavailableBatchDoesNotBlockNextBatchCapabilityCheck() = runFixture { fixture ->
        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
        val single = serviceRequest(RemoteDeviceService.CONTROL)
        // Same key as single makes this batch permanently unavailable on activate().
        val conflictingBatch = batchRequest(single).copy(actionId = single.actionId)
        val validBatch = batchRequest(single).copy(actionId = "valid-batch-action")

        fixture.activate(single)
        assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)

        fixture.activate(conflictingBatch)
        assertEquals(Status.Unavailable, fixture.status(conflictingBatch))

        fixture.activate(validBatch)
        assertTrue(fixture.state(validBatch).hasLoadedDirectory)
        assertTrue(fixture.state(validBatch).canAllow)
    }

    @Test
    fun continueAccessResetsChosenDurationAfterExternalGrant() = runFixture { fixture ->
        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
        val card = serviceRequest(RemoteDeviceService.EXEC)

        fixture.activate(card)
        fixture.model.selectDuration(card, RemoteDeviceDuration.HOURS_24)
        assertEquals(RemoteDeviceDuration.HOURS_24, fixture.state(card).selectedDuration)

        // Grant externally, fail follow-up, then revoke -> duration resets to default 1h.
        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ALLOW))
        fixture.emitDirectoryChange()
        assertEquals(Status.Allowed, fixture.status(card))
        assertTrue(fixture.state(card).canContinue)

        fixture.beforeSend = { throw networkError() }
        fixture.continueAccess(card)
        assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).selectedDuration)

        fixture.servicePolicies =
            listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
        fixture.emitDirectoryChange()
        assertEquals(Status.Ready, fixture.status(card))
        assertEquals(RemoteDeviceDuration.HOUR_1, fixture.state(card).selectedDuration)
    }

    @Test
    fun batchSwitchFailureDoesNotBreakSiblingSingleCardAndResolvesIndependentlyOfDirectoryEpoch() =
        runFixture { fixture ->
            fixture.servicePolicies =
                listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
            val single = serviceRequest(RemoteDeviceService.EXEC, callbackPrompt = null)
            val batch = batchRequest(serviceRequest(RemoteDeviceService.CONTROL))

            // A failing batch switch check must leave sibling single cards ready and usable.
            fixture.readBatchesEnabled = { throw httpError(503, retryAfterSeconds = 0) }
            fixture.model.activate(single)
            fixture.model.activate(batch)
            fixture.advance(10.seconds)

            assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
            assertTrue(fixture.state(single).canAllow)
            assertFalse(fixture.state(single).directoryFailed)
            assertTrue(fixture.state(batch).directoryFailed)
            assertFalse(fixture.state(batch).hasLoadedDirectory)
            assertFalse(fixture.state(batch).canAllow)

            // Recovering the batch switch while a sibling single-card approval advances
            // directoryEpoch still publishes batch capability cleanly.
            val approvalGate = CompletableDeferred<Unit>()
            val switchStarted = CompletableDeferred<Unit>()
            val switchGate = CompletableDeferred<Boolean>()
            fixture.beforeServiceGrant = { approvalGate.await() }
            fixture.readBatchesEnabled = {
                switchStarted.complete(Unit)
                switchGate.await()
            }

            fixture.model.allow(single, RemoteDeviceDuration.HOUR_1)
            fixture.run()
            fixture.emitDirectoryChange()
            switchStarted.await()

            approvalGate.complete(Unit)
            fixture.run()

            switchGate.complete(true)
            fixture.run()

            assertEquals(DirectoryStatus.Ready, fixture.directoryStatus)
            assertTrue(fixture.state(batch).hasLoadedDirectory)
            assertEquals(Status.Allowed, fixture.status(batch))
            assertTrue(fixture.state(batch).canContinue)
        }

    @Test
    fun forbidden403EvictsCachedDirectoryAndBatchSwitchAndStopsPendingRefreshes() =
        runFixture { fixture ->
            fixture.servicePolicies =
                listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
            val single = serviceRequest(RemoteDeviceService.CONTROL)
            val batch = batchRequest(single)
            fixture.activate(single, batch)
            assertTrue(fixture.state(single).canAllow)
            assertTrue(fixture.state(batch).canAllow)

            val directoryGate = CompletableDeferred<Unit>()
            val switchGate = CompletableDeferred<Unit>()
            var directoryCalls = 0
            var switchCalls = 0
            fixture.readDirectory = {
                directoryCalls++
                directoryGate.await()
                throw httpError(403)
            }
            fixture.readBatchesEnabled = {
                switchCalls++
                switchGate.await()
                throw httpError(403)
            }
            fixture.emitDirectoryChange()
            fixture.run()
            // Overlapping invalidation during in-flight 403 must be dropped once 403 settles.
            fixture.emitDirectoryChange()
            directoryGate.complete(Unit)
            switchGate.complete(Unit)
            fixture.run()

            assertEquals(1, directoryCalls)
            assertEquals(1, switchCalls)
            assertEquals(DirectoryStatus.Failed, fixture.directoryStatus)
            assertFalse(fixture.state(single).hasLoadedDirectory)
            assertFalse(fixture.state(single).canAllow)
            assertFalse(fixture.state(batch).hasLoadedDirectory)
            assertFalse(fixture.state(batch).canAllow)
        }

    @Test
    fun emptyDurationIntersectionResolvesToUnavailableUnlessAlreadyActive() =
        runFixture { fixture ->
            val secondDeviceId = "22222222-2222-4222-8222-222222222222"
            var secondAction = RemoteWireAction.ASK
            var firstAction = RemoteWireAction.ASK
            fixture.readDirectory = {
                RemoteDeviceDirectorySnapshot(
                    listOf(
                        RemoteDeviceDirectoryEntry(
                            id = fixture.request.deviceId,
                            displayName = "Alpha Mac",
                            accessAllowed = true,
                            batchAccess = true,
                            services = listOf(servicePolicy(RemoteWireService.EXEC, firstAction)),
                            accessDurations = listOf("1h"),
                        ),
                        RemoteDeviceDirectoryEntry(
                            id = secondDeviceId,
                            displayName = "Beta Mac",
                            accessAllowed = true,
                            batchAccess = true,
                            services = listOf(servicePolicy(RemoteWireService.EXEC, secondAction)),
                            accessDurations = listOf("24h"),
                        ),
                    ),
                )
            }
            val firstItem =
                RemoteBatchItem(
                    fixture.request.deviceId,
                    RemoteDeviceService.CONTROL,
                    "Build",
                    listOf(RemoteDeviceService.EXEC),
                )
            val secondItem =
                RemoteBatchItem(
                    secondDeviceId,
                    RemoteDeviceService.CONTROL,
                    "Test",
                    listOf(RemoteDeviceService.EXEC),
                )
            val batch =
                serviceRequest(RemoteDeviceService.CONTROL)
                    .copy(
                        actionId = "disjoint-batch",
                        batch = RemoteBatch("[]", listOf(firstItem, secondItem)),
                    )

            fixture.activate(batch)
            assertEquals(Status.Unavailable, fixture.status(batch))
            assertTrue(fixture.state(batch).durations.isEmpty())
            assertFalse(fixture.state(batch).canAllow)

            // Single device with empty accessDurations also becomes Unavailable when not active,
            // and Allowed when already granted.
            val single = serviceRequest(RemoteDeviceService.EXEC)
            fixture.readDirectory = {
                RemoteDeviceDirectorySnapshot(
                    listOf(
                        RemoteDeviceDirectoryEntry(
                            id = fixture.request.deviceId,
                            displayName = "Alpha Mac",
                            accessAllowed = true,
                            services = listOf(servicePolicy(RemoteWireService.EXEC, firstAction)),
                            accessDurations = emptyList(),
                        ),
                    ),
                )
            }
            fixture.emitDirectoryChange()
            fixture.activate(single)
            assertEquals(Status.Unavailable, fixture.status(single))

            firstAction = RemoteWireAction.ALLOW
            fixture.emitDirectoryChange()
            assertEquals(Status.Allowed, fixture.status(single))
            assertTrue(fixture.state(single).canContinue)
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

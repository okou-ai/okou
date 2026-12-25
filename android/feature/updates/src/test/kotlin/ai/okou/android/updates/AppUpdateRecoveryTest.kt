package ai.okou.android.updates

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import java.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdateRecoveryTest {
    private fun pendingVerification(
        setup: ControlledUpdates.() -> Unit,
    ): Pair<ControlledUpdates, CompletableDeferred<Unit>> {
        val gate = CompletableDeferred<Unit>()
        val service = ControlledUpdates().apply(setup)
        service.heldRecovery = gate
        return service to gate
    }

    @Test
    fun strongerRejectionSurvivesRestartBeforeApkVerificationFinishes() = runTest {
        val selected = updateRelease()
        val latest = updateRelease("0.14.0")
        val saved = UpdateRecord("0.12.0", UpdateInfo(null, selected), target = selected)
        val store = MemoryUpdateStore(saved)
        val (service, verification) =
            pendingVerification {
                downloaded = File("verified.apk")
                response = UpdateInfo(null, latest)
            }
        createOwner(service, store).use { owner ->
            runCurrent()
            assertEquals(listOf(selected), service.recoveredReleases)
            requireNow(owner, latest.version)
            assertTrue(owner.required.value)
            assertEquals(latest.version, owner.ui.minimum)
            assertNull(owner.ui.selectedRelease)
            assertFalse(owner.ui.canInstall)
            assertEquals(0, service.checks)
            assertEquals(1, store.saveAttempts)
            assertEquals(1, store.saves)
            val expected = saved.copy(blocked = true, minimum = latest.version, target = null)
            assertEquals(expected, store.record)

            requireNow(owner, latest.version)
            assertEquals(1, store.saveAttempts)
            assertEquals(1, store.saves)

            createOwner(ControlledUpdates(), MemoryUpdateStore(store.record)).use { restarted ->
                runCurrent()
                assertTrue(restarted.ui.required)
                assertEquals(latest.version, restarted.ui.minimum)
                assertNull(restarted.ui.selectedRelease)
            }

            release(verification)
            assertNull(owner.installationFile(selected))
            assertEquals(UpdateTransfer.Idle, owner.ui.transfer)
            assertEquals(latest, owner.ui.candidate)
            assertTrue(owner.ui.canDownload)
            assertEquals(1, service.checks)
            assertEquals(2, store.saveAttempts)
            assertEquals(2, store.saves)
            assertTrue(store.record!!.blocked)
            assertEquals(latest.version, store.record!!.minimum)
            assertNull(store.record!!.target)
        }
    }

    @Test
    fun retiredVerificationCannotFailTheEligibleCandidate() = runTest {
        val selected = updateRelease()
        val latest = updateRelease("0.14.0")
        val store =
            MemoryUpdateStore(UpdateRecord("0.12.0", UpdateInfo(null, latest), target = selected))
        val (service, verification) =
            pendingVerification { recoverFailure = UpdateProblem.Integrity }
        createOwner(service, store).use { owner ->
            runCurrent()
            requireNow(owner, latest.version)
            assertEquals(latest, owner.ui.displayedRelease)
            assertFalse(owner.download(latest))
            release(verification)
            assertNull(owner.ui.problem)
            assertTrue(owner.ui.canDownload)
            assertEquals(0, service.checks)
        }
    }

    @Test
    fun rejectionDuringLoadMergesTheStrongerFloorAndKeepsAnEligiblePackage() = runTest {
        val selected = updateRelease("0.14.0")
        val optional =
            UpdateRecord("0.12.0", UpdateInfo(null, selected), checkedAt = 123, target = selected)
        for (saved in listOf(optional, optional.copy(blocked = true, minimum = selected.version))) {
            val load = CompletableDeferred<Unit>()
            val store = MemoryUpdateStore(saved).apply { heldLoad = load }
            val (service, verification) = pendingVerification { downloaded = File("verified.apk") }
            createOwner(service, store).use { owner ->
                runCurrent()
                requireNow(owner, "0.13.0")
                assertTrue(owner.ui.required)
                assertEquals("0.13.0", owner.ui.minimum)
                assertEquals(saved, store.record)

                release(load)
                val minimum = saved.minimum ?: "0.13.0"
                assertEquals(saved.copy(blocked = true, minimum = minimum), store.record)
                val expectedSaves = if (saved.blocked && saved.minimum == selected.version) 0 else 1
                assertEquals(expectedSaves, store.saveAttempts)
                assertEquals(expectedSaves, store.saves)
                assertEquals(minimum, owner.ui.minimum)
                assertEquals(selected, owner.ui.selectedRelease)
                assertFalse(owner.ui.canInstall)
                release(verification)
                assertEquals(File("verified.apk"), owner.installationFile(selected))
                assertEquals(0, service.checks)
            }
        }
    }

    @Test
    fun slowRequirementSaveDoesNotRepeatTheVisibleStartupCheck() = runTest {
        val selected = updateRelease()
        val info = UpdateInfo(null, selected)
        val saved = UpdateRecord("0.12.0", info, checkedAt = 999_000, target = selected)
        val save = CompletableDeferred<Unit>()
        val store = MemoryUpdateStore(saved).apply { heldSave = save }
        val (service, verification) =
            pendingVerification { checkRejection = ApiFailure.Http(403, null, null, null) }
        createOwner(service, store).use { owner ->
            startWindow(owner)
            requireNow(owner, "0.14.0")
            assertEquals(0, service.checks)
            release(verification)
            assertEquals(UpdateCheck.Failed, owner.ui.check)
            assertEquals(1, service.checks)

            release(save)
            val expected = saved.copy(blocked = true, minimum = "0.14.0", target = null)
            assertEquals(expected, store.record)
            advanceTimeBy(600_000)
            assertEquals(1, service.checks)
            runCurrent()
            assertEquals(2, service.checks)
            owner.windowStopped()
        }
    }

    @Test
    fun failedLoadReleasesThePendingRequirementWrite() = runTest {
        val load = CompletableDeferred<Unit>()
        val store = MemoryUpdateStore().apply { heldLoad = load }
        createOwner(ControlledUpdates().apply { failCheck = true }, store).use { owner ->
            requireNow(owner, "0.13.0")
            load.completeExceptionally(IOException("disk"))
            runCurrent()
            assertTrue(owner.ui.required)
            assertEquals(UpdateProblem.Storage, owner.ui.problem)
            assertEquals(UpdateRecord("0.12.0", blocked = true, minimum = "0.13.0"), store.record)
            assertEquals(1, store.saveAttempts)
            assertEquals(1, store.saves)
        }
    }

    @Test
    fun discoveryRetirementFreshnessAndRepeatedRejectionsAvoidDuplicateSaves() = runTest {
        val selected = updateRelease()
        val latest = updateRelease("0.14.0")
        val service = ControlledUpdates()
        val store = MemoryUpdateStore()
        createOwner(service, store).use { owner ->
            owner.check()
            runCurrent()
            assertEquals(1, store.saveAttempts)
            assertEquals(1, store.saves)

            assertTrue(owner.download(selected))
            runCurrent()
            assertEquals(2, store.saveAttempts)
            assertEquals(2, store.saves)
            assertEquals(selected, store.record?.target)
            service.progress!!(500)
            val staleProgress = service.progress!!

            advanceClockBy(1_000)
            owner.check()
            runCurrent()
            assertEquals(3, store.saveAttempts)
            assertEquals(3, store.saves)
            assertEquals(1_001_000L, store.record?.checkedAt)
            assertEquals(selected, store.record?.target)
            assertTrue(owner.ui.transfer is UpdateTransfer.Downloading)

            advanceClockBy(1_000)
            service.response = UpdateInfo(latest.version, latest)
            owner.check()
            runCurrent()
            assertEquals(4, store.saveAttempts)
            assertEquals(4, store.saves)
            assertTrue(owner.ui.required)
            assertEquals(latest.version, owner.ui.minimum)
            assertEquals(UpdateTransfer.Idle, owner.ui.transfer)
            staleProgress(1_000)
            assertEquals(UpdateTransfer.Idle, owner.ui.transfer)
            assertEquals(
                UpdateRecord(
                    "0.12.0",
                    UpdateInfo(latest.version, latest),
                    blocked = true,
                    minimum = latest.version,
                    checkedAt = 1_002_000L,
                    target = null,
                ),
                store.record,
            )
        }
        createOwner(ControlledUpdates(), MemoryUpdateStore(store.record)).use { restarted ->
            runCurrent()
            assertTrue(restarted.ui.required)
            assertEquals(latest.version, restarted.ui.minimum)
            assertEquals(latest, restarted.ui.candidate)
            assertNull(restarted.ui.selectedRelease)
        }

        val optional = UpdateRecord("0.12.0", UpdateInfo(null, latest), checkedAt = 500)
        val burstStore = MemoryUpdateStore(optional)
        val burstService = ControlledUpdates().apply { response = UpdateInfo(null, latest) }
        createOwner(burstService, burstStore).use { owner ->
            runCurrent()
            repeat(5) { owner.requireUpdate(RequiredUpdate(latest.version)) }
            runCurrent()
            assertTrue(owner.ui.required)
            assertEquals(latest.version, owner.ui.minimum)
            assertEquals(0, burstService.checks)
            assertEquals(1, burstStore.saveAttempts)
            assertEquals(1, burstStore.saves)
            val expected = optional.copy(blocked = true, minimum = latest.version)
            assertEquals(expected, burstStore.record)
        }
        val restartStore = MemoryUpdateStore(burstStore.record)
        createOwner(ControlledUpdates(), restartStore).use { restarted ->
            runCurrent()
            assertTrue(restarted.ui.required)
            assertEquals(latest.version, restarted.ui.minimum)
            requireNow(restarted, latest.version)
            assertEquals(0, restartStore.saveAttempts)
            assertEquals(0, restartStore.saves)
        }
    }

    @Test
    fun heldAndFailedSavesSuppressIdenticalRejectionsAndRetryOrAdvanceStrongerFloors() = runTest {
        val candidate = updateRelease("0.20.0")
        val initial = UpdateRecord("0.12.0", UpdateInfo(null, candidate), checkedAt = 500)
        val store = MemoryUpdateStore(initial)
        val service = ControlledUpdates().apply { response = UpdateInfo(null, candidate) }
        createOwner(service, store).use { owner ->
            runCurrent()

            val firstSave = CompletableDeferred<Unit>()
            store.heldSave = firstSave
            requireNow(owner, "0.14.0")
            assertTrue(owner.ui.required)
            assertEquals("0.14.0", owner.ui.minimum)
            assertEquals(1, store.saveAttempts)
            assertEquals(0, store.saves)
            repeat(3) { requireNow(owner, "0.14.0") }
            assertEquals(1, store.saveAttempts)
            assertEquals(0, store.saves)
            store.heldSave = null
            release(firstSave)
            assertEquals(1, store.saveAttempts)
            assertEquals(1, store.saves)
            assertEquals("0.14.0", store.record?.minimum)

            val secondSave = CompletableDeferred<Unit>()
            store.heldSave = secondSave
            requireNow(owner, "0.15.0")
            assertEquals("0.15.0", owner.ui.minimum)
            assertEquals(2, store.saveAttempts)
            assertEquals(1, store.saves)
            requireNow(owner, "0.16.0")
            requireNow(owner, "0.16.0")
            assertEquals("0.16.0", owner.ui.minimum)
            assertEquals(2, store.saveAttempts)
            assertEquals(1, store.saves)
            store.heldSave = null
            release(secondSave)
            assertEquals(3, store.saveAttempts)
            assertEquals(3, store.saves)
            assertEquals("0.16.0", store.record?.minimum)

            val failingHeldSave = CompletableDeferred<Unit>()
            store.heldSave = failingHeldSave
            requireNow(owner, "0.17.0")
            assertEquals("0.17.0", owner.ui.minimum)
            assertEquals(4, store.saveAttempts)
            assertEquals(3, store.saves)
            store.heldSave = null
            requireNow(owner, "0.17.0")
            assertEquals(4, store.saveAttempts)
            assertEquals(3, store.saves)
            assertTrue(failingHeldSave.completeExceptionally(IOException("disk")))
            runCurrent()
            assertEquals(5, store.saveAttempts)
            assertEquals(4, store.saves)
            assertEquals("0.17.0", store.record?.minimum)
            requireNow(owner, "0.17.0")
            assertEquals(5, store.saveAttempts)
            assertEquals(4, store.saves)

            store.fail = true
            requireNow(owner, "0.18.0")
            assertEquals("0.18.0", owner.ui.minimum)
            assertEquals(6, store.saveAttempts)
            assertEquals(4, store.saves)
            assertEquals("0.17.0", store.record?.minimum)
            store.fail = false
            requireNow(owner, "0.19.0")
            assertEquals("0.19.0", owner.ui.minimum)
            assertEquals(7, store.saveAttempts)
            assertEquals(5, store.saves)
            assertEquals("0.19.0", store.record?.minimum)
            requireNow(owner, "0.19.0")
            assertEquals(7, store.saveAttempts)
            assertEquals(5, store.saves)
            assertEquals(0, service.checks)
        }
        createOwner(ControlledUpdates(), MemoryUpdateStore(store.record)).use { restarted ->
            runCurrent()
            assertTrue(restarted.ui.required)
            assertEquals("0.19.0", restarted.ui.minimum)
            assertEquals(candidate, restarted.ui.candidate)
        }
    }
}

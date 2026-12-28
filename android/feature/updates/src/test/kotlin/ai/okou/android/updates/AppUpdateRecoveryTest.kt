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
            store.assertSaves(1)
            val expected = saved.copy(blocked = true, minimum = latest.version, target = null)
            assertEquals(expected, store.record)

            requireNow(owner, latest.version)
            store.assertSaves(1)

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
            store.assertSaves(2)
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
                store.assertSaves(expectedSaves)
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
            store.assertSaves(1)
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
            store.assertSaves(1)

            assertTrue(owner.download(selected))
            runCurrent()
            store.assertSaves(2)
            assertEquals(selected, store.record?.target)
            service.progress!!(500)
            val staleProgress = service.progress!!

            advanceClockBy(1_000)
            owner.check()
            runCurrent()
            store.assertSaves(3)
            assertEquals(1_001_000L, store.record?.checkedAt)
            assertEquals(selected, store.record?.target)
            assertTrue(owner.ui.transfer is UpdateTransfer.Downloading)

            advanceClockBy(1_000)
            service.response = UpdateInfo(latest.version, latest)
            owner.check()
            runCurrent()
            store.assertSaves(4)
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
    fun requiredUpdateKeepsTheSaveErrorUntilTheStrongestMinimumIsStored() = runTest {
        val service = ControlledUpdates()
        val store = MemoryUpdateStore().apply { fail = true }
        createOwner(service, store).use { owner ->
            requireNow(owner, "0.13.0")
            assertEquals(UpdateProblem.Storage, owner.ui.problem)
            assertNull(store.record)

            store.fail = false
            val discoverySave = CompletableDeferred<Unit>()
            store.heldSave = discoverySave
            service.response = UpdateInfo(null, updateRelease("0.14.0"))
            advanceClockBy(1_000)
            owner.check()
            runCurrent()

            val strongerSave = CompletableDeferred<Unit>()
            store.heldSave = strongerSave
            requireNow(owner, "0.14.0")
            release(discoverySave)
            assertEquals("0.13.0", store.record?.minimum)
            assertEquals("0.14.0", owner.ui.minimum)
            assertEquals(UpdateProblem.Storage, owner.ui.problem)

            release(strongerSave)
            assertTrue(owner.ui.required)
            assertTrue(owner.ui.canDownload)
            assertNull(owner.ui.problem)
            assertTrue(store.record!!.blocked)
            assertEquals("0.14.0", store.record?.minimum)
            assertEquals(service.response, store.record?.info)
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
            store.assertSaves(1, completed = 0)
            repeat(3) { requireNow(owner, "0.14.0") }
            store.assertSaves(1, completed = 0)
            store.heldSave = null
            release(firstSave)
            store.assertSaves(1)
            assertEquals("0.14.0", store.record?.minimum)

            val secondSave = CompletableDeferred<Unit>()
            store.heldSave = secondSave
            requireNow(owner, "0.15.0")
            assertEquals("0.15.0", owner.ui.minimum)
            store.assertSaves(2, completed = 1)
            requireNow(owner, "0.16.0")
            requireNow(owner, "0.16.0")
            assertEquals("0.16.0", owner.ui.minimum)
            store.assertSaves(2, completed = 1)
            store.heldSave = null
            release(secondSave)
            store.assertSaves(3)
            assertEquals("0.16.0", store.record?.minimum)

            val failingHeldSave = CompletableDeferred<Unit>()
            store.heldSave = failingHeldSave
            requireNow(owner, "0.17.0")
            assertEquals("0.17.0", owner.ui.minimum)
            store.assertSaves(4, completed = 3)
            store.heldSave = null
            requireNow(owner, "0.17.0")
            store.assertSaves(4, completed = 3)
            assertTrue(failingHeldSave.completeExceptionally(IOException("disk")))
            runCurrent()
            store.assertSaves(5, completed = 4)
            assertEquals("0.17.0", store.record?.minimum)
            requireNow(owner, "0.17.0")
            store.assertSaves(5, completed = 4)

            store.fail = true
            requireNow(owner, "0.18.0")
            assertEquals("0.18.0", owner.ui.minimum)
            store.assertSaves(6, completed = 4)
            assertEquals("0.17.0", store.record?.minimum)
            store.fail = false
            requireNow(owner, "0.19.0")
            assertEquals("0.19.0", owner.ui.minimum)
            store.assertSaves(7, completed = 5)
            assertEquals("0.19.0", store.record?.minimum)
            requireNow(owner, "0.19.0")
            store.assertSaves(7, completed = 5)
            assertEquals(0, service.checks)
        }
        createOwner(ControlledUpdates(), MemoryUpdateStore(store.record)).use { restarted ->
            runCurrent()
            assertTrue(restarted.ui.required)
            assertEquals("0.19.0", restarted.ui.minimum)
            assertEquals(candidate, restarted.ui.candidate)
        }
    }

    @Test
    fun identityRejectionSurvivesRecreationBeforeAndAfterSameOfferCheck() = runTest {
        val release = updateRelease()
        val rejection = UpdateRejection(release)
        for (recheckBeforeRestart in listOf(false, true)) {
            val store = MemoryUpdateStore()
            val original = ControlledUpdates().apply { response = UpdateInfo(null, release) }
            createOwner(original, store).use { owner ->
                startWindow(owner)
                assertTrue(owner.download(release))
                runCurrent()
                original.transfer.completeExceptionally(UpdateException(UpdateProblem.Identity))
                runCurrent()
                assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
                assertEquals(UpdateProblem.Identity, owner.ui.problem)
                assertFalse(owner.ui.canDownload)
                assertNull(store.record?.target)
                assertEquals(rejection, store.record?.rejected)

                if (recheckBeforeRestart) {
                    owner.check()
                    runCurrent()
                    assertEquals(UpdateCheck.Checked, owner.ui.check)
                    assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
                    assertEquals(UpdateProblem.Identity, owner.ui.problem)
                    assertFalse(owner.ui.canDownload)
                    assertNull(store.record?.target)
                    assertEquals(rejection, store.record?.rejected)
                }
            }

            val recreated = ControlledUpdates().apply { response = UpdateInfo(null, release) }
            createOwner(recreated, store).use { owner ->
                startWindow(owner)
                assertEquals(0, recreated.checks)
                assertEquals(UpdateCheck.Checked, owner.ui.check)
                assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
                assertEquals(UpdateProblem.Identity, owner.ui.problem)
                assertFalse(owner.ui.canDownload)
                assertFalse(owner.download(release))
                runCurrent()
                assertTrue(recreated.downloadedReleases.isEmpty())

                recreated.failCheck = true
                owner.check()
                runCurrent()
                assertEquals(UpdateCheck.Failed, owner.ui.check)
                assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
                assertEquals(UpdateProblem.Identity, owner.ui.problem)
                assertFalse(owner.ui.canDownload)
                assertFalse(owner.download(release))
                runCurrent()
                assertTrue(recreated.downloadedReleases.isEmpty())

                recreated.failCheck = false
                owner.check()
                runCurrent()
                assertEquals(UpdateCheck.Checked, owner.ui.check)
                assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
                assertEquals(UpdateProblem.Identity, owner.ui.problem)
                assertFalse(owner.ui.canDownload)
                assertFalse(owner.download(release))
                runCurrent()
                assertTrue(recreated.downloadedReleases.isEmpty())
            }
        }

        val staleRecord =
            UpdateRecord(
                "0.12.0",
                UpdateInfo(null, release),
                checkedAt = 1_000_000L,
                target = release,
                rejected = rejection,
            )
        val staleService = ControlledUpdates().apply { downloaded = File("stale.apk") }
        createOwner(staleService, MemoryUpdateStore(staleRecord)).use { owner ->
            runCurrent()
            assertTrue(staleService.recoveredReleases.isEmpty())
            assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
            assertEquals(UpdateProblem.Identity, owner.ui.problem)
            assertFalse(owner.ui.canDownload)
            assertFalse(owner.ui.canInstall)
            assertNull(owner.installationFile(release))
            assertFalse(owner.download(release))
        }
    }

    @Test
    fun replacementReleaseOrChangedInstalledVersionAllowsDownloadAfterRejection() = runTest {
        val rejected = updateRelease()
        val digest = "b".repeat(64)
        val sameVersionDifferentHash =
            rejected.copy(
                sha256 = digest,
                url = "https://static.okou.io/android-updates/releases/0.13.0/$digest.apk",
            )
        val saved =
            UpdateRecord(
                "0.12.0",
                UpdateInfo(null, rejected),
                checkedAt = 1_000_000L,
                rejected = UpdateRejection(rejected),
            )
        for (replacement in listOf(updateRelease("0.14.0"), sameVersionDifferentHash)) {
            val service = ControlledUpdates().apply { response = UpdateInfo(null, replacement) }
            createOwner(service, MemoryUpdateStore(saved)).use { owner ->
                runCurrent()
                assertEquals(UpdateProblem.Identity, owner.ui.problem)
                assertFalse(owner.ui.canDownload)

                owner.check()
                runCurrent()
                assertEquals(UpdateCheck.Checked, owner.ui.check)
                assertEquals(UpdateTransfer.Idle, owner.ui.transfer)
                assertNull(owner.ui.problem)
                assertTrue(owner.ui.canDownload)

                service.response = UpdateInfo(null, rejected)
                owner.check()
                runCurrent()
                assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
                assertEquals(UpdateProblem.Identity, owner.ui.problem)
                assertFalse(owner.ui.canDownload)
                assertFalse(owner.download(rejected))

                service.response = UpdateInfo(null, replacement)
                owner.check()
                runCurrent()
                assertTrue(owner.ui.canDownload)
                service.transfer.complete(File("replacement.apk"))
                assertTrue(owner.download(replacement))
                runCurrent()
                assertEquals(UpdateTransfer.Ready(replacement), owner.ui.transfer)
                assertTrue(owner.ui.canInstall)
                assertEquals(listOf(replacement), service.downloadedReleases)
            }
        }

        val upgradedService =
            ControlledUpdates().apply {
                response = UpdateInfo(null, rejected)
                transfer.complete(File("verified.apk"))
            }
        createOwner(upgradedService, MemoryUpdateStore(saved), version = "0.12.1").use { owner ->
            startWindow(owner)
            assertNull(owner.ui.rejected)
            assertNull(owner.ui.problem)
            assertTrue(owner.ui.canDownload)
            assertTrue(owner.download(rejected))
            runCurrent()
            assertEquals(UpdateTransfer.Ready(rejected), owner.ui.transfer)
            assertEquals(listOf(rejected), upgradedService.downloadedReleases)
        }
    }

    @Test
    fun ordinaryInterruptedTransferStaysRetryableAfterRecreation() = runTest {
        val release = updateRelease()
        val store = MemoryUpdateStore()
        val original = ControlledUpdates().apply { response = UpdateInfo(null, release) }
        createOwner(original, store).use { owner ->
            startWindow(owner)
            assertTrue(owner.download(release))
            runCurrent()
            original.transfer.completeExceptionally(IOException("network"))
            runCurrent()
            assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
            assertEquals(UpdateProblem.Download, owner.ui.problem)
            assertEquals(release, store.record?.target)
            assertNull(store.record?.rejected)
        }

        val recreated =
            ControlledUpdates().apply {
                response = UpdateInfo(null, release)
                transfer.complete(File("verified.apk"))
            }
        createOwner(recreated, store).use { owner ->
            runCurrent()
            assertEquals(UpdateTransfer.Interrupted, owner.ui.transfer)
            assertEquals(UpdateProblem.Interrupted, owner.ui.problem)
            assertTrue(owner.ui.canDownload)
            assertTrue(owner.download(release))
            runCurrent()
            assertEquals(UpdateTransfer.Ready(release), owner.ui.transfer)
            assertEquals(listOf(release), recreated.downloadedReleases)
        }
    }

    @Test
    fun recoveryAndInstallIdentityRejectionsPersistAcrossRecreation() = runTest {
        val release = updateRelease()
        val rejection = UpdateRejection(release)
        val startupStore =
            MemoryUpdateStore(
                UpdateRecord(
                    "0.12.0",
                    UpdateInfo(null, release),
                    checkedAt = 1_000_000L,
                    target = release,
                ),
            )
        val failingRecovery = ControlledUpdates().apply { recoverFailure = UpdateProblem.Identity }
        createOwner(failingRecovery, startupStore).use { owner ->
            runCurrent()
            assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
            assertEquals(UpdateProblem.Identity, owner.ui.problem)
            assertFalse(owner.ui.canDownload)
            assertNull(startupStore.record?.target)
            assertEquals(rejection, startupStore.record?.rejected)
        }
        val afterRecovery = ControlledUpdates().apply { response = UpdateInfo(null, release) }
        createOwner(afterRecovery, startupStore).use { owner ->
            runCurrent()
            assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
            assertEquals(UpdateProblem.Identity, owner.ui.problem)
            assertFalse(owner.ui.canDownload)
            assertFalse(owner.download(release))
            runCurrent()
            assertTrue(afterRecovery.downloadedReleases.isEmpty())
        }

        val installStore = MemoryUpdateStore()
        val installService =
            ControlledUpdates().apply {
                response = UpdateInfo(null, release)
                transfer.complete(File("cached.apk"))
            }
        createOwner(installService, installStore).use { owner ->
            startWindow(owner)
            assertTrue(owner.download(release))
            runCurrent()
            assertEquals(UpdateTransfer.Ready(release), owner.ui.transfer)
            // Cancelling the install caller while persistence is in flight must not drop the save.
            owner.installation.install(release)
            runCurrent()
            val heldSave = CompletableDeferred<Unit>()
            installStore.heldSave = heldSave
            installService.recoverFailure = UpdateProblem.Identity
            val caller = launch { assertNull(owner.installationFile(release)) }
            runCurrent()
            assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
            assertEquals(UpdateProblem.Identity, owner.ui.problem)
            assertNull(owner.installation.attempt)
            caller.cancel()
            runCurrent()
            assertNull(installStore.record?.rejected)
            installStore.heldSave = null
            release(heldSave)
            assertNull(installStore.record?.target)
            assertEquals(rejection, installStore.record?.rejected)
        }
        val afterInstall = ControlledUpdates().apply { response = UpdateInfo(null, release) }
        createOwner(afterInstall, installStore).use { owner ->
            runCurrent()
            assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
            assertEquals(UpdateProblem.Identity, owner.ui.problem)
            assertFalse(owner.ui.canDownload)
            assertFalse(owner.download(release))
            runCurrent()
            assertTrue(afterInstall.downloadedReleases.isEmpty())
        }
    }
}

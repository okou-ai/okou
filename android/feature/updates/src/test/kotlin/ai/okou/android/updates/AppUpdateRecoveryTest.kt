package ai.okou.android.updates

import ai.okou.android.api.ApiFailure
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdateRecoveryTest {
    @Test
    fun strongerRejectionSurvivesRestartBeforeApkVerificationFinishes() = runTest {
        val selected = updateRelease()
        val latest = updateRelease("0.14.0")
        val saved = UpdateRecord("0.12.0", UpdateInfo(null, selected), target = selected)
        val store = MemoryUpdateStore(saved)
        val verification = CompletableDeferred<Unit>()
        val service =
            ControlledUpdates().apply {
                heldRecovery = verification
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
            assertEquals(
                saved.copy(blocked = true, minimum = latest.version, target = null),
                store.record,
            )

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
            MemoryUpdateStore(
                UpdateRecord("0.12.0", UpdateInfo(null, latest), target = selected),
            )
        val verification = CompletableDeferred<Unit>()
        val service =
            ControlledUpdates().apply {
                heldRecovery = verification
                recoverFailure = UpdateProblem.Integrity
            }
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
            UpdateRecord(
                "0.12.0",
                UpdateInfo(null, selected),
                checkedAt = 123,
                target = selected,
            )
        for (saved in listOf(optional, optional.copy(blocked = true, minimum = selected.version))) {
            val load = CompletableDeferred<Unit>()
            val store = MemoryUpdateStore(saved).apply { heldLoad = load }
            val verification = CompletableDeferred<Unit>()
            val service =
                ControlledUpdates().apply {
                    heldRecovery = verification
                    downloaded = File("verified.apk")
                }
            createOwner(service, store).use { owner ->
                runCurrent()
                requireNow(owner, "0.13.0")
                assertTrue(owner.ui.required)
                assertEquals("0.13.0", owner.ui.minimum)
                assertEquals(saved, store.record)

                release(load)
                val minimum = saved.minimum ?: "0.13.0"
                assertEquals(saved.copy(blocked = true, minimum = minimum), store.record)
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
        val saved =
            UpdateRecord(
                "0.12.0",
                UpdateInfo(null, selected),
                checkedAt = 999_000,
                target = selected,
            )
        val save = CompletableDeferred<Unit>()
        val store = MemoryUpdateStore(saved).apply { heldSave = save }
        val verification = CompletableDeferred<Unit>()
        val service =
            ControlledUpdates().apply {
                heldRecovery = verification
                checkRejection = ApiFailure.Http(403, null, null, null)
            }
        createOwner(service, store).use { owner ->
            startWindow(owner)
            requireNow(owner, "0.14.0")
            assertEquals(0, service.checks)
            release(verification)
            assertEquals(UpdateCheck.Failed, owner.ui.check)
            assertEquals(1, service.checks)

            release(save)
            assertEquals(
                saved.copy(blocked = true, minimum = "0.14.0", target = null),
                store.record,
            )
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
        val service = ControlledUpdates().apply { failCheck = true }
        createOwner(service, store).use { owner ->
            requireNow(owner, "0.13.0")
            load.completeExceptionally(IOException("disk"))
            runCurrent()
            assertTrue(owner.ui.required)
            assertEquals(UpdateProblem.Storage, owner.ui.problem)
            assertEquals(UpdateRecord("0.12.0", blocked = true, minimum = "0.13.0"), store.record)
        }
    }
}

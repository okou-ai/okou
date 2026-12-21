package ai.okou.android.updates

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.generated.AndroidUpdates
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
        val saved = UpdateRecord("0.12.0", AndroidUpdates(null, selected), target = selected)
        val store = MemoryUpdateStore(saved)
        val verification = CompletableDeferred<Unit>()
        val service =
            ControlledUpdates().apply {
                heldRecovery = verification
                downloaded = File("verified.apk")
                response = AndroidUpdates(null, latest)
            }
        createOwner(service, store).use { owner ->
            runCurrent()
            assertEquals(listOf(selected), service.recoveredReleases)
            owner.requireUpdate(RequiredUpdate(latest.version))
            runCurrent()
            assertTrue(owner.required.value)
            assertEquals(latest.version, owner.state.value.minimum)
            assertNull(owner.state.value.selectedRelease)
            assertFalse(owner.state.value.canInstall)
            assertEquals(0, service.checks)
            assertEquals(
                saved.copy(blocked = true, minimum = latest.version, target = null),
                store.record,
            )

            createOwner(ControlledUpdates(), MemoryUpdateStore(store.record)).use { restarted ->
                runCurrent()
                assertTrue(restarted.state.value.required)
                assertEquals(latest.version, restarted.state.value.minimum)
                assertNull(restarted.state.value.selectedRelease)
            }

            verification.complete(Unit)
            runCurrent()
            assertNull(owner.installationFile(selected))
            assertEquals(UpdateTransfer.Idle, owner.state.value.transfer)
            assertEquals(latest, owner.state.value.candidate)
            assertTrue(owner.state.value.canDownload)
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
                UpdateRecord("0.12.0", AndroidUpdates(null, latest), target = selected),
            )
        val verification = CompletableDeferred<Unit>()
        val service =
            ControlledUpdates().apply {
                heldRecovery = verification
                recoverFailure = UpdateProblem.Integrity
            }
        createOwner(service, store).use { owner ->
            runCurrent()
            owner.requireUpdate(RequiredUpdate(latest.version))
            runCurrent()
            assertEquals(latest, owner.state.value.displayedRelease)
            assertFalse(owner.download(latest))
            verification.complete(Unit)
            runCurrent()
            assertNull(owner.state.value.problem)
            assertTrue(owner.state.value.canDownload)
            assertEquals(0, service.checks)
        }
    }

    @Test
    fun rejectionDuringLoadMergesTheStrongerFloorAndKeepsAnEligiblePackage() = runTest {
        val selected = updateRelease("0.14.0")
        val optional =
            UpdateRecord(
                "0.12.0",
                AndroidUpdates(null, selected),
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
                owner.requireUpdate(RequiredUpdate("0.13.0"))
                runCurrent()
                assertTrue(owner.state.value.required)
                assertEquals("0.13.0", owner.state.value.minimum)
                assertEquals(saved, store.record)

                load.complete(Unit)
                runCurrent()
                val minimum = saved.minimum ?: "0.13.0"
                assertEquals(saved.copy(blocked = true, minimum = minimum), store.record)
                assertEquals(minimum, owner.state.value.minimum)
                assertEquals(selected, owner.state.value.selectedRelease)
                assertFalse(owner.state.value.canInstall)
                verification.complete(Unit)
                runCurrent()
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
                AndroidUpdates(null, selected),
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
            owner.windowStarted()
            runCurrent()
            owner.requireUpdate(RequiredUpdate("0.14.0"))
            runCurrent()
            assertEquals(0, service.checks)
            verification.complete(Unit)
            runCurrent()
            assertEquals(UpdateCheck.Failed, owner.state.value.check)
            assertEquals(1, service.checks)

            save.complete(Unit)
            runCurrent()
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
            owner.requireUpdate(RequiredUpdate("0.13.0"))
            runCurrent()
            load.completeExceptionally(IOException("disk"))
            runCurrent()
            assertTrue(owner.state.value.required)
            assertEquals(UpdateProblem.Storage, owner.state.value.problem)
            assertEquals(UpdateRecord("0.12.0", blocked = true, minimum = "0.13.0"), store.record)
        }
    }

    private fun TestScope.createOwner(service: ControlledUpdates, store: MemoryUpdateStore) =
        AppUpdates(
            service,
            store,
            "0.12.0",
            35,
            StandardTestDispatcher(testScheduler),
            now = { 1_000_000L + testScheduler.currentTime },
            clock = testScheduler.timeSource,
        )
}

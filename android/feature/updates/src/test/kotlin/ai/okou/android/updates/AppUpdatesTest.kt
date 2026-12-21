package ai.okou.android.updates

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.HttpRejection
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.api.generated.AndroidUpdatesRelease
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdatesTest {
    @Test
    fun policyComparesVersionComponentsAndRespectsTheFloorAndDevice() {
        val release = updateRelease("0.10.0")
        val state =
            UpdateUiState(
                "0.9.0",
                AndroidUpdates("0.10.0", release),
                minimum = "0.10.0",
                transfer = UpdateTransfer.Idle,
                sdk = 35,
            )
        assertTrue(state.available)
        assertTrue(state.canDownload)
        assertFalse(state.copy(installedVersion = "0.10.0").available)
        assertFalse(state.copy(minimum = "0.10.1").canDownload)
        assertFalse(state.copy(sdk = 23).canDownload)
        assertTrue(state.copy(info = AndroidUpdates(null, updateRelease("0.1000.0"))).canDownload)
    }

    @Test
    fun pendingRecoveryKeepsTheSelectedPackageUntilVerificationCompletes() = runTest {
        val selected = updateRelease()
        val latest = updateRelease("0.14.0")
        val store = MemoryUpdateStore()
        val original = ControlledUpdates().apply { transfer.complete(File("verified.apk")) }
        withUpdates(original, store) { owner ->
            checkIdle(owner)
            owner.download(selected)
            advanceUntilIdle()
            original.response = AndroidUpdates(null, latest)
            checkIdle(owner)
        }
        val saved = checkNotNull(store.record)
        for (complete in listOf(false, true)) {
            val recovery =
                ControlledUpdates().apply {
                    if (complete) downloaded = File("verified.apk")
                    heldRecovery = CompletableDeferred()
                }
            withUpdates(recovery, MemoryUpdateStore(saved)) { owner ->
                runCurrent()
                assertTrue(owner.ui.preparing)
                assertFalse(owner.ui.canDownload)
                assertFalse(owner.ui.canInstall)
                assertEquals("0.13.0", owner.ui.displayedRelease!!.version)
                assertEquals("0.14.0", owner.ui.candidate!!.version)
                owner.download(latest)
                assertNull(owner.installationFile(selected))
                runCurrent()
                assertTrue(owner.ui.preparing)
                assertTrue(recovery.downloadedReleases.isEmpty())
                recovery.heldRecovery!!.complete(Unit)
                advanceUntilIdle()
                assertFalse(owner.ui.preparing)
                assertTrue(recovery.downloadedReleases.isEmpty())
                if (complete) {
                    assertEquals(UpdateTransfer.Ready(selected), owner.ui.transfer)
                    assertTrue(owner.ui.canInstall)
                    assertEquals("0.13.0", owner.ui.displayedRelease!!.version)
                    assertNull(owner.installationFile(latest))
                    assertEquals(File("verified.apk"), owner.installationFile(selected))
                } else {
                    assertEquals(UpdateTransfer.Idle, owner.ui.transfer)
                    assertNull(owner.ui.problem)
                    assertTrue(owner.ui.canDownload)
                    assertEquals("0.14.0", owner.ui.displayedRelease!!.version)
                    downloadNow(owner, latest)
                    assertEquals(listOf(latest), recovery.downloadedReleases)
                }
            }
        }
    }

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
        withUpdates(service, store) { owner ->
            runCurrent()
            assertEquals(listOf(selected), service.recoveredReleases)
            owner.requireUpdate(RequiredUpdate(latest.version))
            runCurrent()
            assertTrue(owner.required.value)
            assertEquals(latest.version, owner.ui.minimum)
            assertNull(owner.ui.selectedRelease)
            assertFalse(owner.ui.canInstall)
            assertEquals(0, service.checks)
            assertEquals(
                saved.copy(blocked = true, minimum = latest.version, target = null),
                store.record,
            )

            withUpdates(store = MemoryUpdateStore(store.record)) { restarted ->
                runCurrent()
                assertTrue(restarted.ui.required)
                assertEquals(latest.version, restarted.ui.minimum)
                assertNull(restarted.ui.selectedRelease)
            }

            verification.complete(Unit)
            runCurrent()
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
                UpdateRecord("0.12.0", AndroidUpdates(null, latest), target = selected),
            )
        val verification = CompletableDeferred<Unit>()
        val service =
            ControlledUpdates().apply {
                heldRecovery = verification
                recoverFailure = UpdateProblem.Integrity
            }
        withUpdates(service, store) { owner ->
            runCurrent()
            owner.requireUpdate(RequiredUpdate(latest.version))
            runCurrent()
            assertEquals(latest, owner.ui.displayedRelease)
            assertFalse(owner.download(latest))
            verification.complete(Unit)
            runCurrent()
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
            withUpdates(service, store) { owner ->
                runCurrent()
                owner.requireUpdate(RequiredUpdate("0.13.0"))
                runCurrent()
                assertTrue(owner.ui.required)
                assertEquals("0.13.0", owner.ui.minimum)
                assertEquals(saved, store.record)

                load.complete(Unit)
                runCurrent()
                val minimum = saved.minimum ?: "0.13.0"
                assertEquals(saved.copy(blocked = true, minimum = minimum), store.record)
                assertEquals(minimum, owner.ui.minimum)
                assertEquals(selected, owner.ui.selectedRelease)
                assertFalse(owner.ui.canInstall)
                verification.complete(Unit)
                runCurrent()
                assertEquals(File("verified.apk"), owner.installationFile(selected))
                assertEquals(0, service.checks)
            }
        }
    }

    @Test
    fun failedLoadReleasesThePendingRequirementWrite() = runTest {
        val load = CompletableDeferred<Unit>()
        val store = MemoryUpdateStore().apply { heldLoad = load }
        val service = ControlledUpdates().apply { failCheck = true }
        withUpdates(service, store) { owner ->
            owner.requireUpdate(RequiredUpdate("0.13.0"))
            runCurrent()
            load.completeExceptionally(IOException("disk"))
            runCurrent()
            assertTrue(owner.ui.required)
            assertEquals(UpdateProblem.Storage, owner.ui.problem)
            assertEquals(UpdateRecord("0.12.0", blocked = true, minimum = "0.13.0"), store.record)
        }
    }

    @Test
    fun automaticCheckAndDownloadRetriesUseTheServerDelay() = runTest {
        val service = ControlledUpdates().apply { checkRejection = rateLimit(1) }
        val release = updateRelease()
        val store = MemoryUpdateStore()
        withUpdates(service, store) { owner ->
            checkNow(owner)
            assertEquals(UpdateCheck.Waiting, owner.ui.check)
            service.checkRejection = null
            advanceTimeBy(999)
            assertEquals(1, service.checks)
            advance(1)
            assertEquals(2, service.checks)
            assertEquals(UpdateCheck.Checked, owner.ui.check)

            service.transfer.completeExceptionally(rateLimit(8))
            assertTrue(downloadNow(owner, release))
            assertEquals(UpdateTransfer.Waiting(release), owner.ui.transfer)
            assertFalse(owner.download(release))
            assertEquals(release, store.record?.target)
            service.transfer = CompletableDeferred(File("verified.apk"))
            advanceTimeBy(7_999)
            assertEquals(listOf(release), service.downloadedReleases)
            advance(1)
            assertEquals(listOf(release, release), service.downloadedReleases)
            assertEquals(UpdateTransfer.Ready(release), owner.ui.transfer)
        }
    }

    @Test
    fun requiredDiscoveryRespectsTheLastServerDelayAndDownloadsKeepTheirRetryBudget() = runTest {
        val release = updateRelease()
        val service = ControlledUpdates().apply { checkRejection = rateLimit(1) }
        withUpdates(service, withClock = true) { owner ->
            owner.check()
            advance(1_000)
            service.checkRejection = rateLimit(8)
            advance(1_000)
            assertEquals(3, service.checks)
            assertEquals(UpdateCheck.Failed, owner.ui.check)

            service.checkRejection = null
            owner.requireUpdate(RequiredUpdate(release.version))
            advanceTimeBy(7_999)
            owner.requireUpdate(RequiredUpdate(release.version))
            runCurrent()
            assertEquals(3, service.checks)
            advanceTimeBy(1)
            owner.requireUpdate(RequiredUpdate(release.version))
            runCurrent()
            assertEquals(4, service.checks)
            assertEquals(UpdateCheck.Checked, owner.ui.check)
            service.transfer.completeExceptionally(SocketTimeoutException("download"))
            assertTrue(owner.download(release))
            advance(6_000)
            assertEquals(List(3) { release }, service.downloadedReleases)
            assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
        }
    }

    @Test
    fun manualCheckAdvancesThePendingRetryWithoutAddingAttempts() = runTest {
        val service = ControlledUpdates().apply { checkRejection = rateLimit(8) }
        withUpdates(service) { owner ->
            owner.windowStarted()
            runCurrent()
            assertEquals(UpdateCheck.Waiting, owner.ui.check)
            owner.windowStopped()
            owner.windowStarted()
            runCurrent()
            assertEquals(1, service.checks)

            val retry = CompletableDeferred<Unit>()
            service.heldCheck = retry
            owner.check()
            checkNow(owner)
            assertEquals(UpdateCheck.Checking, owner.ui.check)
            assertEquals(2, service.checks)
            owner.check()
            advance(8_000)
            assertEquals(2, service.checks)

            service.heldCheck = null
            retry.complete(Unit)
            runCurrent()
            assertEquals(UpdateCheck.Waiting, owner.ui.check)
            advance(8_000)
            assertEquals(UpdateCheck.Failed, owner.ui.check)
            assertEquals(3, service.checks)

            service.checkRejection = null
            checkNow(owner)
            assertEquals(UpdateCheck.Checked, owner.ui.check)
            assertEquals(4, service.checks)
        }
    }

    @Test
    fun manualDownloadAdvancesThePendingRetryForTheSelectedRelease() = runTest {
        val service = ControlledUpdates()
        val selected = updateRelease()
        val newer = updateRelease("0.14.0")
        withUpdates(service) { owner ->
            checkNow(owner)
            service.transfer.completeExceptionally(rateLimit(8))
            assertTrue(downloadNow(owner, selected))
            assertEquals(UpdateTransfer.Waiting(selected), owner.ui.transfer)

            service.response = AndroidUpdates(null, newer)
            checkNow(owner)
            assertFalse(owner.download(newer, advanceRetry = true))
            service.transfer = CompletableDeferred()
            assertTrue(owner.download(selected, advanceRetry = true))
            assertFalse(downloadNow(owner, selected, advanceRetry = true))
            assertEquals(UpdateTransfer.Downloading(selected), owner.ui.transfer)
            assertEquals(listOf(selected, selected), service.downloadedReleases)
            advance(8_000)
            assertEquals(listOf(selected, selected), service.downloadedReleases)

            service.transfer.completeExceptionally(SocketTimeoutException("download"))
            runCurrent()
            assertEquals(UpdateTransfer.Waiting(selected), owner.ui.transfer)
            assertTrue(downloadNow(owner, selected, advanceRetry = true))
            assertEquals(UpdateTransfer.Idle, owner.ui.transfer)
            assertNull(owner.ui.problem)
            advance(6_000)
            assertEquals(List(3) { selected }, service.downloadedReleases)

            service.transfer = CompletableDeferred(File("verified.apk"))
            assertTrue(downloadNow(owner, newer, advanceRetry = true))
            assertEquals(UpdateTransfer.Ready(newer), owner.ui.transfer)
        }
    }

    @Test
    fun invalidSupersededPackageFinishesPreparationAndRetainsRequiredPolicy() = runTest {
        val selected = updateRelease()
        val latest = updateRelease("0.14.0")
        val recovery =
            ControlledUpdates().apply {
                heldRecovery = CompletableDeferred()
                recoverFailure = UpdateProblem.Integrity
            }
        val store =
            MemoryUpdateStore(
                UpdateRecord(
                    "0.12.0",
                    AndroidUpdates(null, latest),
                    true,
                    "0.13.0",
                    target = selected,
                ),
            )
        withUpdates(recovery, store) { owner ->
            runCurrent()
            assertTrue(owner.ui.preparing)
            assertTrue(owner.ui.required)
            recovery.heldRecovery!!.complete(Unit)
            advanceUntilIdle()
            assertFalse(owner.ui.preparing)
            assertTrue(owner.ui.required)
            assertEquals(UpdateTransfer.Idle, owner.ui.transfer)
            assertNull(owner.ui.problem)
            assertTrue(owner.ui.canDownload)
            assertFalse(owner.ui.canInstall)
            downloadNow(owner, latest)
            assertEquals(listOf(latest), recovery.downloadedReleases)
        }
    }

    @Test
    fun actionsFromAnOlderPresentationCannotChangeTheCurrentPackage() = runTest {
        val old = updateRelease()
        val latest = updateRelease("0.14.0")
        val service = ControlledUpdates()
        val store = MemoryUpdateStore()
        withUpdates(service, store) { owner ->
            checkIdle(owner)
            service.response = AndroidUpdates(null, latest)
            checkIdle(owner)
            downloadNow(owner, old)
            assertTrue(service.downloadedReleases.isEmpty())
            downloadNow(owner, latest)
            assertEquals(UpdateTransfer.Downloading(latest), owner.ui.transfer)
            service.transfer.complete(File("latest.apk"))
            advanceUntilIdle()
            assertNull(owner.installationFile(old))
            owner.installFailed(old)
            assertNull(owner.ui.problem)
            assertEquals(File("latest.apk"), owner.installationFile(latest))
            assertEquals(latest, store.record!!.target)
        }
    }

    @Test
    fun discoveryRetainsActiveTransfersAndOffersTheLatestReleaseAfterFailure() = runTest {
        val service = ControlledUpdates()
        val newer = updateRelease("0.14.0")
        withUpdates(service) { owner ->
            checkIdle(owner)
            downloadNow(owner, updateRelease())
            service.response = AndroidUpdates(null, newer)
            checkIdle(owner)
            assertEquals("0.13.0", owner.ui.displayedRelease!!.version)
            assertTrue(owner.ui.transfer is UpdateTransfer.Downloading)
            service.transfer.completeExceptionally(IOException("The old download is unavailable"))
            advanceUntilIdle()
            assertEquals(UpdateTransfer.Idle, owner.ui.transfer)
            assertNull(owner.ui.problem)
            assertEquals("0.14.0", owner.ui.displayedRelease!!.version)
            service.transfer = CompletableDeferred()
            downloadNow(owner, newer)
            assertEquals("0.14.0", owner.ui.selectedRelease!!.version)
            assertTrue(owner.ui.transfer is UpdateTransfer.Downloading)
            service.transfer.complete(File("new.apk"))
            advanceUntilIdle()
            service.response = AndroidUpdates(null, updateRelease("0.15.0"))
            checkIdle(owner)
            assertTrue(owner.ui.transfer is UpdateTransfer.Ready)
            assertEquals("0.14.0", owner.ui.displayedRelease!!.version)
        }
    }

    @Test
    fun obsoleteInstallVerificationCannotFailANewerDownload() = runTest {
        val service = ControlledUpdates()
        val old = updateRelease()
        val newer = updateRelease("0.14.0")
        withUpdates(service) { owner ->
            checkIdle(owner)
            downloadNow(owner, old)
            service.transfer.complete(File("old.apk"))
            advanceUntilIdle()
            service.heldRecovery = CompletableDeferred()
            val oldInstall = async { owner.installationFile(old) }
            runCurrent()
            service.response = AndroidUpdates("0.14.0", newer)
            requireIdle(owner, "0.14.0")
            service.transfer = CompletableDeferred()
            downloadNow(owner, newer)
            service.recoverFailure = UpdateProblem.Integrity
            service.heldRecovery!!.complete(Unit)
            runCurrent()
            assertNull(oldInstall.await())
            assertEquals("0.14.0", owner.ui.displayedRelease!!.version)
            assertTrue(owner.ui.transfer is UpdateTransfer.Downloading)
            assertNull(owner.ui.problem)
        }
    }

    @Test
    fun checksAreNonblockingAndManualRequestsBypassThePeriodicDeadline() = runTest {
        val service = ControlledUpdates().apply { heldCheck = CompletableDeferred() }
        val store = MemoryUpdateStore()
        withUpdates(service, store, now = { 100_000 }, withClock = true) { owner ->
            owner.windowStarted()
            runCurrent()
            assertEquals(UpdateCheck.Checking, owner.ui.check)
            assertFalse(owner.ui.required)
            assertFalse(owner.ui.available)
            service.heldCheck!!.complete(Unit)
            runCurrent()
            assertTrue(owner.ui.canDownload)
            owner.windowStopped()
            owner.windowStarted()
            runCurrent()
            assertEquals(1, service.checks)
            checkNow(owner)
            assertEquals(2, service.checks)
            service.response = AndroidUpdates(null, updateRelease("0.14.0"))
            checkNow(owner)
            assertEquals("0.14.0", owner.ui.candidate?.version)
            assertEquals("0.14.0", store.record?.info?.release?.version)
        }
    }

    @Test
    fun explicitRejectionSurvivesFailedDiscoveryAndOptionalOrMalformedPolicy() = runTest {
        val service = ControlledUpdates().apply { failCheck = true }
        val store = MemoryUpdateStore()
        withUpdates(service, store) { owner ->
            requireIdle(owner, "0.13.0")
            assertTrue(owner.ui.required)
            assertEquals(UpdateCheck.Failed, owner.ui.check)
            service.failCheck = false
            checkIdle(owner)
            assertTrue(owner.ui.required)
            assertEquals("0.13.0", owner.ui.minimum)
            requireIdle(owner, null)
            assertTrue(store.record!!.blocked)
        }
    }

    @Test
    fun requiredUpdateRetriesDiscoveryAndLeavesDownloadsToTheUser() = runTest {
        val service = ControlledUpdates().apply { timeoutCheck = true }
        val release = updateRelease()
        withUpdates(service) { owner ->
            owner.requireUpdate(RequiredUpdate("0.13.0"))
            runCurrent()
            assertTrue(owner.ui.required)
            assertEquals(UpdateCheck.Waiting, owner.ui.check)
            assertNull(owner.ui.displayedRelease)
            assertEquals(1, service.checks)

            service.timeoutCheck = false
            advance(3_000)
            assertEquals(2, service.checks)
            assertTrue(owner.ui.canDownload)
            assertTrue(service.downloadedReleases.isEmpty())
            assertTrue(downloadNow(owner, release))
            assertEquals(listOf(release), service.downloadedReleases)
        }
    }

    @Test
    fun incompatibleOrUnavailablePackageNeverOffersInstallation() = runTest {
        val release = updateRelease()
        val service = ControlledUpdates().apply { response = AndroidUpdates("0.14.0", release) }
        withUpdates(service) { owner ->
            checkIdle(owner)
            assertTrue(owner.ui.required)
            assertFalse(owner.ui.canDownload)
            owner.download(release)
            advanceUntilIdle()
            assertEquals(UpdateTransfer.Idle, owner.ui.transfer)
            assertNull(owner.installationFile(release))
        }
    }

    @Test
    fun higherMinimumRetiresProgressAndReadyStateRequiresActualCompletion() = runTest {
        val service = ControlledUpdates()
        withUpdates(service) { owner ->
            checkIdle(owner)
            downloadNow(owner, updateRelease())
            service.progress!!(500)
            assertEquals(500L, (owner.ui.transfer as UpdateTransfer.Downloading).downloadedBytes)
            val staleProgress = service.progress!!
            val newer = updateRelease("0.14.0")
            service.response = AndroidUpdates(null, newer)
            requireIdle(owner, newer.version)
            staleProgress(1000)
            assertEquals(UpdateTransfer.Idle, owner.ui.transfer)
            service.transfer = CompletableDeferred()
            downloadNow(owner, newer)
            service.transfer.complete(File("verified.apk"))
            advanceUntilIdle()
            assertTrue(owner.ui.transfer is UpdateTransfer.Ready)
            assertEquals(File("verified.apk"), owner.installationFile(newer))
            owner.installFailed(newer)
            service.failCheck = true
            checkIdle(owner)
            assertEquals(UpdateCheck.Failed, owner.ui.check)
            assertTrue(owner.ui.transfer is UpdateTransfer.Ready)
            assertEquals(UpdateProblem.Install, owner.ui.problem)
            service.downloaded = null
            assertNull(owner.installationFile(newer))
            assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
        }
    }

    @Test
    fun restoredDownloadIsRevalidatedAndNewInstalledBuildInvalidatesOldState() = runTest {
        val release = updateRelease()
        val saved =
            UpdateRecord("0.12.0", AndroidUpdates(null, release), true, "0.13.0", target = release)
        for (complete in listOf(false, true)) {
            val service =
                ControlledUpdates().apply { if (complete) downloaded = File("verified.apk") }
            withUpdates(service, MemoryUpdateStore(saved)) { owner ->
                advanceUntilIdle()
                assertTrue(owner.ui.required)
                assertEquals(
                    if (complete) UpdateTransfer.Ready(release) else UpdateTransfer.Interrupted,
                    owner.ui.transfer,
                )
                service.response = AndroidUpdates(null, updateRelease("0.14.0"))
                checkIdle(owner)
                assertEquals(
                    if (complete) "0.13.0" else "0.14.0",
                    owner.ui.displayedRelease!!.version,
                )
            }
        }
        withUpdates(store = MemoryUpdateStore(saved), installedVersion = "0.13.0") { updated ->
            advanceUntilIdle()
            assertFalse(updated.ui.required)
            assertEquals(UpdateCheck.Unknown, updated.ui.check)
            assertNull(updated.ui.selectedRelease)
        }
    }

    @Test
    fun strongerRequirementCancelsAnInadequateTransferWithoutClearingTheGate() = runTest {
        withUpdates { owner ->
            checkIdle(owner)
            downloadNow(owner, updateRelease())
            requireIdle(owner, "0.14.0")
            assertTrue(owner.ui.required)
            assertFalse(owner.ui.canDownload)
            assertEquals(UpdateTransfer.Idle, owner.ui.transfer)
        }
    }

    @Test
    fun saveFailureCannotRelaxAnExplicitRequirement() = runTest {
        val store = MemoryUpdateStore().apply { fail = true }
        withUpdates(store = store) { owner ->
            requireIdle(owner, null)
            assertTrue(owner.ui.required)
            assertEquals(UpdateCheck.Checked, owner.ui.check)
            assertEquals(UpdateProblem.Storage, owner.ui.problem)
        }
    }

    @Test
    fun streamingDownloadHttpRejectionHonorsRetryAfterAndFailsImmediatelyOnPermanentStatus() =
        runTest {
            val release = updateRelease()
            val service = ControlledUpdates()
            withUpdates(service) { owner ->
                checkIdle(owner)
                service.transfer.completeExceptionally(HttpRejection(429, "5", null))
                assertTrue(downloadNow(owner, release))
                assertEquals(UpdateTransfer.Waiting(release), owner.ui.transfer)
                assertEquals(UpdateProblem.Download, owner.ui.problem)

                service.transfer = CompletableDeferred(File("verified.apk"))
                advance(4_999)
                assertEquals(listOf(release), service.downloadedReleases)
                advance(1)
                assertEquals(listOf(release, release), service.downloadedReleases)
                assertEquals(UpdateTransfer.Ready(release), owner.ui.transfer)
                assertNull(owner.ui.problem)
            }

            val failing = ControlledUpdates()
            withUpdates(failing) { owner ->
                checkIdle(owner)
                failing.transfer.completeExceptionally(HttpRejection(404, "5", null))
                assertTrue(downloadNow(owner, release))
                assertEquals(UpdateTransfer.Failed, owner.ui.transfer)
                assertEquals(UpdateProblem.Download, owner.ui.problem)
                advance(10_000)
                assertEquals(listOf(release), failing.downloadedReleases)
            }
        }

    private val AppUpdates.ui
        get() = state.value

    private fun rateLimit(retryAfterSeconds: Long) =
        ApiFailure.Http(429, null, null, retryAfterSeconds)

    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun TestScope.checkIdle(owner: AppUpdates) {
        owner.check()
        advanceUntilIdle()
    }

    private fun TestScope.checkNow(owner: AppUpdates) {
        owner.check()
        runCurrent()
    }

    private fun TestScope.downloadNow(
        owner: AppUpdates,
        release: AndroidUpdatesRelease,
        advanceRetry: Boolean = false,
    ): Boolean = owner.download(release, advanceRetry = advanceRetry).also { runCurrent() }

    private fun TestScope.requireIdle(owner: AppUpdates, minVersion: String?) {
        owner.requireUpdate(RequiredUpdate(minVersion))
        advanceUntilIdle()
    }

    private suspend fun TestScope.withUpdates(
        service: ControlledUpdates = ControlledUpdates(),
        store: MemoryUpdateStore = MemoryUpdateStore(),
        installedVersion: String = "0.12.0",
        now: () -> Long = System::currentTimeMillis,
        withClock: Boolean = false,
        block: suspend (AppUpdates) -> Unit,
    ) {
        val owner =
            AppUpdates(
                service,
                store,
                installedVersion,
                35,
                StandardTestDispatcher(testScheduler),
                now = now,
                clock = if (withClock) testScheduler.timeSource else TimeSource.Monotonic,
            )
        try {
            block(owner)
        } finally {
            owner.close()
            runCurrent()
        }
    }
}

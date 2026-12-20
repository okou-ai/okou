package ai.okou.android.updates

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AndroidUpdates
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val installedVersion = "0.12.0"
private const val tenMinutes = 600_000L

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdateDiscoveryTest {
    @Test
    fun restoredSuccessWaitsTheRemainingTimeAndVisibleChecksRepeatFromCompletion() = runTest {
        val store = MemoryUpdateStore()
        val original =
            ControlledUpdates().apply {
                response = AndroidUpdates(null, updateRelease(installedVersion))
            }
        createOwner(original, store).use { owner ->
            owner.windowStarted()
            runCurrent()
            assertEquals(1, original.checks)
            assertEquals(UpdateCheck.Checked, owner.state.value.check)
        }
        advanceClockBy(240_000)

        val discovery = CompletableDeferred<Unit>()
        val service = ControlledUpdates().apply { heldCheck = discovery }
        createOwner(service, store).use { owner ->
            owner.windowStarted()
            advanceClockBy(359_999)
            assertEquals(0, service.checks)
            assertEquals(UpdateCheck.Checked, owner.state.value.check)

            advanceClockBy(1)
            assertEquals(1, service.checks)
            assertEquals(UpdateCheck.Checking, owner.state.value.check)
            assertEquals(installedVersion, owner.state.value.displayedRelease?.version)
            advanceClockBy(60_000)
            discovery.complete(Unit)
            runCurrent()
            assertEquals("0.13.0", owner.state.value.displayedRelease?.version)
            assertTrue(owner.state.value.canDownload)

            service.response = AndroidUpdates(null, updateRelease("0.14.0"))
            advanceClockBy(tenMinutes - 1)
            assertEquals(1, service.checks)
            advanceClockBy(1)
            assertEquals(2, service.checks)
            assertEquals("0.14.0", owner.state.value.displayedRelease?.version)
        }
    }

    @Test
    fun overlappingWindowsPauseChecksOnlyWhenAllAreHiddenAndResumeOnce() = runTest {
        val service = ControlledUpdates()
        createOwner(service).use { owner ->
            runCurrent()
            assertEquals(0, service.checks)

            owner.windowStarted()
            runCurrent()
            assertEquals(1, service.checks)
            owner.windowStarted()
            owner.windowStopped()
            advanceClockBy(tenMinutes)
            assertEquals(2, service.checks)

            advanceClockBy(240_000)
            owner.windowStopped()
            advanceClockBy(tenMinutes * 3)
            assertEquals(2, service.checks)

            owner.windowStarted()
            runCurrent()
            assertEquals(3, service.checks)
            owner.windowStopped()
            owner.windowStarted()
            advanceClockBy(tenMinutes - 1)
            assertEquals(3, service.checks)
            advanceClockBy(1)
            assertEquals(4, service.checks)
        }
    }

    @Test
    fun hidingDuringInitializationDefersTheFirstAutomaticCheckUntilVisibleAgain() = runTest {
        val initialization = CompletableDeferred<Unit>()
        val service = ControlledUpdates().apply { heldInitialization = initialization }
        createOwner(service).use { owner ->
            owner.windowStarted()
            runCurrent()
            owner.windowStopped()
            initialization.complete(Unit)
            runCurrent()
            assertEquals(0, service.checks)

            owner.windowStarted()
            runCurrent()
            assertEquals(1, service.checks)
        }
    }

    @Test
    fun activeRoundFinishesItsRetriesWhileHiddenAndRetainsTheNewDeadline() = runTest {
        val service = ControlledUpdates().apply { timeoutCheck = true }
        createOwner(service).use { owner ->
            owner.windowStarted()
            runCurrent()
            assertEquals(UpdateCheck.Waiting, owner.state.value.check)
            owner.windowStopped()
            advanceClockBy(3_000)
            assertEquals(2, service.checks)

            owner.windowStarted()
            runCurrent()
            assertEquals(2, service.checks)
            owner.windowStopped()
            service.timeoutCheck = false
            advanceClockBy(3_000)
            assertEquals(3, service.checks)
            assertEquals(UpdateCheck.Checked, owner.state.value.check)

            advanceClockBy(240_000)
            owner.windowStarted()
            advanceClockBy(359_999)
            assertEquals(3, service.checks)
            advanceClockBy(1)
            assertEquals(4, service.checks)
        }
    }

    @Test
    fun exhaustedRetriesRetainVersionUntilTenMinutesOrLaterRetryAfter() = runTest {
        val delays = listOf(null to tenMinutes, 8L to tenMinutes, 1_200L to 1_200_000L)
        for ((retryAfter, nextDelay) in delays) {
            val known = AndroidUpdates(null, updateRelease())
            val store = MemoryUpdateStore(UpdateRecord(installedVersion, known, checkedAt = 1))
            val service =
                ControlledUpdates().apply {
                    checkRejection = ApiFailure.Http(429, null, null, null)
                }
            createOwner(service, store).use { owner ->
                owner.windowStarted()
                advanceClockBy(3_000)
                assertEquals(2, service.checks)
                service.checkRejection = ApiFailure.Http(429, null, null, retryAfter)
                advanceClockBy(3_000)
                assertEquals(3, service.checks)
                assertEquals(UpdateCheck.Failed, owner.state.value.check)

                service.checkRejection = null
                service.response = AndroidUpdates(null, updateRelease("0.14.0"))
                owner.windowStopped()
                owner.windowStarted()
                advanceClockBy(nextDelay - 1)
                assertEquals(3, service.checks)
                assertEquals(UpdateCheck.Failed, owner.state.value.check)
                assertEquals(known.release, owner.state.value.displayedRelease)
                assertTrue(owner.state.value.canDownload)

                advanceClockBy(1)
                assertEquals(4, service.checks)
                assertEquals(UpdateCheck.Checked, owner.state.value.check)
                assertEquals(service.response.release, owner.state.value.displayedRelease)
            }
        }
    }

    @Test
    fun manualCheckDuringInitializationRefreshesARecentSavedResult() = runTest {
        val saved =
            UpdateRecord(
                installedVersion,
                AndroidUpdates(null, updateRelease(installedVersion)),
                checkedAt = 999_000,
            )
        val initialization = CompletableDeferred<Unit>()
        val service = ControlledUpdates().apply { heldInitialization = initialization }
        createOwner(service, MemoryUpdateStore(saved)).use { owner ->
            owner.windowStarted()
            runCurrent()
            owner.check()
            initialization.complete(Unit)
            runCurrent()
            assertEquals(UpdateCheck.Checked, owner.state.value.check)
            assertEquals(service.response.release, owner.state.value.candidate)
            assertEquals(1, service.checks)
        }
    }

    @Test
    fun restoredRequiredUpdateWithoutCompatibleReleaseChecksOnFirstVisibility() = runTest {
        val saved =
            UpdateRecord(
                installedVersion,
                AndroidUpdates(null, updateRelease()),
                blocked = true,
                minimum = "0.14.0",
                checkedAt = 999_000,
            )
        val service =
            ControlledUpdates().apply { response = AndroidUpdates(null, updateRelease("0.14.0")) }
        createOwner(service, MemoryUpdateStore(saved)).use { owner ->
            runCurrent()
            assertTrue(owner.state.value.required)
            assertEquals(0, service.checks)
            owner.windowStarted()
            runCurrent()
            assertEquals(1, service.checks)
            assertTrue(owner.state.value.canDownload)
        }
    }

    private fun TestScope.createOwner(
        service: ControlledUpdates,
        store: MemoryUpdateStore = MemoryUpdateStore(),
    ) =
        AppUpdates(
            service,
            store,
            installedVersion,
            35,
            StandardTestDispatcher(testScheduler),
            now = { 1_000_000L + testScheduler.currentTime },
            clock = testScheduler.timeSource,
        )

    private fun TestScope.advanceClockBy(milliseconds: Long) {
        advanceTimeBy(milliseconds)
        runCurrent()
    }
}

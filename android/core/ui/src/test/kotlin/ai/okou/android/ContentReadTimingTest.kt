package ai.okou.android

import ai.okou.android.preferences.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.time.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35])
class ContentReadTimingTest : CoreUiContentFixture() {

    @Test
    fun shortPreparationStaysQuietAndEndingPreparationClearsTheSkeleton() {
        val preparing = mutableStateOf(true)
        val skeleton = setSkeletonContent { rememberPreparationSkeleton(preparing.value) }
        compose.mainClock.advanceTimeBy(224)
        skeleton.assertDoesNotExist()

        updateRead { preparing.value = false }
        compose.mainClock.advanceTimeBy(112)
        skeleton.assertDoesNotExist()

        updateRead { preparing.value = true }
        compose.mainClock.advanceTimeBy(304)
        skeleton.assertExists()

        updateRead { preparing.value = false }
        skeleton.assertDoesNotExist()
    }

    @Test
    fun replacingTheScopeRestartsPendingSyncFeedback() {
        val thread = mutableStateOf("first")
        val delayMillis = mutableStateOf<Long?>(200L)
        val syncing =
            setSkeletonContent("syncing") {
                key(thread.value) { rememberContentReadFeedbackAfter(delayMillis.value) }
            }
        compose.mainClock.advanceTimeBy(112)

        updateRead { thread.value = "second" }
        compose.mainClock.advanceTimeBy(128)
        syncing.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(112)
        syncing.assertExists()

        updateRead { delayMillis.value = null }
        syncing.assertDoesNotExist()

        updateRead { delayMillis.value = 0L }
        syncing.assertExists()
    }

    @Test
    fun lateMountUsesTheOwningReadDeadline() {
        val clock = TestTimeSource()
        val start = mutableStateOf<TimeMark?>(clock.markNow())
        clock += ContentReadFeedbackDelayMillis.milliseconds
        val skeleton = setSkeletonContent { rememberContentReadSkeleton(start.value) }
        skeleton.assertExists()
        updateRead { start.value = clock.markNow() }
        skeleton.assertAppearsAfter(320)
        updateRead { start.value = null }
        skeleton.assertDoesNotExist()
        val partial = clock.markNow()
        clock += 160.milliseconds
        updateRead { start.value = partial }
        compose.mainClock.advanceTimeBy(48)
        skeleton.assertAppearsAfter(100)
    }

    @Test
    fun firstPresentationRetainsItsDeadlineAndSkeletonAcrossDependencies() {
        val clock = TestTimeSource()
        val startedAt = mutableStateOf<TimeMark?>(clock.markNow())
        val destination = mutableStateOf("first")
        val pending = mutableStateOf(true)
        val skeleton = setSkeletonContent {
            pending.value &&
                key(destination.value) {
                    rememberContentPresentationSkeleton(startedAt.value, readScope = Unit)
                }
        }

        compose.mainClock.advanceTimeBy(144)
        skeleton.assertDoesNotExist()

        clock += 144.milliseconds
        updateRead { startedAt.value = clock.markNow() }
        compose.mainClock.advanceTimeBy(144)
        skeleton.assertExists()

        updateRead { startedAt.value = null }
        skeleton.assertExists()
        updateRead { pending.value = false }
        skeleton.assertDoesNotExist()

        updateRead {
            pending.value = true
            startedAt.value = clock.markNow()
        }
        skeleton.assertAppearsAfter(304)

        updateRead {
            destination.value = "second"
            startedAt.value = clock.markNow()
        }
        skeleton.assertDoesNotExist()
    }

    @Test
    fun preparationKeepsItsDeadlineUntilTheAdoptedReadEndsOrIsReplaced() {
        val start = TestTimeSource().markNow()
        val preparing = mutableStateOf(true)
        val readScope = mutableStateOf<Any?>(null)
        val skeleton = setSkeletonContent {
            val scope = readScope.value
            rememberContentPresentationSkeleton(
                start.takeIf { scope != null },
                preparing = preparing.value,
                readScope = scope,
            )
        }

        compose.mainClock.advanceTimeBy(128)
        skeleton.assertAppearsAfter(192)

        updateRead { preparing.value = false }
        skeleton.assertExists()
        updateRead { readScope.value = Any() }
        skeleton.assertExists()

        updateRead { readScope.value = null }
        skeleton.assertDoesNotExist()

        updateRead { readScope.value = Any() }
        skeleton.assertAppearsAfter(304)

        // Both rounds have the same start time, so the scope must reset visible feedback.
        updateRead { readScope.value = Any() }
        skeleton.assertDoesNotExist()
    }

    @Test
    fun markContentReadStartKeepsImmediateReplacementReadsDistinct() {
        val clock = TestTimeSource()
        val clockedFirst = markContentReadStart(clock)
        val clockedSecond = markContentReadStart(clock)
        assertTrue(clockedFirst !== clockedSecond)
        assertNotEquals(clockedFirst, clockedSecond)
        clock += 250.milliseconds
        assertEquals(250.milliseconds, clockedFirst.elapsedNow())
        assertEquals(250.milliseconds, clockedSecond.elapsedNow())

        val first = markContentReadStart()
        val second = markContentReadStart()
        assertTrue(first !== second)
        val startedAt = mutableStateOf<TimeMark?>(first)
        val skeleton = setSkeletonContent { rememberContentReadSkeleton(startedAt.value) }
        compose.mainClock.advanceTimeBy(304)
        skeleton.assertExists()

        updateRead { startedAt.value = second }
        skeleton.assertAppearsAfter(304)
    }

    @Test
    fun rememberExpiryClockTicksAtOneMinuteThenRemainingDurationAndStopsAfterExpiry() {
        var fakeNow = Instant.fromEpochSeconds(1_000L)
        val expiry = Instant.fromEpochSeconds(1_090L)
        var reads = 0
        val observed = mutableListOf<Instant>()
        fun advanceClock(seconds: Int) {
            fakeNow += seconds.seconds
            compose.advanceAndSettle(seconds * 1_000L)
        }
        compose.setContent {
            val current =
                rememberExpiryClock(listOf(expiry)) {
                    reads++
                    fakeNow
                }
            if (observed.lastOrNull() != current) observed += current
        }
        compose.waitForIdle()
        assertEquals(listOf(Instant.fromEpochSeconds(1_000L)), observed)
        assertEquals(1, reads)

        // First wake is capped at 1 minute (60s < 90s remaining).
        advanceClock(59)
        assertEquals(1, observed.size)

        advanceClock(1)
        assertEquals(Instant.fromEpochSeconds(1_060L), observed.last())

        // Second wake uses the exact remaining 30s to expiry.
        advanceClock(29)
        assertEquals(Instant.fromEpochSeconds(1_060L), observed.last())

        advanceClock(1)
        assertEquals(Instant.fromEpochSeconds(1_090L), observed.last())

        // Once all expiries have elapsed, the clock stops ticking.
        val countAtExpiry = observed.size
        advanceClock(120)
        assertEquals(countAtExpiry, observed.size)
    }

    @Test
    fun rememberExpiryClockPausesBelowResumedAndRefreshesOnResume() {
        val owner = MutableLifecycleOwner()
        var fakeNow = Instant.fromEpochSeconds(2_000L)
        val expiry = Instant.fromEpochSeconds(2_500L)
        var latest: Instant? = null
        fun advanceClock(seconds: Int) {
            fakeNow += seconds.seconds
            compose.advanceAndSettle(seconds * 1_000L)
        }
        fun setLifecycle(state: Lifecycle.State) {
            compose.updateAndSettle { owner.registry.currentState = state }
        }
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                latest = rememberExpiryClock(listOf(expiry), now = { fakeNow })
            }
        }
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(2_000L), latest)

        advanceClock(90)
        assertEquals(Instant.fromEpochSeconds(2_000L), latest)

        // STARTED remains paused so off-screen/background destinations do not tick.
        setLifecycle(Lifecycle.State.STARTED)
        advanceClock(60)
        assertEquals(Instant.fromEpochSeconds(2_000L), latest)

        setLifecycle(Lifecycle.State.RESUMED)
        assertEquals(Instant.fromEpochSeconds(2_150L), latest)

        // Dropping back to STARTED pauses ticking until RESUMED again.
        setLifecycle(Lifecycle.State.STARTED)
        advanceClock(120)
        assertEquals(Instant.fromEpochSeconds(2_150L), latest)

        setLifecycle(Lifecycle.State.RESUMED)
        assertEquals(Instant.fromEpochSeconds(2_270L), latest)
    }

    @Test
    fun rememberExpiryClockAdvancesAcrossMultipleDeadlinesAndResumesAcrossBoundaries() {
        val owner = MutableLifecycleOwner()
        var fakeNow = Instant.fromEpochSeconds(4_000L)
        val firstBoundary = Instant.fromEpochSeconds(4_005L)
        val secondBoundary = Instant.fromEpochSeconds(4_020L)
        val pausedBoundary = Instant.fromEpochSeconds(4_040L)
        val finalExpiry = Instant.fromEpochSeconds(4_120L)
        val observed = mutableListOf<Instant>()
        fun advanceClock(seconds: Int) {
            fakeNow += seconds.seconds
            compose.advanceAndSettle(seconds * 1_000L)
        }
        fun setLifecycle(state: Lifecycle.State) {
            compose.updateAndSettle { owner.registry.currentState = state }
        }
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val current =
                    rememberExpiryClock(
                        listOf(finalExpiry, pausedBoundary, firstBoundary, secondBoundary),
                        now = { fakeNow },
                    )
                if (observed.lastOrNull() != current) observed += current
            }
        }
        compose.waitForIdle()
        assertEquals(listOf(Instant.fromEpochSeconds(4_000L)), observed)

        // Wakes at the earliest boundary even when deadlines are passed unsorted.
        advanceClock(4)
        assertEquals(1, observed.size)
        advanceClock(1)
        assertEquals(firstBoundary, observed.last())

        // Continues ticking after the earlier boundary passes to reach the next deadline.
        advanceClock(14)
        assertEquals(firstBoundary, observed.last())
        advanceClock(1)
        assertEquals(secondBoundary, observed.last())

        // Resuming across an intermediate boundary refreshes immediately and keeps ticking.
        setLifecycle(Lifecycle.State.STARTED)
        advanceClock(25)
        assertEquals(secondBoundary, observed.last())
        setLifecycle(Lifecycle.State.RESUMED)
        assertEquals(Instant.fromEpochSeconds(4_045L), observed.last())

        advanceClock(60)
        assertEquals(Instant.fromEpochSeconds(4_105L), observed.last())

        // Resuming past the final expiry refreshes once and stops scheduling further ticks.
        setLifecycle(Lifecycle.State.STARTED)
        advanceClock(20)
        assertEquals(Instant.fromEpochSeconds(4_105L), observed.last())
        setLifecycle(Lifecycle.State.RESUMED)
        assertEquals(Instant.fromEpochSeconds(4_125L), observed.last())

        val countAfterFinal = observed.size
        advanceClock(120)
        assertEquals(countAfterFinal, observed.size)
    }

    @Test
    fun rememberExpiryClockMemoizesEmptyExpiriesAndResetsOnChangeWithoutRedundantTick() {
        var fakeNow = Instant.fromEpochSeconds(3_000L)
        var reads = 0
        val expiries = mutableStateOf<List<Instant>>(emptyList())
        val recomposeTick = mutableIntStateOf(0)
        var observed: Instant? = null
        compose.setContent {
            recomposeTick.intValue
            observed =
                rememberExpiryClock(expiries.value) {
                    reads += 1
                    fakeNow
                }
        }
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(3_000L), observed)
        assertEquals(1, reads)

        // Recomposition with empty expiries does not re-read the clock.
        fakeNow += 30.seconds
        compose.updateAndSettle { recomposeTick.intValue += 1 }
        assertEquals(Instant.fromEpochSeconds(3_000L), observed)
        assertEquals(1, reads)

        // Switching to non-empty expiries reads once synchronously with no redundant resume tick.
        compose.updateAndSettle { expiries.value = listOf(fakeNow + 10.minutes) }
        assertEquals(Instant.fromEpochSeconds(3_030L), observed)
        assertEquals(2, reads)

        // Replacing an active schedule after its deadline must also read exactly once.
        fakeNow += 15.minutes
        compose.updateAndSettle { expiries.value = listOf(fakeNow + 60.minutes) }
        assertEquals(Instant.fromEpochSeconds(3_930L), observed)
        assertEquals(3, reads)
    }

    @Test
    fun timezoneLabelFormatsHalfHourOffsetAndFallbackId() {
        compose.setContent {
            OkouTheme {
                Column {
                    Text(timezoneLabel(TimezoneOption("Asia/Kolkata", "Kolkata", 330)))
                    Text(timezoneLabel(TimezoneOption("Custom/Unknown", null, null)))
                }
            }
        }
        compose.onNodeWithText("Kolkata (UTC+5:30)").assertIsDisplayed()
        compose.onNodeWithText("Custom/Unknown").assertIsDisplayed()
    }

    private fun SemanticsNodeInteraction.assertAppearsAfter(millis: Long) {
        assertDoesNotExist()
        compose.mainClock.advanceTimeBy(millis)
        assertExists()
    }

    private fun setSkeletonContent(
        tag: String = "skeleton",
        visible: @Composable () -> Boolean,
    ): SemanticsNodeInteraction {
        compose.mainClock.autoAdvance = false
        compose.setContent { if (visible()) Box(Modifier.size(24.dp).testTag(tag)) }
        return compose.onNodeWithTag(tag)
    }

    private fun updateRead(change: () -> Unit) {
        // Publish the snapshot before advancing the clock with auto-advance disabled.
        compose.runOnIdle { Snapshot.withMutableSnapshot(change) }
        compose.mainClock.advanceTimeByFrame()
    }

    private class MutableLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)

        override val lifecycle: Lifecycle
            get() = registry
    }
}

class ContentReadFreshnessTest {
    @Test
    fun cachedContentBecomesStaleAfterTenMinutesOrBackwardWallClockJump() {
        val confirmedAt = 1_000_000L
        assertFalse(contentReadCacheIsStale(confirmedAt, confirmedAt))
        assertFalse(contentReadCacheIsStale(confirmedAt, confirmedAt + 600_000L))
        assertTrue(contentReadCacheIsStale(confirmedAt, confirmedAt + 600_001L))
        assertTrue(contentReadCacheIsStale(confirmedAt, confirmedAt - 1L))
        assertTrue(contentReadCacheIsStale(confirmedAt, 0L))
    }

    @Test
    fun timedMemorySnapshotExpiresAtTenMinutesAndSelectsFreshestMark() {
        val clock = TestTimeSource()
        val first = TimedMemorySnapshot("one", clock.markNow())
        clock += 5.minutes
        val second = TimedMemorySnapshot("two", clock.markNow())

        assertTrue(first.isFresh())
        assertEquals(first, first.forEntry())
        val expected = second.confirmedAt
        assertEquals(expected, freshestMemorySnapshotMark(first.confirmedAt, second.confirmedAt))

        clock += 5.minutes
        assertFalse(first.isFresh())
        assertNull(first.forEntry())
        assertTrue(second.isFresh())
        assertEquals(
            second.confirmedAt,
            freshestMemorySnapshotMark(first.confirmedAt, second.confirmedAt),
        )

        clock += 5.minutes
        assertNull(freshestMemorySnapshotMark(first.confirmedAt, second.confirmedAt))
    }

    @Test
    fun timedLruSnapshotsEnforcesCapacityLruOrderAndEvictsExpiredEntries() {
        val clock = TestTimeSource()
        val cache = TimedLruSnapshots<String, String>(capacity = 2, clock = clock)
        cache.put("a", "alpha")
        clock += 1.minutes
        cache.put("b", "beta")

        // Touching "a" refreshes its LRU order so inserting "c" evicts "b".
        assertEquals("alpha", cache.getFresh("a"))
        cache.put("c", "gamma")
        assertEquals("alpha", cache.getFresh("a"))
        assertNull(cache.getFresh("b"))
        assertEquals("gamma", cache.getFresh("c"))

        // Updating values preserves original snapshot timestamps.
        cache.updateValues { _, value -> value.uppercase() }
        assertEquals("ALPHA", cache.getFresh("a"))

        // Advancing 9 minutes expires "a" (10m old) while keeping "c" (9m old).
        clock += 9.minutes
        assertNull(cache.getFresh("a"))
        assertEquals("GAMMA", cache.getFresh("c"))
        assertEquals(setOf("c"), cache.keys)

        // Expired entries are pruned before LRU eviction.
        clock += 1.minutes
        cache.put("d", "delta")
        assertEquals(setOf("d"), cache.keys)
        assertNotNull(cache.remove("d"))
        assertTrue(cache.keys.isEmpty())
    }

    @Test
    fun aReadOnlyRefreshUpdatesTheBaselineWithoutReplacingInput() {
        val draft = RenameDraft("Original")
        assertTrue(draft.canAdopt())
        assertFalse(draft.canAdopt(readOnly = true))
        assertFalse(draft.receive("Remote", readOnly = true))
        assertEquals("Original", draft.input.text.toString())
        assertFalse(draft.canAdopt())
        assertTrue(draft.form("Remote", true, null).canSave)

        draft.receive("Original")
        assertTrue(draft.canAdopt())
        assertFalse(draft.form("Original", true, null).canSave)
        assertTrue(draft.receive("Newest"))
        assertEquals("Newest", draft.input.text.toString())
        assertTrue(draft.canAdopt())
    }

    @Test
    fun comparesTheNormalizedInputAgainstTheLatestConfirmedName() {
        assertTrue(renameForm("  Original  ", "Remote", true, null).canSave)
        assertFalse(renameForm("  Remote  ", "Remote", true, null).canSave)

        val input = "  New  name  "
        val form = renameForm(input, "Remote", true, null)
        assertEquals("New  name", form.name)
        assertTrue(form.canSave)
        assertFalse(renameForm(input, "Remote", false, null).canSave)
    }

    @Test
    fun confirmedReadsFillPristineNamesAndCompareEditsWithoutChangingTheirSelection() {
        val draft = RenameDraft("Original")
        assertTrue(draft.canAdopt())
        assertFalse(draft.form("Remote", true, null).canSave)
        draft.receive("Remote")
        assertEquals("Remote", draft.input.text.toString())
        assertTrue(draft.canAdopt())

        draft.input.edit {
            replace(0, length, "  Original  ")
            selection = TextRange(3, 7)
        }
        assertFalse(draft.canAdopt())
        draft.receive("Different")
        assertEquals("  Original  ", draft.input.text.toString())
        assertEquals(TextRange(3, 7), draft.input.selection)
        assertTrue(draft.form("Different", true, null).canSave)

        draft.receive("Original")
        assertEquals(TextRange(3, 7), draft.input.selection)
        assertFalse(draft.form("Original", true, null).canSave)
        // Whitespace edits remain dirty against raw readbacks while Save compares trimmed values.
        assertFalse(draft.canAdopt())
        assertFalse(draft.receive("Newest"))
        assertEquals("  Original  ", draft.input.text.toString())
        assertEquals(TextRange(3, 7), draft.input.selection)
        assertTrue(draft.form("Newest", true, null).canSave)

        draft.input.edit { replace(0, length, "Newest") }
        assertTrue(draft.canAdopt())
        assertTrue(draft.receive("Fresh"))
        assertEquals("Fresh", draft.input.text.toString())
    }

    @Test
    fun validatesTheNormalizedValueAgainstTheResourceLimit() {
        val blank = renameForm("  ", "Original", true, 10)
        assertEquals(RenameFieldError.Required, blank.error)
        assertFalse(blank.canSave)

        val tooLong = renameForm(" 123456 ", "Old", true, 5)
        assertEquals(RenameFieldError.TooLong, tooLong.error)
        assertFalse(tooLong.canSave)
        assertTrue(renameForm(" 12345 ", "Old", true, 5).canSave)
        assertTrue(renameForm(" 123456 ", "Old", true, null).canSave)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun showFeedbackVisualsRequiresIndefiniteDurationAndPreservesVisualsIdentity() = runTest {
        val snackbar = SnackbarHostState()
        fun visuals(message: String, duration: SnackbarDuration) =
            object : SnackbarVisuals {
                override val message = message
                override val actionLabel: String? = null
                override val withDismissAction = false
                override val duration = duration
            }
        for (invalidDuration in listOf(SnackbarDuration.Short, SnackbarDuration.Long)) {
            var threw = false
            try {
                snackbar.showFeedbackVisuals(visuals("Transient notice", invalidDuration))
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected showFeedbackVisuals to reject $invalidDuration", threw)
        }

        val indefinite = visuals("Managed notice", SnackbarDuration.Indefinite)
        val shown = async { snackbar.showFeedbackVisuals(indefinite) }
        runCurrent()
        assertSame(indefinite, snackbar.currentSnackbarData?.visuals)
        snackbar.currentSnackbarData?.dismiss()
        assertEquals(SnackbarResult.Dismissed, shown.await())
    }
}

package ai.okou.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContentReadTimingTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun shortPreparationStaysQuietAndEndingPreparationClearsTheSkeleton() {
        val preparing = mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            if (rememberPreparationSkeleton(preparing.value)) {
                Box(Modifier.size(24.dp).testTag("skeleton"))
            }
        }
        val skeleton = compose.onNodeWithTag("skeleton")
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
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val syncing = key(thread.value) { rememberContentReadFeedbackAfter(delayMillis.value) }
            if (syncing) Box(Modifier.size(24.dp).testTag("syncing"))
        }
        val syncing = compose.onNodeWithTag("syncing")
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
        compose.mainClock.autoAdvance = false
        compose.setContent {
            if (rememberContentReadSkeleton(start.value)) {
                Box(Modifier.size(24.dp).testTag("skeleton"))
            }
        }
        val skeleton = compose.onNodeWithTag("skeleton")
        skeleton.assertExists()
        updateRead { start.value = clock.markNow() }
        skeleton.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(320)
        skeleton.assertExists()
        updateRead { start.value = null }
        skeleton.assertDoesNotExist()
        val partial = clock.markNow()
        clock += 160.milliseconds
        updateRead { start.value = partial }
        compose.mainClock.advanceTimeBy(48)
        skeleton.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(100)
        skeleton.assertExists()
    }

    @Test
    fun firstPresentationRetainsItsDeadlineAndSkeletonAcrossDependencies() {
        val clock = TestTimeSource()
        val startedAt = mutableStateOf<TimeMark?>(clock.markNow())
        val destination = mutableStateOf("first")
        val pending = mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            if (
                pending.value &&
                    key(destination.value) {
                        rememberContentPresentationSkeleton(startedAt.value, readScope = Unit)
                    }
            ) {
                Box(Modifier.size(24.dp).testTag("skeleton"))
            }
        }

        val skeleton = compose.onNodeWithTag("skeleton")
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
        skeleton.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(304)
        skeleton.assertExists()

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
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val scope = readScope.value
            if (
                rememberContentPresentationSkeleton(
                    start.takeIf { scope != null },
                    preparing = preparing.value,
                    readScope = scope,
                )
            ) {
                Box(Modifier.size(24.dp).testTag("skeleton"))
            }
        }

        val skeleton = compose.onNodeWithTag("skeleton")
        compose.mainClock.advanceTimeBy(128)
        skeleton.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(192)
        skeleton.assertExists()

        updateRead { preparing.value = false }
        skeleton.assertExists()
        updateRead { readScope.value = Any() }
        skeleton.assertExists()

        updateRead { readScope.value = null }
        skeleton.assertDoesNotExist()

        updateRead { readScope.value = Any() }
        skeleton.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(304)
        skeleton.assertExists()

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
        compose.mainClock.autoAdvance = false
        compose.setContent {
            if (rememberContentReadSkeleton(startedAt.value)) {
                Box(Modifier.size(24.dp).testTag("skeleton"))
            }
        }
        val skeleton = compose.onNodeWithTag("skeleton")
        compose.mainClock.advanceTimeBy(304)
        skeleton.assertExists()

        updateRead { startedAt.value = second }
        skeleton.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(304)
        skeleton.assertExists()
    }

    private fun updateRead(change: () -> Unit) {
        // Publish the snapshot before advancing the clock with auto-advance disabled.
        compose.runOnIdle { Snapshot.withMutableSnapshot(change) }
        compose.mainClock.advanceTimeByFrame()
    }
}

class ContentReadFreshnessTest {
    @Test
    fun cachedContentBecomesStaleAfterTenMinutes() {
        val confirmedAt = 1_000_000L
        assertFalse(contentReadCacheIsStale(confirmedAt, confirmedAt))
        assertFalse(contentReadCacheIsStale(confirmedAt, confirmedAt + 600_000L))
        assertTrue(contentReadCacheIsStale(confirmedAt, confirmedAt + 600_001L))
    }

    @Test
    fun cachedContentTreatsBackwardWallClockJumpsAsStale() {
        val confirmedAt = 1_000_000L
        assertTrue(contentReadCacheIsStale(confirmedAt, confirmedAt - 1L))
        assertTrue(contentReadCacheIsStale(confirmedAt, 0L))
    }
}

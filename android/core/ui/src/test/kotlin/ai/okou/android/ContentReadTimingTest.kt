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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import kotlin.time.*
import kotlin.time.Duration.Companion.milliseconds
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
}

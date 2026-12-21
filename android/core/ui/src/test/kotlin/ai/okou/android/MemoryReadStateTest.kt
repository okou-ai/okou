package ai.okou.android

import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryReadStateTest {
    @Test
    fun coldReadStartsSkeletonTimingAndClearsOnSuccessOrFinish() {
        val clock = TestTimeSource()
        val cold = MemoryReadState<String>().starting(clock)
        assertNull(cold.value)
        assertFalse(cold.refreshing)
        assertNotNull(cold.initialReadStartedAt)

        val cancelled = cold.finished()
        assertNull(cancelled.initialReadStartedAt)
        assertFalse(cancelled.refreshing)

        val confirmed = cold.succeeded("items", clock)
        assertEquals("items", confirmed.value)
        assertTrue(confirmed.isFresh)
        assertNull(confirmed.initialReadStartedAt)
        assertFalse(confirmed.refreshing)
        assertFalse(confirmed.unavailable)
        assertNull(confirmed.refreshFailureOrder)
    }

    @Test
    fun freshSnapshotRevalidatesSilentlyWhileExpiredReentryResetsToCold() {
        val clock = TestTimeSource()
        val confirmed = MemoryReadState<String>().succeeded("v1", clock)

        clock += 5.minutes
        val warmEntry = confirmed.forEntry()
        assertEquals("v1", warmEntry.value)
        assertTrue(warmEntry.isFresh)
        val silentRefresh = warmEntry.starting(clock)
        assertFalse(silentRefresh.refreshing)
        assertNull(silentRefresh.initialReadStartedAt)

        clock += 5.minutes
        assertFalse(confirmed.isFresh)
        // Expired while open shows top progress bar while retaining visible content.
        val staleRefresh = confirmed.starting(clock)
        assertEquals("v1", staleRefresh.value)
        assertTrue(staleRefresh.refreshing)
        assertNull(staleRefresh.initialReadStartedAt)

        // Reentry after expiry discards the expired snapshot for cold first-read feedback.
        val coldEntry = confirmed.forEntry()
        assertNull(coldEntry.value)
        assertNull(coldEntry.confirmedAt)
        assertFalse(coldEntry.unavailable)
        val coldStart = coldEntry.starting(clock)
        assertNotNull(coldStart.initialReadStartedAt)
        assertFalse(coldStart.refreshing)
    }

    @Test
    fun warmNonDenialFailureRetainsVisibleDataAndRecordsDismissibleSnackbarOrder() {
        val clock = TestTimeSource()
        val confirmed = MemoryReadState<String>().succeeded("v1", clock)
        val failed = confirmed.failed(denied = false)

        assertEquals("v1", failed.value)
        assertTrue(failed.unavailable)
        assertFalse(failed.initialFailure)
        val order = checkNotNull(failed.refreshFailureOrder)

        assertEquals(order, failed.dismissRefreshFailure(order + 1).refreshFailureOrder)
        assertNull(failed.dismissRefreshFailure(order).refreshFailureOrder)
        assertNull(failed.clearFeedback().refreshFailureOrder)
        assertNull(failed.starting(clock).refreshFailureOrder)
    }

    @Test
    fun accessDeniedEvictsWarmSnapshotAndForcesFreshColdReentry() {
        val clock = TestTimeSource()
        val confirmed = MemoryReadState<String>().succeeded("v1", clock)
        val denied = confirmed.failed(denied = true)

        assertNull(denied.value)
        assertNull(denied.confirmedAt)
        assertTrue(denied.unavailable)
        assertTrue(denied.initialFailure)
        assertNull(denied.refreshFailureOrder)

        val reentry = denied.forEntry()
        assertNull(reentry.value)
        assertFalse(reentry.unavailable)
        assertFalse(reentry.initialFailure)
    }

    @Test
    fun evictedClearsConfirmedSnapshotAndPreservesColdUnavailableOnlyWhenRequested() {
        val clock = TestTimeSource()
        val confirmed = MemoryReadState<String>().succeeded("v1", clock)

        val neutral = confirmed.evicted()
        assertNull(neutral.value)
        assertNull(neutral.confirmedAt)
        assertFalse(neutral.unavailable)

        val unavailable = confirmed.evicted(unavailable = true)
        assertNull(unavailable.value)
        assertTrue(unavailable.initialFailure)
        assertTrue(unavailable.evicted().initialFailure)
    }
}

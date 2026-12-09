package ai.okou.android

import android.os.SystemClock
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class MemorySnapshotFreshnessTest {
    @Test
    fun memorySnapshotsExpireAfterTenMinutesOfDeepSleep() {
        val mark = MemorySnapshotClock.markNow()
        val wrapped =
            TimedMemorySnapshot(
                "snapshot",
                monotonicTimeSource { MemorySnapshotClock.nowMillis() }.markNow(),
            )
        val uptime = SystemClock.uptimeMillis()

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(599_999))
        assertTrue(mark.isFreshMemorySnapshot())
        assertTrue(wrapped.isFresh())

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        assertFalse(mark.isFreshMemorySnapshot())
        assertFalse(wrapped.isFresh())
        assertEquals(uptime, SystemClock.uptimeMillis())
    }

    @Test
    fun timedMemorySnapshotExpiresAtTenMinutesAndSelectsFreshestMark() {
        val clock = TestTimeSource()
        val first = TimedMemorySnapshot("one", clock.markNow())
        clock += 5.minutes
        val second = TimedMemorySnapshot("two", clock.markNow())

        assertTrue(first.isFresh())
        assertEquals(first, first.forEntry())
        assertEquals(
            second.confirmedAt,
            freshestMemorySnapshotMark(first.confirmedAt, second.confirmedAt),
        )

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
    fun markContentReadStartProducesDistinctMarksOnTheSameClockTick() {
        val clock = TestTimeSource()
        val first = markContentReadStart(clock)
        val second = markContentReadStart(clock)

        assertNotSame(first, second)
        assertNotEquals(first, second)
        clock += 250.milliseconds
        assertEquals(250.milliseconds, first.elapsedNow())
        assertEquals(250.milliseconds, second.elapsedNow())
    }
}

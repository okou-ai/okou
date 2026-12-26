package ai.okou.android.chat

import ai.okou.android.core.ui.R as UiR
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationCardTrackerTest {
    @Test
    fun activateAndDeactivateRefCountDuplicateMountedCards() = trackerTest { tracker, _ ->
        assertFalse(tracker.isVisible("a"))
        assertEquals(emptySet<String>(), tracker.visibleKeys)

        assertTrue(tracker.activate("a"))
        assertTrue(tracker.isVisible("a"))
        assertEquals(setOf("a"), tracker.visibleKeys)

        // Duplicate mount for the same key does not transition hidden -> visible again.
        assertFalse(tracker.activate("a"))
        assertFalse(tracker.deactivate("a"))
        assertTrue(tracker.isVisible("a"))

        // Last unmount transitions visible -> hidden.
        assertTrue(tracker.deactivate("a"))
        assertFalse(tracker.isVisible("a"))
        assertEquals(emptySet<String>(), tracker.visibleKeys)
        // Extra deactivate on an already hidden key stays idempotent.
        assertTrue(tracker.deactivate("a"))
    }

    @Test
    fun keyToEvictMaintainsBoundedLruAndEvictsImmediatelyWhenNotRetained() =
        trackerTest(maxRetained = 2) { tracker, _ ->
            assertEquals("drop", tracker.keyToEvict("drop", retain = false))

            assertNull(tracker.keyToEvict("a", retain = true))
            assertNull(tracker.keyToEvict("b", retain = true))
            // Re-activating "a" removes it from the off-screen LRU queue.
            assertTrue(tracker.activate("a"))
            assertNull(tracker.keyToEvict("c", retain = true))
            // Now off-screen queue has ["b", "c"]; marking "b" active leaves only ["c"].
            tracker.markActive("b")
            assertNull(tracker.keyToEvict("d", retain = true))
            // Queue has ["c", "d"]; adding "e" evicts the oldest off-screen key ("c").
            assertEquals("c", tracker.keyToEvict("e", retain = true))
        }

    @Test
    fun launchCoalescedRunsOneTrailingPassForOverlappingTriggers() = trackerTest { tracker, _ ->
        tracker.activate("a")
        val firstGate = CompletableDeferred<Unit>()
        var runs = 0

        val started =
            tracker.launchCoalesced("a") {
                runs++
                if (runs == 1) firstGate.await()
            }
        assertTrue(started)
        runCurrent()
        assertEquals(1, runs)
        assertTrue(tracker.hasJob("a"))

        // Multiple overlapping triggers coalesce into a single pending flag.
        assertFalse(tracker.launchCoalesced("a") { runs++ })
        assertFalse(tracker.launchCoalesced("a") { runs++ })
        assertTrue(tracker.hasPending("a"))

        firstGate.complete(Unit)
        runCurrent()
        assertEquals(2, runs)
        assertFalse(tracker.hasJob("a"))
        assertFalse(tracker.hasPending("a"))
    }

    @Test
    fun launchCoalescedMarksPendingWhenBusyAndStopsWhenShouldContinueReturnsFalse() =
        trackerTest { tracker, _ ->
            tracker.activate("a")
            var runs = 0

            assertFalse(tracker.launchCoalesced("a", busy = true) { runs++ })
            assertTrue(tracker.hasPending("a"))
            assertEquals(0, runs)

            val firstGate = CompletableDeferred<Unit>()
            assertTrue(
                tracker.launchCoalesced("a") {
                    runs++
                    if (runs == 1) firstGate.await()
                },
            )
            runCurrent()
            assertEquals(1, runs)
            assertFalse(tracker.hasPending("a"))

            // Queue a trailing pass, then deactivate before the first run completes.
            assertFalse(tracker.launchCoalesced("a") { runs++ })
            assertTrue(tracker.hasPending("a"))
            tracker.deactivate("a")

            firstGate.complete(Unit)
            runCurrent()
            assertEquals(1, runs)
            assertTrue(tracker.hasPending("a"))
        }

    @Test
    fun cancelControlsWhetherPendingStateIsCleared() = trackerTest { tracker, _ ->
        tracker.activate("a")
        val gate = CompletableDeferred<Unit>()

        assertTrue(tracker.launchCoalesced("a") { gate.await() })
        runCurrent()
        tracker.requestPending("a")
        assertTrue(tracker.cancel("a", clearPending = false))
        assertTrue(tracker.hasPending("a"))
        assertFalse(tracker.hasJob("a"))
        assertFalse(tracker.cancel("a", clearPending = true))
        assertFalse(tracker.hasPending("a"))
    }

    @Test
    fun launchExclusivePreventsOverlapAndGuardsFinallyAgainstStaleReplacement() =
        trackerTest { tracker, _ ->
            val firstGate = CompletableDeferred<Unit>()
            val secondGate = CompletableDeferred<Unit>()
            var firstStarted = 0
            var firstFinally = 0
            var secondStarted = 0
            var secondFinally = 0

            assertTrue(
                tracker.launchExclusive("a", { firstStarted++ }, { firstFinally++ }) {
                    firstGate.await()
                },
            )
            assertEquals(1, firstStarted)
            assertFalse(tracker.launchExclusive("a") {})

            // Cancel first job and immediately replace it before the first coroutine unwinds.
            assertTrue(tracker.cancel("a"))
            assertTrue(
                tracker.launchExclusive("a", { secondStarted++ }, { secondFinally++ }) {
                    secondGate.await()
                },
            )
            runCurrent()
            assertEquals(1, secondStarted)
            assertEquals(0, firstFinally)
            assertTrue(tracker.hasJob("a"))

            secondGate.complete(Unit)
            runCurrent()
            assertEquals(1, secondFinally)
            assertFalse(tracker.hasJob("a"))
        }

    @Test
    fun cancelledScopeRejectsNewLaunchesAndClearCancelsActiveJobs() =
        trackerTest { tracker, scope ->
            val gate = CompletableDeferred<Unit>()
            var cancelled = false
            var finallyCalls = 0

            tracker.activate("a")
            assertTrue(
                tracker.launchExclusive("a", onFinally = { finallyCalls++ }) {
                    try {
                        gate.await()
                    } catch (cancelledException: CancellationException) {
                        cancelled = true
                        throw cancelledException
                    }
                },
            )
            runCurrent()
            tracker.requestPending("a")
            tracker.keyToEvict("b", retain = true)
            assertTrue(tracker.hasJob("a"))
            assertTrue(tracker.hasPending("a"))

            tracker.clear()
            runCurrent()
            assertTrue(scope.isActive)
            assertTrue(cancelled)
            assertEquals(0, finallyCalls)
            assertFalse(tracker.hasPending("a"))
            assertFalse(tracker.hasJob("a"))
            assertNull(tracker.keyToEvict("c", retain = true))

            scope.cancel()
            assertFalse(tracker.launchCoalesced("a") {})
            assertFalse(tracker.launchExclusive("a") {})
        }

    @Test
    fun visibleConversationCardsQueriesTrackRefCountsAndSnapshotKeysSurviveMutation() =
        trackerTest { tracker, _ ->
            val visible = VisibleConversationCards<String>()
            assertTrue(visible.isEmpty())
            assertFalse(visible.isNotEmpty())
            assertFalse("a" in visible)
            assertFalse(visible.any { true })
            assertEquals(emptySet<String>(), visible.keys)

            assertTrue(visible.enter("a"))
            assertFalse(visible.enter("a"))
            assertTrue(visible.enter("b"))
            assertTrue("a" in visible)
            assertTrue("b" in visible)
            assertFalse("c" in visible)
            assertFalse(visible.isEmpty())
            assertTrue(visible.isNotEmpty())
            assertTrue(visible.any { it == "b" })
            assertFalse(visible.any { it == "c" })

            // Iterating snapshot keys stays stable even when each step mutates occurrences.
            val visited = mutableListOf<String>()
            for (key in visible.keys) {
                visited += key
                visible.leave(key)
                visible.enter("c")
            }
            assertEquals(listOf("a", "b"), visited)
            assertEquals(setOf("a", "c"), visible.keys)
            assertTrue("a" in visible)
            assertFalse("b" in visible)
            assertTrue("c" in visible)

            visible.leave("a")
            visible.leave("a")
            assertFalse("a" in visible)
            visible.leave("c")
            assertTrue("c" in visible)
            visible.leave("c")
            assertTrue(visible.isEmpty())
            assertFalse(visible.isNotEmpty())

            // ConversationCardTracker.visibleKeys also yields a snapshot safe across mutations.
            tracker.activate("x")
            tracker.activate("y")
            val trackerVisited = mutableListOf<String>()
            for (key in tracker.visibleKeys) {
                trackerVisited += key
                assertTrue(tracker.deactivate(key))
                tracker.activate("z")
            }
            assertEquals(listOf("x", "y"), trackerVisited)
            assertEquals(setOf("z"), tracker.visibleKeys)
            assertFalse(tracker.isVisible("x"))
            assertFalse(tracker.isVisible("y"))
            assertTrue(tracker.isVisible("z"))
        }

    @Test
    fun distinctActiveKeyPassAllocatesLinearlyAndHandlesDuplicateDeactivation() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            fun measurePassBytes(keyCount: Int): Long {
                val keys = List(keyCount) { "card-$it" }
                val tracker = ConversationCardTracker<String>(scope)
                for (key in keys) {
                    assertTrue(tracker.activate(key))
                    assertFalse(tracker.activate(key))
                }
                var completed = 0
                fun runPass() {
                    for (key in tracker.visibleKeys) {
                        assertTrue(tracker.isVisible(key))
                        assertTrue(tracker.launchCoalesced(key) { completed++ })
                    }
                }
                val threadBean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
                if (
                    threadBean == null ||
                        !threadBean.isThreadAllocatedMemorySupported ||
                        !threadBean.isThreadAllocatedMemoryEnabled
                ) {
                    runPass()
                    assertEquals(keyCount, completed)
                    for (key in keys) {
                        assertFalse(tracker.deactivate(key))
                        assertTrue(tracker.isVisible(key))
                        assertTrue(tracker.deactivate(key))
                        assertFalse(tracker.isVisible(key))
                    }
                    return -1L
                }
                repeat(20) { runPass() }
                val samples =
                    LongArray(7) {
                        val before = threadBean.currentThreadAllocatedBytes
                        repeat(20) { runPass() }
                        threadBean.currentThreadAllocatedBytes - before
                    }
                samples.sort()
                val expectedRuns = (20 + 7 * 20) * keyCount
                assertEquals(expectedRuns, completed)

                // Single-key visibility checks on active keys must not copy the visible key set.
                repeat(20) { for (i in keys.indices) assertTrue(tracker.isVisible(keys[i])) }
                val beforeChecks = threadBean.currentThreadAllocatedBytes
                repeat(20) { for (i in keys.indices) assertTrue(tracker.isVisible(keys[i])) }
                val checkBytes = threadBean.currentThreadAllocatedBytes - beforeChecks
                assertTrue(
                    "Expected O(1) isVisible allocations at V=$keyCount, got $checkBytes B",
                    checkBytes < 4 * 1024L,
                )

                val beforeDeactivate = threadBean.currentThreadAllocatedBytes
                for (i in keys.indices) {
                    val key = keys[i]
                    assertFalse(tracker.deactivate(key))
                    assertTrue(tracker.isVisible(key))
                    assertTrue(tracker.deactivate(key))
                    assertFalse(tracker.isVisible(key))
                }
                val deactivateBytes = threadBean.currentThreadAllocatedBytes - beforeDeactivate
                assertTrue(
                    "Expected O(1) deactivate allocations at V=$keyCount, got $deactivateBytes B",
                    deactivateBytes < 8 * 1024L,
                )
                assertEquals(emptySet<String>(), tracker.visibleKeys)
                return samples[samples.size / 2]
            }

            val smallBytes = measurePassBytes(10)
            val largeBytes = measurePassBytes(80)
            if (smallBytes > 0L && largeBytes > 0L) {
                // 8x more active keys should grow linearly (~8x), well below quadratic (~64x).
                assertTrue(
                    "Expected linear allocation from V=10 ($smallBytes B) to V=80 ($largeBytes B)",
                    largeBytes <= smallBytes * 16L,
                )
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun followupStatusCopyMapsAllStatesAndOptionalFailureResource() {
        val failedRes = UiR.string.conversation_action_access_followup_failed
        assertNull(followupStatusCopy(FollowupState.Idle, failedRes = failedRes))
        assertNull(followupStatusCopy(FollowupState.Sending, failedRes = failedRes))
        assertNull(followupStatusCopy(FollowupState.Failed))
        val expected = ActionStatusNote(failedRes, error = true)
        assertEquals(expected, followupStatusCopy(FollowupState.Failed, failedRes = failedRes))
        val expectedValue =
            ActionStatusNote(UiR.string.conversation_action_followup_sent, error = false)
        assertEquals(expectedValue, followupStatusCopy(FollowupState.Sent))
        val actionStatusNote = ActionStatusNote(UiR.string.chat_followup_rejected, error = true)
        assertEquals(actionStatusNote, followupStatusCopy(FollowupState.Rejected))
        assertEquals(
            ActionStatusNote(UiR.string.chat_followup_revoked, error = true),
            followupStatusCopy(FollowupState.Revoked),
        )
    }

    private fun trackerTest(
        maxRetained: Int? = null,
        block: suspend TestScope.(ConversationCardTracker<String>, CoroutineScope) -> Unit,
    ) = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val tracker =
                if (maxRetained == null) ConversationCardTracker<String>(scope)
                else ConversationCardTracker(scope, maxRetained = maxRetained)
            block(tracker, scope)
        } finally {
            scope.cancel()
        }
    }
}

package ai.okou.android.chat

import ai.okou.android.core.ui.R as UiR
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
                tracker.launchExclusive(
                    "a",
                    onStarted = { firstStarted++ },
                    onFinally = { firstFinally++ },
                ) {
                    firstGate.await()
                },
            )
            assertEquals(1, firstStarted)
            assertFalse(tracker.launchExclusive("a") {})

            // Cancel first job and immediately replace it before the first coroutine unwinds.
            assertTrue(tracker.cancel("a"))
            assertTrue(
                tracker.launchExclusive(
                    "a",
                    onStarted = { secondStarted++ },
                    onFinally = { secondFinally++ },
                ) {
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
    fun followupStatusCopyReturnsNullForIdleAndSending() {
        assertNull(
            followupStatusCopy(
                FollowupState.Idle,
                failedRes = UiR.string.conversation_action_access_followup_failed,
            ),
        )
        assertNull(
            followupStatusCopy(
                FollowupState.Sending,
                failedRes = UiR.string.conversation_action_access_followup_failed,
            ),
        )
    }

    @Test
    fun followupStatusCopyUsesOptionalResourceForFailed() {
        assertNull(followupStatusCopy(FollowupState.Failed))
        assertEquals(
            ActionStatusNote(UiR.string.conversation_action_access_followup_failed, error = true),
            followupStatusCopy(
                FollowupState.Failed,
                failedRes = UiR.string.conversation_action_access_followup_failed,
            ),
        )
    }

    @Test
    fun followupStatusCopyMapsSettledOutcomesWithExpectedErrorFlags() {
        assertEquals(
            ActionStatusNote(UiR.string.conversation_action_followup_sent, error = false),
            followupStatusCopy(FollowupState.Sent),
        )
        assertEquals(
            ActionStatusNote(UiR.string.chat_followup_rejected, error = true),
            followupStatusCopy(FollowupState.Rejected),
        )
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

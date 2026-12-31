package ai.okou.android.chat

import kotlinx.coroutines.*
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
            runCurrent()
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

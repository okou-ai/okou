package ai.okou.android.chat

import ai.okou.android.feature.conversation.R
import ai.okou.android.runStep
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ResponseFeedbackModelTest {
    private class Service : ResponseFeedbackService {
        var saved = emptyMap<String, ResponseRating>()
        var read: suspend () -> Map<String, ResponseRating> = { saved }
        var beforeWrite: suspend () -> Unit = {}
        val requests = mutableListOf<String>()

        override suspend fun ratings(threadId: String): Map<String, ResponseRating> {
            requests += "read"
            return read()
        }

        override suspend fun update(
            threadId: String,
            runId: String,
            feedback: ResponseFeedback?,
        ) {
            requests += if (feedback == null) "remove" else "save"
            beforeWrite()
            saved = if (feedback == null) saved - runId else saved + (runId to feedback.rating)
        }
    }

    private val service = Service()

    private fun feedbackTest(block: suspend TestScope.(ResponseFeedbackModel) -> Unit) = runTest {
        block(ResponseFeedbackModel(service, this, { true }))
    }

    private fun TestScope.open(
        owner: ResponseFeedbackModel,
        reply: String,
        thread: String = "chat",
    ) {
        owner.historyChanged(thread, setOf(reply))
        load(owner, thread)
    }

    private fun TestScope.load(owner: ResponseFeedbackModel, thread: String = "chat") {
        owner.load(thread)
        runCurrent()
    }

    @Test
    fun firstAndLaterRepliesWaitForOneReadAndThenUseTheRestoredVote() = feedbackTest { owner ->
        owner.historyChanged("chat", emptySet())
        load(owner)
        assertTrue(service.requests.isEmpty())
        owner.endVisit()

        val result = CompletableDeferred<Map<String, ResponseRating>>()
        service.read = { result.await() }
        open(owner, "first")
        owner.historyChanged("chat", setOf("first", "new"))
        owner.rate("first", ResponseRating.UP)
        owner.rate("new", ResponseRating.DOWN)
        assertFalse(owner.state.value.canRate)
        assertNull(owner.state.value.draft)
        runStep { result.complete(mapOf("new" to ResponseRating.DOWN)) }
        owner.load("chat")
        runStep { owner.rate("new", ResponseRating.DOWN) }
        assertEquals(listOf("read", "remove"), service.requests)
        assertNull(owner.state.value.draft)
        assertTrue(owner.state.value.ratings.isEmpty())
        assertTrue(owner.state.value.canRate)
    }

    @Test
    fun reopeningTheSameChatReplacesEvenANonCancellableRead() = feedbackTest { owner ->
        val old = CompletableDeferred<Map<String, ResponseRating>>()
        service.read = { withContext(NonCancellable) { old.await() } }
        open(owner, "reply")
        owner.endVisit()
        service.read = { mapOf("reply" to ResponseRating.DOWN) }
        load(owner)
        val reopened = owner.state.value
        runStep { old.complete(mapOf("reply" to ResponseRating.UP)) }
        assertEquals(ResponseRating.DOWN, reopened.ratings["reply"])
        assertTrue(reopened.canRate)
        assertEquals(reopened, owner.state.value)
    }

    @Test
    fun failedRefreshKeepsTheLastSelectionButLocksAllRepliesUntilReopened() =
        feedbackTest { owner ->
            service.saved = mapOf("old" to ResponseRating.UP)
            open(owner, "old")
            owner.endVisit()
            assertFalse(owner.state.value.canRate)
            val error = IOException("read failed")
            service.read = { throw error }
            load(owner)
            owner.historyChanged("chat", setOf("old", "new"))
            owner.rate("old", ResponseRating.UP)
            owner.rate("new", ResponseRating.DOWN)
            assertNull(owner.state.value.draft)
            assertEquals(service.saved, owner.state.value.ratings)
            assertFalse(owner.state.value.canRate)
            val message = checkNotNull(owner.state.value.failure)
            assertEquals(R.string.response_feedback_load_failed, message.value)
            owner.dismissFailure(message)
            assertNull(owner.state.value.failure)
            assertEquals(ChatReadPhase.Failed, owner.state.value.readPhase)
            assertFalse(owner.state.value.canRate)

            owner.endVisit()
            service.read = { emptyMap() }
            load(owner)
            assertEquals(listOf("read", "read", "read"), service.requests)
            assertNull(owner.state.value.failure)
            assertTrue(owner.state.value.ratings.isEmpty())
            assertTrue(owner.state.value.canRate)
        }

    private fun TestScope.leaveWithPendingVote(
        owner: ResponseFeedbackModel,
    ): CompletableDeferred<Unit> {
        val release = CompletableDeferred<Unit>()
        service.beforeWrite = { release.await() }
        runStep { owner.rate("reply", ResponseRating.UP) }
        owner.endVisit()
        return release
    }

    @Test
    fun reopeningWaitsForEachPendingVoteAndRemovalBeforeRefreshing() = feedbackTest { owner ->
        open(owner, "reply")
        for (expected in listOf(ResponseRating.UP, null)) {
            val release = leaveWithPendingVote(owner)
            load(owner)
            assertFalse(owner.state.value.canRate)
            owner.rate("reply", ResponseRating.UP)
            runStep { release.complete(Unit) }
            assertTrue(owner.state.value.canRate)
            assertEquals(expected, owner.state.value.ratings["reply"])
        }
        assertEquals(listOf("read", "save", "read", "remove", "read"), service.requests)
    }

    @Test
    fun anotherChatCanLoadWhileTheOriginalChatWaitsForItsSave() = feedbackTest { owner ->
        open(owner, "reply")
        val release = leaveWithPendingVote(owner)
        open(owner, "another", thread = "other")
        assertTrue(owner.state.value.canRate)
        assertTrue(owner.state.value.ratings.isEmpty())

        owner.endVisit()
        open(owner, "reply")
        assertFalse(owner.state.value.canRate)
        runStep { release.complete(Unit) }
        assertEquals(ResponseRating.UP, owner.state.value.ratings["reply"])
        assertTrue(owner.state.value.canRate)
        assertEquals(listOf("read", "save", "read", "read"), service.requests)
    }

    @Test
    fun aSaveCompletingOnAnotherChatCannotChangeItsSelectionOrDismissItsDraft() =
        feedbackTest { owner ->
            open(owner, "reply")
            val release = leaveWithPendingVote(owner)
            open(owner, "another", thread = "other")
            owner.rate("another", ResponseRating.DOWN)
            runStep { release.complete(Unit) }
            assertEquals(ResponseRating.UP, service.saved["reply"])
            assertTrue(owner.state.value.ratings.isEmpty())
            assertEquals("another", owner.state.value.draft?.runId)
        }

    @Test
    fun rejectedRemovalKeepsTheConfirmedVoteAndReportsTheFailureInThisVisit() =
        feedbackTest { owner ->
            service.saved = mapOf("reply" to ResponseRating.DOWN)
            open(owner, "reply")
            val denied = IOException("storage unavailable")
            service.beforeWrite = { throw denied }
            runStep { owner.rate("reply", ResponseRating.DOWN) }
            assertEquals(ResponseRating.DOWN, owner.state.value.ratings["reply"])
            assertTrue(owner.state.value.canRate)
            assertEquals(R.string.response_feedback_save_failed, owner.state.value.failure?.value)
            owner.endVisit()
            assertNull(owner.state.value.failure)
        }

    @Test
    fun draftStaysEditableButCannotSubmitDuringRefresh() = feedbackTest { owner ->
        open(owner, "reply")
        owner.rate("reply", ResponseRating.DOWN)
        owner.toggle(ResponseReason.SLOW)
        owner.endVisit()
        val result = CompletableDeferred<Map<String, ResponseRating>>()
        service.read = { result.await() }
        load(owner)
        owner.toggle(ResponseReason.OTHER)
        runStep { owner.submit() }
        val expected = setOf(ResponseReason.SLOW, ResponseReason.OTHER)
        assertEquals(expected, owner.state.value.draft?.reasons)
        assertEquals(listOf("read", "read"), service.requests)
        runStep { result.complete(emptyMap()) }
        runStep { owner.submit() }
        assertEquals(ResponseRating.DOWN, owner.state.value.ratings["reply"])
        assertNull(owner.state.value.draft)
    }

    @Test
    fun switchingOrEvictingHistoryRetiresThePreviousOwner() = feedbackTest { owner ->
        val old = CompletableDeferred<Map<String, ResponseRating>>()
        service.read = { withContext(NonCancellable) { old.await() } }
        open(owner, "old")
        owner.historyChanged("other", setOf("new"))
        runStep { old.completeExceptionally(IOException("storage unavailable")) }
        assertEquals(ResponseFeedbackState(threadId = "other"), owner.state.value)
        owner.historyChanged(null, emptySet())
        assertEquals(ResponseFeedbackState(), owner.state.value)
    }
}

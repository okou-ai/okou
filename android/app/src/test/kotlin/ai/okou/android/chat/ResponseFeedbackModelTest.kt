package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.api.generated.ChatResponseFeedbackRating as Rating
import ai.okou.android.api.generated.ChatResponseFeedbackRequest
import ai.okou.android.api.generated.ChatResponseFeedbackRequestReasonsItem as Reason
import ai.okou.android.api.httpError
import ai.okou.android.runStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ResponseFeedbackModelTest {
    private class Service : ResponseFeedbackService {
        var saved = emptyMap<String, Rating>()
        var read: suspend () -> Map<String, Rating> = { saved }
        var beforeWrite: suspend () -> Unit = {}
        val requests = mutableListOf<String>()

        override suspend fun ratings(threadId: String): Map<String, Rating> {
            requests += "GET"
            return read()
        }

        override suspend fun save(
            threadId: String,
            runId: String,
            request: ChatResponseFeedbackRequest,
        ): Rating {
            requests += "PUT"
            beforeWrite()
            val rating = Rating.valueOf(request.rating.name)
            saved = saved + (runId to rating)
            return rating
        }

        override suspend fun remove(threadId: String, runId: String) {
            requests += "DELETE"
            beforeWrite()
            saved = saved - runId
        }
    }

    private val service = Service()
    private val failures = mutableListOf<Exception>()

    private fun feedbackTest(block: suspend TestScope.(ResponseFeedbackModel) -> Unit) = runTest {
        block(ResponseFeedbackModel(service, this, { true }, failures::add))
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

        val result = CompletableDeferred<Map<String, Rating>>()
        service.read = { result.await() }
        open(owner, "first")
        owner.historyChanged("chat", setOf("first", "new"))
        owner.rate("first", Rating.UP)
        owner.rate("new", Rating.DOWN)
        assertFalse(owner.state.value.canRate)
        assertNull(owner.state.value.draft)
        runStep { result.complete(mapOf("new" to Rating.DOWN)) }
        owner.load("chat")
        runStep { owner.rate("new", Rating.DOWN) }
        assertEquals(listOf("GET", "DELETE"), service.requests)
        assertNull(owner.state.value.draft)
        assertTrue(owner.state.value.ratings.isEmpty())
        assertTrue(owner.state.value.canRate)
    }

    @Test
    fun reopeningTheSameChatReplacesEvenANonCancellableRead() = feedbackTest { owner ->
        val old = CompletableDeferred<Map<String, Rating>>()
        service.read = { withContext(NonCancellable) { old.await() } }
        open(owner, "reply")
        owner.endVisit()
        service.read = { mapOf("reply" to Rating.DOWN) }
        load(owner)
        val reopened = owner.state.value
        runStep { old.complete(mapOf("reply" to Rating.UP)) }
        assertEquals(Rating.DOWN, reopened.ratings["reply"])
        assertTrue(reopened.canRate)
        assertEquals(reopened, owner.state.value)
    }

    @Test
    fun failedRefreshKeepsTheLastSelectionButLocksAllRepliesUntilReopened() =
        feedbackTest { owner ->
            service.saved = mapOf("old" to Rating.UP)
            open(owner, "old")
            owner.endVisit()
            assertFalse(owner.state.value.canRate)
            val error = httpError(400)
            service.read = { throw error }
            load(owner)
            owner.historyChanged("chat", setOf("old", "new"))
            owner.rate("old", Rating.UP)
            owner.rate("new", Rating.DOWN)
            assertNull(owner.state.value.draft)
            assertEquals(service.saved, owner.state.value.ratings)
            assertFalse(owner.state.value.canRate)
            val message = checkNotNull(owner.state.value.failure)
            assertEquals(R.string.response_feedback_load_failed, message.value)
            assertEquals(listOf(error), failures)
            owner.dismissFailure(message)
            assertNull(owner.state.value.failure)
            assertEquals(ChatReadPhase.Failed, owner.state.value.readPhase)
            assertFalse(owner.state.value.canRate)

            owner.endVisit()
            service.read = { emptyMap() }
            load(owner)
            assertEquals(listOf("GET", "GET", "GET"), service.requests)
            assertNull(owner.state.value.failure)
            assertTrue(owner.state.value.ratings.isEmpty())
            assertTrue(owner.state.value.canRate)
        }

    @Test
    fun reopeningWaitsForEachPendingVoteAndRemovalBeforeRefreshing() = feedbackTest { owner ->
        open(owner, "reply")
        for (expected in listOf(Rating.UP, null)) {
            val release = CompletableDeferred<Unit>()
            service.beforeWrite = { release.await() }
            runStep { owner.rate("reply", Rating.UP) }
            owner.endVisit()
            load(owner)
            assertFalse(owner.state.value.canRate)
            owner.rate("reply", Rating.UP)
            runStep { release.complete(Unit) }
            assertTrue(owner.state.value.canRate)
            assertEquals(expected, owner.state.value.ratings["reply"])
        }
        assertEquals(listOf("GET", "PUT", "GET", "DELETE", "GET"), service.requests)
    }

    @Test
    fun anotherChatCanLoadWhileTheOriginalChatWaitsForItsSave() = feedbackTest { owner ->
        open(owner, "reply")
        val release = CompletableDeferred<Unit>()
        service.beforeWrite = { release.await() }
        runStep { owner.rate("reply", Rating.UP) }
        owner.endVisit()
        open(owner, "another", thread = "other")
        assertTrue(owner.state.value.canRate)
        assertTrue(owner.state.value.ratings.isEmpty())

        owner.endVisit()
        open(owner, "reply")
        assertFalse(owner.state.value.canRate)
        runStep { release.complete(Unit) }
        assertEquals(Rating.UP, owner.state.value.ratings["reply"])
        assertTrue(owner.state.value.canRate)
        assertEquals(listOf("GET", "PUT", "GET", "GET"), service.requests)
    }

    @Test
    fun aSaveCompletingOnAnotherChatCannotChangeItsSelectionOrDismissItsDraft() =
        feedbackTest { owner ->
            open(owner, "reply")
            val release = CompletableDeferred<Unit>()
            service.beforeWrite = { release.await() }
            runStep { owner.rate("reply", Rating.UP) }
            owner.endVisit()
            open(owner, "another", thread = "other")
            owner.rate("another", Rating.DOWN)
            runStep { release.complete(Unit) }
            assertEquals(Rating.UP, service.saved["reply"])
            assertTrue(owner.state.value.ratings.isEmpty())
            assertEquals("another", owner.state.value.draft?.runId)
        }

    @Test
    fun rejectedRemovalKeepsTheConfirmedVoteAndReportsTheFailureInThisVisit() =
        feedbackTest { owner ->
            service.saved = mapOf("reply" to Rating.DOWN)
            open(owner, "reply")
            val denied = httpError(403)
            service.beforeWrite = { throw denied }
            runStep { owner.rate("reply", Rating.DOWN) }
            assertEquals(listOf(denied), failures)
            assertEquals(Rating.DOWN, owner.state.value.ratings["reply"])
            assertTrue(owner.state.value.canRate)
            assertEquals(R.string.response_feedback_save_failed, owner.state.value.failure?.value)
            owner.endVisit()
            assertNull(owner.state.value.failure)
        }

    @Test
    fun draftStaysEditableButCannotSubmitDuringRefresh() = feedbackTest { owner ->
        open(owner, "reply")
        owner.rate("reply", Rating.DOWN)
        owner.toggle(Reason.SLOW)
        owner.endVisit()
        val result = CompletableDeferred<Map<String, Rating>>()
        service.read = { result.await() }
        load(owner)
        owner.toggle(Reason.OTHER)
        runStep { owner.submit() }
        assertEquals(setOf(Reason.SLOW, Reason.OTHER), owner.state.value.draft?.reasons)
        assertEquals(listOf("GET", "GET"), service.requests)
        runStep { result.complete(emptyMap()) }
        runStep { owner.submit() }
        assertEquals(Rating.DOWN, owner.state.value.ratings["reply"])
        assertNull(owner.state.value.draft)
    }

    @Test
    fun switchingOrEvictingHistoryRetiresThePreviousOwner() = feedbackTest { owner ->
        val old = CompletableDeferred<Map<String, Rating>>()
        service.read = { withContext(NonCancellable) { old.await() } }
        open(owner, "old")
        owner.historyChanged("other", setOf("new"))
        runStep { old.completeExceptionally(httpError(403)) }
        assertTrue(failures.isEmpty())
        assertEquals(ResponseFeedbackState(threadId = "other"), owner.state.value)
        owner.historyChanged(null, emptySet())
        assertEquals(ResponseFeedbackState(), owner.state.value)
    }
}

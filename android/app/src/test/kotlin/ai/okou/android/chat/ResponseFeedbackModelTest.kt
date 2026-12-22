package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatResponseFeedbackRating as Rating
import ai.okou.android.api.generated.ChatResponseFeedbackRequest
import ai.okou.android.api.generated.ChatResponseFeedbackRequestReasonsItem as Reason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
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

    @Test
    fun firstAndLaterRepliesWaitForOneReadAndThenUseTheRestoredVote() = runTest {
        val owner = ResponseFeedbackModel(service, this, { true }, failures::add)
        owner.historyChanged("chat", emptySet())
        owner.load("chat")
        runCurrent()
        assertTrue(service.requests.isEmpty())
        owner.endVisit()

        val result = CompletableDeferred<Map<String, Rating>>()
        service.read = { result.await() }
        owner.historyChanged("chat", setOf("first"))
        owner.load("chat")
        runCurrent()
        owner.historyChanged("chat", setOf("first", "new"))
        owner.rate("first", Rating.UP)
        owner.rate("new", Rating.DOWN)
        assertFalse(owner.state.value.canRate)
        assertNull(owner.state.value.draft)
        result.complete(mapOf("new" to Rating.DOWN))
        runCurrent()
        owner.load("chat")
        owner.rate("new", Rating.DOWN)
        runCurrent()
        assertEquals(listOf("GET", "DELETE"), service.requests)
        assertNull(owner.state.value.draft)
        assertTrue(owner.state.value.ratings.isEmpty())
        assertTrue(owner.state.value.canRate)
    }

    @Test
    fun reopeningTheSameChatReplacesEvenANonCancellableRead() = runTest {
        val owner = ResponseFeedbackModel(service, this, { true }, failures::add)
        val old = CompletableDeferred<Map<String, Rating>>()
        service.read = { withContext(NonCancellable) { old.await() } }
        owner.historyChanged("chat", setOf("reply"))
        owner.load("chat")
        runCurrent()
        owner.endVisit()
        service.read = { mapOf("reply" to Rating.DOWN) }
        owner.load("chat")
        runCurrent()
        val reopened = owner.state.value
        old.complete(mapOf("reply" to Rating.UP))
        runCurrent()
        assertEquals(Rating.DOWN, reopened.ratings["reply"])
        assertTrue(reopened.canRate)
        assertEquals(reopened, owner.state.value)
    }

    @Test
    fun failedRefreshKeepsTheLastSelectionButLocksAllRepliesUntilReopened() = runTest {
        val owner = ResponseFeedbackModel(service, this, { true }, failures::add)
        service.saved = mapOf("old" to Rating.UP)
        owner.historyChanged("chat", setOf("old"))
        owner.load("chat")
        runCurrent()
        owner.endVisit()
        assertFalse(owner.state.value.canRate)
        val error = ApiFailure.Http(400, null, null, null)
        service.read = { throw error }
        owner.load("chat")
        runCurrent()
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
        owner.load("chat")
        runCurrent()
        assertEquals(listOf("GET", "GET", "GET"), service.requests)
        assertNull(owner.state.value.failure)
        assertTrue(owner.state.value.ratings.isEmpty())
        assertTrue(owner.state.value.canRate)
    }

    @Test
    fun reopeningWaitsForEachPendingVoteAndRemovalBeforeRefreshing() = runTest {
        val owner = ResponseFeedbackModel(service, this, { true }, failures::add)
        owner.historyChanged("chat", setOf("reply"))
        owner.load("chat")
        runCurrent()
        for (expected in listOf(Rating.UP, null)) {
            val release = CompletableDeferred<Unit>()
            service.beforeWrite = { release.await() }
            owner.rate("reply", Rating.UP)
            runCurrent()
            owner.endVisit()
            owner.load("chat")
            runCurrent()
            assertFalse(owner.state.value.canRate)
            owner.rate("reply", Rating.UP)
            release.complete(Unit)
            runCurrent()
            assertTrue(owner.state.value.canRate)
            assertEquals(expected, owner.state.value.ratings["reply"])
        }
        assertEquals(listOf("GET", "PUT", "GET", "DELETE", "GET"), service.requests)
    }

    @Test
    fun anotherChatCanLoadWhileTheOriginalChatWaitsForItsSave() = runTest {
        val owner = ResponseFeedbackModel(service, this, { true }, failures::add)
        owner.historyChanged("chat", setOf("reply"))
        owner.load("chat")
        runCurrent()
        val release = CompletableDeferred<Unit>()
        service.beforeWrite = { release.await() }
        owner.rate("reply", Rating.UP)
        runCurrent()
        owner.endVisit()
        owner.historyChanged("other", setOf("another"))
        owner.load("other")
        runCurrent()
        assertTrue(owner.state.value.canRate)
        assertTrue(owner.state.value.ratings.isEmpty())

        owner.endVisit()
        owner.historyChanged("chat", setOf("reply"))
        owner.load("chat")
        runCurrent()
        assertFalse(owner.state.value.canRate)
        release.complete(Unit)
        runCurrent()
        assertEquals(Rating.UP, owner.state.value.ratings["reply"])
        assertTrue(owner.state.value.canRate)
        assertEquals(listOf("GET", "PUT", "GET", "GET"), service.requests)
    }

    @Test
    fun aSaveCompletingOnAnotherChatCannotChangeItsSelectionOrDismissItsDraft() = runTest {
        val owner = ResponseFeedbackModel(service, this, { true }, failures::add)
        owner.historyChanged("chat", setOf("reply"))
        owner.load("chat")
        runCurrent()
        val release = CompletableDeferred<Unit>()
        service.beforeWrite = { release.await() }
        owner.rate("reply", Rating.UP)
        runCurrent()
        owner.endVisit()
        owner.historyChanged("other", setOf("another"))
        owner.load("other")
        runCurrent()
        owner.rate("another", Rating.DOWN)
        release.complete(Unit)
        runCurrent()
        assertEquals(Rating.UP, service.saved["reply"])
        assertTrue(owner.state.value.ratings.isEmpty())
        assertEquals("another", owner.state.value.draft?.runId)
    }

    @Test
    fun rejectedRemovalKeepsTheConfirmedVoteAndReportsTheFailureInThisVisit() = runTest {
        val owner = ResponseFeedbackModel(service, this, { true }, failures::add)
        service.saved = mapOf("reply" to Rating.DOWN)
        owner.historyChanged("chat", setOf("reply"))
        owner.load("chat")
        runCurrent()
        val denied = ApiFailure.Http(403, null, null, null)
        service.beforeWrite = { throw denied }
        owner.rate("reply", Rating.DOWN)
        runCurrent()
        assertEquals(listOf(denied), failures)
        assertEquals(Rating.DOWN, owner.state.value.ratings["reply"])
        assertTrue(owner.state.value.canRate)
        assertEquals(R.string.response_feedback_save_failed, owner.state.value.failure?.value)
        owner.endVisit()
        assertNull(owner.state.value.failure)
    }

    @Test
    fun draftStaysEditableButCannotSubmitDuringRefresh() = runTest {
        val owner = ResponseFeedbackModel(service, this, { true }, failures::add)
        owner.historyChanged("chat", setOf("reply"))
        owner.load("chat")
        runCurrent()
        owner.rate("reply", Rating.DOWN)
        owner.toggle(Reason.SLOW)
        owner.endVisit()
        val result = CompletableDeferred<Map<String, Rating>>()
        service.read = { result.await() }
        owner.load("chat")
        runCurrent()
        owner.toggle(Reason.OTHER)
        owner.submit()
        runCurrent()
        assertEquals(setOf(Reason.SLOW, Reason.OTHER), owner.state.value.draft?.reasons)
        assertEquals(listOf("GET", "GET"), service.requests)
        result.complete(emptyMap())
        runCurrent()
        owner.submit()
        runCurrent()
        assertEquals(Rating.DOWN, owner.state.value.ratings["reply"])
        assertNull(owner.state.value.draft)
    }

    @Test
    fun switchingOrEvictingHistoryRetiresThePreviousOwner() = runTest {
        val owner = ResponseFeedbackModel(service, this, { true }, failures::add)
        val old = CompletableDeferred<Map<String, Rating>>()
        service.read = { withContext(NonCancellable) { old.await() } }
        owner.historyChanged("chat", setOf("old"))
        owner.load("chat")
        runCurrent()
        owner.historyChanged("other", setOf("new"))
        old.completeExceptionally(ApiFailure.Http(403, null, null, null))
        runCurrent()
        assertTrue(failures.isEmpty())
        assertEquals(ResponseFeedbackState(threadId = "other"), owner.state.value)
        owner.historyChanged(null, emptySet())
        assertEquals(ResponseFeedbackState(), owner.state.value)
    }
}

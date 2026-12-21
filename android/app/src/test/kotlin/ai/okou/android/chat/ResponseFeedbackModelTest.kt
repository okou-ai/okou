package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatResponseFeedbackRating as Rating
import ai.okou.android.api.generated.ChatResponseFeedbackRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ResponseFeedbackModelTest : ConversationHistoryTestFixture() {
    private class Service : ResponseFeedbackService {
        val list = CompletableDeferred<Map<String, Rating>>()
        val saves = mutableListOf<String>()
        var reject = false

        override suspend fun ratings(threadId: String) =
            withContext(NonCancellable) { list.await() }

        override suspend fun save(
            threadId: String,
            runId: String,
            request: ChatResponseFeedbackRequest,
        ): Rating {
            saves += runId
            return Rating.UP
        }

        override suspend fun remove(threadId: String, runId: String) {
            if (reject) throw ApiFailure.Http(403, null, null, null)
        }
    }

    private fun history(vararg runs: String, id: String = CHAT_PERSONAL) =
        ConversationUiState(
            thread = thread(id),
            transcript =
                HistoryTranscript(
                    emptyList(),
                    HistoryExecution.Completed,
                    0,
                    responseRunIds = runs.toSet(),
                ),
            confirmation = HistoryConfirmation(1, 1, HistoryCursor("event", 1), null),
        )

    @Test
    fun newRunsAreIndependentOfColdReadAndLateResultsCannotRevertSaveOrRemoval() = runTest {
        val service = Service()
        val owner = ResponseFeedbackModel(service, this, { true }, { throw it })
        owner.historyChanged(history("old"))
        owner.load(CHAT_PERSONAL)
        runCurrent()
        owner.historyChanged(history("old", "like", "undo"))
        assertFalse(owner.state.value.canRate("old"))
        owner.rate("like", Rating.UP)
        owner.rate("like", Rating.UP)
        runCurrent()
        owner.rate("undo", Rating.UP)
        runCurrent()
        owner.rate("undo", Rating.UP)
        runCurrent()
        service.list.complete(mapOf("old" to Rating.DOWN, "undo" to Rating.UP))
        runCurrent()
        assertEquals(listOf("like", "undo"), service.saves)
        assertEquals(mapOf("like" to Rating.UP, "old" to Rating.DOWN), owner.state.value.ratings)
        assertTrue(owner.state.value.canRate("old"))

        service.reject = true
        owner.rate("old", Rating.DOWN)
        runCurrent()
        assertEquals(Rating.DOWN, owner.state.value.ratings["old"])
        assertNotNull(owner.state.value.failure)
        assertNull(owner.state.value.pending)
    }

    @Test
    fun lateListCannotDismissFailedRemovalOnANewReply() = runTest {
        val service = Service()
        val owner = ResponseFeedbackModel(service, this, { true }, { throw it })
        owner.historyChanged(history("old"))
        owner.load(CHAT_PERSONAL)
        runCurrent()
        owner.historyChanged(history("old", "new"))
        owner.rate("new", Rating.UP)
        runCurrent()
        service.reject = true
        owner.rate("new", Rating.UP)
        runCurrent()
        val notice = owner.state.value.failure
        assertEquals(R.string.response_feedback_save_failed, notice?.value)
        service.list.complete(emptyMap())
        runCurrent()
        assertEquals(notice, owner.state.value.failure)
        assertEquals(Rating.UP, owner.state.value.ratings["new"])
        owner.dismissFailure(checkNotNull(notice))
        assertNull(owner.state.value.failure)
    }

    @Test
    fun switchedOrEvictedHistoryCannotPublishAnOldRead() = runTest {
        val service = Service()
        val owner = ResponseFeedbackModel(service, this, { true }, { throw it })
        owner.historyChanged(history("old"))
        owner.load(CHAT_PERSONAL)
        runCurrent()
        owner.historyChanged(history("new", id = CHAT_IN_PROJECT))
        service.list.complete(mapOf("old" to Rating.DOWN))
        runCurrent()
        assertFalse(owner.state.value.loaded)
        assertTrue(owner.state.value.ratings.isEmpty())
        owner.historyChanged(
            history("new", id = CHAT_IN_PROJECT).copy(phase = HistoryPhase.Missing),
        )
        assertNull(owner.state.value.threadId)
    }
}

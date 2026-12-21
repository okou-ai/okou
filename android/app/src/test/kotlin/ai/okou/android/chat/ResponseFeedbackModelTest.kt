package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatResponseFeedbackRating as Rating
import ai.okou.android.api.generated.ChatResponseFeedbackRequest
import ai.okou.android.historyEventWire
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
    private val prompt =
        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Prompt"}]}}"""

    private class Service(private val allowLateRead: Boolean = false) : ResponseFeedbackService {
        val list = CompletableDeferred<Map<String, Rating>>()
        val saves = mutableListOf<String>()
        val denied = ApiFailure.Http(403, null, null, null)
        var reject = false

        override suspend fun ratings(threadId: String) =
            if (allowLateRead) withContext(NonCancellable) { list.await() } else list.await()

        override suspend fun save(
            threadId: String,
            runId: String,
            request: ChatResponseFeedbackRequest,
        ): Rating {
            saves += runId
            return Rating.UP
        }

        override suspend fun remove(threadId: String, runId: String) {
            if (reject) throw denied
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
        val failures = mutableListOf<Exception>()
        val owner = ResponseFeedbackModel(service, this, { true }) { failures.add(it) }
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
        assertEquals(listOf(service.denied), failures)
        assertEquals(Rating.DOWN, owner.state.value.ratings["old"])
        assertNotNull(owner.state.value.failure)
        assertNull(owner.state.value.pending)
    }

    @Test
    fun firstCatchUpUnlocksLocalRepliesButNotALocalSteerAfterAnOlderAnswer() = runTest {
        val service = Service()
        val owner = ResponseFeedbackModel(service, this, { true }, { throw it })
        val rows =
            listOf(
                row("first", 1),
                row("steer", 2, type = "input.prompt", payload = prompt),
                row("second", 3),
                HistoryEvent.decode(
                    historyEventWire(
                        "local",
                        4,
                        type = "input.prompt",
                        payload = prompt,
                        run = null,
                    ),
                ),
                HistoryEvent.decode(
                    historyEventWire(
                        "claimed",
                        5,
                        type = "input.prompt",
                        payload = prompt,
                        run = "new",
                        revoke = "local",
                    ),
                ),
                HistoryEvent.decode(historyEventWire("reply", 6, run = "new")),
            )
        val checkpoint = HistoryCheckpoint(CHAT_PERSONAL, rows, HistoryCursor("reply", 6))
        val firstSync = history().copy(transcript = projectHistory(checkpoint))
        owner.localInputIds = { setOf("local", "steer") }
        owner.historyChanged(firstSync, rows)
        owner.load(CHAT_PERSONAL)
        runCurrent()
        assertFalse(owner.state.value.canRate(HISTORY_RUN))
        owner.rate("new", Rating.UP)
        runCurrent()
        assertEquals(listOf("new"), service.saves)
        service.list.complete(mapOf(HISTORY_RUN to Rating.DOWN))
        runCurrent()
        assertEquals(
            mapOf("new" to Rating.UP, HISTORY_RUN to Rating.DOWN),
            owner.state.value.ratings,
        )
    }

    @Test
    fun cachedInputReconciledBeforeFirstSyncStillIdentifiesANewReplyWhenRatingsFail() = runTest {
        val service = Service()
        val failures = mutableListOf<Exception>()
        val owner = ResponseFeedbackModel(service, this, { true }) { failures.add(it) }
        val input = row("local", 1, type = "input.prompt", payload = prompt)
        val cached = HistoryCheckpoint(CHAT_PERSONAL, listOf(input), HistoryCursor("local", 1))
        owner.localInputIds = { setOf("local") }
        owner.historyChanged(
            history().copy(transcript = projectHistory(cached), confirmation = null),
            cached.rows,
        )
        owner.localInputIds = { emptySet() }
        owner.historyChanged(history(HISTORY_RUN), listOf(input, row("reply", 2)))
        owner.load(CHAT_PERSONAL)
        val error = ApiFailure.Http(400, null, null, null)
        service.list.completeExceptionally(error)
        runCurrent()
        assertEquals(listOf(error), failures)
        assertFalse(owner.state.value.loaded)
        owner.rate(HISTORY_RUN, Rating.DOWN)
        assertEquals(HISTORY_RUN, owner.state.value.draft?.runId)
    }

    @Test
    fun lateListCannotDismissFailedRemovalOnANewReply() = runTest {
        val service = Service()
        val failures = mutableListOf<Exception>()
        val owner = ResponseFeedbackModel(service, this, { true }) { failures.add(it) }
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
        assertEquals(listOf(service.denied), failures)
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
        val service = Service(allowLateRead = true)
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

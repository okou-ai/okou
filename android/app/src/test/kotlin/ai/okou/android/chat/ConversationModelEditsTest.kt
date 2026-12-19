package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshotVariant1
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestCodexServiceTier
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort
import ai.okou.android.chatEventWire
import ai.okou.android.settings.ModelEffort
import java.net.SocketTimeoutException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ConversationModelEditsTest : ChatListModelTestFixture() {
    private fun modelEditTest(
        write: suspend (SetThreadModelRequest) -> Unit = {},
        block: suspend TestScope.(ModelService, ChatListModel) -> Unit,
    ) = runTest {
        val service = ModelService(write)
        withCatchUpModel(service) { model ->
            model.refresh()
            runCurrent()
            block(service, model)
        }
    }

    private fun ChatListModel.selectModel(model: String) =
        saveConversationModel(CHAT_PERSONAL, model, null, false, selectingModel = true)

    private fun ChatListModel.editModel(
        model: String,
        effort: ModelEffort? = null,
        fast: Boolean? = null,
    ) = saveConversationModel(CHAT_PERSONAL, model, effort, fast)

    @Test
    fun receiptSurvivesEarlierListReadAndYieldsToCanonicalEvents() {
        val acknowledge = CompletableDeferred<Unit>()
        val releaseOlderRead = CompletableDeferred<Unit>()
        modelEditTest({ acknowledge.await() }) { service, model ->
            val initialReads = service.reads
            val rename =
                chatEventWire(
                    UUID.randomUUID().toString(),
                    18,
                    kind = "renamed",
                    title = "New title",
                )
            service.listRead = {
                releaseOlderRead.await()
                page(listOf(rename))
            }
            model.selectModel("first-model")
            model.refreshList()
            runCurrent()
            assertEquals(initialReads + 1, service.reads)
            assertNull(model.confirmedChat.selectedModel)
            assertEquals("first-model", model.displayedChat.selectedModel)

            acknowledge.complete(Unit)
            runCurrent()
            assertEquals("first-model", model.confirmedChat.selectedModel)
            assertNull(model.edits)
            assertEquals(initialReads + 1, service.reads)

            releaseOlderRead.complete(Unit)
            runCurrent()
            assertEquals(initialReads + 1, service.reads)
            assertEquals("first-model", model.confirmedChat.selectedModel)
            assertEquals("New title", model.confirmedChat.title)
            assertEquals(model.confirmedChat, model.uiState.value.threadsByRecency.single())
            assertNull(
                replayChats(checkNotNull(model.cache.load()).checkpoint).single().selectedModel,
            )

            val receipt = service.requests.single()
            service.listRead = { page(confirmedEvents(receipt, seq = 19)) }
            model.refreshList()
            runCurrent()
            assertEquals("other-client-model", model.confirmedChat.selectedModel)
            assertEquals("New title", model.confirmedChat.title)
        }
    }

    @Test
    fun delayedHttpReceiptKeepsTheNewerCanonicalModel() {
        val acknowledge = CompletableDeferred<Unit>()
        modelEditTest({ acknowledge.await() }) { service, model ->
            model.selectModel("first-model")
            runCurrent()
            service.listRead = { page(confirmedEvents(service.requests.single(), seq = 18)) }
            model.refreshList()
            runCurrent()
            val reads = service.reads
            assertEquals("other-client-model", model.confirmedChat.selectedModel)

            acknowledge.complete(Unit)
            runCurrent()
            assertNull(model.edits)
            assertEquals("other-client-model", model.displayedChat.selectedModel)
            assertEquals(reads, service.reads)
        }
    }

    @Test
    fun replacementSnapshotCanAdvancePastAnAcknowledgedModelWrite() =
        modelEditTest { service, model ->
            model.selectModel("first-model")
            runCurrent()
            assertEquals("first-model", model.confirmedChat.selectedModel)
            service.snapshot =
                ChatSnapshotVariant1(
                    "https://example.test/chat-archive",
                    60L,
                    UUID.randomUUID().toString(),
                    30L,
                )
            service.archive =
                ChatArchive(listOf(model.confirmedChat.copy(selectedModel = "from-snapshot")))
            service.listRead = { page(emptyList()) }

            model.refreshList()
            runCurrent()

            assertEquals("from-snapshot", model.confirmedChat.selectedModel)
            assertNull(model.edits)
        }

    @Test
    fun unknownWriteDropsDependentEffortAndKeepsLaterValidChoices() {
        val loseResponse = CompletableDeferred<Unit>()
        modelEditTest({ request ->
            if (request.model == "lost-model") {
                loseResponse.await()
                throw ApiFailure.Network(SocketTimeoutException())
            }
        }) { service, model ->
            val initialReads = service.reads
            model.selectModel("lost-model")
            model.editModel("lost-model", effort = ModelEffort.HIGH)
            model.selectModel("next-model")
            model.editModel("next-model", effort = ModelEffort.MEDIUM)
            runCurrent()
            assertEquals(listOf("lost-model"), service.requests.map { it.model })
            assertEquals("next-model", model.displayedChat.selectedModel)
            assertEquals(
                "MEDIUM",
                model.displayedChat.modelSettings?.get("next-model")?.effort?.name,
            )

            loseResponse.complete(Unit)
            runCurrent()
            assertEquals(
                listOf("lost-model", "next-model", "next-model"),
                service.requests.map { it.model },
            )
            assertEquals(initialReads, service.reads)
            assertEquals("next-model", model.confirmedChat.selectedModel)
            assertEquals(
                "MEDIUM",
                model.confirmedChat.modelSettings?.get("next-model")?.effort?.name,
            )
            val settled = checkNotNull(model.edits)
            assertTrue(settled.pending.isEmpty())
            val failure = settled.failures.single()
            assertEquals(R.string.chat_model_save_failed, failure.value)
            model.dismissConversationModelFailure(CHAT_PERSONAL, failure)
            assertNull(model.edits)
        }
    }

    @Test
    fun rapidModelAndSettingChangesCoalesceWhileAWriteIsInFlight() {
        val holdFirst = CompletableDeferred<Unit>()
        modelEditTest({ request -> if (request.model == "first-model") holdFirst.await() }) {
            service,
            model ->
            model.selectModel("first-model")
            runCurrent()
            model.selectModel("second-model")
            model.selectModel("third-model")
            model.editModel("third-model", effort = ModelEffort.HIGH)
            model.editModel("third-model", fast = true)
            model.editModel("third-model", effort = ModelEffort.MEDIUM)
            model.editModel("third-model", fast = false)
            model.editModel("third-model", fast = true)
            assertEquals(listOf("first-model"), service.requests.map { it.model })
            assertEquals("third-model", model.displayedChat.selectedModel)

            holdFirst.complete(Unit)
            runCurrent()
            assertEquals(
                listOf("first-model", "third-model", "third-model", "third-model"),
                service.requests.map { it.model },
            )
            val modelSwitch = service.requests[1]
            assertNull(modelSwitch.reasoningEffort)
            assertEquals(CanonicalOptional.Present(null), modelSwitch.codexServiceTier)
            val effortWrite = service.requests[2]
            assertEquals(SetThreadModelRequestReasoningEffort.MEDIUM, effortWrite.reasoningEffort)
            assertEquals(CanonicalOptional.Absent, effortWrite.codexServiceTier)
            val tierWrite = service.requests[3]
            assertNull(tierWrite.reasoningEffort)
            assertEquals(
                CanonicalOptional.Present(SetThreadModelRequestCodexServiceTier.FAST),
                tierWrite.codexServiceTier,
            )
            assertEquals("third-model", model.confirmedChat.selectedModel)
            assertNull(model.edits)
        }
    }

    @Test
    fun revertingDuringThrottledRetrySettlesWithoutExtraWriteButConvergesAfterUncertainWrite() {
        var mode = "seed"
        val holdUncertain = CompletableDeferred<Unit>()
        modelEditTest({ request ->
            when (mode) {
                "seed" -> Unit
                "throttle" -> throw ApiFailure.Http(429, null, null, 10L)
                "uncertain" ->
                    if (
                        request.codexServiceTier ==
                            CanonicalOptional.Present(SetThreadModelRequestCodexServiceTier.FAST)
                    ) {
                        holdUncertain.await()
                        throw ApiFailure.Network(SocketTimeoutException())
                    }
            }
        }) { service, model ->
            model.selectModel("gpt-test")
            runCurrent()
            service.requests.clear()

            // Toggle Fast on -> 429 backoff -> toggle back to Standard -> settles silently.
            mode = "throttle"
            model.editModel("gpt-test", fast = true)
            runCurrent()
            assertEquals(1, service.requests.size)

            model.editModel("gpt-test", fast = false)
            runCurrent()
            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(1, service.requests.size)
            assertNull(model.confirmedChat.serviceTier)
            assertNull(model.edits)

            // Toggle Fast on -> uncertain timeout while reverted to Standard -> sends follow-up.
            service.requests.clear()
            mode = "uncertain"
            model.editModel("gpt-test", fast = true)
            runCurrent()
            model.editModel("gpt-test", fast = false)
            holdUncertain.complete(Unit)
            runCurrent()
            assertEquals(2, service.requests.size)
            assertEquals(
                CanonicalOptional.Present(null),
                service.requests.last().codexServiceTier,
            )
            assertNull(model.confirmedChat.serviceTier)
        }
    }

    @Test
    fun consecutiveFailedModelEditsDeduplicateRollbackNotices() {
        val holdFirst = CompletableDeferred<Unit>()
        modelEditTest({ request ->
            if (request.model == "first-fail") {
                holdFirst.await()
                throw ApiFailure.Http(503, null, null, null)
            }
            throw ApiFailure.Http(400, null, null, null)
        }) { service, model ->
            model.selectModel("first-fail")
            runCurrent()
            model.selectModel("second-fail")
            holdFirst.complete(Unit)
            runCurrent()

            assertEquals(listOf("first-fail", "second-fail"), service.requests.map { it.model })
            val failures = checkNotNull(model.edits).failures
            assertEquals(1, failures.size)
            assertEquals(R.string.chat_model_save_failed, failures.single().value)
        }
    }

    private inner class ModelService(private val write: suspend (SetThreadModelRequest) -> Unit) :
        Service() {
        var reads = 0
            private set

        val requests = mutableListOf<SetThreadModelRequest>()
        var snapshot: ChatSnapshotVariant1? = null
        var archive: ChatArchive? = null

        override suspend fun chatSnapshot() = snapshot ?: super.chatSnapshot()

        override suspend fun chatArchive(url: String) = checkNotNull(archive)

        override suspend fun chatEvents(since: Long?): ChatEvents {
            reads++
            if (snapshot != null && since == 17L) throw ApiFailure.Http(410, null, null, null)
            return super.chatEvents(since)
        }

        override suspend fun setThreadModel(threadId: String, request: SetThreadModelRequest) {
            assertEquals(CHAT_PERSONAL, threadId)
            requests += request
            write(request)
        }
    }

    private val ChatListModel.confirmedChat
        get() = uiState.value.confirmedThreads.single()

    private val ChatListModel.edits
        get() = uiState.value.conversationModelEdits[CHAT_PERSONAL]

    private val ChatListModel.displayedChat
        get() = confirmedChat.withModelEdits(edits)

    private fun confirmedEvents(request: SetThreadModelRequest, seq: Long) =
        listOf(
            modelEvent(checkNotNull(request.eventId), seq, checkNotNull(request.model)),
            chatEventWire(
                checkNotNull(request.serviceTierEventId),
                seq + 1,
                kind = "service_tier_updated",
            ),
            modelEvent(UUID.randomUUID().toString(), seq + 2, "other-client-model"),
        )

    private fun modelEvent(id: String, seq: Long, model: String) =
        chatEventWire(id, seq, kind = "model_selection_updated")
            .replace("\"selectedModel\":null", "\"selectedModel\":\"$model\"")
}

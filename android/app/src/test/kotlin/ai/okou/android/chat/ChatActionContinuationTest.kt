package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.*
import ai.okou.android.api.httpError
import ai.okou.android.chat.FollowupDelivery as Delivery
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatActionContinuationTest {
    @Test
    fun recordedMatchesThreadIdCaseInsensitivelyAndLowercasedReceiptKeys() =
        runComposerApiTest { api ->
            val mixedActionId = "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE"
            val history =
                MutableStateFlow(
                    historyWithInput(CHAT_PERSONAL.uppercase(), mixedActionId.lowercase()),
                )
            val continuation = ChatActionContinuation(api.service, history)
            assertEquals(Delivery.Sent, continuation.recorded(CHAT_PERSONAL, mixedActionId))
        }

    private val composer = RecordingChatComposerService()
    private val history = MutableStateFlow(ConversationUiState())
    private val continuation = ChatActionContinuation(composer, history)

    @Test
    fun structuredSendKeepsTheDocumentAndSeparateSortIdAndSkipsRecordedInputs() = runTest {
        val document = questionAnswerDocument("metadata", "Answer")
        history.value = historyWithInput(CHAT_IN_PROJECT, CHAT_EVENT)
        assertEquals(
            Delivery.Sent,
            continuation.sendDocument(CHAT_PERSONAL, CHAT_EVENT, "prompt", document, HISTORY_RUN),
        )
        val sent = composer.writes.single()
        assertEquals(CHAT_PERSONAL, sent.threadId)
        assertEquals(CHAT_EVENT, sent.clientEventId)
        assertEquals(HISTORY_RUN, sent.chatThreadSortEventId)
        assertEquals("prompt", sent.prompt)
        assertEquals(document, sent.userMessage)
        assertTrue(sent.hasTextContent)

        history.value = historyWithInput(CHAT_PERSONAL, CHAT_EVENT, Delivery.Rejected)
        assertEquals(
            Delivery.Rejected,
            continuation.sendDocument(CHAT_PERSONAL, CHAT_EVENT, "prompt", document, HISTORY_RUN),
        )
        assertEquals(1, composer.writes.size)
    }

    @Test
    fun receiptForAnotherThreadCannotConfirmTheWrite() = runTest {
        val wrongThread = TestChatComposerService { AcceptedInput(CHAT_IN_PROJECT) }
        val _ =
            expectFailure<ApiFailure.IncompatibleResponse> {
                ChatActionContinuation(wrongThread).send(CHAT_PERSONAL, CHAT_EVENT, "prompt")
            }
    }

    @Test
    fun inputDispositionsKeepRejectionAndRevocationSeparateFromSubmittedInput() = runTest {
        for (disposition in TextDisposition.entries + null) {
            composer.observe = { thread, event -> InputObservation(thread, event, disposition) }
            val expected =
                when (disposition) {
                    null -> null
                    TextDisposition.Rejected -> FollowupState.Rejected
                    TextDisposition.Revoked -> FollowupState.Revoked
                    else -> FollowupState.Sent
                }
            assertEquals(
                disposition.toString(),
                ConversationInputObservation(CHAT_PERSONAL, CHAT_EVENT, expected),
                continuation.observeInput(CHAT_PERSONAL, CHAT_EVENT),
            )
        }
    }

    private val accepted = mutableListOf<String>()
    private val sessionFailures = mutableListOf<ApiFailure>()

    private fun runWithElicitationModel(block: suspend TestScope.(ElicitationActionModel) -> Unit) =
        runActionCardModelTest(
            build = { scope ->
                ConversationActionCardStores(
                    elicitationActions =
                        ElicitationActionModel(
                            composer,
                            history,
                            accepted::add,
                            sessionFailures::add,
                            scope,
                        ),
                )
            },
        ) { cards ->
            block(checkNotNull(cards.elicitationActions))
        }

    @Test
    fun observeInputSessionFailureForwardsWithoutUnlockingControls() =
        runWithElicitationModel { model ->
            val questionForm =
                elicitationFixtureRequest(
                    """"name":{"type":"string","title":"Display name"}""",
                    """"name"""",
                )
            val failure = httpError(401)
            composer.observe = { _, _ -> throw failure }
            runStep { model.activate(questionForm) }
            assertEquals(listOf(failure), sessionFailures)
            assertEquals(
                ElicitationReadStatus.Loading,
                model.observe(questionForm).first().readStatus,
            )
            assertFalse(model.open(questionForm))
        }

    @Test
    fun revokedReceiptDuringWriteSuppressesAcceptedRefreshCallback() =
        runWithElicitationModel { model ->
            val request = elicitationFixtureRequest()
            val gate = SuspendGate()
            composer.send = { gate.hold() }
            runStep { model.activate(request) }
            completeOnExit(gate.release) {
                runStep { model.submit(request) }
                assertTrue(gate.started.isCompleted)
                val sent = composer.writes.single()
                assertEquals(request.requestId, sent.clientEventId)
                assertEquals(request.requestId, sent.chatThreadSortEventId)
                assertTrue(sent.prompt.contains(""""action":"accept","content":{}"""))
                assertEquals(
                    SendRequestVariant1UserMessage(
                        CanonicalInteger1,
                        listOf(
                            SendRequestVariant1UserMessagePartsItemVariant1(
                                SendRequestVariant1UserMessagePartsItemVariant1Type.TEXT,
                                sent.prompt,
                            ),
                        ),
                    ),
                    sent.userMessage,
                )
                history.value =
                    historyWithInput(request.threadId, request.requestId, Delivery.Revoked)
            }
            runCurrent()
            history.value = ConversationUiState()
            assertEquals(FollowupState.Revoked, model.observe(request).first().entry)
            assertTrue(accepted.isEmpty())
        }
}

package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.ConnectorConversationModel.Phase
import ai.okou.android.connectors.ConnectorModel
import androidx.lifecycle.ViewModelStore
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorConversationModelTest {
    @Test
    fun historyReceiptSettlesMemberFollowupDuringBackoff() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
                val requestId = "30000000-0000-4000-8000-000000000003"
                val account = CONNECTOR_CALENDAR_PRIMARY
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        "Read the calendar",
                        ConnectorConversationAction.MemberApproval(
                            CONNECTOR_CALENDAR,
                            custom = false,
                            account,
                            requestId,
                        ),
                    )
                val chat =
                    ConfirmedChat(
                        threadId,
                        title = "Calendar",
                        sortAt = CHAT_DATE,
                        createdAt = CHAT_DATE,
                        updatedAt = CHAT_DATE,
                        pinnedAt = null,
                        archived = false,
                        renamedAt = null,
                    )
                val history = MutableStateFlow(ConversationUiState(thread = chat))
                var checkedAfterSend = false
                val sentInputs = mutableListOf<String?>()
                val composer =
                    object : ChatComposerService by TestChatComposerService() {
                        override suspend fun observeInput(
                            threadId: String,
                            eventId: String,
                        ): InputObservation {
                            if (sentInputs.isNotEmpty()) checkedAfterSend = true
                            return InputObservation(threadId, eventId, null)
                        }

                        override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                            sentInputs += request.clientEventId
                            throw ApiFailure.Http(503, null, null, retryAfterSeconds = 30)
                        }
                    }
                fixture.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    account,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )

                Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                val store = ViewModelStore()
                try {
                    val auth =
                        ConnectorModel(
                            fixture.service,
                            authorized = { true },
                            sessionFailure = { throw it },
                        )
                    val model =
                        ConnectorConversationModel(
                            fixture.service,
                            composer,
                            auth,
                            {},
                            { throw it },
                            history = history,
                        )
                    store.put("auth", auth)
                    store.put("conversation", model)
                    model.activate(requestId, request)
                    val review =
                        model.state
                            .first { it.entries[requestId]?.phase != Phase.Reading }
                            .entries
                            .getValue(requestId)
                    assertEquals(Phase.Ready, review.phase)
                    model.confirmPolicy(requestId, review)
                    val submitted =
                        model.state
                            .first { it.entries[requestId]?.phase != Phase.Applying }
                            .entries
                            .getValue(requestId)
                    assertEquals(Phase.Continuing, submitted.phase)
                    runCurrent()
                    assertEquals(listOf(requestId), sentInputs)
                    assertTrue(
                        "The first failed send should be checked before backoff",
                        checkedAfterSend,
                    )

                    val input =
                        HistoryMessage(
                            requestId,
                            null,
                            HistoryRole.User,
                            emptyList(),
                            sourceSeqId = 1,
                        )
                    history.value =
                        ConversationUiState(
                            thread = chat,
                            transcript =
                                HistoryTranscript(
                                    listOf(input),
                                    HistoryExecution.Idle,
                                    0,
                                    persistedIds = setOf(requestId),
                                ),
                        )
                    runCurrent()
                    assertEquals(Phase.Sent, model.state.value.entries.getValue(requestId).phase)
                    advanceTimeBy(30_000)
                    runCurrent()
                    assertEquals(listOf(requestId), sentInputs)
                    assertEquals(listOf(account), fixture.memberApprovals.toList())
                } finally {
                    store.clear()
                    runCurrent()
                    Dispatchers.resetMain()
                }
            }
        }
}

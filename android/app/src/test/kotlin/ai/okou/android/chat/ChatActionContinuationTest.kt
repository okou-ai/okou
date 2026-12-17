package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerApiFixture
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun historyWithInput(
    threadId: String,
    eventId: String,
    outcome: FollowupDelivery = FollowupDelivery.Sent,
) =
    ConversationUiState(
        thread =
            ConfirmedChat(
                threadId,
                title = "Chat",
                sortAt = CHAT_DATE,
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            ),
        transcript =
            HistoryTranscript(
                listOf(
                    HistoryMessage(
                        eventId,
                        null,
                        HistoryRole.User,
                        emptyList(),
                        sourceSeqId = 1,
                    ),
                ),
                HistoryExecution.Idle,
                0,
                persistedIds = setOf(eventId),
                pendingInputIds =
                    if (outcome == FollowupDelivery.Sent) setOf(eventId) else emptySet(),
                inputReceipts = mapOf(eventId to outcome),
            ),
    )

class ChatActionContinuationTest {
    // The same assistant events and wire IDs are exercised through the Web page tests.
    private val thread = "b0000000-0000-4000-a000-000000000801"
    private val context = ConversationActionContext(thread, "org_default", "test-user-123")
    private val bankingUrl =
        "https://app.okou.ai/banking/access?reason=Review+recent+cash-flow+activity&threadId=$thread&callbackPrompt=Continue+the+cash-flow+review"

    @Test
    fun webBankingReceiptOnlySettlesItsOwnMessage() = runTest {
        val block =
            classifyConversationActionUrl(bankingUrl, context) as ConversationActionBlock.Banking
        val first =
            BankingCardKey.forCard(block.request, "capability-first-assistant/0", bankingUrl)
        val next =
            BankingCardKey.forCard(block.request, "capability-second-assistant/0", bankingUrl)
        val webId = "c00ceb02-fb2b-3ed3-b87a-b59ff1f6c327"
        val webSort = "61ab6a41-090d-3b05-8d96-4e47bdf4288d"
        assertEquals(BankingCardKey(webId, webSort), first)
        ComposerApiFixture().use { api ->
            val history =
                MutableStateFlow(historyWithInput(thread, webId, FollowupDelivery.Revoked))
            val prompt = block.request.callbackPrompt
            val action = ChatActionContinuation(api.service, history)
            assertEquals(
                FollowupDelivery.Revoked,
                action.send(thread, first.clientEventId, prompt, first.sortEventId),
            )
            assertEquals(0, api.requests.count { it.method == "POST" })
            assertEquals(
                FollowupDelivery.Sent,
                action.send(thread, next.clientEventId, prompt, next.sortEventId),
            )
            assertEquals(1, api.requests.count { it.method == "POST" })
            assertEquals(
                "4c1d2b33-2b00-335a-b4c1-857c882a9bf4",
                api.inputs
                    .getValue("fbcf4413-d6be-35b9-83ea-f1b5f9430aa5")
                    .getValue("chatThreadSortEventId")
                    .jsonPrimitive
                    .content,
            )
        }
    }

    @Test
    fun exactReconnectUsesTheSameAccountLinkAndMessageAsWeb() {
        val link =
            "https://app.okou.ai/connectors/github/reconnect/f0000000-0000-4000-8000-000000000022?threadId=$thread&callbackPrompt=Continue+account+maintenance"
        val block =
            classifyConversationActionUrl(link, context) as ConversationActionBlock.Connector
        assertEquals(
            "9148b345-42a2-3383-bf30-32e5410143d0",
            connectorConversationId(block, "review-copy/0"),
        )
    }

    @Test
    fun connectorAndPermissionCallbacksUseTheSameWireIdsAsWeb() = runTest {
        val links =
            mapOf(
                "/connectors/public-data/authorize?threadId=$thread&callbackPrompt=Resume+with+public+data" to
                    "9fff1d70-374f-3772-9dd0-dc77e7a738d1",
                "https://app.okou.ai/connectors/permissions?orgId=org_default&userId=test-user-123&connectorSlug=reports-service&permission=reports.read&action=allow&callbackPrompt=Reports+access+is+ready.+Continue+the+summary.&threadId=$thread" to
                    "210f3701-d4c4-3a96-8d0c-8aa5a444f4ef",
                "https://app.okou.ai/connectors/permissions/batch?orgId=org_default&userId=test-user-123&items=%5B%7B%22connectorSlug%22%3A%22calendar-service%22%2C%22permission%22%3A%22events%3Aread%22%7D%2C%7B%22connectorSlug%22%3A%22reports-service%22%2C%22permission%22%3A%22reports%3Aread%22%7D%5D&action=allow&threadId=$thread&callbackPrompt=Continue+the+summary" to
                    "a031a765-7f60-3fc1-a0d5-83eec0c5bd2b",
            )
        for ((link, webId) in links) {
            val block =
                classifyConversationActionUrl(link, context) as ConversationActionBlock.Connector
            val id = connectorConversationId(block, "capability-first-assistant/0")
            assertEquals(webId, id)
            val prompt = checkNotNull(block.request.prompt)
            ComposerApiFixture().use { api ->
                val history = MutableStateFlow(ConversationUiState())
                val continuation = ChatActionContinuation(api.service, history)
                assertEquals(FollowupDelivery.Sent, continuation.send(thread, id, prompt))
                assertEquals(1, api.requests.count { it.method == "POST" })
                assertEquals(
                    webId,
                    api.inputs.getValue(id).getValue("chatThreadSortEventId").jsonPrimitive.content,
                )
                history.value = historyWithInput(thread, id, FollowupDelivery.Rejected)
                assertEquals(FollowupDelivery.Rejected, continuation.send(thread, id, prompt))
                assertEquals(1, api.requests.count { it.method == "POST" })
            }
        }
    }

    @Test
    fun sendPreservesSeparateSortEventIdAndDefaultsToActionId() = runTest {
        ComposerApiFixture().use { api ->
            val continuation = ChatActionContinuation(api.service)
            val id = "11111111-1111-4111-8111-111111111111"
            val sort = "22222222-2222-4222-8222-222222222222"
            assertEquals(
                FollowupDelivery.Sent,
                continuation.send(CHAT_PERSONAL, id, "Continue", sort),
            )
            assertEquals(
                sort,
                api.inputs.getValue(id).getValue("chatThreadSortEventId").jsonPrimitive.content,
            )
            assertEquals(FollowupDelivery.Sent, continuation.send(CHAT_PERSONAL, sort, "Continue"))
            assertEquals(
                sort,
                api.inputs.getValue(sort).getValue("chatThreadSortEventId").jsonPrimitive.content,
            )
        }
    }

    @Test
    fun recordedMatchesThreadIdCaseInsensitivelyAndLowercasedReceiptKeys() = runTest {
        ComposerApiFixture().use { api ->
            val mixedActionId = "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE"
            val history =
                MutableStateFlow(
                    historyWithInput(
                        CHAT_PERSONAL.uppercase(),
                        mixedActionId.lowercase(),
                        FollowupDelivery.Sent,
                    ),
                )
            val continuation = ChatActionContinuation(api.service, history)
            assertEquals(
                FollowupDelivery.Sent,
                continuation.recorded(CHAT_PERSONAL, mixedActionId),
            )
        }
    }

    @Test
    fun followupStateReconcilePreservesFinalDispositionOverOlderQueuedReceipt() {
        assertEquals(FollowupState.Sent, FollowupState.Idle.reconcile(FollowupDelivery.Sent))
        assertEquals(FollowupState.Sent, FollowupState.Failed.reconcile(FollowupDelivery.Sent))
        assertEquals(
            FollowupState.Rejected,
            FollowupState.Sent.reconcile(FollowupDelivery.Rejected),
        )
        assertEquals(
            FollowupState.Rejected,
            FollowupState.Rejected.reconcile(FollowupDelivery.Sent),
        )
        assertEquals(
            FollowupState.Revoked,
            FollowupState.Revoked.reconcile(FollowupDelivery.Sent),
        )
        assertTrue(FollowupState.Idle.canSend)
        assertTrue(FollowupState.Failed.canSend)
        assertFalse(FollowupState.Sending.canSend)
        assertFalse(FollowupState.Sent.canSend)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun observeEntryIsolatesSiblingUpdatesAndReconcilesHistory() = runTest {
        val state = MutableStateFlow<Map<String, FollowupState>>(emptyMap())
        val emissions = mutableListOf<FollowupState>()
        val plain = state.observeEntry("first", FollowupState.Idle)
        val plainJob = backgroundScope.launch { plain.collect { emissions += it } }
        runCurrent()
        assertEquals(listOf(FollowupState.Idle), emissions)

        state.value = mapOf("second" to FollowupState.Sending)
        runCurrent()
        assertEquals(listOf(FollowupState.Idle), emissions)

        state.value = mapOf("first" to FollowupState.Sent, "second" to FollowupState.Failed)
        runCurrent()
        assertEquals(listOf(FollowupState.Idle, FollowupState.Sent), emissions)
        plainJob.cancel()

        val history = MutableStateFlow(ConversationUiState())
        val reconciled = mutableListOf<FollowupState>()
        val actionId = "11111111-1111-4111-8111-111111111111"
        val withHistory =
            state.observeEntry("first", FollowupState.Idle, history) { entry, snapshot ->
                entry.reconcile(snapshot?.transcript?.inputReceipts?.get(actionId))
            }
        val reconciledJob = backgroundScope.launch { withHistory.collect { reconciled += it } }
        runCurrent()
        assertEquals(listOf(FollowupState.Sent), reconciled)

        state.value = state.value + ("second" to FollowupState.Sent)
        history.value = historyWithInput(thread, "other-event", FollowupDelivery.Rejected)
        runCurrent()
        assertEquals(listOf(FollowupState.Sent), reconciled)

        history.value = historyWithInput(thread, actionId, FollowupDelivery.Revoked)
        runCurrent()
        assertEquals(listOf(FollowupState.Sent, FollowupState.Revoked), reconciled)
        reconciledJob.cancel()
    }
}

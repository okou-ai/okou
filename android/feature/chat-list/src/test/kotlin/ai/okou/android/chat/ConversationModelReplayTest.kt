package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.advanceAndRun
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalOptional.Present
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier.PRIORITY
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestCodexServiceTier.FAST
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort as Effort
import ai.okou.android.chatEventWire
import ai.okou.android.runStep
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ConversationModelReplayTest : ChatListTestFixture() {
    private val response = gate()
    private var holdResponse = true
    private val requests = mutableListOf<SetThreadModelRequest>()
    private val service =
        object : Service() {
            override suspend fun setThreadModel(threadId: String, request: SetThreadModelRequest) {
                assertEquals(CHAT_PERSONAL, threadId)
                requests += request
                if (holdResponse) response.await()
            }
        }

    private fun events(
        seq: Long,
        model: String,
        receipt: SetThreadModelRequest? = null,
        low: Boolean = false,
    ): List<String> {
        val patch = if (low) ""","modelSettingsPatch":{"model":"$model","effort":"low"}""" else ""
        return listOf(
            chatEventWire(
                    receipt?.eventId ?: seqId(seq),
                    seq,
                    kind = "model_selection_updated",
                    extra = patch,
                )
                .replace("\"selectedModel\":null", "\"selectedModel\":\"$model\""),
            chatEventWire(
                receipt?.serviceTierEventId ?: seqId(seq + 1),
                seq + 1,
                kind = "service_tier_updated",
            ),
        )
    }

    private fun ChatListModel.chooseSettings(model: String = "a") {
        saveConversationModel(CHAT_PERSONAL, model, Effort.MEDIUM, null)
        saveConversationModel(CHAT_PERSONAL, model, null, true)
    }

    private val ChatListModel.confirmedChat
        get() = uiState.value.confirmedThreads.single()

    private val ChatListModel.displayedChat
        get() = confirmedChat.withModelEdits(uiState.value.conversationModelEdits[CHAT_PERSONAL])

    private fun TestScope.publish(model: ChatListModel, events: List<String>) {
        service.listRead = { page(events) }
        refreshList(model)
        assertEquals(1, requests.size)
    }

    private fun checkDeparture(receiptSeparately: Boolean, returnSeparately: Boolean) =
        refreshedModelTest(service) { _, model ->
            runStep { model.selectConversationModel(CHAT_PERSONAL, "a", Effort.entries) }
            model.chooseSettings()
            val receipt = events(18, "a", requests.single())
            val departure = events(20, "a", low = true) + events(22, "b")
            val back = events(24, "a")
            if (receiptSeparately) {
                publish(model, receipt)
                assertEquals("MEDIUM", model.displayedChat.modelSettings?.get("a")?.effort?.name)
                assertEquals(PRIORITY, model.displayedChat.serviceTier)
            }
            val throughB = if (receiptSeparately) departure else receipt + departure
            if (returnSeparately) {
                publish(model, throughB)
                assertEquals("b", model.displayedChat.selectedModel)
                publish(model, back)
            } else publish(model, throughB + back)

            assertEquals("a", model.confirmedChat.selectedModel)
            assertEquals("LOW", model.confirmedChat.modelSettings?.get("a")?.effort?.name)
            assertNull(model.confirmedChat.serviceTier)
            assertEquals(model.confirmedChat, model.displayedChat)
            runStep { response.complete(Unit) }
            assertEquals(1, requests.size)
            assertTrue(model.uiState.value.conversationModelEdits.isEmpty())
        }

    @Test
    fun separateRefreshesRetireDependentChoices() =
        checkDeparture(receiptSeparately = true, returnSeparately = true)

    @Test
    fun oneRefreshAfterTheReceiptRetiresDependentChoices() =
        checkDeparture(receiptSeparately = true, returnSeparately = false)

    @Test
    fun receiptAndBothSwitchesInOneRefreshRetireDependentChoices() =
        checkDeparture(receiptSeparately = false, returnSeparately = false)

    @Test
    fun receiptAndDepartureInOneRefreshRetireDependentChoices() =
        checkDeparture(receiptSeparately = false, returnSeparately = true)

    @Test
    fun aLateThrottleCannotRestoreFastAfterARemoteRoundTrip() =
        refreshedModelTest(service) { _, model ->
            service.listRead = { page(events(18, "a")) }
            refreshList(model)
            runStep { model.saveConversationModel(CHAT_PERSONAL, "a", null, true) }
            model.saveConversationModel(CHAT_PERSONAL, "a", null, false)
            assertEquals(Present(FAST), requests.single().codexServiceTier)
            assertNull(model.displayedChat.serviceTier)

            publish(model, events(20, "b") + events(22, "a"))
            val shown = model.displayedChat
            holdResponse = false
            reject(response, ApiFailure.Http(429, null, null, 10L))
            advanceAndRun(10_000L)

            assertEquals(1, requests.size)
            assertNull(shown.serviceTier)
            assertEquals(shown, model.confirmedChat)
            assertTrue(model.uiState.value.conversationModelEdits.isEmpty())
        }
}

package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.advanceAndRun
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalOptional.Present
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier.PRIORITY
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestCodexServiceTier.FAST
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort as Effort
import ai.okou.android.chatEventWire
import ai.okou.android.feature.chatlist.R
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

    private fun checkInterveningModel(separate: Boolean, rejected: Boolean = false) =
        refreshedModelTest(service) { _, model ->
            service.listRead = { page(events(18, "a")) }
            refreshList(model)
            runStep { model.saveConversationModel(CHAT_PERSONAL, "a", Effort.LOW, null) }

            // While an effort is saving, the picker follows another device's switch to B.
            publish(model, events(20, "b"))
            assertEquals("b", model.displayedChat.selectedModel)
            model.chooseSettings("b")
            assertEquals("MEDIUM", model.displayedChat.modelSettings?.get("b")?.effort?.name)
            assertEquals(PRIORITY, model.displayedChat.serviceTier)

            val departure =
                if (rejected) events(22, "c") else events(22, "a", requests.single(), low = true)
            val back = events(24, "b", low = true)
            if (separate) {
                publish(model, departure)
                assertEquals(if (rejected) "c" else "a", model.displayedChat.selectedModel)
                publish(model, back)
            } else publish(model, departure + back)

            assertEquals("b", model.confirmedChat.selectedModel)
            assertEquals("LOW", model.confirmedChat.modelSettings?.get("b")?.effort?.name)
            assertNull(model.confirmedChat.serviceTier)
            assertEquals(model.confirmedChat, model.displayedChat)
            if (rejected) {
                reject(response, ApiFailure.Http(400, null, null, null))
                val edits = model.uiState.value.conversationModelEdits.getValue(CHAT_PERSONAL)
                assertEquals(R.string.chat_model_save_failed, edits.failures.single().value)
                model.dismissConversationModelFailure(CHAT_PERSONAL, edits.failures.single())
            } else runStep { response.complete(Unit) }
            assertEquals(1, requests.size)
            assertTrue(model.uiState.value.conversationModelEdits.isEmpty())
        }

    @Test
    fun effortReceiptRetiresSettingsForTheInterveningModel() =
        checkInterveningModel(separate = true)

    @Test
    fun effortReceiptAndReturnTogetherRetireSettingsForTheInterveningModel() =
        checkInterveningModel(separate = false)

    @Test
    fun remoteRoundTripRetiresInterveningSettingsEvenWhenTheWriteIsRejected() =
        checkInterveningModel(separate = false, rejected = true)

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

    @Test
    fun anExplicitReturnKeepsTheThrottledEffortAcrossRemoteSelections() =
        refreshedModelTest(service) { _, model ->
            service.listRead = { page(events(18, "a", low = true)) }
            refreshList(model)
            runStep { model.saveConversationModel(CHAT_PERSONAL, "a", Effort.HIGH, null) }
            model.selectConversationModel(CHAT_PERSONAL, "b", Effort.entries)
            model.selectConversationModel(CHAT_PERSONAL, "a", Effort.entries)

            publish(model, events(20, "c") + events(22, "a"))
            assertEquals("HIGH", model.displayedChat.modelSettings?.get("a")?.effort?.name)
            holdResponse = false
            reject(response, ApiFailure.Http(429, null, null, 10L))

            assertEquals(listOf(Effort.HIGH, Effort.HIGH), requests.map { it.reasoningEffort })
            assertEquals(Present(null), requests.last().codexServiceTier)
            assertEquals("HIGH", model.confirmedChat.modelSettings?.get("a")?.effort?.name)
            assertTrue(model.uiState.value.conversationModelEdits.isEmpty())
        }

    @Test
    fun aDisplacedRequestCanStillSucceedBeforeTheNextChoiceIsSent() =
        refreshedModelTest(service) { _, model ->
            service.listRead = { page(events(18, "a")) }
            refreshList(model)
            runStep { model.saveConversationModel(CHAT_PERSONAL, "a", Effort.HIGH, null) }
            publish(model, events(20, "b") + events(22, "a", low = true))
            assertEquals("LOW", model.displayedChat.modelSettings?.get("a")?.effort?.name)

            runStep { model.saveConversationModel(CHAT_PERSONAL, "a", null, true) }
            assertEquals(PRIORITY, model.displayedChat.serviceTier)
            assertEquals(1, requests.size)
            runStep { response.complete(Unit) }

            assertEquals(listOf(Effort.HIGH, null), requests.map { it.reasoningEffort })
            assertEquals(Present(FAST), requests.last().codexServiceTier)
            assertEquals("HIGH", model.confirmedChat.modelSettings?.get("a")?.effort?.name)
            assertEquals(PRIORITY, model.confirmedChat.serviceTier)
            assertTrue(model.uiState.value.conversationModelEdits.isEmpty())
        }

    @Test
    fun aRemoteDepartureDuringBackoffRetiresTheEffortRetry() =
        refreshedModelTest(service) { _, model ->
            service.listRead = { page(events(18, "a")) }
            refreshList(model)
            runStep { model.saveConversationModel(CHAT_PERSONAL, "a", Effort.HIGH, null) }
            holdResponse = false
            reject(response, ApiFailure.Http(429, null, null, 10L))
            assertEquals("HIGH", model.displayedChat.modelSettings?.get("a")?.effort?.name)

            publish(model, events(20, "b"))
            publish(model, events(22, "a", low = true))
            val shown = model.displayedChat
            advanceAndRun(10_000L)

            assertEquals(1, requests.size)
            assertEquals("LOW", shown.modelSettings?.get("a")?.effort?.name)
            assertEquals(shown, model.confirmedChat)
            assertTrue(model.uiState.value.conversationModelEdits.isEmpty())
        }

    private fun checkEarlierSwitches(split: Boolean) =
        refreshedModelTest(service) { _, model ->
            holdResponse = false
            runStep { model.selectConversationModel(CHAT_PERSONAL, "b", Effort.entries) }
            runStep { model.selectConversationModel(CHAT_PERSONAL, "a", Effort.entries) }
            val (b, a) = requests
            assertEquals("a", model.confirmedChat.selectedModel)

            holdResponse = true
            runStep { model.saveConversationModel(CHAT_PERSONAL, "a", Effort.LOW, null) }
            model.chooseSettings()
            val earlier = events(18, "b", b)
            val latest = events(20, "a", a)
            if (split) {
                service.listRead = { page(earlier) }
                refreshList(model)
                assertEquals(PRIORITY, model.displayedChat.serviceTier)
            }
            service.listRead = { page(if (split) latest else earlier + latest) }
            refreshList(model)
            assertEquals("MEDIUM", model.displayedChat.modelSettings?.get("a")?.effort?.name)
            assertEquals(PRIORITY, model.displayedChat.serviceTier)
            assertEquals(3, requests.size)

            runStep { response.complete(Unit) }
            assertEquals(Effort.MEDIUM, requests[3].reasoningEffort)
            assertEquals(Present(FAST), requests[4].codexServiceTier)
            assertEquals("MEDIUM", model.confirmedChat.modelSettings?.get("a")?.effort?.name)
            assertEquals(PRIORITY, model.confirmedChat.serviceTier)
            assertTrue(model.uiState.value.conversationModelEdits.isEmpty())
        }

    @Test fun earlierSwitchesInOneRefreshKeepNewerSettings() = checkEarlierSwitches(split = false)

    @Test
    fun partialReplayOfEarlierSwitchesKeepsNewerSettings() = checkEarlierSwitches(split = true)

    private fun checkSnapshot(selected: String) =
        refreshedModelTest(service) { _, model ->
            runStep { model.selectConversationModel(CHAT_PERSONAL, "a", Effort.entries) }
            model.chooseSettings()
            publish(model, events(18, "a", requests.single()) + events(20, "a", low = true))

            // The cursor expired. Only a departure visible in the snapshot can retire the edits.
            val row = model.confirmedChat.copy(selectedModel = selected)
            service.chatSnapshotRead = { chatSnapshot(eventId = seqId(23), seqId = 23) }
            service.chatArchiveRead = { ChatArchive(listOf(row)) }
            service.eventsRead = { since ->
                if (since == 21L) throw ApiFailure.Http(410, null, null, null)
                page(events(24, "a"))
            }
            refreshList(model)
            assertEquals(23L, listCache.load()?.checkpoint?.snapshotCursor?.seqId)
            assertEquals("a", model.confirmedChat.selectedModel)
            val shown = model.displayedChat
            assertEquals(1, requests.size)
            runStep { response.complete(Unit) }
            assertEquals(shown, model.confirmedChat)
            if (selected == "b") {
                assertEquals(1, requests.size)
                assertEquals("LOW", shown.modelSettings?.get("a")?.effort?.name)
                assertNull(shown.serviceTier)
            } else {
                assertEquals(Effort.MEDIUM, requests[1].reasoningEffort)
                assertEquals(Present(FAST), requests[2].codexServiceTier)
            }
        }

    @Test fun snapshotDepartureAndReturnRetireDependentChoices() = checkSnapshot("b")

    @Test fun snapshotOnTheSameModelKeepsDependentChoices() = checkSnapshot("a")

    @Test
    fun aDepartureBeforeTheReceiptDoesNotInvalidateLaterChoices() =
        refreshedModelTest(service) { _, model ->
            runStep { model.selectConversationModel(CHAT_PERSONAL, "a", Effort.entries) }
            model.chooseSettings()
            publish(
                model,
                events(18, "b") + events(20, "a", requests.single()) + events(22, "a", low = true),
            )
            assertEquals("MEDIUM", model.displayedChat.modelSettings?.get("a")?.effort?.name)
            assertEquals(PRIORITY, model.displayedChat.serviceTier)
            runStep { response.complete(Unit) }
            assertEquals(Effort.MEDIUM, requests[1].reasoningEffort)
            assertEquals(Present(FAST), requests[2].codexServiceTier)
        }

    @Test
    fun refreshDoesNotDiscardChoicesMadeAfterTheReturn() =
        refreshedModelTest(service) { _, model ->
            runStep { model.selectConversationModel(CHAT_PERSONAL, "a", Effort.entries) }
            publish(model, events(18, "a", requests.single()) + events(20, "b") + events(22, "a"))
            model.chooseSettings()
            publish(model, listOf(renamedEvent(24, "Renamed")))
            assertEquals(PRIORITY, model.displayedChat.serviceTier)
            runStep { response.complete(Unit) }
            assertEquals(Effort.MEDIUM, requests[1].reasoningEffort)
            assertEquals(Present(FAST), requests[2].codexServiceTier)
        }
}

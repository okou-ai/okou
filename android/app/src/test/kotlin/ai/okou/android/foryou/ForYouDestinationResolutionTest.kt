package ai.okou.android.foryou

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.*
import ai.okou.android.foryou.ForYouAction as Action
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ForYouDestinationResolutionTest : AppFilesFixture() {
    private val json = Json { ignoreUnknownKeys = true }

    private class Service : ForYouService {
        var cardsRead: suspend () -> ForYouCards = { ForYouCards(emptyList()) }
        var sourceRead: suspend (String) -> ChatThreadMetadata? = { id ->
            ChatThreadMetadata(id, "Chat $id")
        }
        val sourceAttempts = mutableMapOf<String, Int>()
        val consumedOptions = mutableListOf<Pair<String, String?>>()

        override suspend fun unreadCount(): Long = 0L

        override suspend fun cards(): ForYouCards = cardsRead()

        override suspend fun markRead(id: String) = Unit

        override suspend fun source(id: String): ChatThreadMetadata? {
            sourceAttempts[id] = (sourceAttempts[id] ?: 0) + 1
            return sourceRead(id)
        }

        override suspend fun consume(id: String, request: ForYouConsumeRequest) {
            consumedOptions += id to request.optionId
        }

        override suspend fun feedback(id: String, request: ForYouFeedbackRequest) = Unit

        override suspend fun dismissEvent(id: String) = Unit

        override suspend fun enableAutomation(id: String) = Unit
    }

    private class Controls(var listEventsRead: suspend (Long?) -> ChatEvents) {
        var listReads = 0
        var workspaceAuthorized = true
    }

    private class Harness(
        val service: Service,
        val model: ForYouModel,
        val chats: ChatListModel,
        val composer: ChatComposerModel,
        val chatsStore: ViewModelStore,
        val savedDrafts: MutableList<Pair<ServerDraftTarget, String>>,
        private val controls: Controls,
    ) {
        var listEventsRead: suspend (Long?) -> ChatEvents
            get() = controls.listEventsRead
            set(value) {
                controls.listEventsRead = value
            }

        var listReads: Int
            get() = controls.listReads
            set(value) {
                controls.listReads = value
            }

        var workspaceAuthorized: Boolean
            get() = controls.workspaceAuthorized
            set(value) {
                controls.workspaceAuthorized = value
            }
    }

    private fun withHarness(
        delivery: ChatComposerService = TestChatComposerService(),
        block: suspend TestScope.(Harness) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val identity =
            WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
        val cache = ChatCacheStore(context, temporary.newFolder(), dispatcher)
        val journal = ComposerJournalStore(context, temporary.newFolder(), dispatcher)
        val store = ViewModelStore()
        val chatsStore = ViewModelStore()
        val service = Service()
        val savedDrafts = mutableListOf<Pair<ServerDraftTarget, String>>()
        val controls = Controls { since ->
            if (since == null) eventsPage(chatEventWire()) else ChatEvents(emptyList(), false)
        }
        val chatService =
            object : TestChatService() {
                override suspend fun chatSnapshot(): ChatSnapshot =
                    json.decodeFromString(
                        """{"chatThreads":[],"latestEventId":null,"latestSeqId":null}""",
                    )

                override suspend fun chatEvents(since: Long?): ChatEvents {
                    controls.listReads++
                    return controls.listEventsRead(since)
                }

                override suspend fun indicators(): Indicators = Indicators(emptyMap(), emptyMap())
            }
        val composerService =
            object : ChatComposerService by delivery {
                override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) {
                    savedDrafts += target to text
                }
            }
        try {
            val lease = store.openChatCache(cache, identity)
            val chats =
                listOnlyModel(
                        service = chatService,
                        cache = lease,
                        projectCache = lease,
                        identity = identity,
                        dispatcher = dispatcher,
                        readDetail = chatService::threadDetail,
                        authorized = { controls.workspaceAuthorized },
                        monotonicMillis = { testScheduler.currentTime },
                    )
                    .also { chatsStore.put("chats", it) }
            val composer =
                ChatComposerModel(
                        composerService,
                        journal,
                        identity,
                        { controls.workspaceAuthorized },
                        {},
                        {},
                        sendActions = chats.composerSendActions(),
                    )
                    .also { store.put("composer", it) }
            val model =
                ForYouModel(
                        service,
                        CompletableDeferred(WorkspaceForYouResponses(chats, composer)),
                        { controls.workspaceAuthorized },
                        {},
                    )
                    .also { store.put("for-you", it) }
            val harness =
                Harness(
                    service = service,
                    model = model,
                    chats = chats,
                    composer = composer,
                    chatsStore = chatsStore,
                    savedDrafts = savedDrafts,
                    controls = controls,
                )
            runStep { chats.refresh() }
            assertEquals(listOf(CHAT_PERSONAL), chats.uiState.value.threads.map { it.id })
            harness.listReads = 0
            block(harness)
        } finally {
            try {
                runStep {
                    chatsStore.clear()
                    store.clear()
                }
            } finally {
                try {
                    journal.close()
                } finally {
                    try {
                        cache.close()
                    } finally {
                        Dispatchers.resetMain()
                    }
                }
            }
        }
    }

    @Test
    fun alreadyVisibleSourceAndPresetResolveWithoutWaitingForDelayedRefresh() = withHarness { h ->
        val presetText = "Sort the interview notes."
        h.setCard("card-visible", CHAT_PERSONAL, presetText)
        openDeck(h.model)

        val delayedRefresh = CompletableDeferred<ChatEvents>()
        h.listEventsRead = { delayedRefresh.await() }
        try {
            runStep { h.chats.refreshList() }
            assertEquals(1, h.listReads)
            assertEquals(ChatReadPhase.Loading, h.chats.uiState.value.listPhase)

            // Source chip opens immediately without waiting for the delayed list refresh.
            runStep { h.model.act("card-visible", Action.Source(CHAT_PERSONAL)) }
            assertEquals(CHAT_PERSONAL, h.model.state.value.openChat)
            assertEquals(1, h.service.sourceAttempts[CHAT_PERSONAL])
            assertEquals(1, h.listReads)
            assertNull(h.model.state.value.notice)
            h.model.takeOpenChat(CHAT_PERSONAL)

            // Preset choice also resolves immediately, prepends once, consumes once, and opens.
            val option = h.model.singleOption()
            h.service.cardsRead = { ForYouCards(emptyList()) }
            runStep { h.model.act("card-visible", Action.Choose(option)) }
            assertEquals(CHAT_PERSONAL, h.model.state.value.openChat)
            assertEquals(2, h.service.sourceAttempts[CHAT_PERSONAL])
            assertEquals(presetText, h.draftText(CHAT_PERSONAL))
            assertEquals(listOf("card-visible" to "continue"), h.service.consumedOptions)
            assertEquals(1, h.listReads)
            h.model.takeOpenChat(CHAT_PERSONAL)

            // Completing the delayed unchanged refresh causes no duplicate read or action.
            val _ = delayedRefresh.complete(ChatEvents(emptyList(), false))
            advanceTimeBy(500)
            runCurrent()
            assertEquals(1, h.listReads)
            assertNull(h.model.state.value.openChat)
            assertEquals(listOf("card-visible" to "continue"), h.service.consumedOptions)
            assertEquals(presetText, h.draftText(CHAT_PERSONAL))
            assertEquals(listOf(ServerDraftTarget(CHAT_PERSONAL) to presetText), h.savedDrafts)
        } finally {
            delayedRefresh.cancel()
        }
    }

    @Test
    fun submittedDirectionKeepsItsOriginalTargetAcrossRenameDenialAndDeletion() {
        val releaseSend = CompletableDeferred<Unit>()
        val delivery = RecordingChatComposerService(send = { releaseSend.await() })
        withHarness(delivery) { h ->
            val cardId = "submitted"
            val chatId = "chat-a"
            h.setCard(cardId, chatId, "Continue")
            h.service.sourceRead = { id -> ChatThreadMetadata(id, "Original") }
            openDeck(h.model)
            runStep { h.model.act(cardId, Action.OpenDirection) }
            val target = ComposerTarget(threadId = chatId, suggestionId = cardId)
            runStep { h.composer.edit(target, "Keep original destination") }
            val original = checkNotNull(h.model.state.value.direction)
            assertEquals(ChatThreadMetadata(chatId, "Original"), original.chat)
            assertTrue(original.verified)

            try {
                runStep { h.model.submitDirection(original, h.composer.directionSubmission(null)) }
                assertTrue(h.model.state.value.busy)
                assertEquals(2, h.service.sourceAttempts[chatId])
                assertEquals(listOf(chatId), delivery.writes.map { it.threadId })

                h.service.sourceRead = { id -> ChatThreadMetadata(id, "Renamed After Submit") }
                h.model.visible(false)
                runStep { h.model.visible(true) }
                runStep { h.model.checkSource(chatId) }
                assertEquals("Renamed After Submit", h.model.state.value.sourceTitles[chatId])
                assertEquals(original, h.model.state.value.direction)

                h.service.sourceRead = { throw httpError(403) }
                h.model.visible(false)
                runStep { h.model.visible(true) }
                runStep { h.model.checkSource(chatId) }
                assertEquals(setOf(chatId), h.model.state.value.unavailableSources)
                assertEquals(original, h.model.state.value.direction)

                val beforeDeletion = h.service.sourceAttempts.getValue(chatId)
                h.service.sourceRead = { null }
                runStep { h.model.checkSource(chatId) }
                assertEquals(beforeDeletion + 1, h.service.sourceAttempts[chatId])
                assertEquals(original, h.model.state.value.direction)

                h.service.cardsRead = { ForYouCards(emptyList()) }
                runStep { releaseSend.complete(Unit) }
            } finally {
                releaseSend.cancel()
            }
            assertEquals(listOf(chatId), delivery.writes.map { it.threadId })
            assertTrue(checkNotNull(h.model.state.value.cards).isEmpty())
        }
    }

    @Test
    fun missingDestinationCatchesUpForSourceAndPresetEvenWhenListPaneIsHidden() = withHarness { h ->
        val thirdChatId = "88888888-8888-4888-8888-888888888888"
        val presetText = "Draft the project update."
        h.chats.listVisibilityChanged(false)
        h.setCard("card-source", CHAT_IN_PROJECT, presetText)
        openDeck(h.model)

        h.listEventsRead = {
            eventsPage(
                chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 18,
                    thread = CHAT_IN_PROJECT,
                    title = "Project chat",
                ),
            )
        }
        runStep { h.chats.refreshList() }
        assertEquals(0, h.listReads)

        runStep { h.model.act("card-source", Action.Source(CHAT_IN_PROJECT)) }
        assertEquals(1, h.listReads)
        assertEquals(1, h.service.sourceAttempts[CHAT_IN_PROJECT])
        assertEquals(CHAT_IN_PROJECT, h.model.state.value.openChat)
        assertTrue(h.chats.uiState.value.threads.any { it.id == CHAT_IN_PROJECT })
        h.model.takeOpenChat(CHAT_IN_PROJECT)

        h.setCard("card-preset", thirdChatId, presetText)
        runStep { h.model.load() }
        val option = h.model.singleOption()
        h.listEventsRead = {
            eventsPage(
                chatEventWire(
                    id = "99999999-9999-4999-8999-999999999999",
                    seq = 19,
                    thread = thirdChatId,
                    title = "Third chat",
                ),
            )
        }
        h.service.cardsRead = { ForYouCards(emptyList()) }
        runStep { h.model.act("card-preset", Action.Choose(option)) }
        assertEquals(2, h.listReads)
        assertEquals(1, h.service.sourceAttempts[thirdChatId])
        assertEquals(thirdChatId, h.model.state.value.openChat)
        assertEquals(presetText, h.draftText(thirdChatId))
        assertEquals(listOf("card-preset" to "continue"), h.service.consumedOptions)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf(ServerDraftTarget(thirdChatId) to presetText), h.savedDrafts)
    }

    @Test
    fun deniedHiddenRemovedAndBackoffMissingTargetsAreRejectedWithoutDuplicateActions() =
        withHarness { h ->
            val presetText = "Sort the interview notes."
            h.setCard("card-personal", CHAT_PERSONAL, presetText)
            openDeck(h.model)

            // 403 denial rejects even when the chat is locally visible.
            h.service.sourceRead = { throw httpError(403) }
            runStep { h.model.act("card-personal", Action.Source(CHAT_PERSONAL)) }
            assertNull(h.model.state.value.openChat)
            assertTrue(CHAT_PERSONAL in h.model.state.value.unavailableSources)
            assertEquals(R.string.for_you_chat_failed, h.model.state.value.notice?.value?.message)
            assertEquals(0, h.listReads)

            // Hidden target rejects preset without prepending or consuming.
            h.service.sourceRead = { id -> ChatThreadMetadata(id, "Hidden", hidden = true) }
            val personalOption = h.model.singleOption()
            runStep { h.model.act("card-personal", Action.Choose(personalOption)) }
            assertNull(h.model.state.value.openChat)
            assertTrue(h.service.consumedOptions.isEmpty())
            assertEquals("", h.draftText(CHAT_PERSONAL))
            assertEquals(R.string.for_you_action_failed, h.model.state.value.notice?.value?.message)

            // Removed target (404 -> null from source) rejects preset without prepending/consuming.
            h.service.sourceRead = { null }
            runStep { h.model.act("card-personal", Action.Choose(personalOption)) }
            assertNull(h.model.state.value.openChat)
            assertTrue(h.service.consumedOptions.isEmpty())
            assertEquals(R.string.for_you_action_failed, h.model.state.value.notice?.value?.message)

            // Target absent from chat list even after catch-up rejects preset cleanly.
            h.setCard("card-missing", CHAT_IN_PROJECT, presetText)
            runStep { h.model.load() }
            h.service.sourceRead = { id -> ChatThreadMetadata(id, "Removed from list") }
            h.listEventsRead = { ChatEvents(emptyList(), false) }
            val missingOption = h.model.singleOption()
            runStep { h.model.act("card-missing", Action.Choose(missingOption)) }
            assertEquals(1, h.listReads)
            assertNull(h.model.state.value.openChat)
            assertTrue(h.service.consumedOptions.isEmpty())
            assertEquals(R.string.for_you_action_failed, h.model.state.value.notice?.value?.message)

            // Active retry deadline suppresses missing catch-up while visible targets still open.
            h.listEventsRead = { throw httpError(503, retryAfter = 60) }
            runStep { h.chats.refreshList() }
            assertEquals(ChatListReadFailure.Retrying, h.chats.uiState.value.listReadFailure)
            h.listReads = 0
            h.listEventsRead = {
                eventsPage(
                    chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 18,
                        thread = CHAT_IN_PROJECT,
                        title = "Project chat",
                    ),
                )
            }
            runStep { h.model.act("card-missing", Action.Source(CHAT_IN_PROJECT)) }
            assertEquals(0, h.listReads)
            assertNull(h.model.state.value.openChat)
            assertEquals(R.string.for_you_chat_failed, h.model.state.value.notice?.value?.message)

            h.setCard("card-visible", CHAT_PERSONAL, presetText)
            runStep { h.model.load() }
            runStep { h.model.act("card-visible", Action.Source(CHAT_PERSONAL)) }
            assertEquals(0, h.listReads)
            assertEquals(CHAT_PERSONAL, h.model.state.value.openChat)
        }

    @Test
    fun workspaceRetirementCancelsResolutionEvenForAlreadyVisibleDestinations() = withHarness { h ->
        val presetText = "Sort the interview notes."
        h.setCard("card-retire", CHAT_PERSONAL, presetText)
        openDeck(h.model)

        // Retiring the chat list owner before local lookup cancels cleanly without prepending.
        val sourceGate = CompletableDeferred<ChatThreadMetadata?>()
        h.service.sourceRead = { sourceGate.await() }
        try {
            val option = h.model.singleOption()
            runStep { h.model.act("card-retire", Action.Choose(option)) }
            assertTrue(h.model.state.value.busy)
            h.chatsStore.clear()
            val _ = sourceGate.complete(ChatThreadMetadata(CHAT_PERSONAL, "Personal chat"))
            runCurrent()
            assertFalse(h.model.state.value.busy)
            assertNull(h.model.state.value.openChat)
            assertNull(h.model.state.value.notice)
            assertTrue(h.service.consumedOptions.isEmpty())
            assertEquals("", h.draftText(CHAT_PERSONAL))
            assertEquals(0, h.listReads)
        } finally {
            sourceGate.cancel()
        }

        // Full workspace retirement during source verification cancels without navigation.
        val secondGate = CompletableDeferred<ChatThreadMetadata?>()
        h.service.sourceRead = { secondGate.await() }
        try {
            runStep { h.model.act("card-retire", Action.Source(CHAT_PERSONAL)) }
            h.workspaceAuthorized = false
            val _ = secondGate.complete(ChatThreadMetadata(CHAT_PERSONAL, "Personal chat"))
            runCurrent()
            assertNull(h.model.state.value.openChat)
            assertNull(h.model.state.value.notice)
            assertTrue(h.service.consumedOptions.isEmpty())
            assertEquals(0, h.listReads)
        } finally {
            secondGate.cancel()
        }
    }

    private fun Harness.setCard(id: String, threadId: String, draftText: String) {
        service.cardsRead = { cards(suggestionCard(id, threadId, draftText)) }
    }

    private fun Harness.draftText(threadId: String): String =
        composer.uiState.value.entry(ComposerTarget(threadId = threadId)).text

    private fun ForYouModel.singleOption(): ForYouOption =
        (state.value.current as ForYouCard.Suggestion).content.options.single()

    private fun TestScope.openDeck(model: ForYouModel) {
        model.foreground(true)
        model.visible(true)
        runCurrent()
    }

    private fun eventsPage(vararg wires: String): ChatEvents =
        json.decodeFromString("""{"events":[${wires.joinToString(",")}],"hasMore":false}""")

    private fun cards(vararg items: String): ForYouCards =
        json.decodeFromString("""{"items":[${items.joinToString()}]}""")

    private fun suggestionCard(id: String, threadId: String, draftText: String): String =
        """
        {"id":"$id","type":"suggestion","priority":1,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","expiresAt":"2027-12-01T00:00:00.000Z","state":{"status":"active","selectedOptionId":null,"feedbacks":[]},"customContextVersion":"${"a".repeat(64)}","consumeToken":"${"b".repeat(64)}","content":{
          "title":"Follow-up","rationale":"Review the source chat.",
          "options":[{"id":"continue","label":"Continue","description":"Add to existing draft","threadId":"$threadId","draft":{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"$draftText"}]},"draftAttachments":null}}],
          "customOption":{"id":"custom","threadId":"$threadId","draft":{"draftUserMessage":{"version":1,"parts":[{"type":"feedback","quote":"Setup","note":[]}]},"draftAttachments":null}}
        }}
        """
            .trimIndent()
}

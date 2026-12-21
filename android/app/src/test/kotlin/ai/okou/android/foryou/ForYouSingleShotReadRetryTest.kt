package ai.okou.android.foryou

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.FIRST_SUGGESTION
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ChatThreadMetadata
import ai.okou.android.api.generated.ForYouCards
import ai.okou.android.api.generated.ForYouConsumeRequest
import ai.okou.android.api.generated.ForYouFeedbackRequest
import ai.okou.android.api.generated.ForYouFeedbackRequestKind
import ai.okou.android.api.generated.Indicators
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chatEventWire
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ForYouSingleShotReadRetryTest {
    @get:Rule val temporary = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    private class Service : ForYouService {
        var unreadRead: suspend () -> Long = { 0L }
        var cardsRead: suspend () -> ForYouCards = { ForYouCards(emptyList()) }
        var sourceRead: suspend (String) -> ChatThreadMetadata? = { null }
        var mark: suspend (String) -> Unit = {}
        var feedbackWrite: suspend (ForYouFeedbackRequest) -> Unit = {}
        var unreadAttempts = 0
        var cardsAttempts = 0
        val sourceAttempts = mutableMapOf<String, Int>()
        val consumedOptions = mutableListOf<Pair<String, String?>>()

        override suspend fun unreadCount(): Long {
            unreadAttempts++
            return unreadRead()
        }

        override suspend fun cards(): ForYouCards {
            cardsAttempts++
            return cardsRead()
        }

        override suspend fun markRead(id: String) = mark(id)

        override suspend fun source(id: String): ChatThreadMetadata? {
            sourceAttempts[id] = (sourceAttempts[id] ?: 0) + 1
            return sourceRead(id)
        }

        override suspend fun consume(id: String, request: ForYouConsumeRequest) {
            consumedOptions += id to request.optionId
        }

        override suspend fun feedback(id: String, request: ForYouFeedbackRequest) =
            feedbackWrite(request)

        override suspend fun dismissEvent(id: String) = Unit

        override suspend fun enableAutomation(id: String) = Unit
    }

    @Test
    fun deckReloadKeepsAllLiveDraftSourcesAndClearsRemovedSourceMetadata() =
        check { service, model ->
            val live = setOf("option-a", "option-b", "draft-a", "draft-b", "custom", "custom-draft")
            val gone = setOf("gone-option-a", "gone-draft-a")
            service.cardsRead = { cards(suggestion("live"), suggestion("gone", "gone-")) }
            service.sourceRead = { id ->
                if (id == "gone-draft-a") throw ApiFailure.Http(403, null, null, null)
                ChatThreadMetadata(id, "Title for $id")
            }
            model.foreground(true)
            model.visible(true)
            runCurrent()
            (live + gone).forEach(model::checkSource)
            runCurrent()
            assertEquals(live + "gone-option-a", model.state.value.sourceTitles.keys)
            assertEquals(setOf("gone-draft-a"), model.state.value.unavailableSources)

            service.cardsRead = { cards(suggestion("live")) }
            model.load()
            runCurrent()
            assertEquals(live, model.state.value.sourceTitles.keys)
            assertTrue(model.state.value.unavailableSources.isEmpty())

            service.cardsRead = { throw ApiFailure.Http(403, null, null, null) }
            model.load()
            runCurrent()
            assertTrue(model.state.value.sourceTitles.isEmpty())

            service.cardsRead = { cards(suggestion("live")) }
            model.load()
            runCurrent()
            model.checkSource("option-a")
            runCurrent()
            assertEquals(2, service.sourceAttempts["option-a"])
        }

    @Test
    fun removedCardDoesNotKeepLateReadOrPreviousFeedbackAttempt() = check { service, model ->
        val readResponse = CompletableDeferred<Unit>()
        val feedback = mutableListOf<String>()
        var reads = 0
        service.mark = { if (++reads == 1) readResponse.await() }
        service.feedbackWrite = {
            feedback += it.id
            throw ApiFailure.Http(500, null, null, null)
        }
        service.cardsRead = { cards(suggestion("live")) }
        model.foreground(true)
        model.visible(true)
        runCurrent()
        model.shown("live")
        runCurrent()
        model.act("live", ForYouAction.Respond(ForYouFeedbackRequestKind.LATER, false, "first"))
        runCurrent()
        assertEquals(listOf("first"), feedback)

        service.cardsRead = { cards() }
        model.load()
        runCurrent()
        readResponse.complete(Unit)
        runCurrent()
        service.cardsRead = { cards(suggestion("live")) }
        model.load()
        runCurrent()
        model.shown("live")
        model.act("live", ForYouAction.Respond(ForYouFeedbackRequestKind.LATER, false, "second"))
        runCurrent()
        assertEquals(2, reads)
        assertEquals(listOf("first", "second"), feedback)
    }

    @Test
    fun summary403ClearsUnreadCountAndStopsQueuedRefresh() = check { service, model ->
        service.unreadRead = { 3L }
        service.cardsRead = { cards(suggestion("first"), suggestion("second")) }
        model.foreground(true)
        model.visible(true)
        runCurrent()
        assertEquals(3L, model.state.value.unreadCount)
        assertEquals(1, service.unreadAttempts)

        val unreadGate = CompletableDeferred<Long>()
        service.unreadRead = { unreadGate.await() }
        model.shown("first")
        runCurrent()
        assertEquals(2, service.unreadAttempts)

        // Marking a second card read while summary is in flight sets summaryDirty = true.
        model.browse("first", 1)
        model.shown("second")
        runCurrent()
        assertEquals(2, service.unreadAttempts)

        unreadGate.completeExceptionally(ApiFailure.Http(403, "FORBIDDEN", "Denied", null))
        runCurrent()
        assertEquals(0L, model.state.value.unreadCount)
        assertEquals(2, service.unreadAttempts)
    }

    @Test
    fun warmDeck403ShowsReadFailureAndStopsQueuedRefresh() = check { service, model ->
        service.unreadRead = { 4L }
        service.cardsRead = { cards(suggestion("live")) }
        model.foreground(true)
        model.visible(true)
        runCurrent()
        assertEquals(1, model.state.value.cards?.size)
        assertEquals(4L, model.state.value.unreadCount)
        assertEquals(1, service.cardsAttempts)

        val deckGate = CompletableDeferred<ForYouCards>()
        service.cardsRead = { deckGate.await() }
        model.load()
        runCurrent()
        assertEquals(2, service.cardsAttempts)

        // Overlapping load queues deckDirty = true; 403 must drop it and render read failure.
        model.load()
        runCurrent()
        deckGate.completeExceptionally(ApiFailure.Http(403, "FORBIDDEN", "Denied", null))
        runCurrent()

        assertEquals(2, service.cardsAttempts)
        assertNull(model.state.value.cards)
        assertTrue(model.state.value.readFailed)
        assertEquals(0L, model.state.value.unreadCount)
        assertNull(model.state.value.refreshFailure)
    }

    @Test
    fun transientDeckFailureWithQueuedReloadSuppressesPrematureRefreshFailure() =
        check { service, model ->
            service.cardsRead = { cards(suggestion("live")) }
            model.foreground(true)
            model.visible(true)
            runCurrent()
            assertEquals(1, service.cardsAttempts)

            val firstGate = CompletableDeferred<ForYouCards>()
            val secondGate = CompletableDeferred<ForYouCards>()
            var attempts = 0
            service.cardsRead = { if (++attempts == 1) firstGate.await() else secondGate.await() }
            model.load()
            runCurrent()
            model.load()
            runCurrent()
            assertEquals(2, service.cardsAttempts)

            firstGate.completeExceptionally(ApiFailure.Http(400, "BAD_REQUEST", "Transient", null))
            runCurrent()
            assertEquals(3, service.cardsAttempts)
            assertNull(model.state.value.refreshFailure)

            secondGate.complete(cards(suggestion("live")))
            runCurrent()
            assertNull(model.state.value.refreshFailure)
        }

    private fun TestScope.step(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun cards(vararg items: String): ForYouCards =
        json.decodeFromString("""{"items":[${items.joinToString()}]}""")

    private fun suggestion(
        id: String,
        sourcePrefix: String = "",
        optionsJson: String =
            """
            {"id":"a","label":"A","description":"Continue","threadId":"${sourcePrefix}option-a","draft":${draftJson("${sourcePrefix}draft-a")}},
            {"id":"b","label":"B","description":"Continue","threadId":"${sourcePrefix}option-b","draft":${draftJson("${sourcePrefix}draft-b")}}
            """
                .trimIndent(),
        customOptionJson: String =
            """{"threadId":"${sourcePrefix}custom","draft":${draftJson("${sourcePrefix}custom-draft")}}""",
        extraFields: String = "",
    ): String =
        """
        {"id":"$id","type":"suggestion",$extraFields"content":{
          "title":"Follow-up","rationale":"Review the source chats.",
          "options":[$optionsJson],
          "customOption":$customOptionJson
        }}
        """
            .trimIndent()

    private fun draftJson(sourceThreadId: String) =
        """{"draftUserMessage":{"version":1,"parts":[{"type":"chat_thread","threadId":"$sourceThreadId"}]},"draftAttachments":null}"""

    private fun check(block: suspend TestScope.(Service, ForYouModel) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val identity =
            WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
        val cache = ChatCacheStore(context, temporary.newFolder(), dispatcher)
        val journal = ComposerJournalStore(context, temporary.newFolder(), dispatcher)
        val store = ViewModelStore()
        val service = Service()
        val chatService =
            object : TestChatService() {
                override suspend fun chatSnapshot(): ChatSnapshot =
                    json.decodeFromString(
                        """{"chatThreads":[],"latestEventId":null,"latestSeqId":null}""",
                    )

                override suspend fun chatEvents(since: Long?): ChatEvents =
                    json.decodeFromString(
                        """{"events":[${chatEventWire(seq = 17)}],"hasMore":false}""",
                    )

                override suspend fun indicators(): Indicators = Indicators(emptyMap(), emptyMap())

                override suspend fun draftThreadIds(): List<String> = emptyList()
            }
        val composerService =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) =
                    Unit
            }
        try {
            val chats =
                ChatListModel(chatService, cache, identity, { true }, {}, dispatcher).also {
                    store.put("chats", it)
                }
            val composer =
                ChatComposerModel(
                        composerService,
                        journal,
                        identity,
                        { true },
                        {},
                        {},
                        chatList = chats,
                    )
                    .also { store.put("composer", it) }
            val model =
                ForYouModel(service, chats, CompletableDeferred(composer), { true }, {}).also {
                    store.put("for-you", it)
                }
            block(service, model)
        } finally {
            try {
                store.clear()
                runCurrent()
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
    fun passiveSourceCheckRetiresOnHideWhileActiveActionCompletesSourceRetry() =
        check { service, model ->
            service.cardsRead = {
                cards(
                    suggestion(
                        id = FIRST_SUGGESTION,
                        optionsJson =
                            """{"id":"continue","label":"Continue","description":"Add to existing draft","threadId":"$CHAT_PERSONAL","draft":{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Sort the interview notes."}]},"draftAttachments":null}}""",
                        customOptionJson =
                            """{"id":"custom","threadId":"$CHAT_PERSONAL","draft":{"draftUserMessage":{"version":1,"parts":[{"type":"feedback","quote":"Setup","note":[]}]},"draftAttachments":null}}""",
                        extraFields =
                            """"priority":1,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","expiresAt":"2027-12-01T00:00:00.000Z","state":{"status":"active","selectedOptionId":null,"feedbacks":[]},"customContextVersion":"${"a".repeat(64)}","consumeToken":"${"b".repeat(64)}",""",
                    ),
                )
            }
            service.sourceRead = { id ->
                when (id) {
                    CHAT_IN_PROJECT -> throw ApiFailure.Http(503, null, null, null)
                    CHAT_PERSONAL ->
                        if (service.sourceAttempts[id] == 1)
                            throw ApiFailure.Http(503, null, null, null)
                        else ChatThreadMetadata(id, "Design review")
                    else -> null
                }
            }

            model.foreground(true)
            model.visible(true)
            runCurrent()

            // Passive checkSource retires when leaving For You during its retry wait.
            model.checkSource(CHAT_IN_PROJECT)
            runCurrent()
            assertEquals(1, service.sourceAttempts[CHAT_IN_PROJECT])
            model.visible(false)
            step(5_000)
            assertEquals(1, service.sourceAttempts[CHAT_IN_PROJECT])

            // Active Choose action keeps retrying source(id) even if For You hides mid-retry.
            model.visible(true)
            runCurrent()
            val suggestion = model.state.value.current as ForYouCard.Suggestion
            model.act(suggestion.id, ForYouAction.Choose(suggestion.content.options.single()))
            runCurrent()
            assertEquals(1, service.sourceAttempts[CHAT_PERSONAL])
            model.visible(false)
            step(3_000)
            assertEquals(2, service.sourceAttempts[CHAT_PERSONAL])
            assertEquals(listOf(FIRST_SUGGESTION to "continue"), service.consumedOptions)
            assertTrue(model.state.value.cards.orEmpty().isEmpty())
        }
}

package ai.okou.android.foryou

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.FIRST_SUGGESTION
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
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
import ai.okou.android.chat.openChatCache
import ai.okou.android.chatEventWire
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
        var cardAttempts = 0
        var markAttempts = 0
        val sourceAttempts = mutableMapOf<String, Int>()
        val consumedOptions = mutableListOf<Pair<String, String?>>()

        override suspend fun unreadCount(): Long {
            unreadAttempts++
            return unreadRead()
        }

        override suspend fun cards(): ForYouCards {
            cardAttempts++
            return cardsRead()
        }

        override suspend fun markRead(id: String) {
            markAttempts++
            mark(id)
        }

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

    private fun check(
        authorized: () -> Boolean = { true },
        sessionFailure: (Exception) -> Unit = {},
        immediate: Boolean = false,
        block: suspend TestScope.(Service, ForYouModel) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(
            if (immediate) UnconfinedTestDispatcher(testScheduler) else dispatcher,
        )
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
            }
        val composerService =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) =
                    Unit
            }
        try {
            val lease = store.openChatCache(cache, identity)
            val chats =
                ChatListModel(
                        chatService,
                        historyService = chatService,
                        warmingService = chatService,
                        cache = lease,
                        projectCache = lease,
                        historyCache = lease,
                        warmingCache = lease,
                        identity,
                        { true },
                        {},
                        dispatcher,
                    )
                    .also {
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
                ForYouModel(
                        service,
                        chats,
                        CompletableDeferred(composer),
                        authorized,
                        sessionFailure,
                    )
                    .also { store.put("for-you", it) }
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

    @Test
    fun authorizationLossClearsUnreadAndDirtyLoopsAndUnifiesColdAndWarm403() {
        val sessionFailures = mutableListOf<Exception>()
        check(sessionFailure = sessionFailures::add) { service, model ->
            service.unreadRead = { 3L }
            service.cardsRead = { throw ApiFailure.Http(403, null, null, null) }
            model.foreground(true)
            model.visible(true)
            runCurrent()
            assertNull(model.state.value.cards)
            assertTrue(model.state.value.readFailed)
            assertEquals(0L, model.state.value.unreadCount)
            assertNull(model.state.value.refreshFailure)
            assertNull(model.state.value.initialReadStartedAt)

            service.cardsRead = { cards(suggestion("live"), suggestion("other")) }
            model.foreground(false)
            model.foreground(true)
            runCurrent()
            assertEquals(3L, model.state.value.unreadCount)
            assertEquals(2, model.state.value.cards?.size)
            assertFalse(model.state.value.readFailed)

            val heldDeck = CompletableDeferred<ForYouCards>()
            service.cardAttempts = 0
            service.cardsRead = { heldDeck.await() }
            model.load()
            runCurrent()
            model.load()
            val _ = heldDeck.completeExceptionally(ApiFailure.Http(403, null, null, null))
            runCurrent()
            assertEquals(1, service.cardAttempts)
            assertNull(model.state.value.cards)
            assertTrue(model.state.value.readFailed)
            assertEquals(0L, model.state.value.unreadCount)
            assertNull(model.state.value.refreshFailure)
            assertTrue(sessionFailures.isEmpty())

            service.unreadRead = { 4L }
            service.cardsRead = { cards(suggestion("live"), suggestion("other")) }
            model.foreground(false)
            model.foreground(true)
            runCurrent()
            assertEquals(4L, model.state.value.unreadCount)

            val heldSummary = CompletableDeferred<Long>()
            service.unreadAttempts = 0
            service.unreadRead = { heldSummary.await() }
            model.shown("live")
            runCurrent()
            model.selectPage("live", "other")
            model.shown("other")
            runCurrent()
            val _ = heldSummary.completeExceptionally(ApiFailure.Http(403, null, null, null))
            runCurrent()
            assertEquals(1, service.unreadAttempts)
            assertEquals(0L, model.state.value.unreadCount)

            service.unreadRead = { 2L }
            model.foreground(false)
            model.foreground(true)
            runCurrent()
            assertEquals(2L, model.state.value.unreadCount)
            val heldSession = CompletableDeferred<ForYouCards>()
            service.cardAttempts = 0
            service.cardsRead = { heldSession.await() }
            model.load()
            runCurrent()
            model.load()
            val _ =
                heldSession.completeExceptionally(
                    ApiFailure.UpdateRequired(RequiredUpdate("2.0.0")),
                )
            runCurrent()
            assertEquals(1, service.cardAttempts)
            assertEquals(1, sessionFailures.size)
            assertNull(model.state.value.cards)
            assertTrue(model.state.value.readFailed)
            assertEquals(0L, model.state.value.unreadCount)
        }
    }

    @Test
    fun deckDirtySuppressesColdAndWarmNonTerminalFailuresUntilTrailingReadSettles() =
        check { service, model ->
            val firstCold = CompletableDeferred<ForYouCards>()
            val secondCold = CompletableDeferred<ForYouCards>()
            service.cardsRead = {
                if (service.cardAttempts == 1) firstCold.await() else secondCold.await()
            }
            model.foreground(true)
            model.visible(true)
            runCurrent()
            val startedAt = checkNotNull(model.state.value.initialReadStartedAt)
            model.load()
            val _ = firstCold.completeExceptionally(ApiFailure.Http(400, null, null, null))
            runCurrent()
            assertEquals(2, service.cardAttempts)
            assertFalse(model.state.value.readFailed)
            assertNull(model.state.value.cards)
            assertSame(startedAt, model.state.value.initialReadStartedAt)

            val _ = secondCold.complete(cards(suggestion("live")))
            runCurrent()
            assertEquals(listOf("live"), model.state.value.cards?.map { it.id })
            assertFalse(model.state.value.readFailed)
            assertNull(model.state.value.initialReadStartedAt)

            val firstWarm = CompletableDeferred<ForYouCards>()
            val secondWarm = CompletableDeferred<ForYouCards>()
            service.cardAttempts = 0
            service.cardsRead = {
                if (service.cardAttempts == 1) firstWarm.await() else secondWarm.await()
            }
            model.load()
            runCurrent()
            model.load()
            val _ = firstWarm.completeExceptionally(ApiFailure.Http(400, null, null, null))
            runCurrent()
            assertEquals(2, service.cardAttempts)
            assertNull(model.state.value.refreshFailure)
            assertEquals(listOf("live"), model.state.value.cards?.map { it.id })

            val _ = secondWarm.complete(cards(suggestion("next")))
            runCurrent()
            assertEquals(listOf("next"), model.state.value.cards?.map { it.id })
            assertNull(model.state.value.refreshFailure)

            service.cardsRead = { throw ApiFailure.Http(400, null, null, null) }
            model.load()
            runCurrent()
            assertNotNull(model.state.value.refreshFailure)
        }

    @Test
    fun deck403WhileHiddenEvictsWarmCardsAndCancelsPassiveSourceChecks() = check { service, model ->
        service.unreadRead = { 2L }
        service.cardsRead = { cards(suggestion("live")) }
        val heldSource = CompletableDeferred<ChatThreadMetadata?>()
        service.sourceRead = { heldSource.await() }
        model.foreground(true)
        model.visible(true)
        runCurrent()
        model.checkSource("option-a")
        runCurrent()

        val heldDeck = CompletableDeferred<ForYouCards>()
        service.cardsRead = { heldDeck.await() }
        model.load()
        runCurrent()
        model.visible(false)
        val _ = heldDeck.completeExceptionally(ApiFailure.Http(403, null, null, null))
        runCurrent()
        assertNull(model.state.value.cards)
        assertTrue(model.state.value.readFailed)
        assertEquals(0L, model.state.value.unreadCount)

        val _ = heldSource.complete(ChatThreadMetadata("option-a", "Stale title"))
        runCurrent()
        assertTrue(model.state.value.sourceTitles.isEmpty())
    }

    @Test
    fun authorizationLossCancelsSiblingReadsAndEvictsBeforeSessionFailureCallback() {
        var stateAtSessionFailure: ForYouState? = null
        var modelRef: ForYouModel? = null
        check(
            sessionFailure = { stateAtSessionFailure = modelRef?.state?.value },
        ) { service, model ->
            modelRef = model
            service.unreadRead = { 3L }
            service.cardsRead = { cards(suggestion("live"), suggestion("other")) }
            model.foreground(true)
            model.visible(true)
            runCurrent()
            assertEquals(3L, model.state.value.unreadCount)
            assertEquals(2, model.state.value.cards?.size)

            // readDeck 403 cancels an in-flight summary so a late unread response cannot resurrect
            // badge.
            val heldSummary = CompletableDeferred<Long>()
            service.unreadRead = { heldSummary.await() }
            model.shown("live")
            runCurrent()
            service.cardsRead = { throw ApiFailure.Http(403, null, null, null) }
            model.load()
            runCurrent()
            assertNull(model.state.value.cards)
            assertTrue(model.state.value.readFailed)
            assertEquals(0L, model.state.value.unreadCount)
            val _ = heldSummary.complete(9L)
            runCurrent()
            assertEquals(0L, model.state.value.unreadCount)

            // refreshSummary 403 evicts warm cards and cancels an in-flight deck without Snackbar.
            service.unreadRead = { 2L }
            service.cardsRead = { cards(suggestion("live"), suggestion("other")) }
            model.foreground(false)
            model.foreground(true)
            runCurrent()
            val heldDeck = CompletableDeferred<ForYouCards>()
            service.cardsRead = { heldDeck.await() }
            model.load()
            runCurrent()
            service.unreadRead = { throw ApiFailure.Http(403, null, null, null) }
            model.selectPage("live", "other")
            model.shown("other")
            runCurrent()
            assertNull(model.state.value.cards)
            assertTrue(model.state.value.readFailed)
            assertEquals(0L, model.state.value.unreadCount)
            assertNull(model.state.value.refreshFailure)
            val _ = heldDeck.complete(cards(suggestion("stale")))
            runCurrent()
            assertNull(model.state.value.cards)

            // Session failure callback observes already-evicted state (cards == null, unreadCount
            // == 0).
            service.unreadRead = { 5L }
            service.cardsRead = { cards(suggestion("live")) }
            model.foreground(false)
            model.foreground(true)
            runCurrent()
            service.cardsRead = { throw ApiFailure.Http(401, null, null, null) }
            model.load()
            runCurrent()
            val observedAtCallback = checkNotNull(stateAtSessionFailure)
            assertNull(observedAtCallback.cards)
            assertTrue(observedAtCallback.readFailed)
            assertEquals(0L, observedAtCallback.unreadCount)
        }
    }

    @Test
    fun cancelledDeckAndSummaryFailuresCannotEvictOrCancelReplacementReads() =
        check { service, model ->
            val staleDeck = CompletableDeferred<ForYouCards>()
            val staleSummary = CompletableDeferred<Long>()
            val liveDeck = CompletableDeferred<ForYouCards>()
            val liveSummary = CompletableDeferred<Long>()
            service.cardsRead = {
                if (service.cardAttempts == 1) withContext(NonCancellable) { staleDeck.await() }
                else liveDeck.await()
            }
            service.unreadRead = {
                if (service.unreadAttempts == 1)
                    withContext(NonCancellable) { staleSummary.await() }
                else liveSummary.await()
            }

            try {
                model.foreground(true)
                model.visible(true)
                runCurrent()
                assertEquals(1, service.cardAttempts)
                assertEquals(1, service.unreadAttempts)

                // Cancel first deck & summary via foreground(false), then start replacement reads.
                model.foreground(false)
                model.foreground(true)
                runCurrent()
                assertEquals(2, service.cardAttempts)
                assertEquals(2, service.unreadAttempts)

                // Late 403 failures from the cancelled deck and summary must be ignored.
                val _ = staleDeck.completeExceptionally(ApiFailure.Http(403, null, null, null))
                val _ = staleSummary.completeExceptionally(ApiFailure.Http(403, null, null, null))
                runCurrent()
                assertFalse(model.state.value.readFailed)

                val _ = liveSummary.complete(4L)
                val _ = liveDeck.complete(cards(suggestion("live")))
                runCurrent()
                assertEquals(4L, model.state.value.unreadCount)
                assertEquals(listOf("live"), model.state.value.cards?.map { it.id })
                assertFalse(model.state.value.readFailed)
                assertNull(model.state.value.refreshFailure)
            } finally {
                staleDeck.cancel()
                staleSummary.cancel()
            }
        }

    @Test
    fun summaryAuthorizationLossCancelsActiveActionAndClearsBusyWithoutEmptyDeckOverwrite() {
        for (immediate in listOf(false, true)) {
            var authorized = true
            var stateAtSessionFailure: ForYouState? = null
            var modelRef: ForYouModel? = null
            check(
                authorized = { authorized },
                sessionFailure = {
                    stateAtSessionFailure = modelRef?.state?.value
                    authorized = false
                },
                immediate = immediate,
            ) { service, model ->
                modelRef = model
                service.unreadRead = { 2L }
                service.cardsRead = { cards(suggestion("live"), suggestion("other")) }
                model.foreground(true)
                model.visible(true)
                runCurrent()

                // Trace A: refreshSummary 401 while act(OpenDirection) interrupted an active deck
                // read and is suspended inside cancellable source() must cancel the action,
                // suppress any deckDirty follow-up, and emit a single atomic evicted state before
                // invoking sessionFailure (under both queued and Main.immediate dispatch).
                val heldDeckA = CompletableDeferred<ForYouCards>()
                val heldSummary401 = CompletableDeferred<Long>()
                val heldSource = CompletableDeferred<ChatThreadMetadata?>()
                service.cardsRead = { heldDeckA.await() }
                service.unreadRead = { heldSummary401.await() }
                service.sourceRead = { heldSource.await() }
                val traceAStates = mutableListOf<ForYouState>()
                var traceACollector: Job? = null
                try {
                    model.load()
                    runCurrent()
                    model.shown("live")
                    runCurrent()
                    model.act("live", ForYouAction.OpenDirection)
                    runCurrent()
                    assertTrue(model.state.value.busy)

                    traceACollector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.state.collect(traceAStates::add)
                        }
                    runCurrent()
                    service.cardAttempts = 0
                    val _ =
                        heldSummary401.completeExceptionally(ApiFailure.Http(401, null, null, null))
                    runCurrent()
                    val observedAtCallback = checkNotNull(stateAtSessionFailure)
                    assertFalse(observedAtCallback.busy)
                    assertNull(observedAtCallback.cards)
                    assertTrue(observedAtCallback.readFailed)
                    assertEquals(0L, observedAtCallback.unreadCount)
                    assertFalse(model.state.value.busy)
                    assertNull(model.state.value.cards)
                    assertEquals(0, service.cardAttempts)
                    val traceATransitions = traceAStates.drop(1)
                    assertEquals(1, traceATransitions.size)
                    assertFalse(traceATransitions.single().busy)
                    assertNull(traceATransitions.single().cards)
                    assertTrue(traceATransitions.single().readFailed)
                } finally {
                    traceACollector?.cancel()
                    heldDeckA.cancel()
                    heldSummary401.cancel()
                    heldSource.cancel()
                }

                // Trace B: refreshSummary 403 while act(Respond) interrupted an active deck read
                // and is suspended in NonCancellable feedback() must clear busy, suppress
                // deckDirty follow-up, and block late write completion from overwriting cards =
                // null with emptyList.
                authorized = true
                service.unreadRead = { 3L }
                service.cardsRead = { cards(suggestion("live"), suggestion("other")) }
                model.foreground(false)
                model.foreground(true)
                runCurrent()

                val heldDeckB = CompletableDeferred<ForYouCards>()
                val heldSummary403 = CompletableDeferred<Long>()
                val heldFeedback = CompletableDeferred<Unit>()
                service.cardsRead = { heldDeckB.await() }
                service.unreadRead = { heldSummary403.await() }
                service.feedbackWrite = { withContext(NonCancellable) { heldFeedback.await() } }
                val traceBStates = mutableListOf<ForYouState>()
                var traceBCollector: Job? = null
                try {
                    model.selectPage("live", "other")
                    model.load()
                    runCurrent()
                    model.shown("other")
                    runCurrent()
                    model.act(
                        "other",
                        ForYouAction.Respond(ForYouFeedbackRequestKind.LATER, inPanel = false),
                    )
                    runCurrent()
                    assertTrue(model.state.value.busy)

                    traceBCollector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.state.collect(traceBStates::add)
                        }
                    runCurrent()
                    service.cardAttempts = 0
                    val _ =
                        heldSummary403.completeExceptionally(ApiFailure.Http(403, null, null, null))
                    runCurrent()
                    assertFalse(model.state.value.busy)
                    assertNull(model.state.value.cards)
                    assertTrue(model.state.value.readFailed)
                    assertNull(model.state.value.notice)
                    assertEquals(0, service.cardAttempts)

                    val _ = heldFeedback.complete(Unit)
                    runCurrent()
                    assertNull(model.state.value.cards)
                    assertTrue(model.state.value.readFailed)
                    assertFalse(model.state.value.busy)
                    assertEquals(0, service.cardAttempts)
                    val traceBTransitions = traceBStates.drop(1)
                    assertEquals(1, traceBTransitions.size)
                    assertFalse(traceBTransitions.single().busy)
                    assertNull(traceBTransitions.single().cards)
                    assertTrue(traceBTransitions.single().readFailed)
                } finally {
                    traceBCollector?.cancel()
                    heldDeckB.cancel()
                    heldSummary403.cancel()
                    heldFeedback.cancel()
                }
            }
        }
    }

    @Test
    fun authorizationLossCancelsInFlightMarkReadRetriesAndBlocksLateReloads() =
        check { service, model ->
            service.unreadRead = { 2L }
            service.cardsRead = { cards(suggestion("live")) }
            model.foreground(true)
            model.visible(true)
            runCurrent()

            // Case 1: 403 eviction cancels an in-flight markRead 503 retry backoff.
            service.markAttempts = 0
            service.mark = { throw ApiFailure.Http(503, null, null, null) }
            model.shown("live")
            runCurrent()
            assertEquals(1, service.markAttempts)
            service.cardsRead = { throw ApiFailure.Http(403, null, null, null) }
            model.load()
            runCurrent()
            assertNull(model.state.value.cards)
            assertTrue(model.state.value.readFailed)
            assertEquals(0L, model.state.value.unreadCount)
            step(10_000)
            assertEquals(1, service.markAttempts)

            // Case 2: late NonCancellable markRead 404 after 403 eviction cannot trigger load().
            service.unreadRead = { 2L }
            service.cardsRead = { cards(suggestion("live")) }
            model.foreground(false)
            model.foreground(true)
            runCurrent()
            val heldMark404 = CompletableDeferred<Unit>()
            service.mark = { withContext(NonCancellable) { heldMark404.await() } }
            try {
                model.shown("live")
                runCurrent()
                service.cardsRead = { throw ApiFailure.Http(403, null, null, null) }
                model.load()
                runCurrent()
                service.cardAttempts = 0
                service.cardsRead = { cards(suggestion("resurrected")) }
                val _ = heldMark404.completeExceptionally(ApiFailure.Http(404, null, null, null))
                runCurrent()
                assertEquals(0, service.cardAttempts)
                assertNull(model.state.value.cards)
                assertTrue(model.state.value.readFailed)
            } finally {
                heldMark404.cancel()
            }

            // Case 3: late NonCancellable markRead 200 cannot resurrect unreadCount, and a queued
            // checkSource registered before 403 eviction is cancelled before issuing source().
            service.unreadRead = { 2L }
            service.cardsRead = { cards(suggestion("live")) }
            model.foreground(false)
            model.foreground(true)
            runCurrent()
            val heldMark200 = CompletableDeferred<Unit>()
            val heldDeck = CompletableDeferred<ForYouCards>()
            service.mark = { withContext(NonCancellable) { heldMark200.await() } }
            service.cardsRead = { heldDeck.await() }
            try {
                model.shown("live")
                model.load()
                runCurrent()
                val _ = heldDeck.completeExceptionally(ApiFailure.Http(403, null, null, null))
                model.checkSource("option-a")
                runCurrent()
                assertNull(service.sourceAttempts["option-a"])
                assertNull(model.state.value.cards)
                assertTrue(model.state.value.readFailed)

                service.unreadAttempts = 0
                service.unreadRead = { 7L }
                val _ = heldMark200.complete(Unit)
                runCurrent()
                assertEquals(0, service.unreadAttempts)
                assertEquals(0L, model.state.value.unreadCount)
                assertNull(model.state.value.cards)
                assertTrue(model.state.value.readFailed)
            } finally {
                heldMark200.cancel()
                heldDeck.cancel()
            }
        }

    @Test
    fun workspaceSessionFailureInActionMarkReadAndCheckSourceEvictsBeforeCallback() {
        for (immediate in listOf(false, true)) {
            val failures = mutableListOf<Exception>()
            var stateAtSessionFailure: ForYouState? = null
            var modelRef: ForYouModel? = null
            check(
                sessionFailure = { error ->
                    stateAtSessionFailure = modelRef?.state?.value
                    failures += error
                },
                immediate = immediate,
            ) { service, model ->
                modelRef = model

                // Case 1: act() 401 evicts cards/titles/busy, cancels sibling summary, suppresses
                // deckDirty restart, and skips failure notice before invoking sessionFailure.
                service.unreadRead = { 3L }
                service.cardsRead = { cards(suggestion("live"), suggestion("other")) }
                service.sourceRead = { id -> ChatThreadMetadata(id, "Title for $id") }
                model.foreground(true)
                model.visible(true)
                runCurrent()
                model.checkSource("option-a")
                runCurrent()
                assertEquals("Title for option-a", model.state.value.sourceTitles["option-a"])

                val heldDeck1 = CompletableDeferred<ForYouCards>()
                val heldSummary1 = CompletableDeferred<Long>()
                service.cardsRead = { heldDeck1.await() }
                service.unreadRead = { heldSummary1.await() }
                service.feedbackWrite = { throw ApiFailure.Http(401, null, null, null) }
                try {
                    model.load()
                    runCurrent()
                    model.shown("live")
                    runCurrent()
                    service.cardAttempts = 0
                    model.act(
                        "live",
                        ForYouAction.Respond(ForYouFeedbackRequestKind.LATER, inPanel = false),
                    )
                    runCurrent()

                    assertEquals(1, failures.size)
                    val observedAct = checkNotNull(stateAtSessionFailure)
                    assertNull(observedAct.cards)
                    assertTrue(observedAct.readFailed)
                    assertEquals(0L, observedAct.unreadCount)
                    assertFalse(observedAct.busy)
                    assertTrue(observedAct.sourceTitles.isEmpty())
                    assertNull(observedAct.notice)
                    assertEquals(0, service.cardAttempts)
                    assertNull(model.state.value.notice)

                    val _ = heldSummary1.complete(9L)
                    runCurrent()
                    assertEquals(0L, model.state.value.unreadCount)
                    assertNull(model.state.value.cards)
                } finally {
                    heldDeck1.cancel()
                    heldSummary1.cancel()
                }

                // Case 2: shown() UpdateRequired evicts warm state and cancels sibling deck read.
                stateAtSessionFailure = null
                service.unreadRead = { 2L }
                service.cardsRead = { cards(suggestion("live")) }
                service.sourceRead = { id -> ChatThreadMetadata(id, "Title for $id") }
                service.mark = {}
                model.foreground(false)
                model.foreground(true)
                runCurrent()
                model.checkSource("option-a")
                runCurrent()

                val heldDeck2 = CompletableDeferred<ForYouCards>()
                service.cardsRead = { heldDeck2.await() }
                service.mark = { throw ApiFailure.UpdateRequired(RequiredUpdate("2.0.0")) }
                try {
                    model.load()
                    runCurrent()
                    model.shown("live")
                    runCurrent()

                    assertEquals(2, failures.size)
                    val observedShown = checkNotNull(stateAtSessionFailure)
                    assertNull(observedShown.cards)
                    assertTrue(observedShown.readFailed)
                    assertEquals(0L, observedShown.unreadCount)
                    assertTrue(observedShown.sourceTitles.isEmpty())

                    val _ = heldDeck2.complete(cards(suggestion("stale")))
                    runCurrent()
                    assertNull(model.state.value.cards)
                } finally {
                    heldDeck2.cancel()
                }

                // Case 3: checkSource() keeps per-chat 403 local to unavailableSources, while
                // Unauthenticated evicts warm state and cancels sibling deck read before callback.
                stateAtSessionFailure = null
                service.unreadRead = { 2L }
                service.cardsRead = { cards(suggestion("live")) }
                service.sourceRead = { id ->
                    if (id == "option-b") throw ApiFailure.Http(403, null, null, null)
                    else throw ApiFailure.Unauthenticated()
                }
                model.foreground(false)
                model.foreground(true)
                runCurrent()

                model.checkSource("option-b")
                runCurrent()
                assertEquals(2, failures.size)
                assertEquals(listOf("live"), model.state.value.cards?.map { it.id })
                assertTrue("option-b" in model.state.value.unavailableSources)

                val heldDeck3 = CompletableDeferred<ForYouCards>()
                service.cardsRead = { heldDeck3.await() }
                try {
                    model.load()
                    runCurrent()
                    model.checkSource("option-a")
                    runCurrent()

                    assertEquals(3, failures.size)
                    val observedSource = checkNotNull(stateAtSessionFailure)
                    assertNull(observedSource.cards)
                    assertTrue(observedSource.readFailed)
                    assertEquals(0L, observedSource.unreadCount)
                    assertTrue(observedSource.unavailableSources.isEmpty())

                    val _ = heldDeck3.complete(cards(suggestion("stale")))
                    runCurrent()
                    assertNull(model.state.value.cards)
                } finally {
                    heldDeck3.cancel()
                }
            }
        }
    }
}

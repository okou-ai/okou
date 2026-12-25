package ai.okou.android.foryou

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.ApiFailure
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
class ForYouSingleShotReadRetryTest : AppFilesFixture() {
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
                if (id == "gone-draft-a") throw httpError(403)
                ChatThreadMetadata(id, "Title for $id")
            }
            seedDeck(service, model)
            (live + gone).forEach(model::checkSource)
            runCurrent()
            assertEquals(live + "gone-option-a", model.state.value.sourceTitles.keys)
            assertEquals(setOf("gone-draft-a"), model.state.value.unavailableSources)
            service.cardsRead = { cards(suggestion("live")) }
            load(model)
            assertEquals(live, model.state.value.sourceTitles.keys)
            assertTrue(model.state.value.unavailableSources.isEmpty())
            service.cardsRead = { throw httpError(403) }
            load(model)
            assertTrue(model.state.value.sourceTitles.isEmpty())
            service.cardsRead = { cards(suggestion("live")) }
            load(model)
            checkSource(model, "option-a")
            assertEquals(2, service.sourceAttempts["option-a"])
        }

    @Test
    fun destinationDenialKeepsTheRefreshedCardsAndUnreadCount() = check { service, model ->
        service.sourceRead = { id ->
            if (id == "new-custom") throw httpError(403)
            ChatThreadMetadata(id, "Title for $id")
        }
        seedDeck(service, model, "live", "old", unread = 2L)
        runStep { model.act("live", Action.OpenDirection) }
        val previous = checkNotNull(model.state.value.direction)
        service.cardsRead = { cards(suggestion("live", "new-"), suggestion("other")) }
        load(model)

        val state = model.state.value
        assertEquals(listOf("live", "other"), state.cards?.map { it.id })
        assertEquals(2L, state.unreadCount)
        assertEquals(setOf("new-custom"), state.unavailableSources)
        assertNull(state.sourceTitles["new-custom"])
        assertFalse(state.readFailed)
        assertNull(state.refreshFailure)
        assertNotNull(state.notice)
        val current = checkNotNull(state.direction)
        assertFalse(current.verified)
        assertEquals("new-custom", current.chat?.id)
        assertNull(current.chat?.title)
        for (editor in listOf(previous, current)) {
            model.act("live", Action.SendDirection(editor) { _, _ -> error("Unexpected send") })
            assertFalse(model.state.value.busy)
        }
    }

    @Test
    fun onlyTheChangedDestinationRetriesAndARefreshCanVerifyItAgain() = check { service, model ->
        service.sourceRead = { id ->
            if (id == "new-custom") throw httpError(503)
            ChatThreadMetadata(id, "Original chat")
        }
        seedDeck(service, model, "live")
        runStep { model.act("live", Action.OpenDirection) }
        service.cardsRead = { cards(suggestion("live", "new-")) }
        load(model)
        assertEquals("new-custom", model.state.value.unverifiedChatId)
        advanceAndRun(6_000)
        assertEquals(2, service.cardAttempts)
        assertEquals(3, service.sourceAttempts["new-custom"])
        assertNull(model.state.value.refreshFailure)
        assertNotNull(model.state.value.notice)
        assertEquals("new-custom", model.state.value.unverifiedChatId)

        service.sourceRead = { id -> ChatThreadMetadata(id, "Updated chat") }
        load(model)
        assertNull(model.state.value.unverifiedChatId)
        assertEquals("Updated chat", model.state.value.direction?.chat?.title)
        assertEquals(4, service.sourceAttempts["new-custom"])
        checkSource(model, "new-custom")
        assertEquals(4, service.sourceAttempts["new-custom"])
    }

    @Test
    fun preSubmitDenialMarksTargetUnverifiedAndRecoversOnRefreshWithoutDuplicateSend() =
        check { service, model ->
            val chatId = "chat-a"
            val submissions = mutableListOf<Pair<String, String?>>()
            service.cardsRead = { cards(sharedChatSuggestion("live", chatId), suggestion("other")) }
            service.sourceRead = { id -> ChatThreadMetadata(id, "Alpha") }
            seedDeck(service, model, unread = 2L)
            runStep { model.act("live", Action.OpenDirection) }
            val verifiedBeforeDenial = checkNotNull(model.state.value.direction)
            assertTrue(verifiedBeforeDenial.verified)
            assertEquals(ChatThreadMetadata(chatId, "Alpha"), verifiedBeforeDenial.chat)
            assertEquals("Alpha", model.state.value.sourceTitles[chatId])
            assertEquals(1, service.sourceAttempts[chatId])

            service.sourceRead = { throw httpError(403) }
            runStep {
                model.act(
                    "live",
                    Action.SendDirection(verifiedBeforeDenial) { card, threadId ->
                        submissions += card.id to threadId
                    },
                )
            }

            val denied = model.state.value
            assertTrue(submissions.isEmpty())
            assertEquals(2, service.sourceAttempts[chatId])
            assertEquals(listOf("live", "other"), denied.cards?.map { it.id })
            assertEquals(2L, denied.unreadCount)
            assertEquals(setOf(chatId), denied.unavailableSources)
            assertNull(denied.sourceTitles[chatId])
            assertFalse(denied.readFailed)
            assertNull(denied.refreshFailure)
            assertEquals(R.string.for_you_chat_failed, denied.notice?.value?.message)
            val unverified = checkNotNull(denied.direction)
            assertFalse(unverified.verified)
            assertEquals(chatId, unverified.chat?.id)
            assertNull(unverified.chat?.title)
            assertEquals(chatId, denied.unverifiedChatId)
            for (editor in listOf(verifiedBeforeDenial, unverified)) {
                runStep {
                    model.act(
                        "live",
                        Action.SendDirection(editor) { card, threadId ->
                            submissions += card.id to threadId
                        },
                    )
                }
                assertFalse(model.state.value.busy)
            }
            assertTrue(submissions.isEmpty())

            service.sourceRead = { id -> ChatThreadMetadata(id, "Renamed") }
            load(model)
            val recovered = model.state.value
            assertEquals(3, service.sourceAttempts[chatId])
            assertTrue(recovered.unavailableSources.isEmpty())
            assertEquals("Renamed", recovered.sourceTitles[chatId])
            assertNull(recovered.unverifiedChatId)
            val current = checkNotNull(recovered.direction)
            assertTrue(current.verified)
            assertEquals(ChatThreadMetadata(chatId, "Renamed"), current.chat)
            for (editor in listOf(verifiedBeforeDenial, unverified)) {
                runStep {
                    model.act(
                        "live",
                        Action.SendDirection(editor) { card, threadId ->
                            submissions += card.id to threadId
                        },
                    )
                }
                assertFalse(model.state.value.busy)
            }
            assertTrue(submissions.isEmpty())

            val releaseSubmit = CompletableDeferred<Unit>()
            cancelAll(releaseSubmit) {
                val send =
                    Action.SendDirection(current) { card, threadId ->
                        submissions += card.id to threadId
                        service.cardsRead = { cards(suggestion("other")) }
                        releaseSubmit.await()
                    }
                runStep { model.act("live", send) }
                assertTrue(model.state.value.busy)
                runStep { model.act("live", send) }
                resolve(releaseSubmit, Unit)
                runStep { model.act("live", send) }
            }
            assertEquals(listOf("live" to chatId), submissions)
            assertEquals(4, service.sourceAttempts[chatId])
            assertEquals(listOf("other"), model.state.value.cards?.map { it.id })
        }

    @Test
    fun coalescedRefreshDuringPostDenialReloadRetryRechecksDeniedTarget() =
        check { service, model ->
            val chatId = "chat-a"
            val submissions = mutableListOf<Pair<String, String?>>()
            service.cardsRead = { cards(sharedChatSuggestion("live", chatId), suggestion("other")) }
            service.sourceRead = { id -> ChatThreadMetadata(id, "Alpha") }
            seedDeck(service, model, unread = 2L)
            runStep { model.act("live", Action.OpenDirection) }
            val verifiedBeforeDenial = checkNotNull(model.state.value.direction)

            // A transient retry of the automatic post-denial reload without a new refresh still
            // skips the immediate duplicate 403 lookup.
            service.sourceRead = { throw httpError(403) }
            service.cardAttempts = 0
            service.cardsRead = {
                if (service.cardAttempts == 1) throw httpError(503)
                cards(sharedChatSuggestion("live", chatId), suggestion("other"))
            }
            runStep {
                model.act(
                    "live",
                    Action.SendDirection(verifiedBeforeDenial) { card, threadId ->
                        submissions += card.id to threadId
                    },
                )
            }
            assertTrue(submissions.isEmpty())
            assertEquals(1, service.cardAttempts)
            assertEquals(2, service.sourceAttempts[chatId])
            advanceAndRun(6_000)
            assertEquals(2, service.cardAttempts)
            assertEquals(2, service.sourceAttempts[chatId])
            assertEquals(chatId, model.state.value.unverifiedChatId)

            // Restore access and verify that an explicit refresh coalesced while the next
            // post-denial reload is retrying rechecks the denied destination once the retry
            // completes.
            service.sourceRead = { id -> ChatThreadMetadata(id, "Alpha") }
            load(model)
            val verifiedAgain = checkNotNull(model.state.value.direction)
            assertTrue(verifiedAgain.verified)
            assertEquals(3, service.sourceAttempts[chatId])

            service.sourceRead = { throw httpError(403) }
            service.cardAttempts = 0
            service.cardsRead = {
                if (service.cardAttempts == 1) throw httpError(503)
                cards(sharedChatSuggestion("live", chatId), suggestion("other"))
            }
            runStep {
                model.act(
                    "live",
                    Action.SendDirection(verifiedAgain) { card, threadId ->
                        submissions += card.id to threadId
                    },
                )
            }
            assertEquals(1, service.cardAttempts)
            assertEquals(4, service.sourceAttempts[chatId])
            assertEquals(chatId, model.state.value.unverifiedChatId)

            service.sourceRead = { id -> ChatThreadMetadata(id, "Restored After Retry") }
            model.load()
            advanceAndRun(6_000)
            val recovered = model.state.value
            assertEquals(2, service.cardAttempts)
            assertEquals(5, service.sourceAttempts[chatId])
            assertTrue(recovered.unavailableSources.isEmpty())
            assertEquals("Restored After Retry", recovered.sourceTitles[chatId])
            assertNull(recovered.unverifiedChatId)
            val current = checkNotNull(recovered.direction)
            assertTrue(current.verified)
            assertEquals(ChatThreadMetadata(chatId, "Restored After Retry"), current.chat)
            assertTrue(submissions.isEmpty())
        }

    @Test
    fun reconcilesVerifiedRenameReopenDeletionAndKeepsSubmittedTargetFrozen() {
        val sentInputs = mutableListOf<SendRequestVariant1>()
        val releaseSend = CompletableDeferred<AcceptedInput>()
        checkWithComposer(
            onSend = { request ->
                sentInputs += request
                releaseSend.await()
            },
        ) { service, model, composer ->
            val chatId = "chat-a"
            service.cardsRead = { cards(sharedChatSuggestion("live", chatId), suggestion("other")) }
            service.sourceRead = { id -> ChatThreadMetadata(id, "Alpha") }
            seedDeck(service, model)

            // Returning to For You with a renamed chat updates both sourceTitles and direction.
            runStep { model.act("live", Action.OpenDirection) }
            assertEquals(ChatThreadMetadata(chatId, "Alpha"), model.state.value.direction?.chat)
            service.sourceRead = { id -> ChatThreadMetadata(id, "Renamed") }
            model.visible(false)
            runStep { model.visible(true) }
            checkSource(model, chatId)
            assertEquals("Renamed", model.state.value.sourceTitles[chatId])
            assertEquals(ChatThreadMetadata(chatId, "Renamed"), model.state.value.direction?.chat)
            assertTrue(checkNotNull(model.state.value.direction).verified)

            // Reopening the editor after a 403 denial rechecks and restores availability + title.
            service.sourceRead = { throw httpError(403) }
            val renamedDirection = checkNotNull(model.state.value.direction)
            runStep {
                model.act(
                    "live",
                    Action.SendDirection(renamedDirection) { _, _ -> error("Unexpected send") },
                )
            }
            assertEquals(setOf(chatId), model.state.value.unavailableSources)
            assertFalse(checkNotNull(model.state.value.direction).verified)
            model.closeDirection("live")
            runStep { model.act("live", Action.OpenDirection) }
            assertNull(model.state.value.direction)
            assertEquals(R.string.for_you_chat_failed, model.state.value.notice?.value?.message)

            service.sourceRead = { id -> ChatThreadMetadata(id, "Restored") }
            runStep { model.act("live", Action.OpenDirection) }
            assertTrue(model.state.value.unavailableSources.isEmpty())
            assertEquals("Restored", model.state.value.sourceTitles[chatId])
            assertEquals(ChatThreadMetadata(chatId, "Restored"), model.state.value.direction?.chat)
            assertTrue(checkNotNull(model.state.value.direction).verified)

            // Only confirmed 404 deletion redirects an unsubmitted direction to a new chat.
            service.sourceRead = { null }
            model.visible(false)
            runStep { model.visible(true) }
            assertEquals(setOf(chatId), model.state.value.unavailableSources)
            assertNull(model.state.value.sourceTitles[chatId])
            val redirected = checkNotNull(model.state.value.direction)
            assertNull(redirected.chat)
            assertTrue(redirected.verified)
            val deletedAttempts = service.sourceAttempts[chatId]
            val redirectedTargets = mutableListOf<String?>()
            runStep {
                model.act(
                    "live",
                    Action.SendDirection(redirected) { _, threadId ->
                        redirectedTargets += threadId
                        service.cardsRead = { cards(sharedChatSuggestion("submitted", chatId)) }
                    },
                )
            }
            assertEquals(listOf<String?>(null), redirectedTargets)
            assertEquals(deletedAttempts, service.sourceAttempts[chatId])

            // Submitted directions keep their original target across rename, 403, and 404.
            service.sourceRead = { id -> ChatThreadMetadata(id, "Original") }
            runStep { model.act("submitted", Action.OpenDirection) }
            val submittedTarget = ComposerTarget(threadId = chatId, suggestionId = "submitted")
            runStep { composer.edit(submittedTarget, "Keep original destination") }
            val originalDirection = checkNotNull(model.state.value.direction)
            assertEquals(ChatThreadMetadata(chatId, "Original"), originalDirection.chat)

            cancelAll(releaseSend) {
                runStep {
                    model.act(
                        "submitted",
                        Action.SendDirection(originalDirection, composer.directionSubmission(null)),
                    )
                }
                assertTrue(model.state.value.busy)
                assertEquals(listOf(chatId), sentInputs.map { it.threadId })

                service.sourceRead = { id -> ChatThreadMetadata(id, "Renamed After Submit") }
                model.visible(false)
                runStep { model.visible(true) }
                checkSource(model, chatId)
                assertEquals("Renamed After Submit", model.state.value.sourceTitles[chatId])
                assertEquals(
                    ChatThreadMetadata(chatId, "Original"),
                    model.state.value.direction?.chat,
                )
                assertTrue(checkNotNull(model.state.value.direction).verified)

                service.sourceRead = { throw httpError(403) }
                model.visible(false)
                runStep { model.visible(true) }
                checkSource(model, chatId)
                assertEquals(setOf(chatId), model.state.value.unavailableSources)
                assertEquals(
                    ChatThreadMetadata(chatId, "Original"),
                    model.state.value.direction?.chat,
                )
                assertTrue(checkNotNull(model.state.value.direction).verified)

                service.sourceRead = { null }
                checkSource(model, chatId)
                assertEquals(
                    ChatThreadMetadata(chatId, "Original"),
                    model.state.value.direction?.chat,
                )
                assertTrue(checkNotNull(model.state.value.direction).verified)

                service.cardsRead = { cards() }
                resolve(releaseSend, AcceptedInput(chatId))
            }
            assertEquals(listOf(chatId), sentInputs.map { it.threadId })
            assertTrue(model.state.value.cards.orEmpty().isEmpty())
        }
    }

    @Test
    fun removedCardDoesNotKeepLateReadOrPreviousFeedbackAttempt() = check { service, model ->
        val readResponse = CompletableDeferred<Unit>()
        val feedback = mutableListOf<String>()
        var reads = 0
        service.mark = { if (++reads == 1) readResponse.await() }
        service.feedbackWrite = {
            feedback += it.id
            throw httpError(500)
        }
        seedDeck(service, model, "live")
        shown(model, "live")
        runStep { model.respondLater("live", "first") }
        assertEquals(listOf("first"), feedback)
        service.cardsRead = { cards() }
        load(model)
        resolve(readResponse, Unit)
        service.cardsRead = { cards(suggestion("live")) }
        load(model)
        model.shown("live")
        runStep { model.respondLater("live", "second") }
        assertEquals(2, reads)
        assertEquals(listOf("first", "second"), feedback)
    }

    private fun ForYouModel.respondLater(cardId: String, id: String? = null) {
        showFeedback(cardId, true)
        val kind = ForYouFeedbackRequestKind.LATER
        act(cardId, if (id == null) Action.Respond(kind) else Action.Respond(kind, id))
    }

    private fun TestScope.load(model: ForYouModel) = runStep { model.load() }

    private fun TestScope.shown(model: ForYouModel, id: String) = runStep { model.shown(id) }

    private fun TestScope.checkSource(model: ForYouModel, id: String) = runStep {
        model.checkSource(id)
    }

    private fun <T> TestScope.resolve(deferred: CompletableDeferred<T>, value: T) {
        val _ = deferred.complete(value)
        runCurrent()
    }

    private fun TestScope.fail(deferred: CompletableDeferred<*>, error: Throwable) {
        val _ = deferred.completeExceptionally(error)
        runCurrent()
    }

    private fun assertEvicted(state: ForYouState) {
        assertNull(state.cards)
        assertTrue(state.readFailed)
        assertEquals(0L, state.unreadCount)
        assertFalse(state.busy)
        assertNull(state.refreshFailure)
        assertNull(state.notice)
        assertNull(state.initialReadStartedAt)
        assertTrue(state.sourceTitles.isEmpty())
        assertTrue(state.unavailableSources.isEmpty())
    }

    private fun TestScope.seedDeck(
        service: Service,
        model: ForYouModel,
        vararg ids: String,
        unread: Long? = null,
        reopen: Boolean = false,
    ) {
        if (unread != null) service.unreadRead = { unread }
        if (ids.isNotEmpty()) service.cardsRead = { cards(*ids.map(::suggestion).toTypedArray()) }
        if (reopen) {
            model.foreground(false)
            model.foreground(true)
        } else {
            model.foreground(true)
            model.visible(true)
        }
        runCurrent()
    }

    private inline fun cancelAll(vararg jobs: Job, block: () -> Unit) {
        try {
            block()
        } finally {
            jobs.forEach(Job::cancel)
        }
    }

    private inline fun TestScope.withHeldDeck(
        service: Service,
        model: ForYouModel,
        resetAttempts: Boolean = false,
        startLoad: Boolean = true,
        block: (CompletableDeferred<ForYouCards>) -> Unit,
    ) {
        val held = CompletableDeferred<ForYouCards>()
        if (resetAttempts) service.cardAttempts = 0
        service.cardsRead = { held.await() }
        cancelAll(held) {
            if (startLoad) runStep { model.load() }
            block(held)
        }
    }

    private inline fun TestScope.recordTransitions(
        model: ForYouModel,
        block: () -> Unit,
    ): List<ForYouState> {
        val states = mutableListOf<ForYouState>()
        val collector =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                model.state.collect(states::add)
            }
        return try {
            runCurrent()
            block()
            states.drop(1)
        } finally {
            collector.cancel()
        }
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

    private fun sourceSuggestion(
        id: String = "live",
        firstOptionThread: String?,
        secondOptionThread: String? = null,
        secondDraftSource: String? = null,
        customThread: String? = null,
        customDraftSource: String? = null,
    ): String {
        val emptyDraft = """{"draftUserMessage":{"version":1,"parts":[]},"draftAttachments":null}"""
        val firstOption =
            """{"id":"a","label":"A","description":"Continue","threadId":${nullableJson(firstOptionThread)},"draft":$emptyDraft}"""
        val secondDraft = secondDraftSource?.let(::draftJson) ?: emptyDraft
        val secondOption =
            """{"id":"b","label":"B","description":"Continue","threadId":${nullableJson(secondOptionThread)},"draft":$secondDraft}"""
        val customDraft = customDraftSource?.let(::draftJson) ?: emptyDraft
        val customOption = """{"threadId":${nullableJson(customThread)},"draft":$customDraft}"""
        return suggestion(
            id = id,
            optionsJson = "$firstOption,$secondOption",
            customOptionJson = customOption,
        )
    }

    private fun nullableJson(value: String?) = if (value == null) "null" else "\"$value\""

    private fun sharedChatSuggestion(id: String, chatId: String): String =
        suggestion(
            id = id,
            optionsJson =
                """{"id":"a","label":"A","description":"Continue","threadId":"$chatId","draft":${draftJson(chatId)}}""",
            customOptionJson =
                """{"threadId":"$chatId","draft":{"draftUserMessage":{"version":1,"parts":[{"type":"feedback","quote":"Setup","note":[]}]},"draftAttachments":null}}""",
            extraFields = """"customContextVersion":"${"a".repeat(64)}",""",
        )

    private fun check(
        authorized: () -> Boolean = { true },
        sessionFailure: (Exception, ForYouState) -> Unit = { _, _ -> },
        immediate: Boolean = false,
        wrapResponses: (ForYouResponses) -> ForYouResponses = { it },
        block: suspend TestScope.(Service, ForYouModel) -> Unit,
    ) =
        checkWithComposer(
            authorized,
            sessionFailure,
            immediate,
            wrapResponses = wrapResponses,
        ) { service, model, _ ->
            block(service, model)
        }

    private fun checkWithComposer(
        authorized: () -> Boolean = { true },
        sessionFailure: (Exception, ForYouState) -> Unit = { _, _ -> },
        immediate: Boolean = false,
        onSend: suspend (SendRequestVariant1) -> AcceptedInput = {
            error("No command backend in this fixture")
        },
        wrapResponses: (ForYouResponses) -> ForYouResponses = { it },
        block: suspend TestScope.(Service, ForYouModel, ChatComposerModel) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(if (immediate) UnconfinedTestDispatcher(testScheduler) else dispatcher)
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

                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (since != null) return ChatEvents(emptyList(), false)
                    val project =
                        chatEventWire(
                            id = "77777777-7777-4777-8777-777777777777",
                            seq = 23,
                            thread = CHAT_IN_PROJECT,
                            title = "Project chat",
                        )
                    return json.decodeFromString(
                        """{"events":[${chatEventWire()},$project],"hasMore":false}""",
                    )
                }

                override suspend fun indicators(): Indicators = Indicators(emptyMap(), emptyMap())
            }
        val composerService =
            object : ChatComposerService by TestChatComposerService(onSend) {
                override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) =
                    Unit
            }
        try {
            val lease = store.openChatCache(cache, identity)
            val chats =
                listOnlyModel(chatService, lease, identity, dispatcher, chatService::threadDetail)
                    .also { store.put("chats", it) }
            val composer =
                ChatComposerModel(
                        composerService,
                        journal,
                        identity,
                        { true },
                        {},
                        {},
                        sendActions = chats.composerSendActions(),
                    )
                    .also { store.put("composer", it) }
            lateinit var model: ForYouModel
            model =
                ForYouModel(
                        service,
                        CompletableDeferred(
                            wrapResponses(WorkspaceForYouResponses(chats, composer)),
                        ),
                        authorized,
                        { error -> sessionFailure(error, model.state.value) },
                    )
                    .also { store.put("for-you", it) }
            block(service, model, composer)
        } finally {
            try {
                runStep { store.clear() }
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
                    CHAT_IN_PROJECT -> throw httpError(503)
                    CHAT_PERSONAL ->
                        if (service.sourceAttempts[id] == 1) throw httpError(503)
                        else ChatThreadMetadata(id, "Design review")
                    else -> null
                }
            }
            seedDeck(service, model)
            // Passive checkSource retires when leaving For You during its retry wait.
            checkSource(model, CHAT_IN_PROJECT)
            assertEquals(1, service.sourceAttempts[CHAT_IN_PROJECT])
            model.visible(false)
            advanceAndRun(5_000)
            assertEquals(1, service.sourceAttempts[CHAT_IN_PROJECT])
            // Active Choose action keeps retrying source(id) even if For You hides mid-retry.
            runStep { model.visible(true) }
            val suggestion = model.state.value.current as ForYouCard.Suggestion
            model.act(suggestion.id, Action.Choose(suggestion.content.options.single()))
            runCurrent()
            assertEquals(1, service.sourceAttempts[CHAT_PERSONAL])
            model.visible(false)
            advanceAndRun(3_000)
            assertEquals(2, service.sourceAttempts[CHAT_PERSONAL])
            assertEquals(listOf(FIRST_SUGGESTION to "continue"), service.consumedOptions)
            assertTrue(model.state.value.cards.orEmpty().isEmpty())
        }

    @Test
    fun authorizationLossClearsUnreadAndDirtyLoopsAndUnifiesColdAndWarm403() {
        val sessionFailures = mutableListOf<Exception>()
        check(sessionFailure = { error, _ -> sessionFailures += error }) { service, model ->
            service.cardsRead = { throw httpError(403) }
            seedDeck(service, model, unread = 3L)
            assertEvicted(model.state.value)
            seedDeck(service, model, "live", "other", reopen = true)
            assertEquals(3L, model.state.value.unreadCount)
            assertEquals(2, model.state.value.cards?.size)
            assertFalse(model.state.value.readFailed)
            withHeldDeck(service, model, resetAttempts = true) { heldDeck ->
                model.load()
                fail(heldDeck, httpError(403))
                assertEquals(1, service.cardAttempts)
                assertEvicted(model.state.value)
                assertTrue(sessionFailures.isEmpty())
            }
            seedDeck(service, model, "live", "other", unread = 4L, reopen = true)
            assertEquals(4L, model.state.value.unreadCount)
            val heldSummary = CompletableDeferred<Long>()
            service.unreadAttempts = 0
            service.unreadRead = { heldSummary.await() }
            cancelAll(heldSummary) {
                shown(model, "live")
                shown(model, "live")
                fail(heldSummary, httpError(403))
                assertEquals(1, service.unreadAttempts)
                assertEquals(0L, model.state.value.unreadCount)
            }
            seedDeck(service, model, unread = 2L, reopen = true)
            assertEquals(2L, model.state.value.unreadCount)
            withHeldDeck(service, model, resetAttempts = true) { heldSession ->
                model.load()
                fail(heldSession, ApiFailure.UpdateRequired(RequiredUpdate("2.0.0")))
                assertEquals(1, service.cardAttempts)
                assertEquals(1, sessionFailures.size)
                assertEvicted(model.state.value)
            }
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
            seedDeck(service, model)
            val startedAt = checkNotNull(model.state.value.initialReadStartedAt)
            model.load()
            fail(firstCold, httpError(400))
            assertEquals(2, service.cardAttempts)
            assertFalse(model.state.value.readFailed)
            assertNull(model.state.value.cards)
            assertSame(startedAt, model.state.value.initialReadStartedAt)
            resolve(secondCold, cards(suggestion("live")))
            assertEquals(listOf("live"), model.state.value.cards?.map { it.id })
            assertFalse(model.state.value.readFailed)
            assertNull(model.state.value.initialReadStartedAt)
            val firstWarm = CompletableDeferred<ForYouCards>()
            val secondWarm = CompletableDeferred<ForYouCards>()
            service.cardAttempts = 0
            service.cardsRead = {
                if (service.cardAttempts == 1) firstWarm.await() else secondWarm.await()
            }
            load(model)
            model.load()
            fail(firstWarm, httpError(400))
            assertEquals(2, service.cardAttempts)
            assertNull(model.state.value.refreshFailure)
            assertEquals(listOf("live"), model.state.value.cards?.map { it.id })
            resolve(secondWarm, cards(suggestion("next")))
            assertEquals(listOf("next"), model.state.value.cards?.map { it.id })
            assertNull(model.state.value.refreshFailure)
            service.cardsRead = { throw httpError(400) }
            load(model)
            assertNotNull(model.state.value.refreshFailure)
        }

    @Test
    fun deck403WhileHiddenEvictsWarmCardsAndCancelsPassiveSourceChecks() = check { service, model ->
        val heldSource = CompletableDeferred<ChatThreadMetadata?>()
        service.sourceRead = { heldSource.await() }
        seedDeck(service, model, "live", unread = 2L)
        checkSource(model, "option-a")
        cancelAll(heldSource) {
            withHeldDeck(service, model) { heldDeck ->
                model.visible(false)
                fail(heldDeck, httpError(403))
                assertEvicted(model.state.value)
                resolve(heldSource, ChatThreadMetadata("option-a", "Stale title"))
                assertTrue(model.state.value.sourceTitles.isEmpty())
            }
        }
    }

    @Test
    fun authorizationLossCancelsSiblingReadsAndEvictsBeforeSessionFailureCallback() {
        var stateAtSessionFailure: ForYouState? = null
        check(sessionFailure = { _, state -> stateAtSessionFailure = state }) { service, model ->
            seedDeck(service, model, "live", "other", unread = 3L)
            assertEquals(3L, model.state.value.unreadCount)
            assertEquals(2, model.state.value.cards?.size)
            // readDeck 403 cancels an in-flight summary so a late unread response cannot resurrect
            // badge.
            val heldSummary = CompletableDeferred<Long>()
            service.unreadRead = { heldSummary.await() }
            cancelAll(heldSummary) {
                shown(model, "live")
                service.cardsRead = { throw httpError(403) }
                load(model)
                assertEvicted(model.state.value)
                resolve(heldSummary, 9L)
                assertEquals(0L, model.state.value.unreadCount)
            }
            // refreshSummary 403 evicts warm cards and cancels an in-flight deck without Snackbar.
            seedDeck(service, model, "other", unread = 2L, reopen = true)
            withHeldDeck(service, model) { heldDeck ->
                service.unreadRead = { throw httpError(403) }
                shown(model, "other")
                assertEvicted(model.state.value)
                resolve(heldDeck, cards(suggestion("stale")))
                assertNull(model.state.value.cards)
            }
            // Session failure callback observes already-evicted state (cards == null, unreadCount
            // == 0).
            seedDeck(service, model, "live", unread = 5L, reopen = true)
            service.cardsRead = { throw httpError(401) }
            load(model)
            assertEvicted(checkNotNull(stateAtSessionFailure))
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
            cancelAll(staleDeck, staleSummary) {
                seedDeck(service, model)
                assertEquals(1, service.cardAttempts)
                assertEquals(1, service.unreadAttempts)
                // Cancel first deck & summary via foreground(false), then start replacement reads.
                seedDeck(service, model, reopen = true)
                assertEquals(2, service.cardAttempts)
                assertEquals(2, service.unreadAttempts)
                // Late 403 failures from the cancelled deck and summary must be ignored.
                val _ = staleDeck.completeExceptionally(httpError(403))
                fail(staleSummary, httpError(403))
                assertFalse(model.state.value.readFailed)
                val _ = liveSummary.complete(4L)
                resolve(liveDeck, cards(suggestion("live")))
                assertEquals(4L, model.state.value.unreadCount)
                assertEquals(listOf("live"), model.state.value.cards?.map { it.id })
                assertFalse(model.state.value.readFailed)
                assertNull(model.state.value.refreshFailure)
            }
        }

    @Test
    fun summaryAuthorizationLossCancelsActiveActionAndClearsBusyWithoutEmptyDeckOverwrite() {
        for (immediate in listOf(false, true)) {
            var authorized = true
            var stateAtSessionFailure: ForYouState? = null
            check(
                authorized = { authorized },
                sessionFailure = { _, state ->
                    stateAtSessionFailure = state
                    authorized = false
                },
                immediate = immediate,
            ) { service, model ->
                seedDeck(service, model, "live", "other", unread = 2L)
                // Trace A: refreshSummary 401 while act(OpenDirection) interrupted an active deck
                // read and is suspended inside cancellable source() must cancel the action,
                // suppress any deckDirty follow-up, and emit a single atomic evicted state before
                // invoking sessionFailure (under both queued and Main.immediate dispatch).
                val heldSummary401 = CompletableDeferred<Long>()
                val heldSource = CompletableDeferred<ChatThreadMetadata?>()
                service.unreadRead = { heldSummary401.await() }
                service.sourceRead = { heldSource.await() }
                cancelAll(heldSummary401, heldSource) {
                    withHeldDeck(service, model) {
                        shown(model, "live")
                        runStep { model.act("live", Action.OpenDirection) }
                        assertTrue(model.state.value.busy)
                        val transitions =
                            recordTransitions(model) {
                                service.cardAttempts = 0
                                fail(heldSummary401, httpError(401))
                            }
                        assertEvicted(checkNotNull(stateAtSessionFailure))
                        assertEvicted(model.state.value)
                        assertEquals(0, service.cardAttempts)
                        assertEvicted(transitions.single())
                    }
                }
                // Trace B: refreshSummary 403 while act(Respond) interrupted an active deck read
                // and is suspended in NonCancellable feedback() must clear busy, suppress
                // deckDirty follow-up, and block late write completion from overwriting cards =
                // null with emptyList.
                authorized = true
                seedDeck(service, model, "other", unread = 3L, reopen = true)
                val heldSummary403 = CompletableDeferred<Long>()
                val heldFeedback = CompletableDeferred<Unit>()
                service.unreadRead = { heldSummary403.await() }
                service.feedbackWrite = { withContext(NonCancellable) { heldFeedback.await() } }
                cancelAll(heldSummary403, heldFeedback) {
                    withHeldDeck(service, model) {
                        shown(model, "other")
                        runStep { model.respondLater("other") }
                        assertTrue(model.state.value.busy)
                        val transitions =
                            recordTransitions(model) {
                                service.cardAttempts = 0
                                fail(heldSummary403, httpError(403))
                                assertEvicted(model.state.value)
                                assertEquals(0, service.cardAttempts)
                                resolve(heldFeedback, Unit)
                                assertEvicted(model.state.value)
                                assertEquals(0, service.cardAttempts)
                            }
                        assertEvicted(transitions.single())
                    }
                }
            }
        }
    }

    @Test
    fun authorizationLossCancelsInFlightMarkReadRetriesAndBlocksLateReloads() =
        check { service, model ->
            seedDeck(service, model, "live", unread = 2L)
            // Case 1: 403 eviction cancels an in-flight markRead 503 retry backoff.
            service.markAttempts = 0
            service.mark = { throw httpError(503) }
            shown(model, "live")
            assertEquals(1, service.markAttempts)
            service.cardsRead = { throw httpError(403) }
            load(model)
            assertEvicted(model.state.value)
            advanceAndRun(10_000)
            assertEquals(1, service.markAttempts)
            // Case 2: late NonCancellable markRead 404 after 403 eviction cannot trigger load().
            seedDeck(service, model, "live", unread = 2L, reopen = true)
            val heldMark404 = CompletableDeferred<Unit>()
            service.mark = { withContext(NonCancellable) { heldMark404.await() } }
            cancelAll(heldMark404) {
                shown(model, "live")
                service.cardsRead = { throw httpError(403) }
                load(model)
                service.cardAttempts = 0
                service.cardsRead = { cards(suggestion("resurrected")) }
                fail(heldMark404, httpError(404))
                assertEquals(0, service.cardAttempts)
                assertEvicted(model.state.value)
            }
            // Case 3: late NonCancellable markRead 200 cannot resurrect unreadCount, and a queued
            // checkSource registered before 403 eviction is cancelled before issuing source().
            seedDeck(service, model, "live", unread = 2L, reopen = true)
            val heldMark200 = CompletableDeferred<Unit>()
            service.mark = { withContext(NonCancellable) { heldMark200.await() } }
            cancelAll(heldMark200) {
                withHeldDeck(service, model, startLoad = false) { heldDeck ->
                    model.shown("live")
                    load(model)
                    val _ = heldDeck.completeExceptionally(httpError(403))
                    checkSource(model, "option-a")
                    assertNull(service.sourceAttempts["option-a"])
                    assertEvicted(model.state.value)
                    service.unreadAttempts = 0
                    service.unreadRead = { 7L }
                    resolve(heldMark200, Unit)
                    assertEquals(0, service.unreadAttempts)
                    assertEvicted(model.state.value)
                }
            }
        }

    @Test
    fun workspaceSessionFailureInActionMarkReadAndCheckSourceEvictsBeforeCallback() {
        for (immediate in listOf(false, true)) {
            val failures = mutableListOf<Exception>()
            var stateAtSessionFailure: ForYouState? = null
            check(
                sessionFailure = { error, state ->
                    stateAtSessionFailure = state
                    failures += error
                },
                immediate = immediate,
            ) { service, model ->
                // Case 1: act() 401 evicts cards/titles/busy, cancels sibling summary, suppresses
                // deckDirty restart, and skips failure notice before invoking sessionFailure.
                service.sourceRead = { id -> ChatThreadMetadata(id, "Title for $id") }
                seedDeck(service, model, "live", "other", unread = 3L)
                checkSource(model, "option-a")
                assertEquals("Title for option-a", model.state.value.sourceTitles["option-a"])
                val heldSummary1 = CompletableDeferred<Long>()
                service.unreadRead = { heldSummary1.await() }
                service.feedbackWrite = { throw httpError(401) }
                cancelAll(heldSummary1) {
                    withHeldDeck(service, model) {
                        shown(model, "live")
                        service.cardAttempts = 0
                        runStep { model.respondLater("live") }
                        assertEquals(1, failures.size)
                        assertEvicted(checkNotNull(stateAtSessionFailure))
                        assertEquals(0, service.cardAttempts)
                        assertNull(model.state.value.notice)
                        resolve(heldSummary1, 9L)
                        assertEquals(0L, model.state.value.unreadCount)
                        assertNull(model.state.value.cards)
                    }
                }
                // Case 2: shown() UpdateRequired evicts warm state and cancels sibling deck read.
                stateAtSessionFailure = null
                service.sourceRead = { id -> ChatThreadMetadata(id, "Title for $id") }
                service.mark = {}
                seedDeck(service, model, "live", unread = 2L, reopen = true)
                checkSource(model, "option-a")
                service.mark = { throw ApiFailure.UpdateRequired(RequiredUpdate("2.0.0")) }
                withHeldDeck(service, model) { heldDeck2 ->
                    shown(model, "live")
                    assertEquals(2, failures.size)
                    assertEvicted(checkNotNull(stateAtSessionFailure))
                    resolve(heldDeck2, cards(suggestion("stale")))
                    assertNull(model.state.value.cards)
                }
                // Case 3: checkSource() keeps per-chat 403 local to unavailableSources, while
                // Unauthenticated evicts warm state and cancels sibling deck read before callback.
                stateAtSessionFailure = null
                service.sourceRead = { id ->
                    if (id == "option-b") throw httpError(403)
                    else throw ApiFailure.Unauthenticated()
                }
                seedDeck(service, model, "live", unread = 2L, reopen = true)
                checkSource(model, "option-b")
                assertEquals(2, failures.size)
                assertEquals(listOf("live"), model.state.value.cards?.map { it.id })
                assertTrue("option-b" in model.state.value.unavailableSources)
                withHeldDeck(service, model) { heldDeck3 ->
                    checkSource(model, "option-a")
                    assertEquals(3, failures.size)
                    assertEvicted(checkNotNull(stateAtSessionFailure))
                    resolve(heldDeck3, cards(suggestion("stale")))
                    assertNull(model.state.value.cards)
                }
            }
        }
    }

    @Test
    fun obsoleteSourceTapsAreRejectedBeforeInterruptingRefreshOrOpeningChat() =
        check { service, model ->
            service.sourceRead = { id -> ChatThreadMetadata(id, "Title for $id") }
            val initial =
                sourceSuggestion(
                    firstOptionThread = CHAT_PERSONAL,
                    customThread = CHAT_PERSONAL,
                )
            service.cardsRead = { cards(initial) }
            seedDeck(service, model)
            assertEquals(
                CHAT_PERSONAL,
                model.state.value.displayedSource(checkNotNull(model.state.value.current)),
            )

            // Same-ID replacement where the old source remains as secondary references.
            val replaced =
                sourceSuggestion(
                    firstOptionThread = CHAT_IN_PROJECT,
                    secondOptionThread = CHAT_PERSONAL,
                    secondDraftSource = CHAT_PERSONAL,
                    customThread = CHAT_PERSONAL,
                    customDraftSource = CHAT_PERSONAL,
                )
            service.cardsRead = { cards(replaced) }
            load(model)
            val replacedCard = model.state.value.current as ForYouCard.Suggestion
            assertEquals(CHAT_IN_PROJECT, model.state.value.displayedSource(replacedCard))
            assertTrue(CHAT_PERSONAL in replacedCard.sources)
            withHeldDeck(service, model, resetAttempts = true) { heldDeck ->
                val transitions =
                    recordTransitions(model) {
                        runStep { model.act("live", Action.Source(CHAT_PERSONAL)) }
                    }
                assertTrue(transitions.isEmpty())
                assertFalse(model.state.value.busy)
                assertNull(model.state.value.openChat)
                assertNull(service.sourceAttempts[CHAT_PERSONAL])
                assertNull(service.sourceAttempts[CHAT_IN_PROJECT])
                resolve(heldDeck, cards(replaced, suggestion("after-replace")))
                assertEquals(1, service.cardAttempts)
                assertEquals(
                    listOf("live", "after-replace"),
                    model.state.value.cards?.map { it.id },
                )
            }

            // Same-ID removal leaves no displayed source.
            val removed = sourceSuggestion(firstOptionThread = null)
            service.cardsRead = { cards(removed) }
            load(model)
            assertNull(model.state.value.displayedSource(checkNotNull(model.state.value.current)))
            withHeldDeck(service, model, resetAttempts = true) { heldDeck ->
                val transitions =
                    recordTransitions(model) {
                        runStep { model.act("live", Action.Source(CHAT_IN_PROJECT)) }
                    }
                assertTrue(transitions.isEmpty())
                assertFalse(model.state.value.busy)
                assertNull(model.state.value.openChat)
                assertNull(service.sourceAttempts[CHAT_IN_PROJECT])
                resolve(heldDeck, cards(removed, suggestion("after-remove")))
                assertEquals(1, service.cardAttempts)
                assertEquals(
                    listOf("live", "after-remove"),
                    model.state.value.cards?.map { it.id },
                )
            }

            // Unavailable displayed source rejects a delayed tap without another lookup.
            val restored = sourceSuggestion(firstOptionThread = CHAT_IN_PROJECT)
            service.cardsRead = { cards(restored) }
            load(model)
            service.sourceRead = { null }
            checkSource(model, CHAT_IN_PROJECT)
            assertTrue(CHAT_IN_PROJECT in model.state.value.unavailableSources)
            assertNull(model.state.value.displayedSource(checkNotNull(model.state.value.current)))
            assertEquals(1, service.sourceAttempts[CHAT_IN_PROJECT])
            withHeldDeck(service, model, resetAttempts = true) { heldDeck ->
                val transitions =
                    recordTransitions(model) {
                        runStep { model.act("live", Action.Source(CHAT_IN_PROJECT)) }
                    }
                assertTrue(transitions.isEmpty())
                assertFalse(model.state.value.busy)
                assertNull(model.state.value.openChat)
                assertEquals(1, service.sourceAttempts[CHAT_IN_PROJECT])
                resolve(heldDeck, cards(restored, suggestion("after-unavailable")))
                assertEquals(1, service.cardAttempts)
                assertEquals(
                    listOf("live", "after-unavailable"),
                    model.state.value.cards?.map { it.id },
                )
            }
        }

    @Test
    fun freshSourceTapOpensCurrentChatAndHonorsLiveAccessChecks() = check { service, model ->
        service.sourceRead = { id -> ChatThreadMetadata(id, "Title for $id") }
        val initial =
            sourceSuggestion(
                firstOptionThread = CHAT_PERSONAL,
                customThread = CHAT_PERSONAL,
            )
        service.cardsRead = { cards(initial) }
        seedDeck(service, model)

        // Fresh tap on an unchanged card opens the current source chat.
        runStep { model.act("live", Action.Source(CHAT_PERSONAL)) }
        assertEquals(CHAT_PERSONAL, model.state.value.openChat)
        assertEquals(1, service.sourceAttempts[CHAT_PERSONAL])
        assertNull(model.state.value.notice)
        model.takeOpenChat(CHAT_PERSONAL)

        // After an in-place refresh, a fresh tap on the replacement source opens it.
        val replaced =
            sourceSuggestion(
                firstOptionThread = CHAT_IN_PROJECT,
                customThread = CHAT_PERSONAL,
            )
        service.cardsRead = { cards(replaced) }
        load(model)
        runStep { model.act("live", Action.Source(CHAT_IN_PROJECT)) }
        assertEquals(CHAT_IN_PROJECT, model.state.value.openChat)
        assertEquals(1, service.sourceAttempts[CHAT_IN_PROJECT])
        assertNull(model.state.value.notice)
        model.takeOpenChat(CHAT_IN_PROJECT)

        // Live access checks still reject a hidden or forbidden source on tap.
        service.sourceRead = { id -> ChatThreadMetadata(id, "Hidden", hidden = true) }
        runStep { model.act("live", Action.Source(CHAT_IN_PROJECT)) }
        assertNull(model.state.value.openChat)
        assertTrue(CHAT_IN_PROJECT in model.state.value.unavailableSources)
        assertEquals(R.string.for_you_chat_failed, model.state.value.notice?.value?.message)
        assertEquals(2, service.sourceAttempts[CHAT_IN_PROJECT])

        service.cardsRead = { cards(initial) }
        load(model)
        service.sourceRead = { throw httpError(403) }
        runStep { model.act("live", Action.Source(CHAT_PERSONAL)) }
        assertNull(model.state.value.openChat)
        assertTrue(CHAT_PERSONAL in model.state.value.unavailableSources)
        assertEquals(R.string.for_you_chat_failed, model.state.value.notice?.value?.message)
        assertEquals(2, service.sourceAttempts[CHAT_PERSONAL])
    }

    @Test
    fun hiddenDirectionTargetsStayUnverifiedAcrossOpenRefreshAndPreSubmit() =
        check { service, model ->
            val submitted = mutableListOf<String?>()
            val record: SubmitDirection = { _, id -> submitted += id }
            service.sourceRead = { id ->
                when (id) {
                    "hidden-custom" -> ChatThreadMetadata(id, "Task chat", hidden = true)
                    "denied-custom" -> throw httpError(403)
                    "missing-custom" -> null
                    else -> ChatThreadMetadata(id, "Visible chat", hidden = false)
                }
            }
            service.cardsRead = { cards(suggestion("live", "hidden-")) }
            seedDeck(service, model)

            // Open on hidden target: rejected like 403 without opening or redirecting to New chat.
            runStep { model.act("live", Action.OpenDirection) }
            assertNull(model.state.value.direction)
            assertEquals(setOf("hidden-custom"), model.state.value.unavailableSources)
            assertFalse("hidden-custom" in model.state.value.sourceTitles)
            assertEquals(R.string.for_you_chat_failed, model.state.value.notice?.value?.message)

            // Open on denied target matches hidden behavior.
            service.cardsRead = { cards(suggestion("live", "denied-")) }
            load(model)
            runStep { model.act("live", Action.OpenDirection) }
            assertNull(model.state.value.direction)
            assertTrue("denied-custom" in model.state.value.unavailableSources)
            assertEquals(R.string.for_you_chat_failed, model.state.value.notice?.value?.message)

            // Open on confirmed-deleted target redirects to New chat.
            service.cardsRead = { cards(suggestion("live", "missing-")) }
            load(model)
            runStep { model.act("live", Action.OpenDirection) }
            val missing = checkNotNull(model.state.value.direction)
            assertNull(missing.chat)
            assertTrue(missing.verified)
            model.closeDirection("live")

            // Open on visible target, then refresh to a hidden target.
            service.cardsRead = { cards(suggestion("live", "visible-")) }
            load(model)
            runStep { model.act("live", Action.OpenDirection) }
            val previous = checkNotNull(model.state.value.direction)
            assertEquals("visible-custom", previous.chat?.id)
            assertTrue(previous.verified)

            service.unreadRead = { 2L }
            service.cardsRead = { cards(suggestion("live", "hidden-"), suggestion("other")) }
            runStep { model.refresh() }
            val refreshed = model.state.value
            assertEquals(listOf("live", "other"), refreshed.cards?.map { it.id })
            assertEquals(2L, refreshed.unreadCount)
            assertEquals(setOf("hidden-custom"), refreshed.unavailableSources)
            assertFalse("hidden-custom" in refreshed.sourceTitles)
            assertFalse(refreshed.readFailed)
            assertNull(refreshed.refreshFailure)
            assertEquals(R.string.for_you_chat_failed, refreshed.notice?.value?.message)
            val hidden = checkNotNull(refreshed.direction)
            assertEquals(ChatThreadMetadata("hidden-custom", null), hidden.chat)
            assertFalse(hidden.verified)
            assertEquals("hidden-custom", refreshed.unverifiedChatId)
            for (editor in listOf(previous, hidden)) {
                model.act("live", Action.SendDirection(editor) { _, _ -> error("Unexpected send") })
                assertFalse(model.state.value.busy)
            }

            // Subsequent refresh verifies once unhidden, and pre-submit hidden check aborts send
            // once without flashing composer_first_send_rejected or re-reading metadata.
            var targetMeta: () -> ChatThreadMetadata? = {
                ChatThreadMetadata("hidden-custom", "Restored chat", hidden = false)
            }
            service.sourceRead = { id -> if (id == "missing-custom") null else targetMeta() }
            load(model)
            val restored = checkNotNull(model.state.value.direction)
            assertNull(model.state.value.unverifiedChatId)
            assertEquals("Restored chat", restored.chat?.title)
            assertTrue(restored.verified)
            assertTrue("hidden-custom" !in model.state.value.unavailableSources)
            val attemptsBeforePreSubmit = service.sourceAttempts["hidden-custom"] ?: 0

            targetMeta = { ChatThreadMetadata("hidden-custom", "Task chat", hidden = true) }
            val hiddenTransitions =
                recordTransitions(model) {
                    runStep { model.act("live", Action.SendDirection(restored, record)) }
                }
            assertTrue(submitted.isEmpty())
            assertEquals(attemptsBeforePreSubmit + 1, service.sourceAttempts["hidden-custom"])
            val notices = hiddenTransitions.mapNotNull { it.notice }.distinctBy { it.order }
            val messages = notices.map { it.value.message }
            assertEquals(listOf(R.string.for_you_chat_failed), messages)
            val afterHidden = checkNotNull(model.state.value.direction)
            assertEquals(ChatThreadMetadata("hidden-custom", null), afterHidden.chat)
            assertFalse(afterHidden.verified)
            assertEquals(setOf("hidden-custom"), model.state.value.unavailableSources)
            assertFalse("hidden-custom" in model.state.value.sourceTitles)
            for (editor in listOf(restored, afterHidden)) {
                runStep { model.act("live", Action.SendDirection(editor, record)) }
            }
            assertTrue(submitted.isEmpty())

            // Re-verify, then returning to For You while target is hidden unverifies in place.
            targetMeta = { ChatThreadMetadata("hidden-custom", "Visible chat", hidden = false) }
            load(model)
            assertTrue(checkNotNull(model.state.value.direction).verified)
            targetMeta = { ChatThreadMetadata("hidden-custom", "Task chat", hidden = true) }
            model.visible(false)
            runStep { model.visible(true) }
            val afterPassiveHidden = checkNotNull(model.state.value.direction)
            assertEquals(ChatThreadMetadata("hidden-custom", null), afterPassiveHidden.chat)
            assertFalse(afterPassiveHidden.verified)
            assertEquals(R.string.for_you_chat_failed, model.state.value.notice?.value?.message)

            // Pre-submit hidden check while deck refresh fails still reports chat failure directly.
            targetMeta = { ChatThreadMetadata("hidden-custom", "Visible chat", hidden = false) }
            load(model)
            val beforeFailedRefresh = checkNotNull(model.state.value.direction)
            assertTrue(beforeFailedRefresh.verified)
            val attemptsBeforeFailedRefresh = service.sourceAttempts["hidden-custom"] ?: 0
            targetMeta = { ChatThreadMetadata("hidden-custom", "Task chat", hidden = true) }
            service.cardsRead = { throw httpError(400) }
            runStep { model.act("live", Action.SendDirection(beforeFailedRefresh, record)) }
            assertTrue(submitted.isEmpty())
            assertEquals(attemptsBeforeFailedRefresh + 1, service.sourceAttempts["hidden-custom"])
            val afterFailedRefresh = checkNotNull(model.state.value.direction)
            assertEquals(ChatThreadMetadata("hidden-custom", null), afterFailedRefresh.chat)
            assertFalse(afterFailedRefresh.verified)
            assertEquals(R.string.for_you_chat_failed, model.state.value.notice?.value?.message)
            service.cardsRead = { cards(suggestion("live", "hidden-")) }

            // Confirmed deletion (404 -> null) on pre-submit redirects to a new chat.
            targetMeta = { ChatThreadMetadata("hidden-custom", "Visible chat", hidden = false) }
            load(model)
            val beforeDeleted = checkNotNull(model.state.value.direction)
            assertTrue(beforeDeleted.verified)
            targetMeta = { null }
            runStep { model.act("live", Action.SendDirection(beforeDeleted, record)) }
            assertEquals(listOf<String?>(null), submitted)

            // Visible target control submits the existing thread ID.
            submitted.clear()
            targetMeta = { ChatThreadMetadata("visible-custom", "Visible chat", hidden = false) }
            service.cardsRead = { cards(suggestion("second", "visible-")) }
            load(model)
            runStep { model.act("second", Action.OpenDirection) }
            val visibleOpened = checkNotNull(model.state.value.direction)
            runStep { model.act("second", Action.SendDirection(visibleOpened, record)) }
            assertEquals(listOf<String?>("visible-custom"), submitted)
        }

    @Test
    fun alreadySubmittedDirectionPreservesDestinationAcrossOpenRefreshAndHiddenSource() {
        var sendStarted = CompletableDeferred<Unit>()
        var releaseSend = CompletableDeferred<Unit>()
        val reconciled = mutableListOf<String?>()
        var currentAttempt =
            ForYouAttempt(
                optionId = "custom",
                pendingEventId = "event-1",
                pendingThreadId = "hidden-custom",
            )
        check(
            wrapResponses = { delegate ->
                object : ForYouResponses by delegate {
                    override suspend fun open(cardId: String) = currentAttempt

                    override fun attempt(cardId: String) = currentAttempt

                    override val sendDirection: SubmitDirection = { _, threadId ->
                        reconciled += threadId
                        val _ = sendStarted.complete(Unit)
                        releaseSend.await()
                    }
                }
            },
        ) { service, model ->
            service.sourceRead = { id -> ChatThreadMetadata(id, "Task chat", hidden = true) }
            service.cardsRead = { cards(suggestion("live", "hidden-")) }
            seedDeck(service, model)

            // Opening a card with an already-submitted message preserves its original chat without
            // checking or rejecting it as hidden.
            cancelAll(releaseSend) {
                model.act("live", Action.OpenDirection)
                runCurrent()
                assertTrue(sendStarted.isCompleted)
                assertNull(service.sourceAttempts["hidden-custom"])
                assertEquals("hidden-custom", model.state.value.direction?.chat?.id)
                assertTrue(checkNotNull(model.state.value.direction).verified)

                // Hidden and denied passive checks while submitted cannot clear or unverify it.
                checkSource(model, "hidden-custom")
                assertEquals(1, service.sourceAttempts["hidden-custom"])
                assertEquals(setOf("hidden-custom"), model.state.value.unavailableSources)
                assertEquals("hidden-custom", model.state.value.direction?.chat?.id)
                assertTrue(checkNotNull(model.state.value.direction).verified)

                service.sourceRead = { throw httpError(403) }
                model.visible(false)
                runStep { model.visible(true) }
                checkSource(model, "hidden-custom")
                assertEquals("hidden-custom", model.state.value.direction?.chat?.id)
                assertTrue(checkNotNull(model.state.value.direction).verified)

                resolve(releaseSend, Unit)
            }
            assertEquals(listOf<String?>(null), reconciled)

            // An accepted custom attempt with no pendingEventId also skips hidden target checks.
            reconciled.clear()
            service.sourceRead = { id -> ChatThreadMetadata(id, "Task chat", hidden = true) }
            currentAttempt = ForYouAttempt()
            service.cardsRead = { cards(suggestion("second", "hidden-")) }
            load(model)
            currentAttempt = ForYouAttempt(optionId = "custom", accepted = true)
            service.sourceAttempts.clear()
            runStep { model.act("second", Action.OpenDirection) }
            assertNull(service.sourceAttempts["hidden-custom"])
            assertEquals(listOf<String?>(null), reconciled)
            assertTrue(model.state.value.cards.orEmpty().isEmpty())

            // Once a submitted direction to a known-hidden chat is definitively rejected, the
            // follow-up deck refresh must not keep that hidden target verified.
            sendStarted = CompletableDeferred()
            releaseSend = CompletableDeferred()
            service.sourceRead = { id -> ChatThreadMetadata(id, "Task chat", hidden = true) }
            currentAttempt = ForYouAttempt()
            service.cardsRead = { cards(suggestion("third", "hidden-")) }
            load(model)
            currentAttempt =
                ForYouAttempt(
                    optionId = "custom",
                    pendingEventId = "event-3",
                    pendingThreadId = "hidden-custom",
                )
            cancelAll(releaseSend) {
                model.act("third", Action.OpenDirection)
                runCurrent()
                assertTrue(sendStarted.isCompleted)
                checkSource(model, "hidden-custom")
                assertTrue("hidden-custom" in model.state.value.unavailableSources)
                assertTrue(checkNotNull(model.state.value.direction).verified)

                currentAttempt = ForYouAttempt()
                fail(releaseSend, IllegalStateException("rejected"))
            }
            val afterReject = checkNotNull(model.state.value.direction)
            assertEquals(ChatThreadMetadata("hidden-custom", null), afterReject.chat)
            assertFalse(afterReject.verified)
            assertEquals("hidden-custom", model.state.value.unverifiedChatId)
            assertEquals(R.string.for_you_chat_failed, model.state.value.notice?.value?.message)
        }
    }
}

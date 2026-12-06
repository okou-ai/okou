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
import ai.okou.android.api.generated.Indicators
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chatEventWire
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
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
        var summaryRead: suspend () -> Long = { 0L }
        var cardsRead: suspend () -> ForYouCards = { ForYouCards(emptyList()) }
        var sourceRead: suspend (String) -> ChatThreadMetadata? = { null }
        var summaryAttempts = 0
        val sourceAttempts = mutableMapOf<String, Int>()
        val consumedOptions = mutableListOf<Pair<String, String?>>()

        override suspend fun unreadCount(): Long {
            summaryAttempts++
            return summaryRead()
        }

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
                ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer {
                            ChatListModel(
                                chatService,
                                cache,
                                identity,
                                { true },
                                {},
                                dispatcher,
                            )
                        }
                    },
                )[ChatListModel::class.java]
            val composer =
                ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer {
                            ChatComposerModel(
                                composerService,
                                journal,
                                identity,
                                { true },
                                {},
                                {},
                                chatList = chats,
                            )
                        }
                    },
                )[ChatComposerModel::class.java]
            val model =
                ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer {
                            ForYouModel(
                                service,
                                chats,
                                CompletableDeferred(composer),
                                { true },
                                {},
                            )
                        }
                    },
                )[ForYouModel::class.java]
            block(service, model)
        } finally {
            store.clear()
            runCurrent()
            journal.close()
            cache.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun refreshSummaryRetriesTransientFailuresAndUpdatesUnreadCount() = check { service, model ->
        service.summaryRead = {
            when (service.summaryAttempts) {
                1 -> throw ApiFailure.Http(429, null, null, 2)
                2 -> throw ApiFailure.Http(503, null, null, null)
                else -> 5L
            }
        }

        model.foreground(true)
        runCurrent()
        assertEquals(1, service.summaryAttempts)
        assertEquals(0L, model.state.value.unreadCount)

        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(1, service.summaryAttempts)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, service.summaryAttempts)

        advanceTimeBy(2_999)
        runCurrent()
        assertEquals(2, service.summaryAttempts)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, service.summaryAttempts)
        assertEquals(5L, model.state.value.unreadCount)
    }

    @Test
    fun sourceReadRetriesTransientFailuresAndMarksUnavailableImmediatelyOn403() =
        check { service, model ->
            service.sourceRead = { id ->
                when (id) {
                    CHAT_PERSONAL ->
                        if (service.sourceAttempts[id] == 1)
                            throw ApiFailure.Http(503, null, null, null)
                        else ChatThreadMetadata(id, "Design review")
                    CHAT_IN_PROJECT -> throw ApiFailure.Http(403, null, null, null)
                    else -> null
                }
            }

            model.foreground(true)
            model.visible(true)
            runCurrent()

            model.checkSource(CHAT_PERSONAL)
            runCurrent()
            assertEquals(1, service.sourceAttempts[CHAT_PERSONAL])
            advanceTimeBy(2_999)
            runCurrent()
            assertEquals(1, service.sourceAttempts[CHAT_PERSONAL])
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, service.sourceAttempts[CHAT_PERSONAL])
            assertEquals("Design review", model.state.value.sourceTitles[CHAT_PERSONAL])

            model.checkSource(CHAT_IN_PROJECT)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(1, service.sourceAttempts[CHAT_IN_PROJECT])
            assertTrue(CHAT_IN_PROJECT in model.state.value.unavailableSources)
        }

    @Test
    fun passiveSourceCheckRetiresOnHideWhileActiveActionCompletesSourceRetry() =
        check { service, model ->
            val cardsJson =
                """
                {"items":[{
                  "id":"$FIRST_SUGGESTION","type":"suggestion","priority":1,
                  "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","expiresAt":"2027-12-01T00:00:00.000Z",
                  "state":{"status":"active","selectedOptionId":null,"feedbacks":[]},
                  "customContextVersion":"${"a".repeat(64)}","consumeToken":"${"b".repeat(64)}",
                  "content":{
                    "title":"Follow up on interview notes",
                    "rationale":"Sort recurring setup issues.",
                    "options":[{
                      "id":"continue","label":"Continue","description":"Add to existing draft",
                      "threadId":"$CHAT_PERSONAL",
                      "draft":{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Sort the interview notes."}]},"draftAttachments":null}
                    }],
                    "customOption":{"id":"custom","threadId":"$CHAT_PERSONAL","draft":{"draftUserMessage":{"version":1,"parts":[{"type":"feedback","quote":"Setup","note":[]}]},"draftAttachments":null}}
                  }
                }]}
                """
                    .trimIndent()
            service.cardsRead = { json.decodeFromString(cardsJson) }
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
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(1, service.sourceAttempts[CHAT_IN_PROJECT])

            // Active Choose action keeps retrying source(id) even if For You hides mid-retry.
            model.visible(true)
            runCurrent()
            val suggestion = model.state.value.current as ForYouCard.Suggestion
            model.act(suggestion.id, ForYouAction.Choose(suggestion.content.options.single()))
            runCurrent()
            assertEquals(1, service.sourceAttempts[CHAT_PERSONAL])
            model.visible(false)
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(2, service.sourceAttempts[CHAT_PERSONAL])
            assertEquals(listOf(FIRST_SUGGESTION to "continue"), service.consumedOptions)
            assertTrue(model.state.value.cards.orEmpty().isEmpty())
        }
}

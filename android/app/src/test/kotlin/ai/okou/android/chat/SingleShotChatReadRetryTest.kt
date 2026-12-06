package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestAssistantRecoveryService
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.RecoveryBilling
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
internal class SingleShotChatReadRetryTest {
    @get:Rule val temporary = TemporaryFolder()

    private val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
    private val json = Json { ignoreUnknownKeys = true }

    private fun thread(id: String = CHAT_PERSONAL): ConfirmedChat =
        json
            .decodeFromString<ChatArchive>(
                """{"chatThreads":[{"id":"$id","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}]}""",
            )
            .chatThreads
            .single()

    @Test
    fun conversationHistoryRefreshDetailRetriesTransientAndStopsOn403() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val cache = ChatCacheStore(context, temporary.newFolder(), dispatcher)
        var detailAttempts = 0
        var denyDetail = false
        val service =
            object : TestChatService() {
                override suspend fun threadDetail(threadId: String): ThreadDetail {
                    detailAttempts++
                    if (denyDetail) throw ApiFailure.Http(403, null, null, null)
                    return when (detailAttempts) {
                        1 -> throw ApiFailure.Http(429, null, null, 2)
                        2 -> throw ApiFailure.Http(503, null, null, null)
                        else -> ThreadDetail(null, true)
                    }
                }

                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage =
                    if (cursor.seqId == 0L)
                        HistoryPage(
                            listOf(HistoryEvent.decode(historyEventWire(thread = threadId))),
                            HistoryCursor(HISTORY_LAST_EVENT, 37),
                            false,
                        )
                    else HistoryPage(emptyList(), cursor, false)
            }
        val lease = cache.open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                dispatcher,
            )
        try {
            model.open(thread())
            runCurrent()
            assertEquals(1, detailAttempts)
            assertEquals(ChatReadPhase.Loading, model.uiState.value.detailPhase)

            advanceTimeBy(1_999)
            runCurrent()
            assertEquals(1, detailAttempts)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, detailAttempts)

            advanceTimeBy(2_999)
            runCurrent()
            assertEquals(2, detailAttempts)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(3, detailAttempts)
            assertEquals(ChatReadPhase.Ready, model.uiState.value.detailPhase)
            assertTrue(model.uiState.value.detail?.cancellationRecoveryPending == true)

            denyDetail = true
            model.refresh()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(4, detailAttempts)
            assertEquals(HistoryPhase.Missing, model.uiState.value.phase)
        } finally {
            model.close()
            lease.close()
            cache.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun chatListRefreshDraftIndexRetriesTransientAndPreservesConcurrentConfirmDraftPresence() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
            val cache = ChatCacheStore(context, temporary.newFolder(), dispatcher)
            val store = ViewModelStore()
            var draftIndexAttempts = 0
            val service =
                object : TestChatService() {
                    override suspend fun chatSnapshot() =
                        json.decodeFromString<ChatSnapshot>(
                            """{"chatThreads":[],"latestEventId":null,"latestSeqId":null}""",
                        )

                    override suspend fun chatEvents(since: Long?) =
                        json.decodeFromString<ChatEvents>(
                            """{"events":[${chatEventWire(seq = 17)}],"hasMore":false}""",
                        )

                    override suspend fun indicators() =
                        Indicators(
                            mapOf(CHAT_PERSONAL to IndicatorsThreadsValue.UNREAD),
                            emptyMap(),
                        )

                    override suspend fun draftThreadIds(): List<String> {
                        if (++draftIndexAttempts == 1) throw ApiFailure.Http(503, null, null, null)
                        return listOf(CHAT_IN_PROJECT, "remote-draft")
                    }
                }
            try {
                val model =
                    ViewModelProvider(
                        store,
                        viewModelFactory {
                            initializer {
                                ChatListModel(
                                    service,
                                    cache,
                                    identity,
                                    { true },
                                    {},
                                    dispatcher,
                                )
                            }
                        },
                    )[ChatListModel::class.java]
                model.refresh()
                runCurrent()
                assertEquals(1, draftIndexAttempts)

                // Saves during the retry backoff must overlay the retried draft index response.
                model.confirmDraftPresence(CHAT_PERSONAL, true)
                model.confirmDraftPresence(CHAT_IN_PROJECT, false)

                advanceTimeBy(2_999)
                runCurrent()
                assertEquals(1, draftIndexAttempts)
                advanceTimeBy(1)
                runCurrent()
                assertEquals(2, draftIndexAttempts)
                assertEquals(
                    setOf(CHAT_PERSONAL, "remote-draft"),
                    model.uiState.value.draftThreadIds,
                )
            } finally {
                store.clear()
                runCurrent()
                cache.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun chatComposerOpenNewChatReadyRetriesTransientFailures() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val journal = ComposerJournalStore(context, temporary.newFolder(), dispatcher)
        val store = ViewModelStore()
        var readyAttempts = 0
        val service =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun newChatReady(): Boolean {
                    if (++readyAttempts <= 2) throw ApiFailure.Http(503, null, null, null)
                    return true
                }
            }
        try {
            val composer =
                ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer {
                            ChatComposerModel(service, journal, identity, { true }, {}, {})
                        }
                    },
                )[ChatComposerModel::class.java]
            composer.open(ComposerTarget())
            runCurrent()
            assertEquals(1, readyAttempts)
            assertEquals(ComposerContext.Loading, composer.uiState.value.context)

            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(2, readyAttempts)
            assertEquals(ComposerContext.Loading, composer.uiState.value.context)

            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(3, readyAttempts)
            assertEquals(ComposerContext.Ready, composer.uiState.value.context)
        } finally {
            store.clear()
            runCurrent()
            journal.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun conversationReadSessionShowFollowupRetriesTransientFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val cache = ChatCacheStore(context, temporary.newFolder(), dispatcher)
        var followupAttempts = 0
        val service =
            object : TestChatService() {
                override suspend fun threadDetail(threadId: String) = ThreadDetail(null, false)

                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage =
                    if (cursor.seqId == 0L)
                        HistoryPage(
                            listOf(HistoryEvent.decode(historyEventWire(thread = threadId))),
                            HistoryCursor(HISTORY_LAST_EVENT, 37),
                            false,
                        )
                    else HistoryPage(emptyList(), cursor, false)

                override suspend fun suggestFollowup(
                    threadId: String,
                    userEventId: String,
                ): ConversationFollowup {
                    if (++followupAttempts == 1) throw ApiFailure.Http(503, null, null, null)
                    return ConversationFollowup("Try this next", ConversationFollowupKind.Talk)
                }
            }
        val lease = cache.open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                dispatcher,
            )
        try {
            model.open(thread())
            model.uiState.first { it.phase == HistoryPhase.Ready }
            val visit =
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            visit.showFollowup("event-1")
            runCurrent()
            assertEquals(1, followupAttempts)

            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(2, followupAttempts)
            assertEquals("Try this next", visit.followup.value?.followup?.prompt)
            model.endVisit(visit)
        } finally {
            model.close()
            lease.close()
            cache.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun assistantRecoveryValidateRetriesTransientFailureAndFailsImmediatelyOnUnavailable() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
            val cache = ChatCacheStore(context, temporary.newFolder(), dispatcher)
            val owners = ViewModelStore()
            var detailAttempts = 0
            var failDetailOnce = false
            var cancellationPending = false
            var billingAttempts = 0
            val rows =
                listOf(
                    HistoryEvent.decode(RecoveryApiFixture.input()),
                    HistoryEvent.decode(
                        RecoveryApiFixture.failure(reason = "insufficient_credits"),
                    ),
                )
            val chatService =
                object : TestChatService(), RunControlService {
                    override suspend fun sendControl(request: SendRequest): AcceptedInput =
                        error("Unused in recovery validation test")

                    override suspend fun threadDetail(threadId: String): ThreadDetail {
                        detailAttempts++
                        if (failDetailOnce) {
                            failDetailOnce = false
                            throw ApiFailure.Http(503, null, null, null)
                        }
                        return ThreadDetail(null, cancellationPending)
                    }

                    override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                        throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                    override suspend fun historyRows(
                        threadId: String,
                        cursor: HistoryCursor,
                    ): HistoryPage {
                        val tail = rows.filter { it.seqId > cursor.seqId }
                        val last =
                            tail.lastOrNull()?.let { HistoryCursor(it.id, it.seqId) } ?: cursor
                        return HistoryPage(tail, last, false)
                    }
                }
            val recoveryService =
                object : AssistantRecoveryService by TestAssistantRecoveryService() {
                    override suspend fun recoveryBilling(): RecoveryBilling {
                        billingAttempts++
                        return json.decodeFromString(RecoveryApiFixture.billing)
                    }
                }
            val lease = cache.open(identity) { true }
            val history =
                ConversationHistoryModel(
                    chatService,
                    lease,
                    backgroundScope,
                    { true },
                    {},
                    {},
                    dispatcher,
                )
            try {
                val controls =
                    ViewModelProvider(
                        owners,
                        viewModelFactory {
                            initializer {
                                RunControlsModel(
                                    chatService,
                                    RunControlOwners(),
                                    identity,
                                    history,
                                    { true },
                                    {},
                                    dispatcher,
                                )
                            }
                        },
                    )[RunControlsModel::class.java]
                val recovery =
                    AssistantRecoveryModel(
                        recoveryService,
                        history,
                        controls,
                        { true },
                        {},
                        dispatcher,
                    )
                owners.put("recovery", recovery)

                history.open(thread())
                runCurrent()
                val selection = checkNotNull(recovery.selection())
                assertEquals(ChatReadPhase.Ready, recovery.uiState.value.phase)

                // A transient 503 during validate() retries within the shared bounded budget.
                detailAttempts = 0
                billingAttempts = 0
                failDetailOnce = true
                val validated = async { recovery.validate(selection) }
                runCurrent()
                assertEquals(1, detailAttempts)
                advanceTimeBy(3_000)
                runCurrent()
                val result = validated.await()
                assertEquals(2, detailAttempts)
                assertEquals(1, billingAttempts)
                assertNotNull(result.billing)

                // RecoveryUnavailable fails immediately without retrying.
                detailAttempts = 0
                cancellationPending = true
                val beforeFailure = testScheduler.currentTime
                val failed = runCatching { recovery.validate(selection) }
                assertTrue(failed.exceptionOrNull() is RecoveryUnavailable)
                assertEquals(1, detailAttempts)
                assertEquals(beforeFailure, testScheduler.currentTime)
            } finally {
                owners.clear()
                history.close()
                lease.close()
                cache.close()
                Dispatchers.resetMain()
            }
        }
}

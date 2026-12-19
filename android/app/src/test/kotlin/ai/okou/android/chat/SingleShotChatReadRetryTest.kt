package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestAssistantRecoveryService
import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.historyEventWire
import ai.okou.android.settings.WorkspaceBillingSummary
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

    private fun thread(): ConfirmedChat =
        json
            .decodeFromString<ChatArchive>(
                """{"chatThreads":[{"id":"$CHAT_PERSONAL","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}]}""",
            )
            .chatThreads
            .single()

    private fun withHistory(
        service: TestChatService,
        block: suspend TestScope.(ConversationHistoryModel, TestDispatcher) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        var cache: ChatCacheStore? = null
        var lease: ChatCacheStore.Lease? = null
        var model: ConversationHistoryModel? = null
        try {
            val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
            val activeCache = ChatCacheStore(context, temporary.newFolder(), dispatcher)
            cache = activeCache
            val activeLease = activeCache.open(identity) { true }
            lease = activeLease
            val activeModel =
                ConversationHistoryModel(
                    service,
                    activeLease,
                    backgroundScope,
                    { true },
                    {},
                    {},
                    dispatcher,
                )
            model = activeModel
            block(activeModel, dispatcher)
        } finally {
            model?.close()
            lease?.close()
            cache?.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun conversationHistoryRefreshDetailRetriesTransientAndStopsOn403() {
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
                        else -> ThreadDetail(CHAT_DATE)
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
        withHistory(service) { model, _ ->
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
            assertEquals(CHAT_DATE, model.uiState.value.detail?.lastReadAt)

            denyDetail = true
            model.refresh()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(4, detailAttempts)
            assertEquals(HistoryPhase.Missing, model.uiState.value.phase)
        }
    }

    @Test
    fun assistantRecoveryValidateRetriesTransientFailure() {
        var failBillingOnce = false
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

                override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    val tail = rows.filter { it.seqId > cursor.seqId }
                    val last = tail.lastOrNull()?.let { HistoryCursor(it.id, it.seqId) } ?: cursor
                    return HistoryPage(tail, last, false)
                }
            }
        val recoveryService =
            object : AssistantRecoveryService by TestAssistantRecoveryService() {
                override suspend fun recoveryBilling(): WorkspaceBillingSummary {
                    billingAttempts++
                    if (failBillingOnce) {
                        failBillingOnce = false
                        throw ApiFailure.Http(503, null, null, null)
                    }
                    return WorkspaceBillingSummary(
                        credits = 0.0,
                        tier = "free",
                        restrictedBuiltInModels = true,
                    )
                }
            }
        withHistory(chatService) { history, dispatcher ->
            val owners = ViewModelStore()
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
                billingAttempts = 0
                failBillingOnce = true
                val validated = async { recovery.validate(selection) }
                runCurrent()
                assertEquals(1, billingAttempts)
                advanceTimeBy(3_000)
                runCurrent()
                val result = validated.await()
                assertEquals(2, billingAttempts)
                assertNotNull(result.billing)
            } finally {
                owners.clear()
            }
        }
    }
}

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import ai.okou.android.chat.HistoryCheckpoint as Checkpoint
import ai.okou.android.chat.HistoryCursor as Cursor
import androidx.test.core.app.ApplicationProvider
import java.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import org.junit.*

internal suspend fun HistoryModel.awaitPhase(
    phase: HistoryPhase,
): ConversationUiState = uiState.first { it.phase == phase }

internal suspend fun ChatCacheStore.Lease.warmBaselineFor(threadId: String) =
    historyBaselines(listOf(threadId)).getValue(threadId)

internal suspend fun HistoryModel.denyWarmRead(baseline: HistoryWarmBaseline) =
    forgetWarmedHistory(baseline, httpError(403))

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal abstract class ConversationHistoryTestFixture : AppFilesFixture() {
    protected val stores = mutableListOf<ChatCacheStore>()
    protected val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user", "session", "workspace", "member")

    protected fun cache(root: File = temporary.newFolder()) =
        ChatCacheStore(ApplicationProvider.getApplicationContext(), root).also { stores += it }

    @After fun close() = runBlocking { stores.forEach { it.close() } }

    protected fun row(
        id: String = HISTORY_LAST_EVENT,
        seq: Long = 37,
        thread: String = CHAT_PERSONAL,
        type: String = "output.message",
        payload: String = "{\"content\":\"reply\"}",
        revoke: String? = null,
    ) = testHistoryEvent(id, seq, thread, type, payload, revoke = revoke)

    protected fun checkpoint(thread: String = CHAT_PERSONAL) =
        Checkpoint(thread, listOf(row(thread = thread)), Cursor(HISTORY_LAST_EVENT, 37))

    protected fun thread(id: String = CHAT_PERSONAL): ConfirmedChat =
        Json.decodeFromString<ChatArchive>(
                """{"chatThreads":[{"id":"$id","projectId":"project-original","title":"History thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}]}""",
            )
            .chatThreads
            .single()

    protected suspend fun TestScope.withHistoryModel(
        service: ConversationHistoryService = TestHistoryService(),
        lease: ChatCacheStore.Lease = openLease(),
        wallMillis: () -> Long = System::currentTimeMillis,
        recentTimelineBudget: Long? = null,
        gates: List<CompletableDeferred<Unit>> = emptyList(),
        block: suspend (HistoryModel, ChatCacheStore.Lease) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        lease.use {
            val model =
                if (recentTimelineBudget == null)
                    HistoryModel(
                        service,
                        lease,
                        backgroundScope,
                        { true },
                        {},
                        {},
                        dispatcher,
                        wallMillis = wallMillis,
                    )
                else
                    HistoryModel(
                        service,
                        lease,
                        backgroundScope,
                        { true },
                        {},
                        {},
                        dispatcher,
                        wallMillis = wallMillis,
                        recentTimelineBudget = recentTimelineBudget,
                    )
            try {
                block(model, lease)
            } finally {
                gates.forEach { it.complete(Unit) }
                model.close()
            }
        }
    }

    protected fun openLease(
        store: ChatCacheStore = cache(),
        scope: WorkspaceIdentity = identity,
    ): ChatCacheStore.Lease = store.open(scope) { true }

    protected fun HistoryModel.openVisit(
        threadId: String = CHAT_PERSONAL,
    ): ConversationReadSession {
        open(thread(threadId))
        return beginCurrentVisit(threadId)
    }

    protected suspend fun HistoryModel.openReady(
        threadId: String = CHAT_PERSONAL,
    ): ConversationUiState {
        open(thread(threadId))
        return uiState.first { it.thread?.id == threadId && it.phase == HistoryPhase.Ready }
    }

    protected fun HistoryModel.beginCurrentVisit(
        threadId: String = CHAT_PERSONAL,
    ): ConversationReadSession = checkNotNull(beginVisit(threadId, uiState.value.generation))
}

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.Json

internal suspend fun HistoryModel.awaitPhase(
    phase: HistoryPhase,
): ConversationUiState = uiState.first { it.phase == phase }

internal suspend fun HistoryModel.denyWarmRead(baseline: HistoryWarmBaseline) =
    forgetWarmedHistory(baseline, httpError(403))

internal abstract class ConversationHistoryTestFixture : AppFilesFixture() {
    protected val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user", "session", "workspace", "member")

    protected fun row(
        id: String = HISTORY_LAST_EVENT,
        seq: Long = 37,
        thread: String = CHAT_PERSONAL,
        type: String = "output.message",
        payload: String = "{\"content\":\"reply\"}",
    ) = testHistoryEvent(id, seq, thread, type, payload)

    protected fun checkpoint(thread: String = CHAT_PERSONAL) =
        testHistoryCheckpoint(listOf(row(thread = thread)))

    protected fun thread(id: String = CHAT_PERSONAL): ConfirmedChat =
        Json.decodeFromString<ChatArchive>(
                """{"chatThreads":[{"id":"$id","projectId":"project-original","title":"History thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}]}""",
            )
            .chatThreads
            .single()

    protected suspend fun TestScope.withHistoryModel(
        service: ConversationHistoryService = TestHistoryService(),
        store: ChatCacheStore = testChatCacheStore(temporary.newFolder()),
        wallMillis: () -> Long = System::currentTimeMillis,
        block: suspend (HistoryModel, ChatCacheStore.Lease) -> Unit,
    ) = store.useCache {
        store
            .open(identity) { true }
            .use { lease ->
                val model =
                    HistoryModel(
                        service,
                        lease,
                        backgroundScope,
                        { true },
                        {},
                        {},
                        StandardTestDispatcher(testScheduler),
                        wallMillis = wallMillis,
                    )
                try {
                    block(model, lease)
                } finally {
                    model.close()
                }
            }
    }

    protected suspend fun HistoryModel.openReady(
        threadId: String = CHAT_PERSONAL,
    ): ConversationUiState {
        open(thread(threadId))
        return uiState.first { it.thread?.id == threadId && it.phase == HistoryPhase.Ready }
    }
}

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import ai.okou.android.chat.ConversationFollowup as Followup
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

internal fun emptyPage(cursor: Cursor): HistoryPage = HistoryPage(emptyList(), cursor, false)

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

    protected open class Service(
        var onThreadDetail: (suspend (String) -> ThreadDetail)? = null,
        var onSuggestFollowup: (suspend (String, String) -> Followup?)? = null,
    ) : TestChatService() {
        val requested = mutableListOf<Cursor>()
        val marked = CompletableDeferred<Unit>()
        var markCount = 0
        var threadStatus: Int? = null
        var rowsRead: suspend (String, Cursor) -> HistoryPage = { id, cursor ->
            if (cursor.seqId == 0L)
                HistoryPage(
                    listOf(testHistoryEvent(thread = id)),
                    Cursor(HISTORY_LAST_EVENT, 37),
                    false,
                )
            else emptyPage(cursor)
        }

        override suspend fun threadDetail(threadId: String): ThreadDetail {
            onThreadDetail?.let {
                return it(threadId)
            }
            threadStatus?.let { throw httpError(it) }
            return ThreadDetail(null)
        }

        override suspend fun historySnapshot(threadId: String): HistorySnapshot {
            threadStatus?.let { throw httpError(it, "CHAT_THREAD_NOT_FOUND") }
            throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")
        }

        override suspend fun historyRows(threadId: String, cursor: Cursor): HistoryPage {
            threadStatus?.let { throw httpError(it, "CHAT_THREAD_NOT_FOUND") }
            requested += cursor
            return rowsRead(threadId, cursor)
        }

        var onMarkRead: suspend () -> ReadState = { defaultMarkRead() }

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState =
            onMarkRead()

        fun defaultMarkRead(): ReadState {
            markCount++
            val _ = marked.complete(Unit)
            return ReadState(CHAT_DATE)
        }

        override suspend fun suggestFollowup(threadId: String, userEventId: String): Followup? {
            onSuggestFollowup?.let {
                return it(threadId, userEventId)
            }
            return super.suggestFollowup(threadId, userEventId)
        }
    }

    protected suspend fun TestScope.withHistoryModel(
        service: ConversationHistoryService = Service(),
        lease: ChatCacheStore.Lease = cache().open(identity) { true },
        onFailure: (Exception) -> Unit = {},
        onRead: () -> Unit = {},
        precedingReadWrite: (String) -> Job? = { null },
        wallMillis: () -> Long = System::currentTimeMillis,
        recentTimelineBudget: Long? = null,
        runUsageService: ConversationRunUsageService? = null,
        gates: List<CompletableDeferred<Unit>> = emptyList(),
        block: suspend (HistoryModel, ChatCacheStore.Lease) -> Unit,
    ): HistoryModel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var model: HistoryModel? = null
        try {
            val activeModel =
                if (recentTimelineBudget != null)
                    HistoryModel(
                        service,
                        lease,
                        backgroundScope,
                        { true },
                        onFailure,
                        onRead,
                        dispatcher,
                        precedingReadWrite = precedingReadWrite,
                        wallMillis = wallMillis,
                        recentTimelineBudget = recentTimelineBudget,
                        runUsageService = runUsageService,
                    )
                else
                    HistoryModel(
                        service,
                        lease,
                        backgroundScope,
                        { true },
                        onFailure,
                        onRead,
                        dispatcher,
                        precedingReadWrite = precedingReadWrite,
                        wallMillis = wallMillis,
                        runUsageService = runUsageService,
                    )
            model = activeModel
            block(activeModel, lease)
        } finally {
            for (gate in gates) {
                val _ = gate.complete(Unit)
            }
            model?.close()
            lease.close()
        }
        return checkNotNull(model)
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

    protected suspend fun HistoryModel.openReadyVisit() =
        openVisit().also { awaitPhase(HistoryPhase.Ready) }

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

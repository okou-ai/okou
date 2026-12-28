@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.httpError
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import ai.okou.android.testConfirmedChat
import ai.okou.android.testHistoryEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope

internal fun readService(
    onThreadDetail: suspend (String) -> ThreadDetail = { ThreadDetail(null) },
    beforeReply: suspend TestHistoryService.() -> Unit = {},
) =
    TestHistoryService(
            onThreadDetail = onThreadDetail,
            rowsRead = singlePageRowsRead { testHistoryEvent(thread = it, type = "run.completed") },
        )
        .apply { beforeMarkRead = beforeReply }

internal suspend fun TestScope.withHistoryModel(
    service: ConversationHistoryService,
    cache: ConversationHistoryCache = FakeConversationHistoryCache(),
    parentScope: CoroutineScope = backgroundScope,
    onFailure: (Exception) -> Unit = { throw AssertionError(it) },
    onRead: () -> Unit = {},
    precedingReadWrite: (String) -> Job? = { null },
    canConfirmCachedRead: (String, HistoryConfirmation) -> Boolean = { _, _ -> false },
    wallMillis: () -> Long = { testScheduler.currentTime },
    runUsageService: ConversationRunUsageService? = null,
    gates: List<CompletableDeferred<Unit>> = emptyList(),
    block: suspend (HistoryModel) -> Unit,
): HistoryModel {
    val model =
        HistoryModel(
            service = service,
            cache = cache,
            parentScope = parentScope,
            authorized = { true },
            onFailure = onFailure,
            onRead = onRead,
            dispatcher = StandardTestDispatcher(testScheduler),
            precedingReadWrite = precedingReadWrite,
            canConfirmCachedRead = canConfirmCachedRead,
            wallMillis = wallMillis,
            runUsageService = runUsageService,
            clock = testScheduler.timeSource,
        )
    try {
        block(model)
    } finally {
        gates.forEach { it.complete(Unit) }
        model.close()
    }
    return model
}

internal fun historyCheckpoint(threadId: String = CHAT_PERSONAL): HistoryCheckpoint {
    val row = testHistoryEvent(thread = threadId, payload = """{"content":"reply"}""")
    return HistoryCheckpoint(threadId, listOf(row), HistoryCursor(row.id, row.seqId))
}

internal val HistoryModel.state: ConversationUiState
    get() = uiState.value

internal suspend fun HistoryModel.awaitPhase(phase: HistoryPhase) = uiState.first {
    it.phase == phase
}

internal suspend fun HistoryModel.openReady(threadId: String = CHAT_PERSONAL): ConversationUiState {
    open(testConfirmedChat(threadId))
    return uiState.first { it.thread?.id == threadId && it.phase == HistoryPhase.Ready }
}

internal suspend fun HistoryModel.refreshReady(): ConversationUiState {
    refresh()
    return awaitPhase(HistoryPhase.Ready)
}

internal fun HistoryModel.beginCurrentVisit(threadId: String = CHAT_PERSONAL) =
    checkNotNull(beginVisit(threadId, state.generation))

internal suspend fun HistoryModel.denyWarmRead(cache: ConversationHistoryCache, threadId: String) {
    val request = cache.beginHistoryRead(threadId)
    val cursor = cache.loadHistory(threadId)?.checkpoint?.cursor
    forgetWarmedHistory(HistoryWarmBaseline(threadId, cursor, request), httpError(403))
}

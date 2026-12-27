@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatListApiFixture as ChatApi
import ai.okou.android.auth.*
import androidx.lifecycle.*
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*

internal class TestGate(count: Int = 1) {
    private val remaining = AtomicInteger(count)
    private val entered = CountDownLatch(count)
    private val signal = CompletableDeferred<Unit>()
    private val release = CountDownLatch(1)
    private val answered = CountDownLatch(count)

    fun hold(timeoutSeconds: Long = 5) = hold(timeoutSeconds) {}

    fun <T> hold(timeoutSeconds: Long = 5, reply: () -> T): T {
        if (remaining.decrementAndGet() <= 0) signal.complete(Unit)
        entered.countDown()
        check(release.await(timeoutSeconds, TimeUnit.SECONDS))
        answered.countDown()
        return reply()
    }

    suspend fun awaitEntered() = signal.await()

    fun awaitEnteredBlocking() = assertTrue(entered.await(5, TimeUnit.SECONDS))

    fun open() = release.countDown()

    fun awaitAnswered() = assertTrue(answered.await(5, TimeUnit.SECONDS))
}

internal suspend fun withGate(
    count: Int = 1,
    onFinally: () -> Unit = {},
    block: suspend (TestGate) -> Unit,
) {
    val gate = TestGate(count)
    try {
        block(gate)
    } finally {
        try {
            onFinally()
        } finally {
            gate.open()
        }
    }
}

internal class ReadyChatListModel(
    val scope: TestScope,
    val api: ChatApi,
    val model: ChatListModel,
    val history: ConversationHistoryModel,
    val warming: ChatHistoryWarming,
    val realtime: TestRealtimeService,
    val updates: ChatUpdatesModel,
    val owners: ViewModelStore,
    val cache: ChatCacheStore,
    val workspaceCache: ChatCacheStore.Lease,
    val directory: File,
    val errors: MutableList<Exception>,
    val allowed: AtomicBoolean,
) {
    fun runCurrent() = scope.runCurrent()

    inline fun runStep(action: () -> Unit) = scope.runStep(action)

    fun thread(id: String) = model.uiState.value.threads.single { it.id == id }

    suspend fun openAndAwait(
        id: String,
        phase: HistoryPhase = HistoryPhase.Ready,
    ): ConversationUiState {
        history.open(thread(id))
        return history.uiState.first { it.phase == phase }
    }

    suspend fun awaitWarming(afterRevision: Long, phase: ChatReadPhase = ChatReadPhase.Ready) =
        warming.state.first { it.revision > afterRevision && it.phase == phase }
}

internal fun withReadyChatListModel(
    directory: File,
    prepare: (ChatApi) -> Unit = {},
    warmingService: (ChatHistoryWarmingService) -> ChatHistoryWarmingService = { it },
    historyService: (ConversationHistoryService) -> ConversationHistoryService = { it },
    onError: ((Exception) -> Unit)? = null,
    expectFailure: Boolean = false,
    refreshMetadata: Boolean = false,
    block: suspend ReadyChatListModel.() -> Unit,
) = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    withTestMain(dispatcher) {
        val jobs = mutableListOf<Job>()
        ChatCacheStore(ApplicationProvider.getApplicationContext(), directory, dispatcher)
            .useCache { cache ->
                try {
                    ChatApi().use { api ->
                        prepare(api)
                        val owners = ViewModelStore()
                        try {
                            val errors = mutableListOf<Exception>()
                            val allowed = AtomicBoolean(true)
                            val realtime = TestRealtimeService()
                            val onFailure: (Exception) -> Unit = onError ?: { errors += it }
                            val lease = owners.openChatCache(cache, api.identity, allowed::get)
                            val (model, history) =
                                owners.workspaceChats(
                                    api.service.chatList,
                                    historyService(api.service.conversation),
                                    lease,
                                    api.identity,
                                    allowed::get,
                                    onFailure,
                                    dispatcher,
                                    { testScheduler.currentTime },
                                )
                            jobs += model.viewModelScope.coroutineContext.job
                            jobs += history.viewModelScope.coroutineContext.job
                            val warming =
                                owners.openHistoryWarming(
                                    warmingService(api.service.historyWarming),
                                    lease,
                                    model,
                                    history,
                                    allowed::get,
                                    onFailure,
                                    dispatcher,
                                )
                            jobs += warming.viewModelScope.coroutineContext.job
                            val workspace = WorkspaceRealtime()
                            owners.put("realtime", workspace)
                            jobs += workspace.viewModelScope.coroutineContext.job
                            val updates =
                                workspace.attach(
                                    realtime,
                                    model,
                                    history,
                                    warming,
                                    allowed::get,
                                    onFailure,
                                    onDraftChanged = {},
                                    onNotificationsMayBeRead = {},
                                )
                            suspend fun awaitListReady(projects: Boolean = false) =
                                model.uiState.first {
                                    it.listPhase == ChatReadPhase.Ready &&
                                        it.indicatorsPhase == ChatReadPhase.Ready &&
                                        (!projects || it.projectsPhase == ChatReadPhase.Ready)
                                }
                            suspend fun awaitHistoryReady(detail: Boolean = false) =
                                history.uiState.first {
                                    it.phase == HistoryPhase.Ready &&
                                        (!detail || it.detailPhase == ChatReadPhase.Ready)
                                }
                            fun openPersonal() =
                                history.open(
                                    model.uiState.value.threads.single { it.id == CHAT_PERSONAL },
                                )
                            if (refreshMetadata) {
                                runStep { updates.foreground(true) }
                                awaitListReady()
                                model.refreshMetadata()
                                awaitListReady(projects = true)
                                openPersonal()
                                awaitHistoryReady(detail = true)
                                warming.state.first { it.phase == ChatReadPhase.Ready }
                                runCurrent()
                            } else {
                                model.refresh()
                                awaitListReady()
                                openPersonal()
                                awaitHistoryReady()
                                runStep { updates.foreground(true) }
                                warming.state.first { it.phase == ChatReadPhase.Ready }
                                awaitListReady()
                                runStep { awaitHistoryReady() }
                            }
                            ReadyChatListModel(
                                    this,
                                    api,
                                    model,
                                    history,
                                    warming,
                                    realtime,
                                    updates,
                                    owners,
                                    cache,
                                    lease,
                                    directory,
                                    errors,
                                    allowed,
                                )
                                .block()
                            if (!expectFailure && onError == null)
                                assertTrue(errors.toString(), errors.isEmpty())
                        } finally {
                            owners.clear()
                        }
                    }
                } finally {
                    drainScopeJobs(jobs)
                }
            }
    }
}

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.auth.*
import androidx.compose.runtime.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import org.junit.*
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS")
internal abstract class ConversationRouteTestFixture : ActivityFileFixture() {
    protected val owners = ViewModelStore()
    protected val fixture = ChatListApiFixture()
    protected var cache: ChatCacheStore? = null
    private val trackedJobs = mutableListOf<Job>()

    protected fun scrollEventId(sequence: Long) =
        "aaaaaaaa-aaaa-4aaa-8aaa-${sequence.toString().padStart(12, '0')}"

    protected fun scrollEventId(sequence: Int) = scrollEventId(sequence.toLong())

    protected fun createChatModels(
        wallMillis: () -> Long = System::currentTimeMillis,
    ): WorkspaceChatModels = compose.runOnUiThread {
        val storage = ChatCacheStore(compose.activity.application, temporary.newFolder())
        cache = storage
        owners
            .workspaceChats(
                fixture.service.chatList,
                fixture.service.conversation,
                owners.openChatCache(storage, fixture.identity),
                fixture.identity,
                { true },
                {},
                wallMillis = wallMillis,
            )
            .also {
                it.list.viewModelScope.coroutineContext[Job]?.let(trackedJobs::add)
                it.history.viewModelScope.coroutineContext[Job]?.let(trackedJobs::add)
                it.list.refresh()
            }
    }

    protected fun createRunControlsModel(
        history: ConversationHistoryModel,
        service: RunControlService = fixture.service.conversation,
    ): RunControlsModel = compose.runOnUiThread {
        owners
            .testModel {
                RunControlsModel(
                    service,
                    RunControlOwners(),
                    fixture.identity,
                    history,
                    { true },
                    {},
                )
            }
            .also { it.viewModelScope.coroutineContext[Job]?.let(trackedJobs::add) }
    }

    protected fun openRoute(
        threadId: String = CHAT_PERSONAL,
        waitForIdle: Boolean = false,
        content: @Composable (WorkspaceChatModels, State<ChatListUiState>) -> Unit,
    ): WorkspaceChatModels {
        val model = createChatModels()
        compose.setContent {
            val list = model.list.uiState.collectAsStateWithLifecycle()
            content(model, list)
        }
        awaitOpen(model, threadId)
        if (waitForIdle) compose.waitForIdle()
        return model
    }

    protected fun awaitOpen(model: WorkspaceChatModels, threadId: String = CHAT_PERSONAL) {
        waitIdle { model.list.uiState.value.listPhase == ChatReadPhase.Ready }
        onIdle { model.history.open(model.list.uiState.value.threads.single { it.id == threadId }) }
        waitIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
    }

    protected open fun beforeClose() = Unit

    private fun awaitCleared(): Boolean = trackedJobs.all(Job::isCompleted)

    @After
    fun close() =
        runAllCleanups(
            { beforeClose() },
            { compose.runOnUiThread { owners.clear() } },
            {
                if (!awaitCleared()) waitMainIdle { awaitCleared() }
            },
            { cache?.let { runBlocking { it.close() } } },
            { fixture.close() },
        )
}

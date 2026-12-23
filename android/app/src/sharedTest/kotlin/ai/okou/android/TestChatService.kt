package ai.okou.android

import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.CreatedThread
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.api.generated.ProjectSnapshot
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ReorderProjectRequest
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.chat.AssistantRecoveryService
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatHistoryWarmingService
import ai.okou.android.chat.ChatListService
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ConversationHistoryService
import ai.okou.android.chat.HistoryBatch
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chat.InputObservation
import ai.okou.android.chat.RealtimePhase
import ai.okou.android.chat.RealtimeService
import ai.okou.android.chat.RealtimeSnapshot
import ai.okou.android.chat.RunOutputSignal
import ai.okou.android.chat.RunOutputTarget
import ai.okou.android.chat.SearchArtifactPage
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.WorkspaceSearchService
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.settings.ModelAccountSubscriptions
import ai.okou.android.settings.SubscriptionResetResult
import ai.okou.android.settings.UserModelCatalog
import ai.okou.android.settings.WorkspaceBillingSummary
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/** A single external backend for fixtures that simulate a whole workspace. */
interface TestChatBackend : ChatListService, ConversationHistoryService, ChatHistoryWarmingService

/** Empty external workspace data for shell/preferences tests. */
open class TestChatService : TestChatBackend {
    override suspend fun historyCatchUp(cursors: Map<String, HistoryCursor>) =
        HistoryBatch(cursors.mapValues { emptyList() }, emptyList())

    override suspend fun historySnapshot(threadId: String): HistorySnapshot =
        error("Unexpected history request")

    override suspend fun historyArchive(url: String): List<HistoryEvent> =
        error("Unexpected history archive")

    override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage =
        error("Unexpected history tail")

    override suspend fun threadDetail(threadId: String): ThreadDetail =
        error("Unexpected thread detail")

    override suspend fun markRead(threadId: String, throughEventId: String?): ReadState =
        error("Unexpected mark read")

    override suspend fun markUnread(threadId: String): ReadState = error("Unexpected mark unread")

    override suspend fun markAllRead(): Unit = error("Unexpected mark all read")

    override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String): Unit =
        error("Unexpected mute change")

    override suspend fun setArchived(threadId: String, archived: Boolean, eventId: String): Unit =
        error("Unexpected archive change")

    override suspend fun deleteThread(threadId: String, eventId: String): Unit =
        error("Unexpected deletion")

    override suspend fun createProject(
        projectId: String,
        name: String,
        fromThreadId: String?,
    ): ConfirmedProject = error("Unexpected Project creation")

    override suspend fun projectDetail(projectId: String): ConfirmedProject =
        error("Unexpected Project lookup")

    override suspend fun renameProject(
        projectId: String,
        name: String,
        eventId: String,
    ): ConfirmedProject = error("Unexpected Project rename")

    override suspend fun setProjectArchived(
        projectId: String,
        archived: Boolean,
        eventId: String,
    ): Unit = error("Unexpected Project archive change")

    override suspend fun reorderProject(projectId: String, request: ReorderProjectRequest): Unit =
        error("Unexpected Project reorder")

    override suspend fun moveThreadToProject(
        threadId: String,
        projectId: String?,
        eventId: String,
    ): Unit = error("Unexpected Project move")

    override suspend fun deleteProject(projectId: String, eventId: String): Unit =
        error("Unexpected Project deletion")

    override suspend fun renameThread(threadId: String, title: String, eventId: String): Unit =
        error("Unexpected rename")

    override suspend fun setThreadModel(threadId: String, request: SetThreadModelRequest): Unit =
        error("Unexpected model change")

    override suspend fun setPinned(threadId: String, pinOrder: String?, eventId: String): Unit =
        error("Unexpected pin change")

    override suspend fun reorderPinnedThread(
        threadId: String,
        pinOrder: String,
        eventId: String,
    ): Unit = error("Unexpected pin reorder")

    override suspend fun chatSnapshot() =
        Json.decodeFromString<ChatSnapshot>(
            """{"chatThreads":[],"latestEventId":null,"latestSeqId":null}""",
        )

    override suspend fun chatArchive(url: String): ChatArchive = error("Unexpected archive request")

    override suspend fun chatEvents(since: Long?) = ChatEvents(emptyList(), false)

    override suspend fun indicators() = Indicators(emptyMap(), emptyMap())

    override suspend fun projectSnapshot() =
        Json.decodeFromString<ProjectSnapshot>(
            """{"projects":[],"latestEventId":null,"latestSeqId":0}""",
        )

    override suspend fun projectArchive(url: String): ProjectArchive =
        error("Unexpected archive request")

    override suspend fun projectEvents(since: Long) = ProjectEvents(emptyList(), false)
}

internal object EmptyWorkspaceSearchService : WorkspaceSearchService {
    override suspend fun searchMessages(keyword: String, htmlPreviewEnabled: Boolean) =
        emptyList<SearchMessageHit>()

    override suspend fun searchArtifacts(keyword: String) = SearchArtifactPage(emptyList(), null)
}

class TestAssistantRecoveryService : AssistantRecoveryService {
    override suspend fun userModels(): UserModelCatalog =
        error("No recovery backend in this fixture")

    override suspend fun recoverySubscriptions(): ModelAccountSubscriptions =
        error("No recovery backend in this fixture")

    override suspend fun recoveryBilling(): WorkspaceBillingSummary =
        error("No recovery backend in this fixture")

    override suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): SubscriptionResetResult = error("No recovery backend in this fixture")
}

/** Existing shell/auth fixtures do not expose a remote text-write capability. */
open class TestChatComposerService(
    private val onSend: suspend (SendRequestVariant1) -> AcceptedInput = {
        error("No command backend in this fixture")
    },
) : ChatComposerService {
    override suspend fun workspaceSkills(
        projectId: String,
    ): ai.okou.android.api.generated.WorkspaceSkills = error("No workspace skills in this fixture")

    override suspend fun newChatReady(): Boolean = false

    override suspend fun composerDraft(target: ServerDraftTarget): ComposerDraft =
        plainDraftDocument("")

    override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) =
        error("No draft backend in this fixture")

    override suspend fun createThread(request: CreateThreadRequest): CreatedThread =
        error("No command backend in this fixture")

    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput = onSend(request)

    override suspend fun sendFirstInput(request: SendRequestVariant4): AcceptedInput =
        error("No command backend in this fixture")

    override suspend fun observeInput(threadId: String, eventId: String): InputObservation =
        error("No command backend in this fixture")
}

class RecordingChatComposerService(
    var send: suspend () -> Unit = {},
    var observe: suspend (threadId: String, eventId: String) -> InputObservation =
        { threadId, eventId ->
            InputObservation(threadId, eventId, null)
        },
) : TestChatComposerService() {
    val writes = mutableListOf<SendRequestVariant1>()
    val observations = mutableListOf<Pair<String, String>>()

    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
        writes += request
        send()
        return AcceptedInput(checkNotNull(request.threadId))
    }

    override suspend fun observeInput(threadId: String, eventId: String): InputObservation {
        observations += threadId to eventId
        return observe(threadId, eventId)
    }
}

/** Controlled external SDK observations; production HTTP/cache/state owners remain installed. */
class TestRealtimeService : RealtimeService {
    val snapshot = MutableStateFlow(RealtimeSnapshot(RealtimePhase.Connected))
    val opened = AtomicInteger()
    val closed = AtomicInteger()
    val target = MutableStateFlow<RunOutputTarget?>(null)
    private val chunks = Channel<Pair<RunOutputTarget, RunOutputSignal>>(64)

    override suspend fun observeRealtime(
        target: StateFlow<RunOutputTarget?>,
        output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
        observe: suspend (RealtimeSnapshot) -> Unit,
    ): Nothing {
        opened.incrementAndGet()
        try {
            coroutineScope {
                launch { target.collect { this@TestRealtimeService.target.value = it } }
                launch { for ((owner, signal) in chunks) output(owner, signal) }
                var revision = -1L
                snapshot.collect {
                    val next = if (it.revision == revision) it.copy(changes = ChatChanges()) else it
                    revision = it.revision
                    observe(next)
                }
            }
        } finally {
            this.target.value = null
            closed.incrementAndGet()
        }
    }

    fun output(signal: RunOutputSignal) {
        check(chunks.trySend(checkNotNull(target.value) to signal).isSuccess)
    }

    fun invalidate(changes: ChatChanges = ChatChanges(resync = true)) {
        snapshot.value =
            snapshot.value.copy(revision = snapshot.value.revision + 1, changes = changes)
    }
}

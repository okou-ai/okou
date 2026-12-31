package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.continuousRetryDelays
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.nextContinuousRetryIndex
import ai.okou.android.api.retryAfterDelayMillis
import ai.okou.android.api.retryAfterSeconds
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.contentReadCacheIsStale
import ai.okou.android.markContentReadStart
import ai.okou.android.monotonicTimeSource
import ai.okou.android.nextPaneFeedbackOrder
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

private const val listRetryProgressThreshold = 3
private const val unreadSnapshotRenewalMillis = 30_000L

enum class ChatListReadFailure {
    Retrying,
    NeedsRetry,
}

enum class ChatListFilter {
    Inbox,
    Unread,
    Archived,
    Muted,
}

data class PreparedChatList(
    val identity: WorkspaceIdentity,
    val saved: CachedChats,
    val rows: ReplayedChats,
)

internal class ChatMarkAllReadFailure {
    val feedbackOrder = nextPaneFeedbackOrder()
}

internal class ChatReadIntent(
    val action: ChatRowAction,
    val through: String?,
    val undoRequest: ChatRowUndo? = null,
    val verifyingUnread: Boolean = action == ChatRowAction.MarkUnread,
) {
    // Indicators use the server's fixed-width UTC ISO timestamps.
    // A locally marked unread row can still lack a server watermark on the next action.
    fun isUnread(serverUnreadAt: String?): Boolean =
        action == ChatRowAction.MarkUnread ||
            (through != null && serverUnreadAt != null && serverUnreadAt > through)
}

internal data class ChatPinOrderLock(val projectId: String?, val moveTargetId: String? = null) {
    val blocksUnpin: Boolean
        get() = moveTargetId != null
}

internal class ChatRowActionFailure(
    val action: ChatRowAction,
    val connectionFailed: Boolean = false,
    val conversationId: String? = null,
    val feedbackWorkflowId: String? = null,
    val feedbackInSearch: Boolean = false,
    val renameThreadId: String? = null,
    val renameEventId: String? = null,
    val fromUndo: Boolean = false,
) {
    val feedbackOrder = nextPaneFeedbackOrder()
    val feedbackConversationId: String?
        get() = conversationId.takeUnless { action == ChatRowAction.Delete }
}

@ConsistentCopyVisibility
data class RenameSubmission internal constructor(val eventId: String, val name: String)

internal enum class ChatUndoPhase {
    Offered,
    Applying,
}

@ConsistentCopyVisibility
data class ChatRowUndo
internal constructor(
    val threadId: String,
    val action: ChatRowAction,
    internal val sequence: Long,
    internal val phase: ChatUndoPhase = ChatUndoPhase.Offered,
    internal val fromConversation: Boolean = false,
) {
    val isApplying: Boolean
        get() = phase == ChatUndoPhase.Applying

    internal val inverse: ChatRowAction
        get() =
            when (action) {
                ChatRowAction.Archive -> ChatRowAction.Unarchive
                ChatRowAction.Unarchive -> ChatRowAction.Archive
                ChatRowAction.MarkRead -> ChatRowAction.MarkUnread
                else -> error("Chat action cannot be undone")
            }
}

@ConsistentCopyVisibility
data class ChatListUiState
internal constructor(
    val threads: List<ConfirmedChat> = emptyList(),
    val listPhase: ChatReadPhase = ChatReadPhase.Idle,
    val listReadFailure: ChatListReadFailure? = null,
    val draftListReadOrder: Long = 0,
    val listSkeletonStartedAt: TimeMark? = null,
    val listRetryProgressVisible: Boolean = false,
    internal val listRefreshFailureOrder: Long? = null,
    val confirmedAt: Long? = null,
    val source: ChatListSource? = null,
    val projectList: ProjectListUiState = ProjectListUiState(),
    val indicators: Indicators? = null,
    val indicatorsPhase: ChatReadPhase = ChatReadPhase.Idle,
    internal val indicatorsNonRetryableFailure: Boolean = false,
    internal val indicatorsConfirmedAt: Long? = null,
    internal val indicatorsSkeletonStartedAt: TimeMark? = null,
    internal val indicatorsRefreshFailureOrder: Long? = null,
    val filter: ChatListFilter = ChatListFilter.Inbox,
    val pendingRowActions: Map<String, ChatRowAction> = emptyMap(),
    internal val activePinOrderLocks: Map<String, ChatPinOrderLock> = emptyMap(),
    internal val inFlightProjectMoves: Map<String, Set<String>> = emptyMap(),
    internal val rowActionFailures: List<ChatRowActionFailure> = emptyList(),
    internal val confirmedRenameIds: Map<String, String> = emptyMap(),
    internal val conversationModelEdits: Map<String, ConversationModelEdits> = emptyMap(),
    val rowUndo: ChatRowUndo? = null,
    internal val conversationUndo: ChatRowUndo? = null,
    val markingAllRead: Boolean = false,
    internal val markAllReadFailures: List<ChatMarkAllReadFailure> = emptyList(),
    internal val cachedUnread: CachedUnread? = null,
    internal val readIntents: Map<String, ChatReadIntent> = emptyMap(),
    internal val automaticReadIntents: Map<String, ChatReadIntent> = emptyMap(),
    val confirmedThreads: List<ConfirmedChat> = emptyList(),
    val threadsByRecency: List<ConfirmedChat> = emptyList(),
    val acceptedNewChats: List<ProvisionalChat> = emptyList(),
    val confirmationRevision: Long = 0,
) {
    constructor(
        threads: List<ConfirmedChat> = emptyList(),
        listPhase: ChatReadPhase = ChatReadPhase.Idle,
        listReadFailure: ChatListReadFailure? = null,
        draftListReadOrder: Long = 0,
        listSkeletonStartedAt: TimeMark? = null,
        listRetryProgressVisible: Boolean = false,
        confirmedAt: Long? = null,
        source: ChatListSource? = null,
        projectList: ProjectListUiState = ProjectListUiState(),
        indicators: Indicators? = null,
        indicatorsPhase: ChatReadPhase = ChatReadPhase.Idle,
        filter: ChatListFilter = ChatListFilter.Inbox,
        pendingRowActions: Map<String, ChatRowAction> = emptyMap(),
        markingAllRead: Boolean = false,
        confirmedThreads: List<ConfirmedChat> = emptyList(),
        threadsByRecency: List<ConfirmedChat> = emptyList(),
        acceptedNewChats: List<ProvisionalChat> = emptyList(),
    ) : this(
        threads = threads,
        listPhase = listPhase,
        listReadFailure = listReadFailure,
        draftListReadOrder = draftListReadOrder,
        listSkeletonStartedAt = listSkeletonStartedAt,
        listRetryProgressVisible = listRetryProgressVisible,
        listRefreshFailureOrder = null,
        confirmedAt = confirmedAt,
        source = source,
        projectList = projectList,
        indicators = indicators,
        indicatorsPhase = indicatorsPhase,
        indicatorsNonRetryableFailure = false,
        indicatorsConfirmedAt = null,
        indicatorsSkeletonStartedAt = null,
        indicatorsRefreshFailureOrder = null,
        filter = filter,
        pendingRowActions = pendingRowActions,
        activePinOrderLocks = emptyMap(),
        inFlightProjectMoves = emptyMap(),
        rowActionFailures = emptyList(),
        confirmedRenameIds = emptyMap(),
        conversationModelEdits = emptyMap(),
        rowUndo = null,
        conversationUndo = null,
        markingAllRead = markingAllRead,
        markAllReadFailures = emptyList(),
        cachedUnread = null,
        readIntents = emptyMap(),
        automaticReadIntents = emptyMap(),
        confirmedThreads = confirmedThreads,
        threadsByRecency = threadsByRecency,
        acceptedNewChats = acceptedNewChats,
        confirmationRevision = 0,
    )

    val projects: List<ConfirmedProject>
        get() = projectList.rows

    val projectsPhase: ChatReadPhase
        get() = projectList.phase

    val projectsSource: ChatListSource?
        get() = projectList.source

    val hasRowActionFailures: Boolean
        get() = rowActionFailures.isNotEmpty()

    internal val renamingProjectId: String?
        get() = projectList.renamingId

    internal val projectRenameRejection: ProjectRenameRejection?
        get() = projectList.renameRejection

    fun conversationModelEdits(threadId: String): ConversationModelEdits? =
        conversationModelEdits[threadId]

    fun hasPendingModelSwitch(threadId: String): Boolean =
        conversationModelEdits[threadId]?.hasPendingModelSwitch == true

    /** Hide unconfirmed provisional project children and their placeholder projects from lists. */
    fun withoutHiddenProjectEntries(
        hiddenProjectIds: Set<String>,
        hiddenThreadIds: Set<String>,
    ): ChatListUiState =
        if (hiddenProjectIds.isEmpty() && hiddenThreadIds.isEmpty()) this
        else
            copy(
                threads = threads.filterNot { it.id in hiddenThreadIds },
                projectList =
                    projectList.copy(rows = projects.filterNot { it.id in hiddenProjectIds }),
            )

    /** Confirmed project workspace eligible for skills for an existing chat or new-chat target. */
    fun skillWorkspaceProject(
        threadId: String?,
        destinationProjectId: String?,
    ): ConfirmedProject? {
        val projectId =
            if (threadId == null) destinationProjectId
            else {
                if (threadId in inFlightProjectMoves) return null
                confirmedThreads.firstOrNull { it.id == threadId }?.projectId
            }
        if (projectId == null || projectList.isDeleting(projectId)) return null
        // Archiving removes a new chat destination, but keeps existing conversations accessible.
        return projects.firstOrNull {
            it.id == projectId && (threadId != null || it.archived != true)
        }
    }
}

internal fun ChatListUiState.withRowFailure(failure: ChatRowActionFailure): ChatListUiState =
    copy(rowActionFailures = rowActionFailures + failure)

private fun ChatListUiState.withoutListDeleteFailures(inSearch: Boolean): ChatListUiState {
    val remaining = rowActionFailures.filterNot {
        it.action == ChatRowAction.Delete &&
            it.feedbackWorkflowId == null &&
            it.feedbackInSearch == inSearch
    }
    return if (remaining.size == rowActionFailures.size) this
    else copy(rowActionFailures = remaining)
}

internal fun ChatListUiState.canRenameProject(projectId: String): Boolean =
    projectList.canRename(projectId)

internal fun ChatListUiState.canDeleteProject(projectId: String): Boolean =
    projectList.canDelete(projectId) && inFlightProjectMoves.values.none { projectId in it }

internal fun ChatListUiState.projectMoveDestinations(
    thread: ConfirmedChat,
): List<ConfirmedProject> = projects.filter { it.id != thread.projectId && it.archived != true }

private fun ChatListUiState.canMoveProject(thread: ConfirmedChat): Boolean {
    if (projectsSource == null) return false
    if (projectList.pendingDeletes.isEmpty() && projectList.confirmedDeleteIds.isEmpty())
        return true
    if (thread.projectId?.let(projectList::isDeleting) == true) return false
    // Optimistic detachment can hide the source until the chat feed confirms the move.
    val confirmedProjectId = confirmedThreads.firstOrNull { it.id == thread.id }?.projectId
    return confirmedProjectId == null || !projectList.isDeleting(confirmedProjectId)
}

val ChatListUiState.displayUnreadAt: Map<String, String>?
    get() = indicators?.unreadAt ?: cachedUnread?.unreadAt

val ChatListUiState.waitingForUnreadIndicators: Boolean
    get() {
        if (filter != ChatListFilter.Unread || displayUnreadAt != null) return false
        if (readIntents.isEmpty()) return true
        return chatListGroups(this).none { it.threads.isNotEmpty() }
    }

internal val ChatListUiState.hasUsableList: Boolean
    get() = confirmedAt != null && !waitingForUnreadIndicators

internal fun ChatListUiState.needsProjectsToConfirmEmptyInbox(
    provisionalChats: List<ProvisionalChat>,
): Boolean =
    filter == ChatListFilter.Inbox &&
        projectsSource == null &&
        projects.isEmpty() &&
        threads.none { !it.archived && it.hidden != true } &&
        provisionalChats.none { provisional -> threads.none { it.id == provisional.threadId } }

private fun ChatListUiState.clearRefreshFailures() =
    copy(
        listRefreshFailureOrder = null,
        indicatorsRefreshFailureOrder = null,
        projectList = projectList.copy(refreshFailureOrder = null, organizationFailure = null),
    )

fun ChatListUiState.isUnread(threadId: String): Boolean {
    if (indicators?.threads?.get(threadId) == IndicatorsThreadsValue.ACTIVE) return false
    val serverUnreadAt = displayUnreadAt?.get(threadId)
    val manual = readIntents[threadId]
    if (manual?.action == ChatRowAction.MarkUnread) return true
    val unread = manual?.isUnread(serverUnreadAt) ?: (serverUnreadAt != null)
    return unread && automaticReadIntents[threadId]?.isUnread(serverUnreadAt) != false
}

fun ChatListUiState.canConfirmCachedRead(
    threadId: String,
    boundary: HistoryReadBoundary?,
): Boolean {
    if (boundary == null) return false
    if (readIntents[threadId]?.action == ChatRowAction.MarkUnread) return false
    if (!isUnread(threadId)) return false
    val serverUnreadAt = displayUnreadAt?.get(threadId) ?: return false
    return boundary.watermark >= serverUnreadAt
}

fun ChatListUiState.unreadChatIds(): Set<String> {
    val serverUnread = displayUnreadAt.orEmpty().keys
    if (readIntents.isEmpty() && automaticReadIntents.isEmpty()) return serverUnread
    return serverUnread.toMutableSet().apply {
        for (id in readIntents.keys + automaticReadIntents.keys) {
            if (isUnread(id)) add(id) else remove(id)
        }
    }
}

fun ChatListUiState.projectUnreadChatIds(
    unreadIds: Set<String> = unreadChatIds(),
): Set<String> {
    if (unreadIds.isEmpty()) return unreadIds
    val cutoffs = projectUnreadCutoffs()
    if (projectList.archivingProjectId == null && cutoffs.isEmpty()) return unreadIds
    val result = unreadIds.toMutableSet()
    // Replay emits one row per ID. A retained unread also resolves a candidate.
    var remaining = unreadIds.size
    for (thread in threads) {
        if (thread.id !in unreadIds) continue
        if (!countsAsProjectUnread(thread, cutoffs[thread.projectId])) result.remove(thread.id)
        if (--remaining == 0) break
    }
    return result
}

private fun ChatListUiState.projectUnreadCutoffs(): Map<String, Long> {
    if (projects.none { it.lastArchivedAt != null }) return emptyMap()
    return buildMap {
        for (project in projects) {
            project.lastArchivedAt?.let { put(project.id, chatTime(it)) }
        }
    }
}

private fun ChatListUiState.countsAsProjectUnread(
    thread: ConfirmedChat?,
    cutoff: Long?,
): Boolean {
    val projectId = thread?.projectId ?: return true
    // While archiving, hide the summary until the Project stream supplies the cutoff.
    if (projectId == projectList.archivingProjectId) return false
    if (cutoff == null) return true
    return displayUnreadAt?.get(thread.id)?.let { chatTime(it) > cutoff } == true
}

// A synchronized network rank scope stays usable across refreshes and retryable failures.
private fun ChatListUiState.canOrderPins(projectId: String?, project: ConfirmedProject?): Boolean =
    source == ChatListSource.Network &&
        projectsSource != null &&
        (projectId == null || project != null) &&
        activePinOrderLocks.values.none { it.projectId == projectId }

/** Resolve the menu selection against the current snapshot before claiming the project lock. */
private fun ChatListUiState.pinOrderLock(index: Int, action: ChatRowAction): ChatPinOrderLock? {
    val thread = threads[index]
    val projectId = thread.projectId
    val project = projectId?.let { id -> projects.firstOrNull { it.id == id } }
    if (!canOrderPins(projectId, project)) return null
    val cutoff =
        if (filter == ChatListFilter.Unread) project?.lastArchivedAt?.let(::chatTime) else null
    fun visible(row: ConfirmedChat) =
        row.matchesFilter(filter, project?.archived == true) {
            // Mirror unreadChatIds for this row without materializing the workspace's unread set.
            val unread =
                if (row.id in readIntents || row.id in automaticReadIntents) isUnread(row.id)
                else displayUnreadAt?.containsKey(row.id) == true
            unread && countsAsProjectUnread(row, cutoff)
        }
    if (!visible(thread)) return null
    if (action == ChatRowAction.Pin) {
        return if (thread.pinnedAt == null) ChatPinOrderLock(projectId) else null
    }
    if (thread.pinnedAt == null) return null
    // Replay puts every pin first. Other projects and filtered pins can separate visible neighbors.
    val step = if (action == ChatRowAction.MovePinUp) -1 else 1
    var next = index + step
    while (next in threads.indices) {
        val row = threads[next]
        if (row.pinnedAt == null) break
        if (row.projectId == projectId && visible(row)) {
            return ChatPinOrderLock(projectId, row.id)
        }
        next += step
    }
    return null
}

/**
 * What a chat's menu offers, in iOS `ChatThreadMenu`'s order. Inbox rows can set
 * [includeProjectMove] to false to defer checking confirmed membership until Manage chat opens.
 */
fun ChatListUiState.rowActions(
    thread: ConfirmedChat,
    group: ChatListGroup? = null,
    index: Int = -1,
    includeProjectMove: Boolean = true,
): List<ChatRowAction> = buildList {
    if (source != null) {
        val pinned = thread.pinnedAt != null
        val pinReorderActive =
            activePinOrderLocks.values.any { it.projectId == thread.projectId && it.blocksUnpin }
        if (pinned && !pinReorderActive) add(ChatRowAction.Unpin)
        if (group != null && canOrderPins(group.projectId, group.project)) {
            if (!pinned) add(ChatRowAction.Pin)
            else {
                if (group.pinNeighbor(index, -1) != null) add(ChatRowAction.MovePinUp)
                if (group.pinNeighbor(index, 1) != null) add(ChatRowAction.MovePinDown)
            }
        }
    }
    if (source != null) {
        add(ChatRowAction.Rename)
        if (includeProjectMove && canMoveProject(thread)) add(ChatRowAction.MoveProject)
        add(if (thread.muted == true) ChatRowAction.Unmute else ChatRowAction.Mute)
    }
    if (displayUnreadAt != null && thread.muted != true) {
        add(if (isUnread(thread.id)) ChatRowAction.MarkRead else ChatRowAction.MarkUnread)
    }
    if (source != null) {
        add(if (thread.archived) ChatRowAction.Unarchive else ChatRowAction.Archive)
        add(ChatRowAction.Delete)
    }
}

fun ChatListUiState.canMarkAllRead(): Boolean {
    val unreadAt = indicators?.unreadAt ?: return false
    if (markingAllRead || unreadAt.isEmpty()) return false
    val unread = unreadChatIds()
    if (unread.isEmpty()) return false
    val candidates = unreadAt.keys.filterTo(hashSetOf()) { it in unread }
    if (candidates.isEmpty()) return false
    val chats = findChatsByIds(threads, candidates)
    val cutoffs = projectUnreadCutoffs()
    val archivedProjects = projects.filter { it.archived == true }.mapTo(hashSetOf()) { it.id }
    return candidates.any { id ->
        val chat = chats[id]
        chat?.muted != true &&
            chat?.hidden != true &&
            chat?.projectId !in archivedProjects &&
            countsAsProjectUnread(chat, cutoffs[chat?.projectId])
    }
}

sealed interface ThreadResolution {
    data class Found(val chat: ConfirmedChat) : ThreadResolution

    data object Missing : ThreadResolution

    data object ReadFailed : ThreadResolution
}

/** Workspace-retained HTTP observations; no row collector owns synchronization or durable state. */
class ChatListModel(
    private val service: ChatListService,
    private val cache: ChatListCache,
    projectCache: ProjectListCache,
    private val identity: WorkspaceIdentity,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val monotonicMillis: () -> Long = MemorySnapshotClock::nowMillis,
    private val wallMillis: () -> Long = System::currentTimeMillis,
    initialFilter: ChatListFilter = ChatListFilter.Inbox,
    private val remoteAccessVerified: () -> Boolean = { true },
    initiallyInForeground: Boolean = true,
    private val onNotificationsMayBeRead: ((Long) -> Unit)? = null,
    private val readCoordinator: ChatReadCoordinator,
    private val readDetail: suspend (String) -> ThreadDetail?,
    private val onDeleted: (String) -> Unit,
    private val draftReadOrder: () -> Long = ChatDraftOrder::current,
) : ViewModel() {
    private val mutable = ChatListStatePublisher(initialFilter)
    val uiState = mutable.flow
    @Volatile private var retired = false

    internal fun isCacheStale(confirmedAt: Long): Boolean =
        contentReadCacheIsStale(confirmedAt, wallMillis())

    internal val readMutations =
        ChatReadMutationOwner(
            service,
            mutable,
            viewModelScope,
            ::current,
            ::requireCurrent,
            remoteAccessVerified,
            onFailure,
            onNotificationsMayBeRead,
            ::invalidateIndicators,
            restartIndicatorsAfterBulkRead = {
                if (needsListRead && remoteAccessVerified()) {
                    viewModelScope.launch { readIndicatorsAfterWrite(showFailureFeedback = true) }
                }
            },
            indicatorsReading = { indicatorsJob?.isActive == true },
            readIndicatorsAfterWrite = ::readIndicatorsAfterWrite,
            readCoordinator = readCoordinator,
            readDetail = readDetail,
        )

    fun projectAutomaticRead(threadId: String, boundary: HistoryReadBoundary?): (() -> Unit)? =
        readMutations.projectAutomaticRead(threadId, boundary)

    suspend fun acknowledgeDisplayedRead(
        threadId: String,
        boundary: HistoryReadBoundary?,
    ): Boolean = readMutations.acknowledgeDisplayedRead(threadId, boundary)

    private val sync = ChatListSync(service, dispatcher)
    private var confirmed: CachedChats? = null
    private var persistedCacheEpoch: Long? = null
    private val projection = ChatListProjection()
    private val modelEdits =
        ChatModelEditOwner(
            service,
            projection,
            mutable,
            viewModelScope,
            ::current,
            ::requireCurrent,
            remoteAccessVerified,
            onFailure,
            ::publishRows,
        )
    private val pendingRenameIds = mutableMapOf<String, String>()
    private val confirmedPendingDeletes = mutableSetOf<String>()
    private val rowMutations =
        ChatRowMutationOwner(
            service,
            projection,
            dispatcher,
            wallMillis,
            requireCurrent = ::requireCurrent,
            onFailure = onFailure,
            publishRows = { publishRows() },
            awaitListRead = ::awaitListRead,
        )
    private val projectOwner =
        ProjectListOwner(
            service,
            projectCache,
            viewModelScope,
            current = ::current,
            onFailure = onFailure,
            dispatcher = dispatcher,
            wallMillis = wallMillis,
            syncChatsAfterDelete = {
                onNotificationsMayBeRead?.invoke(0L)
                awaitListRead { true }
            },
            onChatMembershipChanged = { requestListRead() },
            hasConfirmedProjectChildren = { id ->
                mutable.value.source != ChatListSource.Network ||
                    projection.confirmedRows.byRecency.any {
                        it.hidden != true && it.projectId == id
                    }
            },
            isListPaneOpen = { listFeedbackScope != null },
            visibleListFeedbackScope = { visibleListFeedbackScope },
            readState = { mutable.value.projectList },
            publish = { reconcileProjectMoves(mutable.value.copy(projectList = it)) },
        )
    private var cacheRead = false
    private var restoreJob: Job? = null
    private var indicatorsJob: Job? = null
    private var indicatorRefreshJob: Job? = null
    private val indicatorRetry = ContinuousReadRetry()

    private val writes = Mutex()

    private class ListReadBatch {
        var refresh = false
        val confirmations = mutableListOf<ListConfirmation>()
    }

    private class ListConfirmation(
        val needsRead: () -> Boolean,
        val done: CompletableDeferred<Boolean>,
    )

    private class IndicatorWriteRead(
        val verifyPendingRead: ((String) -> Boolean)?,
        val showFailureFeedback: Boolean,
        val done: CompletableDeferred<Unit>,
    )

    private class PreparedListRebase(
        val baseline: ChatCheckpoint,
        val result: ChatListSync.Result,
        val projection: ReplayedChats,
        val acknowledgedBeforeRead: Set<String>,
        val draftListReadOrder: Long,
    )

    private var pendingListRead: ListReadBatch? = null
    private val acceptedChatsToVerify = mutableSetOf<String>()
    private val verifyingAcceptedChats = mutableSetOf<String>()
    private val mutableMissingAcceptedChats = MutableSharedFlow<String>()
    val missingAcceptedChats = mutableMissingAcceptedChats.asSharedFlow()
    // Reconciliation survives transport backoff and lasts until a read publishes successfully.
    private var completedActivityReconciliation: Any? = null
    private val listRetry = ContinuousReadRetry()
    private var listIsVisible = true
    private var listInForeground = initiallyInForeground
    private var listReadScope = Any()
    private val needsListRead: Boolean
        get() = listIsVisible && listInForeground

    // A conversation can keep list reads active after the list pane leaves the screen.
    private var listFeedbackScope: Any? = Any()
    private val visibleListFeedbackScope: Any?
        get() = listFeedbackScope.takeIf { needsListRead }

    // A delete can target the next visible destination when it leaves a conversation.
    private var inboxDeleteFeedbackVisit = 0L
    private var searchDeleteFeedbackVisit = 0L

    private var listRefreshJob: Job? = null
    private var listRebaseJob: Job? = null
    private var readyListRebase: PreparedListRebase? = null
    private val listReadRequests = Channel<Unit>(Channel.CONFLATED)
    private val indicatorRequests = Channel<Unit>(Channel.CONFLATED)
    private val pendingIndicatorWriteReads = mutableListOf<IndicatorWriteRead>()
    private val unreadCacheWrites = Channel<CachedUnread>(Channel.CONFLATED)
    private val chatConfirmationWrites = Channel<CachedChats>(Channel.CONFLATED)
    private var indicatorsInvalidated = false
    private var immediateIndicators = false
    private var readCursorChanged = false
    private var indicatorsStartedAt: Long? = null

    suspend fun historyWarmingCandidates(): Set<String> {
        val state = uiState.first { it.source != null && it.indicators != null }
        return withContext(dispatcher) {
            state.threadsByRecency
                .asSequence()
                .filter { it.hidden != true }
                .take(100)
                .map { it.id }
                .plus(checkNotNull(state.indicators).threads.keys)
                .toSet()
        }
    }

    init {
        viewModelScope.launch { for (ignored in listReadRequests) readPendingListBatch() }
        viewModelScope.launch {
            try {
                for (ignored in indicatorRequests) drainIndicatorRequests()
            } finally {
                pendingIndicatorWriteReads.forEach { it.done.cancel() }
                pendingIndicatorWriteReads.clear()
            }
        }
        viewModelScope.launch {
            for (saved in chatConfirmationWrites) cache.renewChatConfirmation(saved)
        }
        viewModelScope.launch {
            var saved: CachedUnread? = null
            for (snapshot in unreadCacheWrites) {
                if (
                    saved != null &&
                        saved.unreadAt == snapshot.unreadAt &&
                        snapshot.confirmedAt - saved.confirmedAt in
                            0 until unreadSnapshotRenewalMillis
                )
                    continue
                if (cache.saveUnread(snapshot)) saved = snapshot
            }
        }
    }

    /** The commit identifies when a newer checkpoint already on disk needs to be loaded. */
    private suspend fun persistChats(saved: CachedChats): CachedChats = writes.withLock {
        requireCurrent()
        try {
            val savedEpoch = cache.saveWithEpoch(saved.checkpoint, saved.confirmedAt)
            if (savedEpoch != null) {
                requireCurrent()
                persistedCacheEpoch = savedEpoch
                return@withLock saved
            }
            val disk = cache.load()
            requireCurrent()
            val newer = disk?.takeIf { it.checkpoint.cursor.seqId > saved.checkpoint.cursor.seqId }
            persistedCacheEpoch = newer?.databaseEpoch
            newer ?: saved
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            requireCurrent()
            persistedCacheEpoch = null
            Log.w("ChatListModel", "Could not save the chat list cache")
            saved
        }
    }

    private fun current() = !retired && authorized()

    private suspend fun requireCurrent() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("Chat owner retired")
    }

    fun selectFilter(value: ChatListFilter) {
        val state = mutable.value
        if (!current() || state.filter == value) return
        mutable.value = state.clearRefreshFailures().copy(filter = value)
        if (
            value == ChatListFilter.Unread &&
                (state.indicators == null ||
                    state.indicatorsPhase == ChatReadPhase.Failed ||
                    state.indicatorsConfirmedAt?.let(::isCacheStale) == true)
        ) {
            refreshIndicators()
        }
    }

    internal fun dismissListRefreshFailure(order: Long) {
        if (!current()) return
        val state = mutable.value
        mutable.value =
            when (order) {
                state.listRefreshFailureOrder -> state.copy(listRefreshFailureOrder = null)
                state.indicatorsRefreshFailureOrder ->
                    state.copy(indicatorsRefreshFailureOrder = null)
                state.projectList.refreshFailureOrder ->
                    state.copy(projectList = state.projectList.copy(refreshFailureOrder = null))
                state.projectList.organizationFailure ->
                    state.copy(projectList = state.projectList.copy(organizationFailure = null))
                else -> return
            }
    }

    fun markAllRead() = readMutations.markAllRead()

    internal fun dismissMarkAllReadFailure(failure: ChatMarkAllReadFailure) =
        readMutations.dismissMarkAllReadFailure(failure)

    fun undoRowAction(undo: ChatRowUndo): Boolean =
        readMutations.undoRowAction(undo) {
            performRowAction(
                it.threadId,
                it.inverse,
                value = null,
                undoRequest = it,
                fromConversation = it.fromConversation,
            )
        }

    internal fun dismissRowUndo(undo: ChatRowUndo) = readMutations.dismissRowUndo(undo)

    internal fun clearListRowUndo() = readMutations.clearListRowUndo()

    private fun deleteFeedbackVisit(inSearch: Boolean): Long =
        if (inSearch) searchDeleteFeedbackVisit else inboxDeleteFeedbackVisit

    fun retireSearchDeleteFeedback() {
        searchDeleteFeedbackVisit++
        if (current()) mutable.value = mutable.value.withoutListDeleteFailures(inSearch = true)
    }

    fun performRowAction(
        threadId: String,
        action: ChatRowAction,
        fromConversation: Boolean = false,
        feedbackWorkflowId: String? = null,
        feedbackInSearch: Boolean = false,
    ): Boolean =
        action != ChatRowAction.MoveProject &&
            performRowAction(
                threadId,
                action,
                value = null,
                fromConversation = fromConversation,
                feedbackWorkflowId = feedbackWorkflowId,
                feedbackInSearch = feedbackInSearch,
            )

    fun setChatStatus(
        threadId: String,
        emoji: String?,
        fromConversation: Boolean,
    ): RenameSubmission? {
        // A sync may have replaced the title since the menu opened.
        val title = mutable.value.threads.firstOrNull { it.id == threadId }?.title ?: return null
        if (!title.canSetChatStatus()) return null
        val next = chatStatusTitle(title).withStatus(emoji) ?: return null
        return renameThread(threadId, next, fromConversation)
    }

    fun renameThread(
        threadId: String,
        title: String,
        fromConversation: Boolean = false,
    ): RenameSubmission? {
        val submission = RenameSubmission(UUID.randomUUID().toString(), title.trim())
        return submission.takeIf {
            performRowAction(
                threadId,
                ChatRowAction.Rename,
                it.name,
                fromConversation = fromConversation,
                renameEventId = it.eventId,
            )
        }
    }

    fun moveThreadToProject(
        threadId: String,
        projectId: String?,
        fromConversation: Boolean = false,
    ): Boolean =
        performRowAction(
            threadId,
            ChatRowAction.MoveProject,
            projectId,
            fromConversation = fromConversation,
        )

    private fun performRowAction(
        threadId: String,
        action: ChatRowAction,
        value: String?,
        undoRequest: ChatRowUndo? = null,
        fromConversation: Boolean = false,
        feedbackWorkflowId: String? = null,
        feedbackInSearch: Boolean = false,
        renameEventId: String? = null,
    ): Boolean {
        if (!current()) return false
        val state = mutable.value
        val index = state.threads.indexOfFirst { it.id == threadId && it.hidden != true }
        val thread = state.threads.getOrNull(index) ?: return false
        if (threadId in state.pendingRowActions) return false
        if (
            action == ChatRowAction.Rename &&
                (value.isNullOrBlank() || value == thread.title?.trim())
        )
            return false
        val movingProject = action == ChatRowAction.MoveProject
        val pinOrderLock =
            if (action.requiresPinGroup) state.pinOrderLock(index, action) ?: return false
            else {
                if (action !in state.rowActions(thread)) return false
                null
            }
        if (!action.updatesChat) {
            readMutations.submit(threadId, action, undoRequest, fromConversation)
            return true
        }
        if (movingProject) {
            val validDestination =
                if (value == null) thread.projectId != null
                else state.projectMoveDestinations(thread).any { it.id == value }
            if (!validDestination) return false
        }
        val conversationId = threadId.takeIf { fromConversation }
        val deleteVisit =
            if (action == ChatRowAction.Delete && feedbackWorkflowId == null)
                deleteFeedbackVisit(feedbackInSearch)
            else null
        fun mayPublishFailure() =
            deleteVisit == null || deleteVisit == deleteFeedbackVisit(feedbackInSearch)
        val archiveAction = action == ChatRowAction.Archive || action == ChatRowAction.Unarchive
        val undo =
            if (undoRequest == null && archiveAction)
                readMutations.nextUndo(threadId, action, fromConversation)
            else null
        val write =
            if (action == ChatRowAction.Unmute) readCoordinator.beginManualWrite(threadId) else null
        val projectMoveScope =
            if (movingProject) setOfNotNull(thread.projectId, value).takeIf { it.isNotEmpty() }
            else null
        val pending =
            state.copy(
                pendingRowActions = state.pendingRowActions + (threadId to action),
                activePinOrderLocks =
                    if (pinOrderLock == null) state.activePinOrderLocks
                    else state.activePinOrderLocks + (threadId to pinOrderLock),
                inFlightProjectMoves =
                    if (projectMoveScope == null) state.inFlightProjectMoves
                    else state.inFlightProjectMoves + (threadId to projectMoveScope),
                rowActionFailures =
                    if (action == ChatRowAction.Rename)
                        state.rowActionFailures.filterNot { it.renameThreadId == threadId }
                    else state.rowActionFailures,
            )
        if (renameEventId != null) pendingRenameIds[threadId] = renameEventId
        mutable.value =
            if (undoRequest == null) pending
            else
                pending.withUndo(fromConversation, undoRequest.copy(phase = ChatUndoPhase.Applying))
        fun ChatListUiState.releaseWriteLocks(): ChatListUiState =
            if (threadId !in activePinOrderLocks && threadId !in inFlightProjectMoves) this
            else
                copy(
                    activePinOrderLocks = activePinOrderLocks - threadId,
                    inFlightProjectMoves = inFlightProjectMoves - threadId,
                )
        viewModelScope.launch {
            try {
                val edits =
                    try {
                        rowMutations.prepareEdits(
                            threadId,
                            action,
                            value,
                            pinOrderLock,
                            state.threads,
                            renameEventId,
                        )
                    } catch (_: IllegalArgumentException) {
                        requireCurrent()
                        if (!mayPublishFailure()) return@launch
                        mutable.value =
                            mutable.value.withRowFailure(
                                ChatRowActionFailure(
                                    action,
                                    conversationId = conversationId,
                                    feedbackWorkflowId = feedbackWorkflowId,
                                    feedbackInSearch = feedbackInSearch,
                                    renameThreadId =
                                        threadId.takeIf { action == ChatRowAction.Rename },
                                ),
                            )
                        return@launch
                    }
                val submission =
                    try {
                        requireCurrent()
                        if (undoRequest != null && !mutable.value.undoApplies(undoRequest)) {
                            readMutations.failRowUndo(undoRequest)
                            return@launch
                        }
                        rowMutations.submit(
                            action,
                            edits,
                            optimistic = action != ChatRowAction.Rename,
                            publishOptimistic = {
                                if (action == ChatRowAction.Pin) {
                                    val currentState = mutable.value
                                    publishRows(
                                        currentState.copy(
                                            activePinOrderLocks =
                                                currentState.activePinOrderLocks - threadId,
                                        ),
                                    )
                                } else publishRows()
                            },
                        ) {
                            // Acknowledge replies that arrived while this chat was muted.
                            readMutations.markReadWithReceipt(threadId)
                        }
                    } finally {
                        write?.close()
                    }
                requireCurrent()
                if (submission.renameAcknowledged) {
                    if (projection.hasUnsettledEdits(submission.edits)) refreshList()
                    return@launch
                }
                if (renameEventId != null && pendingRenameIds[threadId] != renameEventId)
                    return@launch
                val rollback = rowMutations.discardRejected(submission)
                val rolledBack = rollback != null
                // Once DELETE succeeds, a slow list read or workspace retirement must not
                // keep the old transcript available. A 404 or lost response still needs proof.
                val verifyDeletion =
                    action == ChatRowAction.Delete &&
                        (rollback == ChatRowMutationOwner.Rollback.CheckMissingDelete ||
                            submission.uncertainEdit != null)
                if (action == ChatRowAction.Delete && !rolledBack && !verifyDeletion)
                    confirmDeletion(threadId)
                val releaseLocksNow = submission.uncertainEdit == null
                if (rolledBack) {
                    val state = mutable.value
                    val next =
                        if (
                            rollback == ChatRowMutationOwner.Rollback.CheckMissingDelete ||
                                undoRequest != null ||
                                !mayPublishFailure()
                        )
                            state
                        else
                            state.withRowFailure(
                                ChatRowActionFailure(
                                    action,
                                    connectionFailed =
                                        rollback == ChatRowMutationOwner.Rollback.ConnectionFailed,
                                    conversationId = conversationId,
                                    feedbackWorkflowId = feedbackWorkflowId,
                                    feedbackInSearch = feedbackInSearch,
                                    renameThreadId =
                                        threadId.takeIf { action == ChatRowAction.Rename },
                                    renameEventId = renameEventId,
                                ),
                            )
                    publishRows(if (releaseLocksNow) next.releaseWriteLocks() else next)
                    if (rollback == ChatRowMutationOwner.Rollback.MissingTarget) {
                        refreshList()
                        if (movingProject) refreshMetadata()
                    }
                } else if (releaseLocksNow) {
                    val currentState = mutable.value
                    val released = currentState.releaseWriteLocks()
                    if (released !== currentState) mutable.value = released
                }
                if (undoRequest != null && rolledBack) {
                    if (rollback == ChatRowMutationOwner.Rollback.Rejected) refreshList()
                    readMutations.failRowUndo(undoRequest)
                    invalidateIndicators()
                    return@launch
                }
                val confirmedEdits = coroutineScope {
                    if (archiveAction || rolledBack && action.updatesIndicators)
                        invalidateIndicators()
                    else if (action.updatesIndicators) {
                        // Mute changes settle through the chat feed. Read intents still await
                        // indicator reconciliation before this action completes.
                        val indicatorScope =
                            if (action == ChatRowAction.Mute || action == ChatRowAction.Unmute)
                                viewModelScope
                            else this
                        indicatorScope.launch { readIndicatorsAfterWrite() }
                    }
                    val confirmation =
                        rowMutations.confirm(
                            submission,
                            rollback,
                            conversationId,
                            feedbackWorkflowId,
                            feedbackInSearch,
                        )
                    val failure = confirmation.failure
                    if (verifyDeletion && failure == null) confirmDeletion(threadId)
                    if (undoRequest == null) {
                        if (failure != null) {
                            if (mayPublishFailure()) {
                                val state = mutable.value.withRowFailure(failure)
                                if (movingProject) reconcileProjectMoves(state, rowsChanged = true)
                                else mutable.value = state
                            }
                        } else if (!rolledBack) {
                            if (confirmation.ownWriteConfirmed && undo != null)
                                readMutations.offerUndo(undo)
                            if (movingProject && !confirmation.ownWriteConfirmed) {
                                // Project metadata can arrive before the chat event readback.
                                reconcileProjectMoves(mutable.value, rowsChanged = true)
                            }
                        }
                    }
                    if (
                        failure == null &&
                            !rolledBack &&
                            (action == ChatRowAction.Mute ||
                                action == ChatRowAction.Archive ||
                                action == ChatRowAction.Delete)
                    ) {
                        onNotificationsMayBeRead?.invoke(0L)
                    }
                    failure == null
                }
                requireCurrent()
                if (undoRequest != null) {
                    if (confirmedEdits) dismissRowUndo(undoRequest)
                    else readMutations.failRowUndo(undoRequest)
                }
            } finally {
                if (action == ChatRowAction.Delete) confirmedPendingDeletes.remove(threadId)
                if (current()) {
                    val releasePending =
                        renameEventId == null || pendingRenameIds.remove(threadId, renameEventId)
                    val currentState = mutable.value
                    val released =
                        if (releasePending) {
                            currentState.releasePendingRowAction(threadId).releaseWriteLocks()
                        } else {
                            currentState.releaseWriteLocks()
                        }
                    if (released !== currentState) mutable.value = released
                }
            }
        }
        return true
    }

    // The feed and the local response can arrive in either order. Share one cleanup
    // while the action is in flight, then let later feed events stand on their own.
    private fun confirmDeletion(threadId: String) {
        if (
            mutable.value.pendingRowActions[threadId] == ChatRowAction.Delete &&
                !confirmedPendingDeletes.add(threadId)
        )
            return
        onDeleted(threadId)
    }

    private fun publishRows(state: ChatListUiState = mutable.value) {
        val rows = projection.rows()
        val confirmedRenameIds = projection.confirmedRenameIds
        var pendingRowActions = state.pendingRowActions
        if (pendingRenameIds.isNotEmpty()) {
            pendingRenameIds.entries.removeAll { (threadId, eventId) ->
                if (confirmedRenameIds[threadId] != eventId) false
                else {
                    pendingRowActions = pendingRowActions - threadId
                    true
                }
            }
        }
        mutable.value =
            state.copy(
                threads = rows.threads,
                confirmedThreads = projection.confirmedRows.threads,
                threadsByRecency = rows.byRecency,
                acceptedNewChats = projection.acceptedNewChats,
                pendingRowActions = pendingRowActions,
                confirmedRenameIds = confirmedRenameIds,
            )
    }

    private fun reconcileProjectMoves(state: ChatListUiState, rowsChanged: Boolean = false) {
        val detachedChanged = projection.setDetachedProjects(state.projectList.deletingProjectIds)
        val discarded =
            state.projectsSource == ChatListSource.Network &&
                projection.discardUnconfirmedMovesToMissingProjects(
                    projectOwner.authoritativeProjects(state.projectList),
                )
        if (rowsChanged || detachedChanged || discarded) publishRows(state)
        else mutable.value = state
    }

    fun retainAcceptedNewChats(chats: List<ProvisionalChat>, restored: Boolean = false) {
        if (!current() || chats.isEmpty()) return
        // A new draft can replace the composer target while these chats await their list rows.
        val state = mutable.value
        projection.retainAcceptedNewChats(chats)
        mutable.value = state.copy(acceptedNewChats = projection.acceptedNewChats)
        if (restored) {
            chats.mapTo(acceptedChatsToVerify) { it.threadId }
            if (state.source == ChatListSource.Network) verifyAcceptedChats()
        }
    }

    private fun verifyAcceptedChats() {
        if (acceptedChatsToVerify.isEmpty()) return
        val accepted = projection.acceptedNewChats
        acceptedChatsToVerify.retainAll(accepted.map { it.threadId }.toSet())
        for (chat in accepted) {
            val id = chat.threadId
            if (id !in acceptedChatsToVerify || !verifyingAcceptedChats.add(id)) continue
            viewModelScope.launch {
                try {
                    verifyAcceptedChat(id)
                } finally {
                    verifyingAcceptedChats.remove(id)
                }
            }
        }
    }

    private suspend fun verifyAcceptedChat(id: String) {
        // Consume the current request before reading so a newer snapshot can request another read.
        while (acceptedChatsToVerify.remove(id)) {
            requireCurrent()
            if (projection.acceptedNewChats.none { it.threadId == id }) return
            when (acceptedChatIsMissing(id)) {
                true -> {
                    acceptedChatsToVerify.remove(id)
                    if (projection.removeMissingAcceptedChat(id)) {
                        mutable.value =
                            mutable.value.copy(acceptedNewChats = projection.acceptedNewChats)
                        mutableMissingAcceptedChats.emit(id)
                    }
                    return
                }
                null -> {
                    // Wait for another list publication unless newer verification is queued.
                    if (acceptedChatsToVerify.add(id)) return
                }
                false -> Unit
            }
        }
    }

    /** A list read can lag a successful send. Only the chat's own 404 confirms absence. */
    suspend fun acceptedChatIsMissing(id: String): Boolean? {
        requireCurrent()
        if (!remoteAccessVerified()) return null
        return try {
            val detail = readDetail(id)
            requireCurrent()
            if (detail == null) null else false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            requireCurrent()
            if (error is ApiFailure.Http && error.status == 404) return true
            if (error.isWorkspaceSessionFailure()) {
                onFailure(error)
            }
            null
        }
    }

    internal fun dismissRowActionFailure(failure: ChatRowActionFailure) {
        val state = mutable.value
        if (current() && failure in state.rowActionFailures)
            mutable.value = state.copy(rowActionFailures = state.rowActionFailures - failure)
    }

    fun showOutgoingActivity(threadId: String, sortEventId: String) {
        if (!current()) return
        if (projection.showOutgoing(sortEventId, threadId)) publishRows()
    }

    fun acknowledgeOutgoingActivity(sortEventId: String?) {
        if (!current()) return
        // Send accepts the input before the server's list sort work finishes.
        projection.completeOutgoing(sortEventId)
    }

    fun selectConversationModel(
        threadId: String,
        model: String?,
        supportedEfforts: List<SetThreadModelRequestReasoningEffort>,
    ) =
        modelEdits.save(
            threadId,
            model,
            effort = null,
            fast = false,
            switchEfforts = supportedEfforts,
        )

    fun saveConversationModel(
        threadId: String,
        model: String,
        effort: SetThreadModelRequestReasoningEffort?,
        fast: Boolean?,
    ) = modelEdits.save(threadId, model, effort, fast)

    internal fun dismissConversationModelFailure(threadId: String, receipt: FeedbackReceipt<Int>) =
        modelEdits.dismissFailure(threadId, receipt)

    fun refreshAfterSendFailure(sortEventId: String?, rejected: Boolean) {
        if (!current()) return
        if (projection.completeOutgoing(sortEventId, rejected)) publishRows()
        refreshList()
    }

    fun refresh() {
        if (!current() || !remoteAccessVerified()) return
        // Activity resume refreshes this owner even while workspace preferences are loading.
        restoreCache()
        requestListRead(resetCompletedActivity = true)
        if (listInForeground) refreshMetadata()
        refreshIndicators()
    }

    fun activityForegroundChanged(foreground: Boolean) {
        val wasReading = needsListRead
        listInForeground = foreground
        if (foreground) {
            // A write's readback can outlive a list visit. Catch up after it finishes.
            if (!wasReading && indicatorsJob?.isActive == true) {
                requestIndicators(immediate = true, verifyReadCursors = true)
            }
            refresh()
        } else if (wasReading) {
            endListReadScope()
        }
    }

    fun listVisibilityChanged(visible: Boolean) {
        if (visible == listIsVisible) return
        listIsVisible = visible
        if (!listInForeground || !current()) return
        if (visible) {
            if (remoteAccessVerified()) {
                requestListRead()
                requestIndicators(immediate = true, verifyReadCursors = true)
            }
            val state = mutable.value
            if (state.projectsPhase == ChatReadPhase.Failed) refreshMetadata()
        } else if (mutable.value.source == ChatListSource.Network || listRefreshJob == null) {
            endListReadScope()
        } else if (indicatorRetry.isScheduled) {
            indicatorRetry.reset(keepServerDelay = true)
            val state = mutable.value
            mutable.value =
                state.copy(
                    indicatorsPhase = settledIndicatorsPhase(state),
                    indicatorsSkeletonStartedAt = null,
                )
        }
        // The first read goes on: every other page offers these chats, such as in the @ panel.
    }

    fun listPaneVisibilityChanged(visible: Boolean) {
        if (visible == (listFeedbackScope != null)) return
        listFeedbackScope = if (visible) Any() else null
        if (!visible && current()) {
            inboxDeleteFeedbackVisit++
            val state =
                mutable.value.clearRefreshFailures().withoutListDeleteFailures(inSearch = false)
            mutable.value =
                state.copy(projectList = state.projectList.copy(deleteFeedback = emptyList()))
        }
    }

    private fun endListReadScope() {
        listReadScope = Any()
        if (listFeedbackScope != null) listFeedbackScope = Any()
        val listRefresh = listRefreshJob
        val indicatorRefresh = indicatorRefreshJob
        val stopIndicators = indicatorRefresh != null || indicatorRetry.isScheduled
        listRebaseJob?.cancel()
        readyListRebase = null
        pendingListRead?.refresh = false
        // A visit owns the jobs and ordinary backoff. Server waits belong to the workspace.
        listRetry.reset(keepServerDelay = true)
        indicatorRetry.reset(keepServerDelay = true)
        indicatorsInvalidated = false
        immediateIndicators = false
        readCursorChanged = false
        indicatorsStartedAt = null
        if (current()) {
            val state = mutable.value
            mutable.value =
                state
                    .clearRefreshFailures()
                    .copy(
                        listPhase =
                            if (listRefresh == null && state.listPhase == ChatReadPhase.Loading)
                                state.listPhase
                            else settledListPhase(state),
                        listReadFailure = null,
                        listSkeletonStartedAt =
                            state.listSkeletonStartedAt.takeIf {
                                listRefresh == null && state.listPhase == ChatReadPhase.Loading
                            },
                        listRetryProgressVisible = false,
                        indicatorsPhase =
                            if (stopIndicators) settledIndicatorsPhase(state)
                            else state.indicatorsPhase,
                        indicatorsSkeletonStartedAt =
                            state.indicatorsSkeletonStartedAt.takeIf { !stopIndicators },
                    )
        }
        listRefresh?.cancel()
        indicatorRefresh?.cancel()
        // Wake the indicator worker if it is delaying a now-obsolete read.
        indicatorRequests.trySend(Unit)
    }

    fun restoreStartupCache(prepared: Deferred<PreparedChatList?>) {
        restoreCache(prepared)
    }

    private fun restoreCache(prepared: Deferred<PreparedChatList?>? = null) {
        if (cacheRead) return
        cacheRead = true
        viewModelScope.launch { restoreUnread() }
        val chatRestore = viewModelScope.launch {
            try {
                val startup = prepared?.await()?.takeIf { it.identity == identity }
                val saved = startup?.saved ?: cache.load() ?: return@launch
                val rows =
                    startup?.rows ?: withContext(dispatcher) { replayChatList(saved.checkpoint) }
                requireCurrent()
                val state = mutable.value
                confirmed = saved
                persistedCacheEpoch = saved.databaseEpoch
                projection.restore(saved.checkpoint, rows)
                publishRows(
                    state.copy(confirmedAt = saved.confirmedAt, source = ChatListSource.Cache),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (current()) {
                    persistedCacheEpoch = null
                    Log.w("ChatListModel", "Could not read the chat list cache")
                }
            }
        }
        restoreJob = chatRestore
        projectOwner.restore(afterChatCache = chatRestore)
    }

    private suspend fun restoreUnread() {
        val saved = cache.loadUnread() ?: return
        requireCurrent()
        val state = mutable.value
        if (state.indicators == null) mutable.value = state.copy(cachedUnread = saved)
    }

    private fun listReadBatch(): ListReadBatch =
        pendingListRead ?: ListReadBatch().also { pendingListRead = it }

    fun refreshList() = requestListRead()

    /**
     * Retry, asked for from a failure notice: read again now instead of waiting out the backoff.
     * The failure count restarts one short of the notice, so if this attempt fails too, it returns.
     */
    fun retryListReads() {
        if (!current() || !remoteAccessVerified()) return
        // A failure from an in-flight read must not put the user's request back on hold.
        listReadScope = Any()
        listRetry.seedManualRetry()
        requestListRead()
        refreshMetadata()
        indicatorRetry.seedManualRetry()
        requestIndicators(immediate = true)
    }

    suspend fun resolveThread(
        threadId: String,
        respectRetryDeadline: Boolean = false,
    ): ThreadResolution {
        requireCurrent()
        val initialThreads = mutable.value.threads
        val initialMatch = initialThreads.firstOrNull { it.id == threadId && it.hidden != true }
        if (initialMatch != null) return ThreadResolution.Found(initialMatch)
        var checkedThreads = initialThreads
        var found: ConfirmedChat? = null

        fun findThread(): ConfirmedChat? {
            val current = mutable.value.threads
            if (current !== checkedThreads) {
                checkedThreads = current
                found = current.firstOrNull { it.id == threadId && it.hidden != true }
            }
            return found
        }

        val request = currentCoroutineContext()
        val readSucceeded = awaitListRead {
            request.isActive && (!respectRetryDeadline || canRefreshList()) && findThread() == null
        }
        requireCurrent()
        findThread()?.let {
            return ThreadResolution.Found(it)
        }
        return if (readSucceeded) ThreadResolution.Missing else ThreadResolution.ReadFailed
    }

    suspend fun resolveSearchChats(chatIds: Set<String>): Set<String> {
        requireCurrent()
        if (chatIds.isEmpty()) return emptySet()
        val initialRows = mutable.value.threadsByRecency
        val initialMissing = missingChatIds(initialRows, chatIds)
        if (initialMissing.isEmpty()) return emptySet()
        var checkedRows = initialRows
        var missing = initialMissing

        fun currentMissing(): Set<String> {
            val current = mutable.value.threadsByRecency
            if (current !== checkedRows) {
                checkedRows = current
                missing = missingChatIds(current, chatIds)
            }
            return missing
        }

        val request = currentCoroutineContext()
        // The list worker can skip the catch-up if another read already found the chats.
        awaitListRead { request.isActive && canRefreshList() && currentMissing().isNotEmpty() }
        requireCurrent()
        return currentMissing()
    }

    private fun missingChatIds(rows: List<ConfirmedChat>, chatIds: Set<String>): Set<String> {
        if (rows.isEmpty()) return chatIds
        if (chatIds.size == 1) {
            val target = chatIds.first()
            return if (rows.any { it.id == target }) emptySet() else chatIds
        }
        val missing = chatIds.toMutableSet()
        for (row in rows) {
            if (missing.remove(row.id) && missing.isEmpty()) return emptySet()
        }
        return missing
    }

    // Search can need a catch-up while the list timer is stopped.
    private fun canRefreshList() = listRetry.canStartAutomaticRead()

    private fun requestListRead(resetCompletedActivity: Boolean = false) {
        if (!current()) return
        if (resetCompletedActivity) completedActivityReconciliation = Any()
        if (!needsListRead || listRetry.isScheduled) return
        listRetry.pendingDeadline?.let {
            val previous = mutable.value
            mutable.value =
                previous.copy(
                    listPhase =
                        if (previous.listPhase == ChatReadPhase.Loading) previous.listPhase
                        else ChatReadPhase.Failed,
                    listReadFailure = ChatListReadFailure.Retrying,
                    listSkeletonStartedAt =
                        previous.listSkeletonStartedAt
                            ?: markContentReadStart(monotonicTimeSource(monotonicMillis)),
                )
            listRetry.schedule(it.atMillis, ::refreshList)
            return
        }
        val batch = listReadBatch()
        batch.refresh = true
        listReadRequests.trySend(Unit)
    }

    private suspend fun awaitListRead(needsRead: () -> Boolean): Boolean {
        val completion = CompletableDeferred<Boolean>(currentCoroutineContext()[Job])
        val batch = listReadBatch()
        batch.confirmations.add(ListConfirmation(needsRead, completion))
        listReadRequests.trySend(Unit)
        return completion.await()
    }

    private suspend fun readPendingListBatch() {
        val batch = pendingListRead
        pendingListRead = null
        val unconfirmed =
            batch?.confirmations.orEmpty().filter { confirmation ->
                if (confirmation.needsRead()) true
                else {
                    confirmation.done.complete(false)
                    false
                }
            }
        // Signals received during a read share the next batch. A write can skip it if an
        // earlier read settled its event IDs; cursorless refresh signals still need a read.
        if (batch != null) {
            if (unconfirmed.isNotEmpty()) {
                completeListBatch(batch, unconfirmed)
                return
            }
            if (batch.refresh && needsListRead && canRefreshList()) {
                runListRefresh { completeListBatch(batch, unconfirmed) }
                return
            }
        }

        // The same worker publishes both results, with pending refreshes taking priority.
        val rebased = readyListRebase ?: return
        readyListRebase = null
        if (!needsListRead || confirmed?.checkpoint !== rebased.baseline) return
        // Keep unseen mutation IDs available to the next incremental confirmation read.
        if (
            projection.hasPendingMutations &&
                rebased.result.checkpoint.snapshotCursor.seqId > rebased.baseline.cursor.seqId
        )
            return
        runListRefresh {
            try {
                publishList(
                    rebased.result,
                    rebased.projection,
                    acknowledgedBeforeRead = rebased.acknowledgedBeforeRead,
                    draftListReadOrder = rebased.draftListReadOrder,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                requireCurrent()
                if (error.isWorkspaceSessionFailure()) onFailure(error)
            }
        }
    }

    private suspend fun runListRefresh(read: suspend () -> Unit) = coroutineScope {
        // Cancel a visit's work without cancelling the worker or its queued explicit reads.
        val job = launch(start = CoroutineStart.LAZY) { read() }
        listRefreshJob = job
        try {
            job.join()
        } finally {
            listRefreshJob = null
        }
    }

    private suspend fun completeListBatch(batch: ListReadBatch, pending: List<ListConfirmation>) {
        listRebaseJob?.cancel()
        readyListRebase = null
        try {
            val succeeded = readList(batch)
            pending.forEach { it.done.complete(succeeded) }
        } finally {
            pending.forEach { it.done.cancel() }
        }
    }

    private suspend fun readList(batch: ListReadBatch): Boolean {
        restoreJob?.join()
        requireCurrent()
        // Explicit readbacks can outlive the visit that started them.
        val retryScope = listReadScope.takeIf { needsListRead }
        val feedbackScope = visibleListFeedbackScope
        val previous = mutable.value
        mutable.value =
            previous.copy(
                listPhase = ChatReadPhase.Loading,
                listReadFailure =
                    previous.listReadFailure?.takeIf { it == ChatListReadFailure.Retrying },
                listSkeletonStartedAt =
                    previous.listSkeletonStartedAt
                        ?: markContentReadStart(monotonicTimeSource(monotonicMillis)),
            )
        try {
            // A normal catch-up still needs the sort event. Resume can
            // restore the canonical order for completed attempts after a successful read.
            val reconciliation = completedActivityReconciliation
            val finishedActivity =
                if (reconciliation != null) projection.completedOutgoingAttempts() else emptyMap()
            val acknowledgedBeforeRead = projection.acknowledgedEventIds(includeRowEdits = true)
            val draftListReadOrder = draftReadOrder()
            val result = sync.synchronize(confirmed?.checkpoint)
            publishList(
                result,
                draftListReadOrder = draftListReadOrder,
                finishedActivity = finishedActivity,
                acknowledgedBeforeRead = acknowledgedBeforeRead,
            )
            if (completedActivityReconciliation === reconciliation)
                completedActivityReconciliation = null
            if (
                needsListRead && result.shouldRebase && confirmed?.checkpoint === result.checkpoint
            ) {
                startListRebase(result.checkpoint)
            }
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            requireCurrent()
            val retryDelay = chatReadRetryDelayMillis(error, listRetry.retryIndex)
            val serverDelay = retryAfterDelayMillis(error.retryAfterSeconds())
            fail(error) { state ->
                val failed = state.copy(listPhase = ChatReadPhase.Failed)
                if (retryDelay == null) {
                    if (!needsListRead || retryScope === listReadScope) {
                        listRetry.reset()
                    }
                    if (needsListRead && retryScope !== listReadScope) {
                        inactiveListFailureState(state)
                    } else {
                        failed.copy(
                            listReadFailure = ChatListReadFailure.NeedsRetry,
                            listSkeletonStartedAt = null,
                            listRetryProgressVisible = false,
                            listRefreshFailureOrder =
                                if (
                                    batch.refresh &&
                                        feedbackScope != null &&
                                        feedbackScope === visibleListFeedbackScope &&
                                        state.hasUsableList
                                )
                                    nextPaneFeedbackOrder()
                                else state.listRefreshFailureOrder,
                        )
                    }
                } else if (needsListRead && retryScope === listReadScope) {
                    listRetry.recordFailure(retryDelay, error.retryAfterSeconds(), ::refreshList)
                    failed.copy(
                        listReadFailure = ChatListReadFailure.Retrying,
                        listRetryProgressVisible =
                            state.confirmedAt != null &&
                                (state.listRetryProgressVisible ||
                                    listRetry.failures >= listRetryProgressThreshold),
                        // Say so once per streak; the retries go on underneath.
                        listRefreshFailureOrder =
                            if (
                                listRetry.failures == listRetryProgressThreshold &&
                                    feedbackScope != null &&
                                    feedbackScope === visibleListFeedbackScope &&
                                    state.hasUsableList
                            )
                                nextPaneFeedbackOrder()
                            else state.listRefreshFailureOrder,
                    )
                } else {
                    if (retryScope === listReadScope) {
                        listRetry.recordHiddenFailure(serverDelay)
                    }
                    inactiveListFailureState(state)
                }
            }
            return false
        }
    }

    private fun inactiveListFailureState(state: ChatListUiState): ChatListUiState {
        val retryPending = needsListRead && listRetry.isScheduled
        return state.copy(
            listPhase = if (retryPending) ChatReadPhase.Failed else settledListPhase(state),
            listReadFailure = if (needsListRead) state.listReadFailure else null,
            listSkeletonStartedAt = state.listSkeletonStartedAt.takeIf { retryPending },
            listRetryProgressVisible = needsListRead && state.listRetryProgressVisible,
        )
    }

    private fun inactiveIndicatorsFailureState(state: ChatListUiState): ChatListUiState {
        val retryPending = needsListRead && indicatorRetry.isScheduled
        return state.copy(
            indicatorsPhase =
                if (retryPending) ChatReadPhase.Loading else settledIndicatorsPhase(state),
            indicatorsNonRetryableFailure = false,
            indicatorsSkeletonStartedAt = state.indicatorsSkeletonStartedAt.takeIf { retryPending },
        )
    }

    private fun settledListPhase(state: ChatListUiState) =
        if (state.source == ChatListSource.Network) ChatReadPhase.Ready else ChatReadPhase.Idle

    private fun settledIndicatorsPhase(state: ChatListUiState) =
        if (state.indicators != null) ChatReadPhase.Ready else ChatReadPhase.Idle

    private class RetryDeadline(val atMillis: Long, val serverAtMillis: Long?) {
        fun serverOnly(nowMillis: Long) =
            serverAtMillis?.takeIf { it > nowMillis }?.let { RetryDeadline(it, it) }
    }

    /** Owns timer scheduling, ordinary backoff, and workspace server retry-after floors. */
    private inner class ContinuousReadRetry {
        var timer: Job? = null
            private set

        var deadline: RetryDeadline? = null
            private set

        var failures = 0
            private set

        var retryIndex = 0
            private set

        val isScheduled: Boolean
            get() = timer != null

        val pendingDeadline: RetryDeadline?
            get() = deadline?.takeIf { it.atMillis > monotonicMillis() }

        fun canStartAutomaticRead(): Boolean = timer == null && pendingDeadline == null

        fun cancelTimer() {
            timer?.cancel()
            timer = null
        }

        fun reset(keepServerDelay: Boolean = false) {
            cancelTimer()
            deadline = if (keepServerDelay) deadline?.serverOnly(monotonicMillis()) else null
            failures = 0
            retryIndex = 0
        }

        fun seedManualRetry() {
            reset()
            failures = listRetryProgressThreshold - 1
        }

        fun recordFailure(delayMillis: Long, retryAfterSeconds: Long?, onReady: () -> Unit) {
            failures = (failures + 1).coerceAtMost(continuousRetryDelays.size)
            retryIndex = nextContinuousRetryIndex(retryIndex, retryAfterSeconds)
            val next =
                nextDeadline(
                    delayMillis,
                    fromServer = retryAfterDelayMillis(retryAfterSeconds) != null,
                )
            deadline = next
            schedule(next.atMillis, onReady)
        }

        fun recordHiddenFailure(serverDelayMillis: Long?) {
            reset(keepServerDelay = true)
            if (serverDelayMillis != null) {
                deadline = nextDeadline(serverDelayMillis, fromServer = true)
            }
        }

        fun schedule(retryAt: Long, onReady: () -> Unit) {
            cancelTimer()
            timer = viewModelScope.launch {
                val wait = retryAt - monotonicMillis()
                // A zero-delay retry must wait for the current failure to finish publishing.
                if (wait > 0) delay(wait) else yield()
                timer = null
                deadline = null
                onReady()
            }
        }

        private fun nextDeadline(delayMillis: Long, fromServer: Boolean): RetryDeadline {
            val now = monotonicMillis()
            val at = now + minOf(delayMillis, Long.MAX_VALUE - now.coerceAtLeast(0L))
            // Explicit verification can run early. Its failure cannot shorten the automatic wait.
            val serverAt = deadline?.serverAtMillis?.takeIf { it > now }
            val next = maxOf(at, serverAt ?: at)
            return RetryDeadline(next, if (fromServer) next else serverAt)
        }
    }

    private fun startListRebase(checkpoint: ChatCheckpoint) {
        val acknowledgedBeforeRead = projection.acknowledgedEventIds(includeRowEdits = false)
        listRebaseJob = viewModelScope.launch {
            try {
                val draftListReadOrder = draftReadOrder()
                val rebased = sync.rebase(checkpoint) ?: return@launch
                val projection = withContext(dispatcher) { replayChatList(rebased.checkpoint) }
                requireCurrent()
                readyListRebase =
                    PreparedListRebase(
                        checkpoint,
                        rebased,
                        projection,
                        acknowledgedBeforeRead,
                        draftListReadOrder,
                    )
                listReadRequests.trySend(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                requireCurrent()
                if (error.isWorkspaceSessionFailure()) onFailure(error)
            }
        }
    }

    private suspend fun publishList(
        result: ChatListSync.Result,
        preparedProjection: ReplayedChats? = null,
        finishedActivity: Map<String, ChatListProjection.OutgoingAttempt> = emptyMap(),
        acknowledgedBeforeRead: Set<String>,
        draftListReadOrder: Long,
    ) {
        requireCurrent()
        result.deletedThreadIds.forEach(::confirmDeletion)
        val previous = confirmed
        val checkpoint = result.checkpoint
        val baselineCheckpoint = projection.confirmedCheckpoint
        val baselineRows = projection.replayedRows
        val replayed =
            preparedProjection
                ?: if (checkpoint === previous?.checkpoint && checkpoint === baselineCheckpoint)
                    baselineRows
                else
                    withContext(dispatcher) {
                        replayChatList(checkpoint, baselineCheckpoint, baselineRows)
                    }
        requireCurrent()
        val refreshed = CachedChats(checkpoint, wallMillis())
        val saved =
            if (!result.changed && previous != null && persistedCacheEpoch == cache.databaseEpoch) {
                refreshed.also {
                    if (it.confirmedAt != previous.confirmedAt) chatConfirmationWrites.trySend(it)
                }
            } else persistChats(refreshed)
        val rows =
            if (saved.checkpoint === checkpoint) replayed
            else withContext(dispatcher) { replayChatList(saved.checkpoint, checkpoint, replayed) }
        requireCurrent()
        confirmed = saved
        val changes =
            projection.reconcile(
                result,
                saved.checkpoint,
                rows,
                finishedActivity,
                acknowledgedBeforeRead,
            )
        val previousState = mutable.value
        val failures = previousState.rowActionFailures
        // A late event can retire the notice without completing an editor submission.
        val remainingFailures =
            if (failures.none { it.renameEventId != null }) failures
            else
                failures.filterNot { failure ->
                    val eventId = failure.renameEventId ?: return@filterNot false
                    eventId in result.eventIdsBeforeRebase ||
                        checkpoint.containsEvent(eventId) ||
                        (saved.checkpoint !== checkpoint && saved.checkpoint.containsEvent(eventId))
                }
        val state =
            previousState.copy(
                confirmedAt = saved.confirmedAt,
                draftListReadOrder = draftListReadOrder,
                source = ChatListSource.Network,
                listPhase = ChatReadPhase.Ready,
                listReadFailure = null,
                listSkeletonStartedAt = null,
                listRetryProgressVisible = false,
                listRefreshFailureOrder = null,
                rowActionFailures = remainingFailures,
                conversationModelEdits =
                    modelEdits.afterReplay(previousState.conversationModelEdits, changes),
                confirmationRevision = previousState.confirmationRevision + 1,
            )
        listRetry.reset()
        if (changes.rowsChanged) publishRows(state) else mutable.value = state
        projectOwner.reconcileConfirmedDeletes()
        // Snapshot absence can also mean a creation raced the read. Verify by thread ID.
        if (result.replacedSnapshot)
            projection.acceptedNewChats.mapTo(acceptedChatsToVerify) { it.threadId }
        verifyAcceptedChats()
    }

    fun refreshMetadata() {
        if (!current()) return
        projectOwner.refresh()
    }

    fun invalidateProjectMetadata() {
        if (current()) projectOwner.invalidate()
    }

    fun renameProject(id: String, input: String) = projectOwner.renameProject(id, input)

    fun setProjectArchived(id: String, archived: Boolean): Boolean =
        remoteAccessVerified() && projectOwner.archive(id, archived)

    fun stepProject(id: String, up: Boolean): Boolean =
        remoteAccessVerified() &&
            mutable.value.filter == ChatListFilter.Inbox &&
            projectOwner.move(id, up)

    fun createProject(
        name: String,
        fromThreadId: String? = null,
        folder: ProjectFolder? = null,
        refreshComputers: (() -> Unit)? = null,
    ) = projectOwner.createProject(name, fromThreadId, folder, refreshComputers)

    fun dismissProjectCreation() = projectOwner.dismissProjectCreation()

    internal fun settleProjectCreation(
        creation: ProjectCreation,
        expand: Boolean,
        expansion: ProjectExpansionModel?,
    ): Boolean {
        val state = mutable.value
        if (
            !current() ||
                creation.phase != ProjectCreatePhase.Confirmed ||
                state.projectList.creation != creation
        )
            return false
        if (expand && state.projects.any { it.id == creation.id }) {
            if (creation.fromThreadId == null) selectFilter(ChatListFilter.Inbox)
            expansion?.setExpanded(creation.id, true)
        }
        projectOwner.dismissProjectCreation()
        return true
    }

    internal fun dismissProjectRenameRejection(rejection: ProjectRenameRejection) =
        projectOwner.dismissProjectRenameRejection(rejection)

    fun deleteProject(id: String, onDeleting: () -> Unit = {}) {
        if (mutable.value.canDeleteProject(id)) projectOwner.deleteProject(id, onDeleting)
    }

    internal fun dismissProjectDeleteFeedback(feedback: ProjectDeleteFeedback) =
        projectOwner.dismissProjectDeleteFeedback(feedback)

    private fun invalidateIndicators() {
        requestIndicators(immediate = true)
    }

    fun requestIndicators(immediate: Boolean, verifyReadCursors: Boolean = false) {
        if (!needsListRead || !current() || !remoteAccessVerified()) return
        if (
            indicatorsJob?.isCompleted != false &&
                !hasPendingIndicatorWriteReads() &&
                armPendingIndicatorRetry(verifyReadCursors)
        ) {
            return
        }
        indicatorsInvalidated = true
        immediateIndicators = immediateIndicators || immediate
        readCursorChanged = readCursorChanged || verifyReadCursors
        indicatorRequests.trySend(Unit)
    }

    private fun hasPendingIndicatorWriteReads(): Boolean {
        pendingIndicatorWriteReads.removeAll { !it.done.isActive }
        return pendingIndicatorWriteReads.isNotEmpty()
    }

    private fun armPendingIndicatorRetry(verifyReadCursors: Boolean): Boolean {
        if (verifyReadCursors) readCursorChanged = true
        if (indicatorRetry.isScheduled) return true
        val pending = indicatorRetry.pendingDeadline ?: return false
        val previous = mutable.value
        mutable.value =
            previous.copy(
                indicatorsPhase = ChatReadPhase.Loading,
                indicatorsNonRetryableFailure = false,
                indicatorsSkeletonStartedAt =
                    previous.indicatorsSkeletonStartedAt
                        ?: markContentReadStart(monotonicTimeSource(monotonicMillis)),
            )
        indicatorRetry.schedule(pending.atMillis) { requestIndicators(immediate = true) }
        return true
    }

    private suspend fun drainIndicatorRequests() {
        while (true) {
            if (hasPendingIndicatorWriteReads()) {
                awaitIndicatorRead()
                if (!hasPendingIndicatorWriteReads()) continue
                requireCurrent()
                readIndicators(afterWrite = true)
                indicatorsJob?.join()
                continue
            }
            awaitIndicatorRead()
            if (hasPendingIndicatorWriteReads()) continue
            if (!indicatorsInvalidated || !needsListRead || !current()) return
            if (armPendingIndicatorRetry(verifyReadCursors = readCursorChanged)) {
                indicatorsInvalidated = false
                immediateIndicators = false
                return
            }
            val remaining =
                indicatorsStartedAt?.let { (it + 1_000 - monotonicMillis()).coerceAtLeast(0) } ?: 0
            if (!immediateIndicators && remaining > 0) {
                withTimeoutOrNull(remaining) {
                    // New status demand does not postpone the deadline. A write readback or
                    // read-cursor signal wakes it immediately and cannot be downgraded.
                    while (
                        needsListRead && !immediateIndicators && !hasPendingIndicatorWriteReads()
                    ) {
                        indicatorRequests.receive()
                    }
                }
            }
            if (hasPendingIndicatorWriteReads()) continue
            // A refresh may have covered this demand while the worker was throttled.
            awaitIndicatorRead()
            if (hasPendingIndicatorWriteReads()) continue
            if (!indicatorsInvalidated || !needsListRead || !current()) return
            if (armPendingIndicatorRetry(verifyReadCursors = readCursorChanged)) {
                indicatorsInvalidated = false
                immediateIndicators = false
                return
            }
            readIndicators()
            indicatorsJob?.join()
        }
    }

    private suspend fun awaitIndicatorRead() {
        while (indicatorsJob?.isCompleted == false) {
            indicatorsJob?.join()
        }
    }

    private suspend fun readIndicatorsAfterWrite(
        verifyPendingRead: ((String) -> Boolean)? = null,
        showFailureFeedback: Boolean = false,
    ) {
        requireCurrent()
        val completion = CompletableDeferred<Unit>(currentCoroutineContext()[Job])
        pendingIndicatorWriteReads.add(
            IndicatorWriteRead(verifyPendingRead, showFailureFeedback, completion),
        )
        indicatorRequests.trySend(Unit)
        completion.await()
    }

    fun refreshIndicators() {
        if (!needsListRead || !remoteAccessVerified()) return
        val read = indicatorsJob
        if (read?.isCompleted != false) {
            if (hasPendingIndicatorWriteReads()) {
                readCursorChanged = true
                indicatorRequests.trySend(Unit)
            } else if (!armPendingIndicatorRetry(verifyReadCursors = true)) {
                readIndicators(verifyAllCursors = true)
            }
        } else if (read.isCancelled) {
            // The old read still owns cleanup. Its replacement goes through the worker.
            requestIndicators(immediate = true, verifyReadCursors = true)
        }
    }

    private fun readIndicators(
        verifyAllCursors: Boolean = false,
        afterWrite: Boolean = false,
    ) {
        if (!current() || indicatorsJob?.isCompleted == false) return
        indicatorRetry.cancelTimer()
        val retryScope = listReadScope.takeIf { needsListRead }
        val feedbackScope = visibleListFeedbackScope
        val verifyInvalidatedCursors = verifyAllCursors || (needsListRead && readCursorChanged)
        if (needsListRead) {
            indicatorsInvalidated = false
            readCursorChanged = false
            immediateIndicators = false
        }
        val previous = mutable.value
        mutable.value =
            previous.copy(
                indicatorsPhase = ChatReadPhase.Loading,
                indicatorsNonRetryableFailure = false,
                // Write verification can take over the active indicator read during backoff.
                indicatorsSkeletonStartedAt =
                    previous.indicatorsSkeletonStartedAt
                        ?: markContentReadStart(monotonicTimeSource(monotonicMillis)),
            )
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                var writeReads = emptyList<IndicatorWriteRead>()
                try {
                    var verifyRead: ((String) -> Boolean)? = null
                    if (afterWrite) {
                        // Freeze at transport start so writes queued behind an older read share
                        // this request. Writes finishing during it belong to the next request.
                        writeReads = pendingIndicatorWriteReads.filter { it.done.isActive }
                        pendingIndicatorWriteReads.clear()
                        verifyRead = { id ->
                            writeReads.any { it.verifyPendingRead?.invoke(id) == true }
                        }
                    }
                    indicatorsStartedAt = monotonicMillis()
                    val eligible = readMutations.beginIndicatorRead()
                    val result = service.indicators()
                    requireCurrent()
                    val checkedCursors =
                        readMutations.verifyCursors(
                            eligible,
                            result,
                            verifyInvalidatedCursors,
                            verifyRead,
                        )
                    val unreadConfirmedAt = wallMillis()
                    val state = mutable.value
                    val (reconciled, settled, confirmedUnread) =
                        readMutations.reconcileIndicators(eligible, result, checkedCursors)
                    indicatorRetry.reset()
                    mutable.publish(
                        state.copy(
                            indicators = reconciled,
                            indicatorsPhase = ChatReadPhase.Ready,
                            indicatorsConfirmedAt = unreadConfirmedAt,
                            indicatorsSkeletonStartedAt = null,
                            indicatorsRefreshFailureOrder = null,
                            cachedUnread = null,
                            readIntents = state.readIntents - settled,
                            confirmationRevision = state.confirmationRevision + 1,
                        ),
                        confirmedUnread,
                    )
                    unreadCacheWrites.trySend(CachedUnread(unreadConfirmedAt, reconciled.unreadAt))
                } catch (cancelled: CancellationException) {
                    writeReads.forEach { it.done.cancel(cancelled) }
                    throw cancelled
                } catch (error: Exception) {
                    requireCurrent()
                    val retryDelay = dependencyRetryDelayMillis(error, indicatorRetry.retryIndex)
                    val serverDelay = retryAfterDelayMillis(error.retryAfterSeconds())
                    fail(error) { state ->
                        if (retryDelay == null) {
                            if (!needsListRead || retryScope === listReadScope) {
                                indicatorRetry.reset()
                            }
                            if (needsListRead && retryScope !== listReadScope) {
                                if (verifyInvalidatedCursors) readCursorChanged = true
                                inactiveIndicatorsFailureState(state)
                            } else {
                                state.copy(
                                    indicatorsPhase = ChatReadPhase.Failed,
                                    indicatorsNonRetryableFailure = true,
                                    indicatorsSkeletonStartedAt = null,
                                    indicatorsRefreshFailureOrder =
                                        if (
                                            (!afterWrite ||
                                                writeReads.any { it.showFailureFeedback }) &&
                                                feedbackScope != null &&
                                                feedbackScope === visibleListFeedbackScope
                                        )
                                            nextPaneFeedbackOrder()
                                        else state.indicatorsRefreshFailureOrder,
                                )
                            }
                        } else if (needsListRead && retryScope === listReadScope) {
                            if (verifyInvalidatedCursors) readCursorChanged = true
                            indicatorRetry.recordFailure(retryDelay, error.retryAfterSeconds()) {
                                requestIndicators(immediate = true)
                            }
                            state.copy(
                                indicatorsPhase = ChatReadPhase.Loading,
                                indicatorsNonRetryableFailure = false,
                                // Only Unread depends on this read; the other lists stay as they
                                // are.
                                indicatorsRefreshFailureOrder =
                                    if (
                                        indicatorRetry.failures == listRetryProgressThreshold &&
                                            state.filter == ChatListFilter.Unread &&
                                            state.hasUsableList &&
                                            feedbackScope != null &&
                                            feedbackScope === visibleListFeedbackScope
                                    )
                                        nextPaneFeedbackOrder()
                                    else state.indicatorsRefreshFailureOrder,
                            )
                        } else {
                            if (retryScope === listReadScope) {
                                indicatorRetry.recordHiddenFailure(serverDelay)
                            }
                            if (verifyInvalidatedCursors && needsListRead) readCursorChanged = true
                            inactiveIndicatorsFailureState(state)
                        }
                    }
                } finally {
                    if (indicatorRefreshJob === coroutineContext[Job]) indicatorRefreshJob = null
                    readMutations.finishIndicatorRead()
                    writeReads.forEach { it.done.complete(Unit) }
                }
            }
        indicatorsJob = job
        if (!afterWrite) indicatorRefreshJob = job
        job.start()
    }

    private fun fail(error: Exception, update: (ChatListUiState) -> ChatListUiState) {
        if (!current()) return
        if (error.isWorkspaceSessionFailure()) onFailure(error)
        if (current()) mutable.value = update(mutable.value)
    }

    override fun onCleared() {
        retired = true
        listRetry.reset()
        indicatorRetry.reset()
        listReadRequests.close()
        pendingListRead?.confirmations?.forEach { it.done.cancel() }
        pendingListRead = null
        readyListRebase = null
        projectOwner.close()
        indicatorRequests.close()
        pendingIndicatorWriteReads.forEach { it.done.cancel() }
        pendingIndicatorWriteReads.clear()
        unreadCacheWrites.close()
        chatConfirmationWrites.close()
    }
}

package ai.okou.android.workflows

import ai.okou.android.FeedbackReceipt
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.TimedMemorySnapshot
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.workflows.ChatWorkflow
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailShadowedBy
import ai.okou.android.api.generated.workflows.WorkflowDetailVisibility
import ai.okou.android.api.generated.workflows.WorkspaceWorkflowAutomations
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isUnauthenticatedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.api.writeDidNotExecute
import ai.okou.android.markContentReadStart
import ai.okou.android.monotonicTimeSource
import ai.okou.android.nextPaneFeedbackOrder
import ai.okou.android.state.WorkflowDraftReturn
import ai.okou.android.state.WorkflowTab
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class WorkflowState
internal constructor(
    val catalog: List<WorkflowCatalogItem>?,
    val catalogStartedAt: TimeMark?,
    internal val rules: Map<String, List<WorkflowAutomation>>?,
    val connections: Set<String>?,
    internal val detail: WorkflowDetail?,
    internal val detailReadStart: WorkflowReadStart?,
    val catalogFailure: WorkflowReadFailure?,
    val rulesFailure: WorkflowReadFailure?,
    val connectionsFailure: WorkflowReadFailure?,
    val detailFailure: WorkflowReadFailure?,
    val writing: Boolean,
    internal val toggles: Map<String, WorkflowToggle>,
    internal val issue: WorkflowWriteIssue?,
    internal val editing: WorkflowEditSession?,
    val savedRuleId: String?,
) {
    constructor(
        catalog: List<WorkflowCatalogItem>? = null,
        catalogStartedAt: TimeMark? = null,
        catalogFailure: WorkflowReadFailure? = null,
    ) : this(
        catalog = catalog,
        catalogStartedAt = catalogStartedAt,
        rules = null,
        connections = null,
        detail = null,
        detailReadStart = null,
        catalogFailure = catalogFailure,
        rulesFailure = null,
        connectionsFailure = null,
        detailFailure = null,
        writing = false,
        toggles = emptyMap(),
        issue = null,
        editing = null,
        savedRuleId = null,
    )

    val catalogRefreshing: Boolean
        get() = catalogStartedAt != null

    val hasDetail: Boolean
        get() = detail != null

    val isEditing: Boolean
        get() = editing != null

    val hasUnsavedEdits: Boolean
        get() = editing?.draft?.changed == true

    internal val editor: WorkflowEdit?
        get() = editing?.draft

    internal fun copy(
        catalog: List<WorkflowCatalogItem>? = this.catalog,
        catalogStartedAt: TimeMark? = this.catalogStartedAt,
        rules: Map<String, List<WorkflowAutomation>>? = this.rules,
        connections: Set<String>? = this.connections,
        detail: WorkflowDetail? = this.detail,
        detailReadStart: WorkflowReadStart? = this.detailReadStart,
        catalogFailure: WorkflowReadFailure? = this.catalogFailure,
        rulesFailure: WorkflowReadFailure? = this.rulesFailure,
        connectionsFailure: WorkflowReadFailure? = this.connectionsFailure,
        detailFailure: WorkflowReadFailure? = this.detailFailure,
        writing: Boolean = this.writing,
        toggles: Map<String, WorkflowToggle> = this.toggles,
        issue: WorkflowWriteIssue? = this.issue,
        editing: WorkflowEditSession? = this.editing,
        savedRuleId: String? = this.savedRuleId,
    ): WorkflowState =
        WorkflowState(
            catalog = catalog,
            catalogStartedAt = catalogStartedAt,
            rules = rules,
            connections = connections,
            detail = detail,
            detailReadStart = detailReadStart,
            catalogFailure = catalogFailure,
            rulesFailure = rulesFailure,
            connectionsFailure = connectionsFailure,
            detailFailure = detailFailure,
            writing = writing,
            toggles = toggles,
            issue = issue,
            editing = editing,
            savedRuleId = savedRuleId,
        )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WorkflowState) return false
        return catalog == other.catalog &&
            catalogStartedAt == other.catalogStartedAt &&
            rules == other.rules &&
            connections == other.connections &&
            detail == other.detail &&
            detailReadStart == other.detailReadStart &&
            catalogFailure == other.catalogFailure &&
            rulesFailure == other.rulesFailure &&
            connectionsFailure == other.connectionsFailure &&
            detailFailure == other.detailFailure &&
            writing == other.writing &&
            toggles == other.toggles &&
            issue == other.issue &&
            editing == other.editing &&
            savedRuleId == other.savedRuleId
    }

    override fun hashCode(): Int {
        var result = catalog?.hashCode() ?: 0
        result = 31 * result + (catalogStartedAt?.hashCode() ?: 0)
        result = 31 * result + (rules?.hashCode() ?: 0)
        result = 31 * result + (connections?.hashCode() ?: 0)
        result = 31 * result + (detail?.hashCode() ?: 0)
        result = 31 * result + (detailReadStart?.hashCode() ?: 0)
        result = 31 * result + (catalogFailure?.hashCode() ?: 0)
        result = 31 * result + (rulesFailure?.hashCode() ?: 0)
        result = 31 * result + (connectionsFailure?.hashCode() ?: 0)
        result = 31 * result + (detailFailure?.hashCode() ?: 0)
        result = 31 * result + writing.hashCode()
        result = 31 * result + toggles.hashCode()
        result = 31 * result + (issue?.hashCode() ?: 0)
        result = 31 * result + (editing?.hashCode() ?: 0)
        result = 31 * result + (savedRuleId?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "WorkflowState(catalog=$catalog, catalogStartedAt=$catalogStartedAt, rules=$rules, " +
            "connections=$connections, detail=$detail, detailReadStart=$detailReadStart, " +
            "catalogFailure=$catalogFailure, rulesFailure=$rulesFailure, " +
            "connectionsFailure=$connectionsFailure, detailFailure=$detailFailure, " +
            "writing=$writing, toggles=$toggles, issue=$issue, editing=$editing, " +
            "savedRuleId=$savedRuleId)"
}

internal data class WorkflowReadStart(val workflowId: String, val startedAt: TimeMark)

enum class WorkflowDraftOutcome {
    Pending,
    Ready,
    Failed,
}

interface WorkflowDraftOrigin

data class WorkflowDraftHandoff(
    val requestId: Long,
    val workflowId: String?,
    val origin: WorkflowDraftOrigin,
    val useOriginTab: WorkflowTab?,
    val draftReturn: WorkflowDraftReturn?,
    val outcome: WorkflowDraftOutcome = WorkflowDraftOutcome.Pending,
)

private fun WorkflowState.editingFor(detail: WorkflowDetail?): WorkflowEditSession? = detail?.let {
    val session = editing ?: return null
    if (writing || session.receiveConfirmed(it)) session else null
}

internal enum class WorkflowTogglePhase {
    Submitting,
    Checking,
    Unconfirmed,
    Failed;

    val needsReadback: Boolean
        get() = this == Checking || this == Unconfirmed
}

internal data class WorkflowToggle(val enabled: Boolean, val phase: WorkflowTogglePhase)

sealed interface WorkflowReadFailure {
    data object Unavailable : WorkflowReadFailure

    // The result identifies one completed read round, even when the next round fails the same way.
    data class Failed(val sequence: Long) : WorkflowReadFailure {
        val feedbackOrder = nextPaneFeedbackOrder()
    }
}

private fun WorkflowReadFailure?.whileReading(hasContent: Boolean): WorkflowReadFailure? =
    takeUnless {
        !hasContent && it is WorkflowReadFailure.Failed
    }

internal enum class WorkflowWriteFailure {
    Failed,
    Network,
    Conflict,
    UncertainCreate,
}

internal data class WorkflowWriteIssue(
    val failure: WorkflowWriteFailure,
    val ruleId: String? = null,
    val rejectedDraft: WorkflowEdit? = null,
)

internal typealias ChatRuleGroups = Map<ChatWorkflow, List<WorkflowAutomation>>

internal data class ChatAutomationState(
    val threadId: String? = null,
    val groups: ChatRuleGroups? = null,
    val startedAt: TimeMark? = null,
    val failure: WorkflowReadFailure? = null,
    val pending: Set<String> = emptySet(),
    val outcomes: List<FeedbackReceipt<ChatRunOutcome>> = emptyList(),
) {
    val rules = groups?.values?.flatten()
    val outcome
        get() = outcomes.firstOrNull { it.value != ChatRunOutcome.Queued } ?: outcomes.firstOrNull()
}

internal enum class ChatRunOutcome {
    Queued,
    Rejected,
    Unconfirmed,
}

/** Confirmed data belongs to the authorized workspace and survives leaving the destination. */
class WorkflowModel(
    service: WorkflowService,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val onRunAccepted: (String) -> Unit = {},
    private val monotonicMillis: () -> Long = MemorySnapshotClock::nowMillis,
) : ViewModel() {
    private val operations = service.operations
    private val mutable = MutableStateFlow(WorkflowState())
    val state = mutable.asStateFlow()
    private val mutableDraftHandoff = MutableStateFlow<WorkflowDraftHandoff?>(null)
    val draftHandoff = mutableDraftHandoff.asStateFlow()
    private var draftHandoffJob: Job? = null
    private var nextDraftHandoffId = 0L
    private val scopeUpdates = MutableStateFlow(0L)
    private val readClock = monotonicTimeSource(monotonicMillis)
    private var visible = false
    private var searchingCatalog = false
    private var foreground = false
    private var selected: String? = null
    private var tab = WorkflowTab.Instructions
    private var readSequence = 0L
    private val catalogRead = WorkflowRangeRead()
    private val rulesRead = WorkflowRangeRead()
    private val connectionsRead = WorkflowRangeRead()
    private val details =
        TimedLruSnapshots<String, WorkflowDetail>(WORKFLOW_DETAIL_CACHE_CAPACITY, readClock)
    private val chatRules =
        TimedLruSnapshots<String, ChatRuleGroups>(
            WORKFLOW_DETAIL_CACHE_CAPACITY,
            readClock,
        )
    private val chat = MutableStateFlow(ChatAutomationState())
    internal val chatAutomations = chat.asStateFlow()
    private var chatRead: Job? = null
    private var detailLoad: Job? = null
    private var writeJob: Job? = null
    private val readsAfterWrite = mutableSetOf<WorkflowReadScope>()

    fun startDraftHandoff(
        workflowId: String?,
        origin: WorkflowDraftOrigin,
        useOriginTab: WorkflowTab?,
        draftReturn: WorkflowDraftReturn?,
        prefill: suspend () -> Boolean,
    ): Boolean {
        if (!authorized() || draftHandoff.value != null) return false
        val request =
            WorkflowDraftHandoff(
                ++nextDraftHandoffId,
                workflowId,
                origin,
                useOriginTab,
                draftReturn,
            )
        mutableDraftHandoff.value = request
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val outcome =
                        if (prefill()) WorkflowDraftOutcome.Ready else WorkflowDraftOutcome.Failed
                    currentCoroutineContext().ensureActive()
                    if (authorized()) {
                        mutableDraftHandoff.compareAndSet(request, request.copy(outcome = outcome))
                    }
                } finally {
                    mutableDraftHandoff.compareAndSet(request, null)
                    if (draftHandoffJob === currentCoroutineContext()[Job]) draftHandoffJob = null
                }
            }
        draftHandoffJob = job
        job.start()
        return true
    }

    fun consumeDraftHandoff(requestId: Long): WorkflowDraftHandoff? {
        val result = draftHandoff.value ?: return null
        if (result.requestId != requestId || result.outcome == WorkflowDraftOutcome.Pending)
            return null
        return result.takeIf { authorized() && mutableDraftHandoff.compareAndSet(it, null) }
    }

    fun cancelDraftHandoff(): WorkflowDraftHandoff? {
        val cancelled = mutableDraftHandoff.getAndUpdate { null }
        draftHandoffJob?.cancel()
        draftHandoffJob = null
        return cancelled
    }

    override fun onCleared() {
        cancelDraftHandoff()
    }

    fun visibilityChanged(open: Boolean, retainCurrentVisit: Boolean = false) {
        if (visible == open) return
        visible = open
        scopeUpdates.value++
        if (open) {
            if (!retainCurrentVisit) presentCachedRanges()
            refresh()
        } else stopReads(keepCatalog = searchingCatalog)
    }

    fun searchVisibilityChanged(open: Boolean) {
        if (searchingCatalog == open) return
        searchingCatalog = open
        if (open) {
            if (!visible && !catalogRead.isFresh) {
                mutable.value = mutable.value.copy(catalog = null, catalogFailure = null)
            }
            refresh(catalogScope)
        } else if (!visible) {
            cancelCatalogRead()
        }
    }

    fun foregroundChanged(resumed: Boolean) {
        if (foreground == resumed) return
        foreground = resumed
        scopeUpdates.value++
        // Foreground changes retain the current visit, including the active editor.
        if (resumed) {
            refresh()
            loadChatAutomations()
        } else {
            chatRead?.cancel()
            stopReads()
        }
    }

    fun showChatAutomations(threadId: String?) {
        if (chat.value.threadId == threadId) return
        chatRead?.cancel()
        if (!visible) connectionsRead.cancel()
        chat.value =
            ChatAutomationState(
                threadId = threadId,
                groups = threadId?.takeIf { authorized() }?.let(chatRules::getFresh),
                pending = chat.value.pending,
            )
        if (threadId != null && !connectionsRead.isFresh) {
            mutable.value = mutable.value.copy(connections = null, connectionsFailure = null)
        }
        loadChatAutomations()
    }

    fun forgetChatAutomations(threadId: String) {
        chatRules.remove(threadId)
        if (chat.value.threadId == threadId) {
            chatRead?.cancel()
            chat.value =
                ChatAutomationState(
                    threadId = threadId,
                    failure = WorkflowReadFailure.Unavailable,
                    pending = chat.value.pending,
                )
        }
    }

    fun invalidateChatAutomations(threadId: String) {
        if (chat.value.threadId != threadId) return
        // A change published during an earlier read needs a newer snapshot.
        chatRead?.cancel()
        loadChatAutomations()
    }

    private fun loadChatAutomations() {
        val threadId = chat.value.threadId ?: return
        if (!foreground || !authorized() || chatRead?.isActive == true) return
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                chat.value =
                    chat.value.copy(
                        startedAt = markContentReadStart(readClock),
                        failure = chat.value.failure.whileReading(chat.value.rules != null),
                    )
                retryReads({ chat.value = chat.value.copy(failure = it, startedAt = null) }) {
                    val result = read { readRules { operations.chatAutomations(threadId) } }
                    if (!authorized() || chat.value.threadId != threadId) return@retryReads null
                    val error = result.exceptionOrNull()
                    when {
                        error?.isAccessDeniedFailure() == true ||
                            (error as? ApiFailure.Http)?.status == 404 -> {
                            forgetChatAutomations(threadId)
                        }
                        error != null -> return@retryReads error
                        else -> {
                            val (rules, catalog) = result.getOrThrow()
                            val groups =
                                rules.groupBy { checkNotNull(it.workflow) }.withCatalog(catalog)
                            chatRules.put(threadId, groups)
                            chat.value =
                                chat.value.copy(groups = groups, failure = null, startedAt = null)
                            if (chat.value.rules.orEmpty().any { it.source.connector != null })
                                loadConnections()
                        }
                    }
                    null
                }
            }
        chatRead = job
        job.start()
    }

    internal fun runChatAutomation(threadId: String, ruleId: String) {
        val current = chat.value
        if (
            !foreground ||
                !authorized() ||
                threadId != current.threadId ||
                ruleId in current.pending
        )
            return
        if (current.rules?.any { it.id == ruleId && it.official == null } != true) return
        chat.value = current.copy(pending = current.pending + ruleId)
        viewModelScope.launch {
            // This command has no idempotency key. A lost response cannot be replayed.
            val outcome =
                try {
                    val receipt = operations.runAutomation(ruleId)
                    currentCoroutineContext().ensureActive()
                    if (!authorized()) return@launch
                    onRunAccepted(receipt.chatThreadId)
                    if (receipt.chatThreadId != threadId) {
                        // All of this member's rules for the workflow share a delivery chat.
                        updateChatGroups { id, groups ->
                            if (id != threadId) groups
                            else groups.filterValues { rules -> rules.none { it.id == ruleId } }
                        }
                        invalidateChatAutomations(threadId)
                    }
                    ChatRunOutcome.Queued
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!authorized()) return@launch
                    reportSessionFailure(error)
                    if (error is ApiFailure.Http && error.status in setOf(403, 404, 409)) {
                        // Losing write access to one rule does not revoke access to the list.
                        if (error.status == 404) forgetChatRule(threadId, ruleId)
                        invalidateChatAutomations(threadId)
                    }
                    if (
                        error.writeDidNotExecute() ||
                            error is ApiFailure.Http && error.status == 409
                    )
                        ChatRunOutcome.Rejected
                    else ChatRunOutcome.Unconfirmed
                }
            chat.value =
                chat.value.copy(
                    pending = chat.value.pending - ruleId,
                    outcomes =
                        if (chat.value.threadId == threadId)
                            chat.value.outcomes + FeedbackReceipt(outcome)
                        else chat.value.outcomes,
                )
        }
    }

    internal fun clearChatRunOutcome(receipt: FeedbackReceipt<ChatRunOutcome>) {
        chat.value = chat.value.copy(outcomes = chat.value.outcomes - receipt)
    }

    // A partial confirmation must not renew the age of the full chat snapshot.
    private fun updateChatGroups(transform: (String, ChatRuleGroups) -> ChatRuleGroups) {
        chatRules.updateValues(transform)
        val current = chat.value
        val threadId = current.threadId ?: return
        val groups = current.groups ?: return
        val updated = transform(threadId, groups)
        if (updated != groups) chat.value = current.copy(groups = updated)
    }

    private fun forgetChatRule(threadId: String, ruleId: String) {
        updateChatGroups { id, groups ->
            if (id != threadId) groups
            else
                groups
                    .mapValues { (_, rules) -> rules.filterNot { it.id == ruleId } }
                    .filterValues { it.isNotEmpty() }
        }
    }

    private fun stopReads(keepCatalog: Boolean = false) {
        stopWorkflowReads(keepCatalog)
        connectionsRead.cancel()
    }

    private fun stopWorkflowReads(keepCatalog: Boolean = false) {
        if (!keepCatalog) cancelCatalogRead()
        rulesRead.cancel()
        cancelDetailRead()
    }

    private fun cancelCatalogRead() {
        catalogRead.cancel()
        if (mutable.value.catalogRefreshing) {
            mutable.value = mutable.value.copy(catalogStartedAt = null)
        }
    }

    private fun cancelDetailRead() {
        detailLoad?.cancel()
        detailLoad = null
        if (mutable.value.detailReadStart != null) {
            mutable.value = mutable.value.copy(detailReadStart = null)
        }
    }

    private fun invalidateCachedDetail(id: String) {
        details.remove(id)
    }

    fun select(id: String?, tab: WorkflowTab = WorkflowTab.Instructions) {
        val previousSelection = selected
        val newSelection = previousSelection != id
        if (!newSelection && this.tab == tab) return
        if (
            newSelection &&
                previousSelection != null &&
                (mutable.value.writing ||
                    mutable.value.toggles.values.any { it.phase == WorkflowTogglePhase.Submitting })
        ) {
            // A receipt can arrive while this workflow is no longer selected.
            invalidateCachedDetail(previousSelection)
        }
        selected = id
        this.tab = tab
        scopeUpdates.value++
        if (newSelection) cancelDetailRead()
        val current = mutable.value
        mutable.value =
            current.copy(
                detail = if (newSelection) id?.let(details::getFresh) else current.detail,
                detailFailure = current.detailFailure.takeUnless { newSelection },
                toggles = if (newSelection) emptyMap() else current.toggles,
                issue = current.issue.takeUnless { newSelection },
                savedRuleId =
                    current.savedRuleId.takeUnless {
                        newSelection || tab != WorkflowTab.Automations
                    },
                editing = current.editing.takeUnless { newSelection },
            )
        if (id == null) {
            if (visible) presentCachedRanges()
            refresh(directoryScopes)
        } else {
            refresh(
                when (tab) {
                    WorkflowTab.Instructions -> setOf(WorkflowReadScope.Detail)
                    WorkflowTab.Automations ->
                        setOf(WorkflowReadScope.Detail, WorkflowReadScope.Connections)
                },
            )
        }
    }

    private fun presentCachedRanges() {
        val current = mutable.value
        val catalog = current.catalog.takeIf { searchingCatalog || catalogRead.isFresh }
        val rules = current.rules.takeIf { rulesRead.isFresh }
        val connections = current.connections.takeIf { connectionsRead.isFresh }
        val detail = selected?.let(details::getFresh)
        mutable.value =
            current.copy(
                catalog = catalog,
                rules = rules,
                connections = connections,
                detail = detail,
                catalogFailure = current.catalogFailure.takeIf { catalog != null },
                rulesFailure = current.rulesFailure.takeIf { rules != null },
                connectionsFailure = current.connectionsFailure.takeIf { connections != null },
                detailFailure = current.detailFailure.takeIf { detail != null },
            )
    }

    private fun refresh(scopes: Set<WorkflowReadScope> = allReadScopes) {
        if (!authorized() || !foreground || !visible && !searchingCatalog) return
        val activeScopes =
            if (visible) scopes
            else if (WorkflowReadScope.Catalog in scopes) catalogScope else return
        if (mutable.value.writing) {
            readsAfterWrite.addAll(activeScopes)
            return
        }
        for (scope in activeScopes) when (scope) {
            WorkflowReadScope.Detail -> selected?.let(::loadDetail)
            WorkflowReadScope.Catalog -> loadCatalog()
            WorkflowReadScope.Rules -> loadDirectoryRules()
            WorkflowReadScope.Connections -> loadConnections()
        }
    }

    private fun loadCatalog() {
        var startedMark: TimeMark? = null
        refreshRange(
            catalogRead,
            started = {
                val mark = markContentReadStart(readClock)
                startedMark = mark
                val current = mutable.value
                mutable.value =
                    current.copy(
                        catalogStartedAt = mark,
                        catalogFailure =
                            current.catalogFailure.whileReading(current.catalog != null),
                    )
            },
            fetch = {
                operations.workflows().mapNotNull {
                    if (it.official == null) it.toCatalogItem() else null
                }
            },
            receive = ::publishCatalog,
            denied = ::clearAccess,
            failure = {
                mutable.value = mutable.value.copy(catalogStartedAt = null, catalogFailure = it)
            },
            finished = {
                if (startedMark != null && mutable.value.catalogStartedAt === startedMark) {
                    mutable.value = mutable.value.copy(catalogStartedAt = null)
                }
            },
        )
    }

    // A catalog confirmed during a rule read also covers owners that have never been cached.
    private suspend fun <T> readRules(
        fetch: suspend () -> T,
    ): Pair<T, Map<String, WorkflowCatalogItem>?> {
        val before = catalogRead.receipt
        val rules = fetch()
        val catalog =
            if (catalogRead.receipt === before) null
            else mutable.value.catalog?.associateBy(WorkflowCatalogItem::id)
        return rules to catalog
    }

    private fun loadDirectoryRules() {
        refreshRange(
            rulesRead,
            fetch = { readRules(operations::workflowAutomations) },
            receive = { (directory, catalog), updates ->
                publishDirectoryRules(directory, catalog, updates)
            },
            denied = {
                mutable.value =
                    mutable.value.copy(rules = null, rulesFailure = WorkflowReadFailure.Unavailable)
            },
            failure = { mutable.value = mutable.value.copy(rulesFailure = it) },
        )
    }

    private fun loadConnections() {
        refreshRange(
            connectionsRead,
            fetch = operations::workflowConnections,
            receive = { connections, _ ->
                mutable.value =
                    mutable.value.copy(connections = connections, connectionsFailure = null)
            },
            denied = {
                mutable.value =
                    mutable.value.copy(
                        connections = null,
                        connectionsFailure = WorkflowReadFailure.Unavailable,
                    )
            },
            failure = { mutable.value = mutable.value.copy(connectionsFailure = it) },
        )
    }

    private fun <T> refreshRange(
        range: WorkflowRangeRead,
        started: () -> Unit = {},
        fetch: suspend () -> T,
        receive: (T, Map<String, WorkflowDirectoryUpdate?>) -> Unit,
        denied: () -> Unit,
        failure: (WorkflowReadFailure) -> Unit,
        finished: () -> Unit = {},
    ) {
        if (range.job?.isActive == true) return
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                started()
                try {
                    retryReads(failure) {
                        val attempt = WorkflowRangeAttempt(++readSequence)
                        range.pending = attempt
                        val result =
                            try {
                                read(fetch)
                            } finally {
                                if (range.pending === attempt) range.pending = null
                            }
                        if (!authorized()) return@retryReads null
                        val error = result.exceptionOrNull()
                        when {
                            error?.isAccessDeniedFailure() == true -> {
                                range.receipt = null
                                denied()
                                null
                            }
                            error != null -> error
                            else -> {
                                range.receipt =
                                    TimedMemorySnapshot(attempt.sequence, readClock.markNow())
                                receive(result.getOrThrow(), attempt.updates)
                                null
                            }
                        }
                    }
                } finally {
                    if (isActive) finished()
                }
            }
        range.job = job
        job.start()
    }

    private fun publishCatalog(
        directory: List<WorkflowCatalogItem>,
        updates: Map<String, WorkflowDirectoryUpdate?>,
    ) {
        val rows =
            if (updates.isEmpty()) directory
            else
                directory.mapNotNull { row ->
                    if (row.id in updates) updates[row.id]?.applyTo(row) else row
                }
        val summaries = rows.associateBy(WorkflowCatalogItem::id)
        val current = mutable.value
        val previouslyKnown = current.catalog.orEmpty().mapTo(mutableSetOf()) { it.id }
        previouslyKnown.addAll(current.rules.orEmpty().keys)
        previouslyKnown.addAll(details.keys)
        selected?.let(previouslyKnown::add)
        updateChatGroups { _, groups -> groups.withCatalog(summaries, updates) }
        val removed = previouslyKnown.filter { it !in summaries && updates[it] == null }
        for (id in removed) {
            details.remove(id)
            rulesRead.pending?.updates?.set(id, null)
        }
        details.updateValues { id, cached ->
            val summary = summaries[id]
            if (summary == null) cached else cached.withSummary(summary)
        }
        val lostSelected = selected?.let(removed::contains) == true
        if (lostSelected) cancelDetailRead()
        val detail =
            current.detail
                ?.takeUnless { it.id in removed }
                ?.let { open ->
                    val summary = summaries[open.id]
                    if (summary == null) open else open.withSummary(summary)
                }
        mutable.value =
            current.copy(
                catalog = rows,
                catalogStartedAt = null,
                catalogFailure = null,
                rules = if (removed.isEmpty()) current.rules else current.rules?.minus(removed),
                detail = detail,
                detailReadStart = current.detailReadStart.takeUnless { lostSelected },
                detailFailure =
                    if (lostSelected) WorkflowReadFailure.Unavailable else current.detailFailure,
                editing = current.editingFor(detail),
                savedRuleId = current.savedRuleId.takeUnless { lostSelected },
                toggles = if (lostSelected) emptyMap() else current.toggles,
                issue = current.issue.takeUnless { lostSelected },
            )
    }

    private fun publishDirectoryRules(
        response: WorkspaceWorkflowAutomations,
        catalog: Map<String, WorkflowCatalogItem>?,
        updates: Map<String, WorkflowDirectoryUpdate?>,
    ) {
        val directory =
            if (catalog == null) response else response.filter { it.workflow.id in catalog }
        val confirmed =
            directory.groupBy({ it.workflow.id }, { it.automation }).withDirectoryUpdates(updates)
        // A previously empty chat can receive its first rule. Newer detail confirmations
        // already updated their groups, including any changes to the workflow's name.
        val deliveries =
            directory
                .filter {
                    it.automation.chatThreadId in chatRules.keys && it.workflow.id !in updates
                }
                .groupBy { it.automation.chatThreadId }
        updateChatGroups { threadId, groups ->
            val owners = groups.keys.associateByTo(linkedMapOf(), ChatWorkflow::id)
            for ((workflow, _) in deliveries[threadId].orEmpty()) {
                owners[workflow.id] =
                    (catalog?.get(workflow.id) ?: workflow.toCatalogItem()).chatOwner()
            }
            owners.values
                .associateWith { workflow ->
                    val existing = groups[workflow].orEmpty()
                    if (existing.any { it.official != null }) existing
                    else confirmed[workflow.id].orEmpty().filter { it.chatThreadId == threadId }
                }
                .filterValues { it.isNotEmpty() }
        }
        // The detail and directory endpoints include the same caller-owned rules.
        details.updateValues { id, cached -> cached.withRules(confirmed[id].orEmpty()) }
        val current = mutable.value
        val detail = current.detail?.let { it.withRules(confirmed[it.id].orEmpty()) }
        mutable.value =
            current.copy(
                rules = confirmed,
                rulesFailure = null,
                detail = detail,
                editing = current.editingFor(detail),
            )
    }

    private fun clearAccess() {
        chat.value.threadId?.let(::forgetChatAutomations)
        chatRules.clear()
        catalogRead.invalidate()
        rulesRead.invalidate()
        connectionsRead.invalidate()
        cancelDetailRead()
        details.clear()
        mutable.value =
            mutable.value.copy(
                catalog = null,
                catalogStartedAt = null,
                rules = null,
                connections = null,
                detail = null,
                catalogFailure = WorkflowReadFailure.Unavailable,
                rulesFailure = null,
                connectionsFailure = null,
                detailFailure = WorkflowReadFailure.Unavailable,
                toggles = emptyMap(),
                editing = null,
                savedRuleId = null,
                issue = null,
            )
    }

    private fun loadDetail(id: String) {
        if (detailLoad?.isActive == true) return
        val state = mutable.value
        val failure = state.detailFailure.whileReading(state.detail != null)
        if (
            failure != state.detailFailure ||
                state.toggles.any { it.value.phase == WorkflowTogglePhase.Unconfirmed }
        ) {
            mutable.value =
                state.copy(
                    detailFailure = failure,
                    toggles =
                        state.toggles.mapValues { (_, toggle) ->
                            if (toggle.phase == WorkflowTogglePhase.Unconfirmed)
                                toggle.copy(phase = WorkflowTogglePhase.Checking)
                            else toggle
                        },
                )
        }
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                mutable.value =
                    mutable.value.copy(
                        detailReadStart = WorkflowReadStart(id, markContentReadStart(readClock)),
                    )
                retryReads(::publishDetailFailure) {
                    val sequence = ++readSequence
                    val response = read {
                        operations.workflow(id).also {
                            if (it.id != id) throw ApiFailure.IncompatibleResponse()
                        }
                    }
                    if (!authorized() || selected != id) return@retryReads null
                    val detail = response.getOrNull()
                    val error = response.exceptionOrNull()
                    when {
                        error?.isAccessDeniedFailure() == true ||
                            (error as? ApiFailure.Http)?.status == 404 ||
                            detail?.official != null -> {
                            recordDetailUpdate(id, null, sequence)
                            updateChatGroups { _, groups ->
                                groups.filterKeys { it.id != id }
                            }
                            details.remove(id)
                            val current = mutable.value
                            mutable.value =
                                current.copy(
                                    catalog = current.catalog?.filterNot { it.id == id },
                                    rules = current.rules?.minus(id),
                                    detail = null,
                                    detailFailure = WorkflowReadFailure.Unavailable,
                                    editing = null,
                                    savedRuleId = null,
                                    toggles = emptyMap(),
                                    issue = null,
                                )
                            null
                        }
                        detail != null -> {
                            publishDetail(detail, sequence)
                            null
                        }
                        else -> error
                    }
                }
                if (isActive) mutable.value = mutable.value.copy(detailReadStart = null)
            }
        detailLoad = job
        job.start()
    }

    private fun publishDetailFailure(failure: WorkflowReadFailure) {
        val current = mutable.value
        mutable.value =
            current.copy(
                detailFailure = failure,
                toggles =
                    current.toggles.mapValues { (_, toggle) ->
                        if (toggle.phase == WorkflowTogglePhase.Checking)
                            toggle.copy(phase = WorkflowTogglePhase.Unconfirmed)
                        else toggle
                    },
            )
    }

    private suspend fun retryReads(
        publishFailure: (WorkflowReadFailure) -> Unit,
        attempt: suspend () -> Throwable?,
    ) {
        retryBoundedRead(canRead = authorized, attempt = attempt) ?: return
        publishFailure(WorkflowReadFailure.Failed(++readSequence))
    }

    fun clearEdit() = edit(null)

    internal fun edit(value: WorkflowEdit?) {
        val state = mutable.value
        if (!authorized() || state.writing) return
        val editor = value?.let {
            val detail = state.detail ?: return
            // A user action can arrive from the frame before the confirmed values changed.
            it.updateConfirmed(detail, keepInput = state.editor != null || it.changed) ?: return
        }
        val issue =
            state.issue?.takeIf {
                editor != null &&
                    state.editing != null &&
                    (it.failure == WorkflowWriteFailure.UncertainCreate ||
                        it.failure == WorkflowWriteFailure.Network)
            }
        val editing =
            when (editor) {
                is WorkflowEdit.Instructions -> WorkflowEditSession.Instructions(editor)
                is WorkflowEdit.Rule -> WorkflowEditSession.Rule(editor)
                null -> null
            }
        mutable.value = state.copy(editing = editing, issue = issue, savedRuleId = null)
    }

    internal fun ruleSaveFocusRestored(ruleId: String) {
        val state = mutable.value
        if (state.savedRuleId == ruleId) {
            mutable.value = state.copy(savedRuleId = null)
        }
    }

    internal fun canEdit(editing: WorkflowEditSession): Boolean {
        val state = mutable.value
        return state.editing === editing &&
            !state.writing &&
            authorized() &&
            state.detail?.canEdit(editing.draft) == true
    }

    internal fun editRuleOptions(
        editing: WorkflowEditSession.Rule,
        change: (WorkflowEdit.Rule) -> WorkflowEdit.Rule,
    ) {
        if (canEdit(editing)) editing.editOptions(change)
    }

    internal fun clearRejectedEdit(editing: WorkflowEditSession, issue: WorkflowWriteIssue) {
        val current = mutable.value
        if (current.editing === editing && current.issue === issue)
            mutable.value = current.copy(issue = null)
    }

    internal fun toggle(rule: WorkflowAutomation) {
        val state = mutable.value
        val detail = state.detail ?: return
        val confirmed = detail.automations.firstOrNull { it.id == rule.id } ?: return
        if (confirmed.enabled != rule.enabled) return
        if (!confirmed.enabled && !confirmed.canEnable(state.connections)) return
        val enabled = !confirmed.enabled
        fun canRetryToggle(current: WorkflowState): Boolean =
            authorized() &&
                visible &&
                foreground &&
                selected == detail.id &&
                current.toggles[rule.id]?.phase == WorkflowTogglePhase.Submitting
        changeRule(rule.id, toggleTo = enabled) {
            retryUnexecutedWrite(
                canWrite = { canRetryToggle(mutable.value) },
                awaitRetired = {
                    combine(mutable, scopeUpdates) { current, _ -> canRetryToggle(current) }
                        .first { !it }
                },
            ) {
                try {
                    operations.setAutomationEnabled(rule.id, enabled)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (authorized() && !canRetryToggle(mutable.value)) {
                        reportSessionFailure(error, currentCoroutineContext()[Job])
                    }
                    throw error
                }
            }
        }
    }

    internal fun save(editor: WorkflowEdit) {
        val state = mutable.value
        val detail = state.detail ?: return
        if (
            state.editor != editor ||
                !editor.canSave ||
                state.issue?.failure == WorkflowWriteFailure.UncertainCreate
        )
            return
        when (editor) {
            is WorkflowEdit.Instructions ->
                mutate { before ->
                    val confirmed = operations.updateWorkflow(before.id, editor.updateRequest())
                    if (confirmed.id != before.id) throw ApiFailure.IncompatibleResponse()
                    publishDetail(confirmed)
                }
            is WorkflowEdit.Rule -> {
                if (editor.blockingConnection(detail, state.connections) == null) saveRule(editor)
            }
        }
    }

    private fun saveRule(editor: WorkflowEdit.Rule) {
        val id = editor.id
        if (id == null) {
            mutate(creating = true) { detail ->
                val added = operations.createAutomation(detail.id, editor.value.createRequest())
                publishRules(detail, detail.automations + added, added.id)
            }
        } else {
            changeRule(id, restoreRuleFocus = true) {
                operations.updateAutomation(id, editor.value.updateRequest())
            }
        }
    }

    private fun changeRule(
        id: String,
        toggleTo: Boolean? = null,
        restoreRuleFocus: Boolean = false,
        change: suspend () -> WorkflowAutomation,
    ) =
        mutate(ruleId = id, toggleTo = toggleTo) { detail ->
            val confirmed = change()
            if (confirmed.id != id || toggleTo != null && confirmed.enabled != toggleTo)
                throw ApiFailure.IncompatibleResponse()
            publishRules(
                detail,
                detail.automations.map { if (it.id == id) confirmed else it },
                id.takeIf { restoreRuleFocus },
            )
        }

    private fun mutate(
        creating: Boolean = false,
        ruleId: String? = null,
        toggleTo: Boolean? = null,
        action: suspend (WorkflowDetail) -> Unit,
    ) {
        val state = mutable.value
        val detail = state.detail ?: return
        if (!authorized() || !visible || !foreground || state.writing || detail.id != selected)
            return
        if (ruleId != null && state.toggles[ruleId]?.phase?.needsReadback == true) return
        val permitted =
            when {
                creating -> detail.canAddAutomation
                ruleId != null -> detail.canManageAutomation(ruleId)
                else -> detail.canManage
            }
        if (!permitted) {
            if (ruleId != null)
                mutable.value =
                    state.copy(issue = WorkflowWriteIssue(WorkflowWriteFailure.Failed, ruleId))
            return
        }
        if (catalogRead.job?.isActive == true) readsAfterWrite.add(WorkflowReadScope.Catalog)
        if (rulesRead.job?.isActive == true) readsAfterWrite.add(WorkflowReadScope.Rules)
        if (detailLoad?.isActive == true) readsAfterWrite.add(WorkflowReadScope.Detail)
        stopWorkflowReads()
        val toggles =
            when {
                ruleId != null && toggleTo != null ->
                    state.toggles +
                        (ruleId to WorkflowToggle(toggleTo, WorkflowTogglePhase.Submitting))
                ruleId != null && ruleId in state.toggles -> state.toggles - ruleId
                else -> state.toggles
            }
        val submittedDraft = state.editor.takeIf { toggleTo == null }
        mutable.value = mutable.value.copy(writing = true, toggles = toggles, issue = null)
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    action(detail)
                    if (authorized() && selected == detail.id)
                        mutable.value = mutable.value.copy(editing = null)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (authorized()) reportSessionFailure(error, currentCoroutineContext()[Job])
                    if (authorized() && selected == detail.id) {
                        if (mutable.value.detail != null) {
                            val status = (error as? ApiFailure.Http)?.status
                            val current = mutable.value
                            if (
                                ruleId != null && toggleTo != null && error.toggleOutcomeUnknown()
                            ) {
                                // Keep the displayed detail. Reentering it must read before
                                // toggling
                                // again.
                                invalidateCachedDetail(detail.id)
                                mutable.value =
                                    current.copy(
                                        toggles =
                                            current.toggles +
                                                (ruleId to
                                                    WorkflowToggle(
                                                        toggleTo,
                                                        WorkflowTogglePhase.Checking,
                                                    )),
                                    )
                            } else {
                                val failure =
                                    when {
                                        creating && (status == null || status >= 500) ->
                                            WorkflowWriteFailure.UncertainCreate
                                        error is ApiFailure.Network -> WorkflowWriteFailure.Network
                                        !creating && ruleId == null && status == 409 ->
                                            WorkflowWriteFailure.Conflict
                                        else -> WorkflowWriteFailure.Failed
                                    }
                                val rejectedDraft = submittedDraft.takeIf {
                                    failure == WorkflowWriteFailure.Failed ||
                                        failure == WorkflowWriteFailure.Conflict
                                }
                                mutable.value =
                                    current.copy(
                                        issue = WorkflowWriteIssue(failure, ruleId, rejectedDraft),
                                    )
                            }
                        }
                        readsAfterWrite.add(WorkflowReadScope.Detail)
                    } else if (authorized()) {
                        invalidateCachedDetail(detail.id)
                    }
                } finally {
                    if (writeJob === currentCoroutineContext()[Job]) {
                        writeJob = null
                        val current = mutable.value
                        val updatedToggles =
                            if (
                                ruleId != null &&
                                    current.toggles[ruleId]?.phase == WorkflowTogglePhase.Submitting
                            )
                                current.toggles - ruleId
                            else current.toggles
                        if (current.writing || updatedToggles !== current.toggles) {
                            mutable.value = current.copy(writing = false, toggles = updatedToggles)
                        }
                        val pending = readsAfterWrite.toSet()
                        readsAfterWrite.clear()
                        if (authorized() && pending.isNotEmpty()) refresh(pending)
                    }
                }
            }
        writeJob = job
        job.start()
    }

    private suspend fun publishDetail(
        response: WorkflowDetail,
        sequence: Long = ++readSequence,
        confirmsToggles: Boolean = true,
    ) {
        currentCoroutineContext().ensureActive()
        val id = response.id
        if (!authorized()) return
        val current = mutable.value
        val selectedMatches = selected == id
        // This screen does not use the attached file bodies returned by GET.
        var detail =
            if (response.fileContents == null) response else response.copy(fileContents = null)
        // A late detail response can still supply its own fields, while shared fields use a
        // subsequently started read that has already been confirmed.
        if (catalogRead.isNewerThan(sequence)) {
            current.catalog?.firstOrNull { it.id == id }?.let { detail = detail.withSummary(it) }
        }
        if (rulesRead.isNewerThan(sequence) && current.rules != null) {
            detail = detail.withRules(current.rules[id].orEmpty())
        }
        val toggles =
            if (
                selectedMatches &&
                    confirmsToggles &&
                    current.toggles.any { it.value.phase.needsReadback }
            ) {
                current.toggles
                    .mapNotNull { (ruleId, toggle) ->
                        val rule = detail.automations.firstOrNull { it.id == ruleId }
                        when {
                            !toggle.phase.needsReadback -> ruleId to toggle
                            rule == null || rule.enabled == toggle.enabled -> null
                            else -> ruleId to toggle.copy(phase = WorkflowTogglePhase.Failed)
                        }
                    }
                    .toMap()
            } else current.toggles
        if (selectedMatches && toggles.any { it.value.phase.needsReadback }) details.remove(id)
        else details.put(id, detail)
        val update = WorkflowDirectoryUpdate(detail)
        val owner = ChatWorkflow(id, detail.name, detail.displayName, detail.description)
        updateChatGroups { threadId, groups ->
            val bound = detail.automations.filter { it.chatThreadId == threadId }
            val existing = groups.keys.firstOrNull { it.id == id }
            when {
                bound.isEmpty() -> if (existing == null) groups else groups - existing
                existing == null -> groups + (owner to bound)
                else -> groups.mapKeys { if (it.key.id == id) owner else it.key } + (owner to bound)
            }
        }
        // The directory read may complete after the user has left this detail.
        recordDetailUpdate(id, update, sequence)
        val catalog =
            current.catalog?.map { item ->
                if (item.id == detail.id) update.applyTo(item) else item
            }
        val rules =
            current.rules?.let { previous ->
                when {
                    previous[id].orEmpty() == detail.automations -> previous
                    detail.automations.isEmpty() -> previous - id
                    else -> previous + (id to detail.automations)
                }
            }
        mutable.value =
            if (selectedMatches) {
                current.copy(
                    detail = detail,
                    editing = current.editingFor(detail),
                    detailFailure = null,
                    toggles = toggles,
                    catalog = catalog,
                    rules = rules,
                )
            } else {
                current.copy(
                    catalog = catalog,
                    rules = rules,
                )
            }
    }

    private suspend fun publishRules(
        detail: WorkflowDetail,
        rules: List<WorkflowAutomation>,
        savedRuleId: String? = null,
    ) {
        publishDetail(detail.copy(automations = rules), confirmsToggles = false)
        if (savedRuleId != null && authorized() && selected == detail.id) {
            mutable.value = mutable.value.copy(savedRuleId = savedRuleId)
        }
    }

    private fun recordDetailUpdate(id: String, detail: WorkflowDirectoryUpdate?, sequence: Long) {
        catalogRead.pending?.record(id, detail, sequence)
        rulesRead.pending?.record(id, detail, sequence)
    }

    private suspend fun <T> read(block: suspend () -> T): Result<T> =
        try {
            val value = block()
            currentCoroutineContext().ensureActive()
            Result.success(value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (authorized()) reportSessionFailure(error, currentCoroutineContext()[Job])
            Result.failure(error)
        }

    private fun reportSessionFailure(error: Exception, callerJob: Job? = null) {
        if (error.isUnauthenticatedFailure()) {
            if (catalogRead.job !== callerJob) catalogRead.invalidate()
            else catalogRead.receipt = null
            if (rulesRead.job !== callerJob) rulesRead.invalidate() else rulesRead.receipt = null
            if (connectionsRead.job !== callerJob) connectionsRead.invalidate()
            else connectionsRead.receipt = null
            if (detailLoad !== callerJob) cancelDetailRead()
            val retiringWrite = writeJob?.takeIf { it !== callerJob }
            val cancelledOtherWrite = retiringWrite != null
            if (cancelledOtherWrite) {
                writeJob = null
                readsAfterWrite.clear()
            }
            details.clear()
            chatRules.clear()
            chatRead?.cancel()
            chat.value = ChatAutomationState()
            mutable.value =
                mutable.value.copy(
                    catalog = null,
                    catalogStartedAt = null,
                    rules = null,
                    connections = null,
                    detail = null,
                    detailReadStart = null,
                    catalogFailure = null,
                    rulesFailure = null,
                    connectionsFailure = null,
                    detailFailure = null,
                    writing = if (cancelledOtherWrite) false else mutable.value.writing,
                    toggles = emptyMap(),
                    editing = null,
                    savedRuleId = null,
                    issue = null,
                )
            retiringWrite?.cancel()
        }
        if (error.isWorkspaceSessionFailure()) onFailure(error)
    }
}

private enum class WorkflowReadScope {
    Detail,
    Catalog,
    Rules,
    Connections,
}

private val directoryScopes =
    setOf(WorkflowReadScope.Catalog, WorkflowReadScope.Rules, WorkflowReadScope.Connections)
private val catalogScope = setOf(WorkflowReadScope.Catalog)
private val allReadScopes = WorkflowReadScope.entries.toSet()

private class WorkflowRangeRead {
    var receipt: TimedMemorySnapshot<Long>? = null
    val isFresh: Boolean
        get() = receipt?.isFresh() == true

    var job: Job? = null
    var pending: WorkflowRangeAttempt? = null

    fun isNewerThan(sequence: Long): Boolean = (receipt?.value ?: 0L) > sequence

    fun cancel() {
        job?.cancel()
        job = null
        pending = null
    }

    fun invalidate() {
        cancel()
        receipt = null
    }
}

private class WorkflowRangeAttempt(val sequence: Long) {
    val updates = mutableMapOf<String, WorkflowDirectoryUpdate?>()

    fun record(id: String, update: WorkflowDirectoryUpdate?, fromSequence: Long) {
        // A confirmed loss of access also removes the workflow from this in-flight result.
        if (update == null || fromSequence > sequence) updates[id] = update
    }
}

private const val WORKFLOW_DETAIL_CACHE_CAPACITY = 8

private class WorkflowDirectoryUpdate(detail: WorkflowDetail) {
    private val name = detail.name
    private val displayName = detail.displayName
    private val description = detail.description
    private val canManage = detail.canManage
    private val shadowedBy =
        detail.shadowedBy?.let { WorkflowShadow(it.id, it.name, it.displayName) }
    private val visibility =
        when (detail.visibility) {
            WorkflowDetailVisibility.PUBLIC -> WorkflowVisibility.Public
            WorkflowDetailVisibility.PRIVATE -> WorkflowVisibility.Private
        }
    val automations = detail.automations

    fun applyTo(row: WorkflowCatalogItem): WorkflowCatalogItem =
        row.copy(
            name = name,
            displayName = displayName,
            description = description,
            canManage = canManage,
            visibility = visibility,
            shadowedBy = shadowedBy,
        )
}

private fun WorkflowCatalogItem.chatOwner() = ChatWorkflow(id, name, displayName, description)

private fun ChatRuleGroups.withCatalog(
    catalog: Map<String, WorkflowCatalogItem>?,
    updates: Map<String, WorkflowDirectoryUpdate?> = emptyMap(),
): ChatRuleGroups {
    if (catalog == null) return this
    return buildMap {
        for ((owner, rules) in this@withCatalog) {
            // System workflows are absent from the user catalog.
            val visible =
                if (rules.any { it.official != null } || updates[owner.id] != null) owner
                else catalog[owner.id]?.chatOwner() ?: continue
            this[visible] = rules
        }
    }
}

private fun WorkflowDetail.withSummary(summary: WorkflowCatalogItem): WorkflowDetail =
    copy(
        name = summary.name,
        displayName = summary.displayName,
        description = summary.description,
        canManage = summary.canManage,
        visibility =
            when (summary.visibility) {
                WorkflowVisibility.Public -> WorkflowDetailVisibility.PUBLIC
                WorkflowVisibility.Private -> WorkflowDetailVisibility.PRIVATE
            },
        shadowedBy =
            summary.shadowedBy?.let { WorkflowDetailShadowedBy(it.id, it.name, it.displayName) },
    )

private fun WorkflowDetail.withRules(rules: List<WorkflowAutomation>): WorkflowDetail =
    if (automations == rules) this else copy(automations = rules)

private fun Map<String, List<WorkflowAutomation>>.withDirectoryUpdates(
    updates: Map<String, WorkflowDirectoryUpdate?>,
): Map<String, List<WorkflowAutomation>> {
    if (updates.all { (id, update) -> this[id].orEmpty() == update?.automations.orEmpty() })
        return this
    return toMutableMap().apply {
        for ((id, update) in updates) {
            val rules = update?.automations.orEmpty()
            if (rules.isEmpty()) remove(id) else put(id, rules)
        }
    }
}

private fun Exception.toggleOutcomeUnknown(): Boolean = this is ApiFailure && !writeDidNotExecute()

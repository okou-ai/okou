package ai.okou.android.workflows

import ai.okou.android.FeedbackReceipt
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.TimedMemorySnapshot
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.generated.workflows.ChatWorkflow
import ai.okou.android.api.generated.workflows.ChatWorkflowAutomations
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowRequest
import ai.okou.android.api.generated.workflows.WorkflowAccess
import ai.okou.android.api.generated.workflows.WorkflowAccessVisibility
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailFileContentsItem
import ai.okou.android.api.generated.workflows.WorkflowDetailShadowedBy
import ai.okou.android.api.generated.workflows.WorkflowDetailVisibility
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isUnauthenticatedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.rerunWhileRetriesRemain
import ai.okou.android.api.retryBoundedReadWithRemaining
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.api.writeDidNotExecute
import ai.okou.android.markContentReadStart
import ai.okou.android.monotonicTimeSource
import ai.okou.android.nextPaneFeedbackOrder
import ai.okou.android.state.WorkflowTab
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Private visibility confirms the audience by itself. Shared workflows need the role read.
internal sealed interface WorkflowSharing {
    data object Private : WorkflowSharing

    data class Shared(val access: WorkflowAccess) : WorkflowSharing
}

// One identity per uninterrupted period of ownership with the same displayed title.
internal class WorkflowDeleteTarget(val id: String, val title: String)

class WorkflowState
private constructor(
    internal val membership: WorkflowMembership,
    val catalogStartedAt: TimeMark?,
    internal val rules: Map<String, List<WorkflowAutomation>>?,
    val connections: Set<String>?,
    internal val detail: WorkflowDetail?,
    internal val deleteTarget: WorkflowDeleteTarget?,
    private val fileCompleteness: Lazy<Boolean>,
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
    internal val sharing: WorkflowSharing? = null,
    internal val deletedId: String? = null,
) {
    internal val access
        get() = (sharing as? WorkflowSharing.Shared)?.access

    internal val contentEditable
        get() = detail?.canManage == true || access?.canEdit == true

    internal val filesComplete by fileCompleteness

    private fun deleteTargetFor(updated: WorkflowDetail?): WorkflowDeleteTarget? {
        if (updated === detail) return deleteTarget
        if (updated == null || !updated.canManage) return null
        val title = workflowDisplayTitle(updated.name, updated.displayName)
        return deleteTarget?.takeIf { it.id == updated.id && it.title == title }
            ?: WorkflowDeleteTarget(updated.id, title)
    }

    // Role and rule updates can replace the detail while retaining both immutable file lists.
    private fun fileCompletenessFor(updated: WorkflowDetail?): Lazy<Boolean> {
        val files = updated?.files
        val contents = updated?.fileContents
        if (files === detail?.files && contents === detail?.fileContents) return fileCompleteness
        return lazy { completeWorkflowFiles(files, contents) != null }
    }

    internal val viewingFile
        get() = editing is WorkflowEditSession.File && !contentEditable && !hasUnsavedEdits

    constructor(
        catalog: List<WorkflowCatalogItem>? = null,
        catalogStartedAt: TimeMark? = null,
        catalogFailure: WorkflowReadFailure? = null,
    ) : this(
        membership = WorkflowMembership(catalog),
        catalogStartedAt = catalogStartedAt,
        rules = null,
        connections = null,
        detail = null,
        deleteTarget = null,
        fileCompleteness = lazyOf(false),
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

    val catalog: List<WorkflowCatalogItem>?
        get() = membership.visible

    val catalogRefreshing: Boolean
        get() = catalogStartedAt != null

    val hasDetail: Boolean
        get() = detail != null

    val isEditing: Boolean
        get() = editing != null

    val hasUnsavedEdits: Boolean
        get() =
            when (val draft = editor) {
                is WorkflowEdit.File -> draft.differsFrom(draft.replacementIn(detail))
                else -> draft?.changed == true
            }

    internal val editor: WorkflowEdit?
        get() = editing?.draft

    internal fun copy(
        membership: WorkflowMembership = this.membership,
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
        sharing: WorkflowSharing? = retainedSharing(detail),
        deletedId: String? = this.deletedId,
    ): WorkflowState =
        WorkflowState(
            membership = membership,
            catalogStartedAt = catalogStartedAt,
            rules = rules,
            connections = connections,
            detail = detail,
            deleteTarget = deleteTargetFor(detail),
            fileCompleteness = fileCompletenessFor(detail),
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
            sharing = sharing,
            deletedId = deletedId,
        )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WorkflowState) return false
        return membership == other.membership &&
            catalogStartedAt == other.catalogStartedAt &&
            rules == other.rules &&
            connections == other.connections &&
            detail == other.detail &&
            deleteTarget === other.deleteTarget &&
            detailReadStart == other.detailReadStart &&
            catalogFailure == other.catalogFailure &&
            rulesFailure == other.rulesFailure &&
            connectionsFailure == other.connectionsFailure &&
            detailFailure == other.detailFailure &&
            writing == other.writing &&
            toggles == other.toggles &&
            issue == other.issue &&
            editing == other.editing &&
            savedRuleId == other.savedRuleId &&
            sharing == other.sharing &&
            deletedId == other.deletedId
    }

    override fun hashCode(): Int {
        var result = membership.hashCode()
        result = 31 * result + (catalogStartedAt?.hashCode() ?: 0)
        result = 31 * result + (rules?.hashCode() ?: 0)
        result = 31 * result + (connections?.hashCode() ?: 0)
        result = 31 * result + (detail?.hashCode() ?: 0)
        result = 31 * result + (deleteTarget?.hashCode() ?: 0)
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
        result = 31 * result + (sharing?.hashCode() ?: 0)
        result = 31 * result + (deletedId?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "WorkflowState(catalog=$catalog, catalogStartedAt=$catalogStartedAt, rules=$rules, " +
            "connections=$connections, detailId=${detail?.id}, detailReadStart=$detailReadStart, " +
            "catalogFailure=$catalogFailure, rulesFailure=$rulesFailure, " +
            "connectionsFailure=$connectionsFailure, detailFailure=$detailFailure, " +
            "writing=$writing, toggles=$toggles, issue=$issue, editing=$editing, " +
            "savedRuleId=$savedRuleId)"
}

internal data class WorkflowReadStart(val workflowId: String, val startedAt: TimeMark)

private fun WorkflowState.reconcileEditor(): WorkflowState {
    val session = editing ?: return this
    if (detail == null) return copy(editing = null)
    if (writing) return this
    val before = session.draft
    // A visible shared workflow may become read-only while there is unsaved input.
    // Keep that draft frozen until the member regains edit access or discards it.
    if (session !is WorkflowEditSession.Rule && !contentEditable && hasUnsavedEdits) return this
    if (!session.receiveConfirmed(detail, contentEditable)) return copy(editing = null)
    // Only an existing rule has an authoritative counterpart on a refresh. A new
    // rule may submit untouched defaults and still needs to show a rejection.
    val rejected = issue?.rejectedDraft ?: return this
    if (rejected is WorkflowEdit.Rule && rejected.id == null) return this
    if (before != rejected || !hasUnsavedEdits) return copy(issue = null)
    return if (session.draft != rejected) copy(issue = issue.copy(rejectedDraft = session.draft))
    else this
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
    val confirmedFailure: Boolean = false,
    val failedDeletion: FeedbackReceipt<WorkflowDeleteTarget>? = null,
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
    val needsConnections
        get() = rules.orEmpty().any { it.source.connector != null }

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
    private val service: WorkflowService,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val onRunAccepted: (String) -> Unit = {},
    commandCache: File? = null,
    private val monotonicMillis: () -> Long = MemorySnapshotClock::nowMillis,
) : ViewModel() {
    private val operations = service.operations
    private val mutable = MutableStateFlow(WorkflowState())
    val state = mutable.asStateFlow()
    private val scopeUpdates = MutableStateFlow(0L)
    private val readClock = monotonicTimeSource(monotonicMillis)
    private var visible = false
    private var searchingCatalog = false
    private var foreground = false
    private var selected: String? = null
    private var tab = WorkflowTab.Instructions
    val repository =
        WorkflowRepository(
            service.composer,
            commandCache,
            viewModelScope,
            authorized,
            ::reportSessionFailure,
            onAccessDenied = ::clearAccess,
            onCommandsReceived = ::publishCommands,
        )
    private val catalogRead = repository.catalogRead
    internal val imports =
        WorkflowImports(
            operations,
            active = { authorized() && visible && foreground },
            report = { error ->
                if (error.isAccessDeniedFailure()) repository.denyAccess()
                reportSessionFailure(error)
            },
            changed = {
                // Results can arrive without a member signal, and leaving cancels the catalog read.
                repository.invalidateCommands()
                refresh(catalogScope)
            },
        )
    private val rulesRead = WorkflowRangeRead()
    private val connectionsRead = WorkflowRangeRead()
    private val details =
        TimedLruSnapshots<String, WorkflowDetail>(WORKFLOW_DETAIL_CACHE_CAPACITY, readClock)
    private val ruleStore = WorkflowRuleStore(WORKFLOW_DETAIL_CACHE_CAPACITY, readClock)
    private val chat = MutableStateFlow(ChatAutomationState())
    internal val chatAutomations = chat.asStateFlow()
    private val chatRead =
        CoalescedRead(
            scope = viewModelScope,
            canRead = ::canReadChat,
            rerunPendingOnFailure = ::rerunWhileRetriesRemain,
            onStart = {
                chat.value =
                    chat.value.copy(
                        startedAt = chat.value.startedAt ?: markContentReadStart(readClock),
                        failure = chat.value.failure.whileReading(chat.value.rules != null),
                    )
            },
            read = {
                val threadId = chat.value.threadId ?: return@CoalescedRead null
                readRules { operations.chatAutomations(threadId) }
            },
            onSuccess = ::receiveChatAutomations,
            isAccessDenied = {
                it.isAccessDeniedFailure() || (it as? ApiFailure.Http)?.status == 404
            },
            onSessionFailure = { reportSessionFailure(it) },
            onFailure = { _, denied ->
                if (denied) chat.value.threadId?.let(::forgetChatAutomations)
                else
                    chat.value =
                        chat.value.copy(
                            failure = WorkflowReadFailure.Failed(repository.nextSequence()),
                            startedAt = null,
                        )
            },
            onFinish = {
                if (chat.value.startedAt != null) chat.value = chat.value.copy(startedAt = null)
            },
        )
    private val pendingRuleReads = mutableSetOf<WorkflowRuleOwners>()
    private var detailLoad: Job? = null
    private var detailRetryWait: Job? = null
    private var pendingDetail: DetailRefresh? = null
    private var writeJob: Job? = null
    private val readsAfterWrite = mutableSetOf<WorkflowReadScope>()

    override fun onCleared() {
        imports.close()
    }

    fun visibilityChanged(open: Boolean, retainCurrentVisit: Boolean = false) {
        if (visible == open) return
        visible = open
        scopeUpdates.value++
        if (open) {
            if (!retainCurrentVisit) presentCachedRanges()
            refresh()
        } else {
            imports.close()
            stopReads(keepCatalog = searchingCatalog)
            if (!retainCurrentVisit) {
                // A direct link closes without selecting another ID. Keep only its metadata.
                val current = mutable.value
                mutable.value =
                    current.copy(detail = current.detail?.copy(fileContents = null), sharing = null)
            }
        }
    }

    fun searchVisibilityChanged(open: Boolean) {
        if (searchingCatalog == open) return
        searchingCatalog = open
        if (open) {
            if (!visible && !catalogRead.isFresh) {
                val current = mutable.value
                mutable.value =
                    current.copy(
                        membership = current.membership.copy(rows = null),
                        catalogFailure = null,
                    )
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
            refresh(joinOnly = true)
            joinChatReads()
        } else {
            chatRead.cancel(keepScheduledRetry = true)
            stopReads(keepScheduledRetry = true)
        }
    }

    fun showChatAutomations(threadId: String?) {
        if (chat.value.threadId == threadId) return
        chatRead.cancel()
        if (!visible) connectionsRead.cancel()
        chat.value =
            ChatAutomationState(
                threadId = threadId,
                groups =
                    threadId
                        ?.takeIf { authorized() }
                        ?.let { ruleStore.cachedChat(it, state.value.membership.unresolved) },
                pending = chat.value.pending,
            )
        if (threadId != null && !connectionsRead.isFresh) {
            mutable.value = mutable.value.copy(connections = null, connectionsFailure = null)
        }
        joinChatReads()
    }

    fun forgetChatAutomations(threadId: String) {
        ruleStore.forgetChat(threadId)
        if (chat.value.threadId == threadId) {
            chatRead.cancel()
            if (!visible) connectionsRead.cancel()
            chat.value =
                ChatAutomationState(
                    threadId = threadId,
                    failure = WorkflowReadFailure.Unavailable,
                    pending = chat.value.pending,
                )
        }
    }

    fun realtimeChanged(
        automationThreads: Set<String> = emptySet(),
        workflowThreads: Set<String> = emptySet(),
        skillImport: Boolean = false,
        connectorSlugs: Set<String> = emptySet(),
        accountAccessChanged: Boolean = false,
        resync: Boolean = false,
    ) {
        val connectionsChanged =
            resync || accountAccessChanged || connectorSlugs.any { it in workflowConnectors }
        // Rules carry account-specific fields, including Calendar reconnection warnings.
        val rulesChanged = connectionsChanged || automationThreads.isNotEmpty()
        // A desktop import can shadow a shared command in any chat, even after dismissal.
        val memberCatalogChanged = resync || skillImport
        val catalogChanged = memberCatalogChanged || workflowThreads.isNotEmpty()
        if (!rulesChanged && !catalogChanged) return
        if (!authorized()) return

        val affectedChats =
            if (connectionsChanged && !resync) {
                val connectors = if (accountAccessChanged) workflowConnectors else connectorSlugs
                automationThreads + ruleStore.chatsUsing(connectors)
            } else automationThreads
        ruleStore.invalidateChats(affectedChats, resync)
        if (connectionsChanged) {
            // Supersede a dispatched response, but let a scheduled retry serve this change.
            connectionsRead.receipt = null
            connectionsRead.pending?.invalidated = true
        }
        if (catalogChanged) repository.invalidateCommands()
        if (memberCatalogChanged) imports.invalidateResults()
        if (!foreground) {
            // A kept shared-access retry only reads the role; preserve a full detail refresh.
            if (rulesChanged && detailLoad != null && detailRetryWait === detailLoad) {
                queueDetailRefresh()
            }
            return
        }

        if (visible || searchingCatalog) {
            refresh(
                buildSet {
                    if (catalogChanged) add(WorkflowReadScope.Catalog)
                    if (rulesChanged) {
                        add(WorkflowReadScope.Rules)
                        add(WorkflowReadScope.Detail)
                    }
                    if (connectionsChanged) add(WorkflowReadScope.Connections)
                },
            )
        }
        if (catalogChanged) repository.refreshSuggestions(workflowThreads, memberCatalogChanged)

        val threadId = chat.value.threadId ?: return
        if (resync || threadId in affectedChats || connectionsChanged && chatRead.running) {
            invalidateChatAutomations(threadId, connectionsChanged)
        } else if (connectionsChanged) {
            refreshChatConnections()
        }
    }

    private fun canReadChat() =
        foreground && authorized() && !mutable.value.writing && chat.value.threadId != null

    private fun canReadCatalog() =
        foreground && authorized() && (visible || searchingCatalog) && !mutable.value.writing

    private fun canReadRules() = foreground && authorized() && visible && !mutable.value.writing

    private fun canReadConnections() =
        foreground &&
            authorized() &&
            (visible || chat.value.threadId != null && chat.value.needsConnections)

    private fun canReadDetail(id: String) =
        foreground && authorized() && visible && selected == id && mutable.value.deletedId != id

    private fun refreshChatConnections(joinOnly: Boolean = false) {
        if (!visible && canReadChat() && chat.value.needsConnections) loadConnections(joinOnly)
    }

    private fun joinChatReads() {
        refreshChatConnections(joinOnly = true)
        chatRead.join()
    }

    internal fun invalidateChatAutomations(threadId: String, connectionsChanged: Boolean = false) {
        if (chat.value.threadId != threadId) return
        // A pending rules retry covers rule-only signals, but cannot refresh connections.
        if (connectionsChanged || !chatRead.running) refreshChatConnections()
        chatRead.refresh()
    }

    private fun receiveChatAutomations(result: Pair<ChatWorkflowAutomations, WorkflowRuleOwners>) {
        if (chatRead.pending) return
        val threadId = chat.value.threadId ?: return
        val checkingConnections = chat.value.needsConnections
        val (rules, catalog) = result
        ruleStore.replaceChat(threadId, rules, catalog)
        publishRules(chatReceived = true)
        if (!checkingConnections && chat.value.needsConnections) loadConnections()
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
        val owner =
            current.groups
                ?.entries
                ?.firstOrNull { (_, rules) ->
                    rules.any { it.id == ruleId && it.official == null }
                }
                ?.key ?: return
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
                        ruleStore.detach(owner.id, threadId)
                        publishRunTargetChange(owner.id)
                    }
                    ChatRunOutcome.Queued
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!authorized()) return@launch
                    reportSessionFailure(error)
                    when ((error as? ApiFailure.Http)?.status) {
                        404 -> {
                            ruleStore.removeRule(owner.id, ruleId)
                            publishRunTargetChange(owner.id)
                        }
                        // Losing write access to one rule does not revoke access to the list.
                        403,
                        409 -> invalidateChatAutomations(threadId)
                    }
                    if (error.workflowWriteRejected()) ChatRunOutcome.Rejected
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

    private fun publishRunTargetChange(workflowId: String) {
        publishRules()
        // The user can leave the source chat while Run now is in flight. Reads started
        // on the next page can still contain the deleted rule or its old delivery.
        refreshChatConnections()
        chatRead.replace(keepScheduledRetry = true)
        if (rulesRead.pending != null) {
            rulesRead.cancel()
            loadDirectoryRules()
        }
        if (selected == workflowId && detailLoad?.isActive == true) {
            if (detailRetryWait === detailLoad) {
                queueDetailRefresh()
            } else {
                cancelDetailRead()
                loadDetail(workflowId)
            }
        }
    }

    internal fun clearChatRunOutcome(receipt: FeedbackReceipt<ChatRunOutcome>) {
        chat.value = chat.value.copy(outcomes = chat.value.outcomes - receipt)
    }

    // Cached details only carry metadata. Render each range from the same confirmed rules.
    private fun cachedDetail(id: String): WorkflowDetail? =
        if (id in state.value.membership.unresolved) null
        else details.getFresh(id)?.withRules(ruleStore.forWorkflow(id))

    private fun publishCommands(byId: Map<String, ComposerWorkflow>) {
        // A command response confirms labels for matching IDs without refreshing detail age.
        details.updateValues { id, cached -> cached.withCommand(byId[id]) }
        ruleStore.updateCommands(byId)
        val current = mutable.value
        val detail = current.detail?.let { it.withCommand(byId[it.id]) }
        val membership = current.membership.withCommands(byId)
        publishChat(chatReceived = false, membership.unresolved)
        if (membership == current.membership && detail == current.detail) return
        val rules =
            if (current.rules != null && membership.unresolved != current.membership.unresolved)
                ruleStore.directory(membership.unresolved)
            else current.rules
        mutable.value =
            current.copy(detail = detail, membership = membership, rules = rules).reconcileEditor()
    }

    internal fun useTarget(shown: ComposerWorkflow): WorkflowUseTarget? {
        val detail = state.value.detail ?: return null
        if (!authorized() || selected != detail.id) return null
        val current = repository.state.value.commandFor(detail) ?: return null
        if (current.id != shown.id || current.name != shown.name) return null
        return WorkflowUseTarget(current.id, current.name)
    }

    private fun publishChat(chatReceived: Boolean, unresolved: Set<String>) {
        val current = chat.value
        val threadId = current.threadId
        if (threadId != null && (chatReceived || current.groups != null)) {
            chat.value =
                current.copy(
                    groups = ruleStore.chat(threadId, unresolved),
                    failure = current.failure.takeUnless { chatReceived },
                    startedAt = current.startedAt.takeUnless { chatReceived },
                )
        }
    }

    private fun publishRules(
        state: WorkflowState = mutable.value,
        directoryLoaded: Boolean = state.rules != null,
        chatReceived: Boolean = false,
    ) {
        val unresolved = state.membership.unresolved
        publishChat(chatReceived, unresolved)
        val detail = state.detail?.let { it.withRules(ruleStore.forWorkflow(it.id)) }
        mutable.value =
            state
                .copy(
                    detail = detail,
                    rules = if (directoryLoaded) ruleStore.directory(unresolved) else null,
                    issue =
                        state.issue?.takeUnless { issue ->
                            detail != null &&
                                issue.ruleId != null &&
                                ruleStore.rule(detail.id, issue.ruleId) == null
                        },
                )
                .reconcileEditor()
        // An older directory read can still need a newer detail after its metadata is evicted.
        ruleStore.prune(directoryLoaded, chat.value.threadId) { id ->
            id == detail?.id || id in details.keys || pendingRuleReads.any { id in it.newerDetails }
        }
    }

    private fun stopReads(keepCatalog: Boolean = false, keepScheduledRetry: Boolean = false) {
        stopWorkflowReads(keepCatalog, keepScheduledRetry)
        connectionsRead.cancel(keepScheduledRetry)
    }

    private fun stopWorkflowReads(
        keepCatalog: Boolean = false,
        keepScheduledRetry: Boolean = false,
    ) {
        if (!keepCatalog) cancelCatalogRead(keepScheduledRetry)
        rulesRead.cancel(keepScheduledRetry)
        cancelDetailRead(keepScheduledRetry)
    }

    private fun cancelCatalogRead(keepScheduledRetry: Boolean = false) {
        catalogRead.cancel(keepScheduledRetry)
        if (catalogRead.job == null && mutable.value.catalogRefreshing) {
            mutable.value = mutable.value.copy(catalogStartedAt = null)
        }
    }

    private fun cancelDetailRead(keepScheduledRetry: Boolean = false) {
        val retiring = detailLoad
        if (retiring != null && keepScheduledRetry && detailRetryWait === retiring) return
        pendingDetail = null
        retiring?.cancel()
        detailLoad = null
        if (detailRetryWait === retiring) detailRetryWait = null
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
                deletedId = current.deletedId.takeUnless { newSelection },
                detail = if (newSelection) id?.let(::cachedDetail) else current.detail,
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
        val membership =
            if (searchingCatalog || catalogRead.isFresh) current.membership
            else current.membership.copy(rows = null)
        val rules = current.rules.takeIf { rulesRead.isFresh }
        val connections = current.connections.takeIf { connectionsRead.isFresh }
        val detail = selected?.let(::cachedDetail)
        mutable.value =
            current.copy(
                membership = membership,
                rules = rules,
                connections = connections,
                detail = detail,
                catalogFailure = current.catalogFailure.takeIf { membership.visible != null },
                rulesFailure = current.rulesFailure.takeIf { rules != null },
                connectionsFailure = current.connectionsFailure.takeIf { connections != null },
                detailFailure = current.detailFailure.takeIf { detail != null },
            )
    }

    private fun refresh(scopes: Set<WorkflowReadScope> = allReadScopes, joinOnly: Boolean = false) {
        if (!authorized() || !foreground || !visible && !searchingCatalog) return
        val activeScopes =
            if (visible) scopes
            else if (WorkflowReadScope.Catalog in scopes) catalogScope else return
        for (scope in activeScopes) {
            // Connection retries continue during workflow writes and can consume this refresh.
            if (mutable.value.writing && scope != WorkflowReadScope.Connections) {
                readsAfterWrite.add(scope)
                continue
            }
            when (scope) {
                WorkflowReadScope.Detail -> selected?.let { loadDetail(it, joinOnly = joinOnly) }
                WorkflowReadScope.Catalog -> loadCatalog(joinOnly)
                WorkflowReadScope.Rules -> loadDirectoryRules(joinOnly)
                WorkflowReadScope.Connections -> loadConnections(joinOnly)
            }
        }
    }

    private fun loadCatalog(joinOnly: Boolean = false) {
        var startedMark: TimeMark? = null
        refreshRange(
            catalogRead,
            canRead = ::canReadCatalog,
            joinOnly = joinOnly,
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
            fetch = service::visibleWorkflows,
            receive = ::publishCatalog,
            denied = repository::denyAccess,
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
    ): Pair<T, WorkflowRuleOwners> {
        val start = repository.nextSequence()
        val before = catalogRead.receipt
        val owners = WorkflowRuleOwners(start)
        pendingRuleReads.add(owners)
        try {
            val rules = fetch()
            if (catalogRead.receipt !== before) {
                owners.catalog = mutable.value.membership.rows?.associateBy(WorkflowCatalogItem::id)
            }
            owners.commands = repository.commandsAfter(start)
            return rules to owners
        } finally {
            pendingRuleReads.remove(owners)
        }
    }

    private fun loadDirectoryRules(joinOnly: Boolean = false) {
        refreshRange(
            rulesRead,
            canRead = ::canReadRules,
            joinOnly = joinOnly,
            fetch = { readRules(operations::workflowAutomations) },
            receive = { (directory, owners), _ ->
                ruleStore.replaceDirectory(directory, owners)
                publishRules(mutable.value.copy(rulesFailure = null), directoryLoaded = true)
            },
            denied = {
                publishRules(
                    mutable.value.copy(rulesFailure = WorkflowReadFailure.Unavailable),
                    directoryLoaded = false,
                )
            },
            failure = { mutable.value = mutable.value.copy(rulesFailure = it) },
        )
    }

    private fun loadConnections(joinOnly: Boolean = false) {
        refreshRange(
            connectionsRead,
            canRead = ::canReadConnections,
            joinOnly = joinOnly,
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
        canRead: () -> Boolean,
        joinOnly: Boolean = false,
        started: () -> Unit = {},
        fetch: suspend () -> T,
        receive: (T, WorkflowRangeAttempt) -> Unit,
        denied: () -> Unit,
        failure: (WorkflowReadFailure) -> Unit,
        finished: () -> Unit = {},
    ) {
        if (range.job?.isActive == true) {
            if (!joinOnly) range.pendingRefresh = true
            return
        }
        if (!canRead()) return
        range.pendingRefresh = false
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val owner = coroutineContext.job
                fun current() = isActive && range.job === owner && canRead()
                try {
                    if (!current()) return@launch
                    started()
                    do {
                        range.pendingRefresh = false
                        retryReads(
                            canRead = ::current,
                            awaitRetry = { wait ->
                                range.retryWait = owner
                                if (range === connectionsRead) delay(wait)
                                else awaitWorkflowRetry(wait)
                                range.retryWait = null
                            },
                            publishFailure = { if (!range.pendingRefresh) failure(it) },
                        ) { remaining ->
                            range.pendingRefresh = false
                            val attempt = WorkflowRangeAttempt(repository.nextSequence())
                            range.pending = attempt
                            val result =
                                try {
                                    read(fetch)
                                } finally {
                                    if (range.pending === attempt) range.pending = null
                                }
                            if (!current()) {
                                range.pendingRefresh = false
                                return@retryReads null
                            }
                            val error = result.exceptionOrNull()
                            when {
                                error?.isAccessDeniedFailure() == true -> {
                                    range.pendingRefresh = false
                                    range.receipt = null
                                    denied()
                                    null
                                }
                                error?.isWorkspaceSessionFailure() == true -> {
                                    range.pendingRefresh = false
                                    error
                                }
                                error != null -> {
                                    if (
                                        range.pendingRefresh && !rerunWhileRetriesRemain(remaining)
                                    ) {
                                        range.pendingRefresh = false
                                    }
                                    error
                                }
                                // A newer change superseded this response after dispatch.
                                attempt.invalidated -> null
                                else -> {
                                    range.receipt =
                                        TimedMemorySnapshot(attempt.sequence, readClock.markNow())
                                    receive(result.getOrThrow(), attempt)
                                    null
                                }
                            }
                        }
                    } while (current() && range.pendingRefresh)
                } finally {
                    if (range.job === owner) {
                        range.job = null
                        if (range.retryWait === owner) range.retryWait = null
                    }
                    if (isActive) finished()
                }
            }
        range.job = job
        job.start()
    }

    private fun publishCatalog(
        directory: List<WorkflowCatalogItem>,
        attempt: WorkflowRangeAttempt,
    ) {
        mutable.value.deletedId?.let { attempt.changes.deny(it) }
        val unresolved = mutableSetOf<String>()
        val rows = attempt.changes.catalog(directory, unresolved)
        val membership = WorkflowMembership(rows, unresolved)
        repository.replaceCatalog(directory, attempt.changes)
        val summaries = rows.associateBy(WorkflowCatalogItem::id)
        val current = mutable.value
        ruleStore.updateCatalog(summaries)
        val previouslyKnown = details.keys.toMutableSet()
        selected?.takeUnless { it == current.deletedId }?.let(previouslyKnown::add)
        val removed = previouslyKnown - summaries.keys
        for (id in removed) details.remove(id)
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
        publishRules(
            current.copy(
                membership = membership,
                catalogStartedAt = current.catalogStartedAt.takeIf { catalogRead.pendingRefresh },
                catalogFailure = null,
                detail = detail,
                detailReadStart = current.detailReadStart.takeUnless { lostSelected },
                sharing = current.confirmedSharing(detail),
                detailFailure =
                    if (lostSelected) WorkflowReadFailure.Unavailable else current.detailFailure,
                savedRuleId = current.savedRuleId.takeUnless { lostSelected },
                toggles = if (lostSelected) emptyMap() else current.toggles,
                issue = current.issue.takeUnless { lostSelected },
            ),
        )
        if (
            current.detail?.visibility != detail?.visibility ||
                current.detail?.canManage != detail?.canManage
        )
            loadSharedAccess()
    }

    private fun cancelWriteUnlessCaller(caller: Job? = null) {
        val pending = writeJob ?: return
        if (pending === caller) return
        writeJob = null
        readsAfterWrite.clear()
        pending.cancel()
    }

    private fun clearAccess() {
        imports.close()
        cancelWriteUnlessCaller()
        chat.value.threadId?.let(::forgetChatAutomations)
        ruleStore.clear()
        catalogRead.invalidate()
        rulesRead.invalidate()
        connectionsRead.invalidate()
        cancelDetailRead()
        details.clear()
        mutable.value =
            mutable.value.copy(
                membership = WorkflowMembership(),
                catalogStartedAt = null,
                rules = null,
                connections = null,
                detail = null,
                writing = false,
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

    // A newer catalog or content response can reveal sharing without returning the role.
    private fun loadSharedAccess(refresh: Boolean = false) {
        val state = mutable.value
        val detail = state.detail ?: return
        if (
            visible &&
                foreground &&
                detail.visibility == WorkflowDetailVisibility.PUBLIC &&
                (refresh || state.access == null) &&
                WorkflowReadScope.Detail !in readsAfterWrite
        )
            loadDetail(detail.id, accessOnly = true)
    }

    private enum class DetailRefresh {
        Sync,
        AfterWrite,
    }

    private fun queueDetailRefresh() {
        if (pendingDetail == null) pendingDetail = DetailRefresh.Sync
    }

    private fun loadDetail(id: String, accessOnly: Boolean = false, joinOnly: Boolean = false) {
        // The route may still be visible while a confirmed deletion is waiting to pop.
        if (mutable.value.deletedId == id) return
        if (detailLoad?.isActive == true) {
            // A full refresh also reads the role. A role read alone cannot replace a full refresh.
            if (!joinOnly && !accessOnly && selected == id) queueDetailRefresh()
            return
        }
        if (!canReadDetail(id)) return
        pendingDetail = null
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val owner = coroutineContext.job
                fun current() = isActive && detailLoad === owner && canReadDetail(id)
                var readStart: WorkflowReadStart? = null
                try {
                    if (!current()) return@launch
                    readStart = WorkflowReadStart(id, markContentReadStart(readClock))
                    mutable.value = mutable.value.copy(detailReadStart = readStart)
                    if (accessOnly || readDetail(id, ::current)) loadAccess(id, ::current)
                    while (current() && pendingDetail != null) {
                        if (readDetail(id, ::current)) loadAccess(id, ::current)
                    }
                } finally {
                    if (detailLoad === owner) {
                        detailLoad = null
                        if (detailRetryWait === owner) detailRetryWait = null
                        pendingDetail = null
                    }
                    if (readStart != null && mutable.value.detailReadStart === readStart) {
                        mutable.value = mutable.value.copy(detailReadStart = null)
                    }
                }
            }
        detailLoad = job
        job.start()
    }

    // File changes also read the detail. A denied read invalidates the cached content,
    // while a rejected PATCH may only mean the workflow is now read-only.
    private suspend fun fetchVisibleWorkflow(id: String): WorkflowDetail? {
        val detail =
            try {
                operations.workflow(id)
            } catch (error: ApiFailure.Http) {
                if (error.status != 403 && error.status != 404) throw error
                null
            }
        currentCoroutineContext().ensureActive()
        if (!authorized()) return null
        if (detail != null && detail.id != id) throw ApiFailure.IncompatibleResponse()
        if (detail == null || detail.official != null) {
            publishUnavailableWorkflow(id)
            return null
        }
        return detail
    }

    // Only a confirmed shared detail needs a follow-up role read.
    private suspend fun readDetail(id: String, canRead: () -> Boolean): Boolean {
        repository.hydrate()
        if (!canRead()) return false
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
        var needsAccess = false
        retryReads(
            canRead = canRead,
            awaitRetry = ::awaitDetailRetry,
            publishFailure = { if (pendingDetail == null) publishDetailFailure(it) },
        ) { remaining ->
            pendingDetail = null
            val sequence = repository.nextSequence()
            val response = read { fetchVisibleWorkflow(id) }
            if (!canRead()) {
                pendingDetail = null
                return@retryReads null
            }
            val detail = response.getOrNull()
            val error = response.exceptionOrNull()
            when {
                error?.isUnauthenticatedFailure() == true -> {
                    publishUnavailableWorkflow(id)
                    null
                }
                error?.isWorkspaceSessionFailure() == true -> {
                    pendingDetail = null
                    error
                }
                detail != null -> {
                    publishDetail(detail, sequence)
                    needsAccess =
                        mutable.value.detail?.visibility == WorkflowDetailVisibility.PUBLIC
                    null
                }
                error != null -> {
                    if (!rerunWhileRetriesRemain(remaining)) pendingDetail = null
                    error
                }
                else -> null
            }
        }
        return needsAccess
    }

    private suspend fun loadAccess(id: String, canRead: () -> Boolean) {
        retryReads(
            canRead = canRead,
            awaitRetry = ::awaitDetailRetry,
            publishFailure = { if (pendingDetail == null) publishDetailFailure(it) },
        ) { remaining ->
            // A role cannot confirm a write. Read the workflow first without restarting this retry.
            if (pendingDetail == DetailRefresh.AfterWrite && !readDetail(id, canRead))
                return@retryReads null
            readCurrentAccess(id, canRead, remaining)
        }
    }

    private suspend fun readCurrentAccess(
        id: String,
        canRead: () -> Boolean,
        remainingRetries: Int,
    ): Throwable? {
        do {
            val sequence = repository.nextSequence()
            val result = read { operations.workflowAccess(id) }
            val detail = mutable.value.detail
            if (!canRead() || detail?.id != id) return null
            val failure = result.exceptionOrNull()
            val access = result.getOrNull()
            if (
                failure?.isAccessDeniedFailure() == true ||
                    (failure as? ApiFailure.Http)?.status == 404 ||
                    access?.visibility == WorkflowAccessVisibility.PRIVATE && !access.canManage
            ) {
                publishUnavailableWorkflow(id)
                return null
            }
            if (access == null) {
                if (
                    failure?.isWorkspaceSessionFailure() == true ||
                        !rerunWhileRetriesRemain(remainingRetries)
                ) {
                    pendingDetail = null
                }
                return failure
            }
            if (catalogRead.isNewerThan(sequence)) {
                if (detail.visibility == WorkflowDetailVisibility.PRIVATE) return null
                // A newer catalog confirms sharing but has no role. Discard a stale private
                // response and read only the role unless a queued detail will do so.
                if (access.visibility == WorkflowAccessVisibility.PRIVATE) continue
            }
            publishAccess(detail, access, sequence)
            return null
        } while (pendingDetail == null)
        return null
    }

    private fun publishAccess(detail: WorkflowDetail, access: WorkflowAccess, sequence: Long) {
        val id = detail.id
        val current = mutable.value
        val updated = detail.withAccess(access)
        val item = updated.toCatalogItem()
        val pending = catalogRead.pending
        if (pending != null && pending.sequence < sequence) pending.changes.confirmAccess(item)
        details.updateValues { key, cached ->
            if (key == id) cached.withAccess(access) else cached
        }
        val membership = current.membership.withAccess(item)
        publishRules(
            if (selected == id)
                current.copy(
                    detail = updated,
                    sharing =
                        if (access.visibility == WorkflowAccessVisibility.PRIVATE)
                            WorkflowSharing.Private
                        else WorkflowSharing.Shared(access),
                    membership = membership,
                )
            else current.copy(membership = membership),
        )
    }

    private fun publishUnavailableWorkflow(id: String, deleted: Boolean = false) {
        if (selected == id) {
            if (detailRetryWait != null) cancelDetailRead() else pendingDetail = null
            readsAfterWrite.remove(WorkflowReadScope.Detail)
        }
        pendingRuleReads.forEach { it.remove(id) }
        repository.remove(id)
        ruleStore.removeWorkflow(id)
        details.remove(id)
        val current = mutable.value
        val membership = current.membership.without(id)
        publishRules(
            if (selected == id) {
                current.copy(
                    membership = membership,
                    detail = null,
                    detailFailure = if (deleted) null else WorkflowReadFailure.Unavailable,
                    deletedId = id.takeIf { deleted },
                    editing = null,
                    savedRuleId = null,
                    toggles = emptyMap(),
                    issue = null,
                )
            } else current.copy(membership = membership),
        )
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

    private suspend fun awaitDetailRetry(waitMillis: Long) {
        detailRetryWait = currentCoroutineContext().job
        awaitWorkflowRetry(waitMillis)
        detailRetryWait = null
    }

    private suspend fun awaitWorkflowRetry(waitMillis: Long) {
        delay(waitMillis)
        // A write can outlast the delay. Keep the same retry budget until it settles.
        mutable.first { !it.writing }
    }

    private suspend fun retryReads(
        canRead: () -> Boolean,
        awaitRetry: suspend (Long) -> Unit,
        publishFailure: (WorkflowReadFailure) -> Unit,
        attempt: suspend (remainingRetries: Int) -> Throwable?,
    ) {
        retryBoundedReadWithRemaining(
            canRead = canRead,
            awaitRetry = { wait, _ -> awaitRetry(wait) },
            attempt = attempt,
        ) ?: return
        if (canRead()) publishFailure(WorkflowReadFailure.Failed(repository.nextSequence()))
    }

    fun clearEdit() = edit(null)

    internal fun edit(value: WorkflowEdit?) {
        val state = mutable.value
        if (!authorized() || state.writing) return
        val editing = value?.let { edit ->
            val detail = state.detail ?: return
            // A user action can arrive from the frame before the confirmed values changed.
            when (edit) {
                is WorkflowEdit.Instructions -> {
                    val current = state.editor as? WorkflowEdit.Instructions
                    WorkflowEditSession.Instructions(current?.copy(value = edit.value) ?: edit)
                        .also {
                            if (!it.receiveConfirmed(detail, state.contentEditable)) return
                        }
                }
                is WorkflowEdit.File ->
                    WorkflowEditSession.File(
                        edit.updateConfirmed(
                            detail,
                            state.editor != null || edit.changed,
                            state.contentEditable,
                        ) ?: return,
                    )
                is WorkflowEdit.Rule ->
                    WorkflowEditSession.Rule(edit).also {
                        if (!it.receiveConfirmed(detail)) return
                    }
            }
        }
        val issue =
            state.issue?.takeIf {
                editing != null &&
                    state.editing != null &&
                    (it.failure == WorkflowWriteFailure.UncertainCreate ||
                        it.failure == WorkflowWriteFailure.Network && it.rejectedDraft == null)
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
            state.canEdit(editing.draft)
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
                    // Leaving the page stops retries. A final response still belongs to the
                    // workspace, including a missing rule or an expired session.
                    try {
                        Result.success(operations.setAutomationEnabled(rule.id, enabled))
                    } catch (error: ApiFailure) {
                        if (error.canRetryUnexecutedWrite()) throw error
                        Result.failure(error)
                    }
                }
                .getOrThrow()
        }
    }

    internal fun save(editor: WorkflowEdit, replacing: WorkflowDetailFileContentsItem? = null) {
        val state = mutable.value
        val detail = state.detail ?: return
        val editing = state.editing ?: return
        if (editing.draft != editor) return
        val status = WorkflowEditStatus(state, editing)
        if (!status.canSave) return
        when (editor) {
            is WorkflowEdit.File -> {
                if (status.replacement != replacing) return
                val existing = (editor.target as? WorkflowFileTarget.Existing)?.file
                changeFile(detail, editor.path, (existing ?: replacing)?.content, editor.text)
            }
            is WorkflowEdit.Instructions ->
                mutate(contentWrite = ContentWrite.Instructions) {
                    updateContent(it, editor.updateRequest())
                }
            is WorkflowEdit.Rule -> saveRule(editor)
        }
    }

    internal fun deleteAutomation(target: WorkflowAutomationDeleteTarget): Boolean {
        val state = mutable.value
        val detail = state.detail ?: return false
        if (selected != detail.id || detail.id != target.workflowId || state.editing != null)
            return false
        val current = detail.automations.firstOrNull { it.id == target.ruleId } ?: return false
        if (WorkflowAutomationDeleteTarget(detail.id, current) != target) return false
        return mutate(ruleId = target.ruleId) {
            operations.deleteAutomation(target.ruleId)
            currentCoroutineContext().ensureActive()
            if (!authorized()) return@mutate
            ruleStore.removeRule(target.workflowId, target.ruleId)
            publishRules()
        }
    }

    internal fun deleteWorkflow(reviewed: WorkflowDeleteTarget): Boolean {
        fun canDelete(): Boolean {
            val state = mutable.value
            return state.deleteTarget === reviewed && state.editing == null
        }
        if (!canDelete()) return false
        return mutate(reviewedDeletion = reviewed) {
            operations.deleteWorkflow(reviewed.id) {
                if (!canDelete()) throw CancellationException("Workflow changed before deletion")
            }
            currentCoroutineContext().ensureActive()
            if (!authorized()) return@mutate
            publishUnavailableWorkflow(reviewed.id, deleted = true)
            readsAfterWrite.add(WorkflowReadScope.Catalog)
        }
    }

    internal fun dismissDeleteFailure(receipt: FeedbackReceipt<WorkflowDeleteTarget>) {
        val state = mutable.value
        if (state.issue?.failedDeletion === receipt) mutable.value = state.copy(issue = null)
    }

    internal fun share(
        id: String,
        reviewed: WorkflowSharing,
        request: UpdateWorkflowAccessRequest,
    ): Boolean {
        val state = mutable.value
        if (selected != id || state.editing != null || state.sharing != reviewed) return false
        return mutate { before ->
            // A lost response can mean the change took effect. Wait for the receipt or readback.
            mutable.value = mutable.value.copy(sharing = null)
            val access = operations.updateWorkflowAccess(id, request)
            currentCoroutineContext().ensureActive()
            if (!authorized()) return@mutate
            val latest = mutable.value.detail?.takeIf { it.id == id } ?: before
            publishAccess(latest, access, repository.nextSequence())
            readsAfterWrite.add(WorkflowReadScope.Catalog)
        }
    }

    internal fun deleteFile(id: String, path: String, expected: String): Boolean {
        val detail = mutable.value.detail ?: return false
        if (
            id != detail.id ||
                mutable.value.editing != null ||
                detail.fileContents?.none { it.path == path && it.content == expected } != false
        )
            return false
        return changeFile(detail, path, expected, null)
    }

    private fun changeFile(
        detail: WorkflowDetail,
        path: String,
        expected: String?,
        replacement: String?,
    ): Boolean {
        if (detail.completeFiles() == null) return false
        return mutate(contentWrite = ContentWrite.Files) { latest ->
            if (latest.canManage != detail.canManage) throw WorkflowFileConflict()
            val request =
                withContext(Dispatchers.Default) { latest.fileUpdate(path, expected, replacement) }
            if (!authorized() || selected != detail.id) return@mutate
            updateContent(detail, request)
        }
    }

    private suspend fun updateContent(before: WorkflowDetail, request: UpdateWorkflowRequest) {
        val id = before.id
        val confirmed = operations.updateWorkflow(id, request)
        if (confirmed.id != id) throw ApiFailure.IncompatibleResponse()
        publishDetail(confirmed)
        // Paths and sizes cannot identify a version. Only a complete read supplies the text.
        if (selected == id && !confirmed.files.isNullOrEmpty() && confirmed.completeFiles() == null)
            readsAfterWrite.add(WorkflowReadScope.Detail)
        else if (selected == id) loadSharedAccess()
    }

    private fun saveRule(editor: WorkflowEdit.Rule) {
        val id = editor.id
        if (id == null) {
            mutate(creating = true) { detail ->
                val added = operations.createAutomation(detail.id, editor.value.createRequest())
                publishRule(detail, added, restoreFocus = true)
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
            publishRule(detail, confirmed, restoreRuleFocus)
        }

    private enum class ContentWrite {
        Instructions,
        Files,
    }

    private fun mutate(
        creating: Boolean = false,
        contentWrite: ContentWrite? = null,
        ruleId: String? = null,
        toggleTo: Boolean? = null,
        reviewedDeletion: WorkflowDeleteTarget? = null,
        action: suspend (WorkflowDetail) -> Unit,
    ): Boolean {
        val state = mutable.value
        val detail = state.detail ?: return false
        if (!authorized() || !visible || !foreground || state.writing || detail.id != selected)
            return false
        if (ruleId != null && state.toggles[ruleId]?.phase?.needsReadback == true) return false
        val permitted =
            when {
                creating -> detail.canAddAutomation
                ruleId != null -> detail.canManageAutomation(ruleId)
                contentWrite != null -> state.contentEditable
                else -> detail.canManage
            }
        if (!permitted) {
            if (ruleId != null)
                mutable.value =
                    state.copy(issue = WorkflowWriteIssue(WorkflowWriteFailure.Failed, ruleId))
            return false
        }
        if (catalogRead.job?.isActive == true) readsAfterWrite.add(WorkflowReadScope.Catalog)
        if (rulesRead.job?.isActive == true) readsAfterWrite.add(WorkflowReadScope.Rules)
        if (detailLoad?.isActive == true) readsAfterWrite.add(WorkflowReadScope.Detail)
        stopWorkflowReads(keepScheduledRetry = true)
        if (detailLoad != null) pendingDetail = DetailRefresh.AfterWrite
        chatRead.cancel()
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
                val startSequence = repository.nextSequence()
                var checkingFiles = contentWrite == ContentWrite.Files
                try {
                    // File writes replace the whole set. Check the latest siblings before writing.
                    val target =
                        if (checkingFiles) fetchVisibleWorkflow(detail.id) ?: return@launch
                        else detail
                    checkingFiles = false
                    action(target)
                    if (authorized() && selected == detail.id)
                        mutable.value = mutable.value.copy(editing = null)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (authorized()) reportSessionFailure(error, currentCoroutineContext()[Job])
                    if (!authorized()) return@launch
                    val status = (error as? ApiFailure.Http)?.status
                    // A 404 identifies the write target even if the next read fails. Creating
                    // a rule and editing instructions address the workflow itself.
                    if (status == 404) {
                        if (ruleId == null) {
                            publishUnavailableWorkflow(detail.id)
                        } else {
                            ruleStore.removeRule(detail.id, ruleId)
                            publishRules(mutable.value.copy(editing = null))
                            if (selected == detail.id) readsAfterWrite.add(WorkflowReadScope.Detail)
                        }
                        return@launch
                    }
                    if (selected == detail.id) {
                        if (mutable.value.detail != null) {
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
                                val rejected = error.workflowWriteRejected()
                                val failure =
                                    when {
                                        creating && !rejected ->
                                            WorkflowWriteFailure.UncertainCreate
                                        error is ApiFailure.Network -> WorkflowWriteFailure.Network
                                        error is WorkflowFileConflict ||
                                            !creating && ruleId == null && status == 409 ->
                                            WorkflowWriteFailure.Conflict
                                        else -> WorkflowWriteFailure.Failed
                                    }
                                // A lost create receipt must still block another submission.
                                val rejectedDraft = submittedDraft.takeUnless {
                                    failure == WorkflowWriteFailure.UncertainCreate
                                }
                                mutable.value =
                                    current.copy(
                                        sharing =
                                            current.sharing?.takeUnless {
                                                contentWrite != null &&
                                                    status == 403 &&
                                                    !detail.canManage
                                            },
                                        issue =
                                            WorkflowWriteIssue(
                                                failure,
                                                ruleId,
                                                rejectedDraft,
                                                confirmedFailure = !checkingFiles && rejected,
                                                failedDeletion =
                                                    reviewedDeletion?.let(::FeedbackReceipt),
                                            ),
                                    )
                            }
                        }
                        val latest = (error as? WorkflowFileConflict)?.latest
                        if (latest != null && visible) {
                            publishDetail(latest, startSequence)
                            loadSharedAccess(refresh = true)
                        } else readsAfterWrite.add(WorkflowReadScope.Detail)
                    } else {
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
                            // A command read may have confirmed labels while the draft was frozen.
                            mutable.value =
                                current
                                    .copy(writing = false, toggles = updatedToggles)
                                    .reconcileEditor()
                        }
                        val pending = readsAfterWrite.toSet()
                        readsAfterWrite.clear()
                        if (authorized() && pending.isNotEmpty()) refresh(pending)
                        joinChatReads()
                    }
                }
            }
        writeJob = job
        return job.start()
    }

    private suspend fun publishDetail(
        response: WorkflowDetail,
        sequence: Long = repository.nextSequence(),
    ) {
        currentCoroutineContext().ensureActive()
        val id = response.id
        if (!authorized()) return
        val current = mutable.value
        val selectedMatches = selected == id
        // Only the active detail retains supporting text. The LRU holds metadata.
        var detail = response.copy(automations = emptyList())
        // A late detail response can still supply its own fields, while shared fields use a
        // subsequently started read that has already been confirmed.
        if (catalogRead.isNewerThan(sequence)) {
            current.catalog?.firstOrNull { it.id == id }?.let { detail = detail.withSummary(it) }
        }
        val commands = repository.commandsAfter(sequence)
        val command = commands?.commandFor(id)
        detail = detail.withCommand(command)
        if (!rulesRead.isNewerThan(sequence)) {
            ruleStore.replaceWorkflow(detail.chatOwner(), response.automations)
        }
        details.put(id, detail.copy(fileContents = null))
        val toggles =
            if (selectedMatches && current.toggles.any { it.value.phase.needsReadback }) {
                current.toggles
                    .mapNotNull { (ruleId, toggle) ->
                        val rule = ruleStore.rule(id, ruleId)
                        when {
                            !toggle.phase.needsReadback -> ruleId to toggle
                            rule == null || rule.enabled == toggle.enabled -> null
                            else -> ruleId to toggle.copy(phase = WorkflowTogglePhase.Failed)
                        }
                    }
                    .toMap()
            } else current.toggles
        val membership =
            confirmDetail(
                current.membership,
                detail.toCatalogItem(),
                sequence,
                canUpdateCommands = commands == null || command != null,
            )
        publishRules(
            if (selectedMatches) {
                current.copy(
                    detail = detail,
                    sharing = current.confirmedSharing(detail),
                    detailFailure = null,
                    toggles = toggles,
                    membership = membership,
                )
            } else current.copy(membership = membership),
        )
    }

    private fun confirmDetail(
        previous: WorkflowMembership,
        item: WorkflowCatalogItem,
        sequence: Long,
        canUpdateCommands: Boolean,
    ): WorkflowMembership {
        val winner = item.shadowedBy?.takeIf { canUpdateCommands }
        for (owners in pendingRuleReads) owners.confirm(item, sequence, winner)
        winner?.let(ruleStore::updateWinner)
        // A newer command list may omit this accessible workflow. Its detail still
        // confirms its own management fields, but cannot reclaim the name.
        val changes =
            if (canUpdateCommands) {
                repository.confirm(item, sequence) { id ->
                    previous.rows?.firstOrNull { it.id == id }?.command
                        ?: details.getFresh(id)?.toCommand()
                }
            } else WorkflowDirectoryChanges().apply { confirmSummary(item) }
        val unresolved = previous.unresolved.toMutableSet()
        unresolved.remove(item.id)
        val rows = previous.rows?.let { changes.catalog(it, unresolved) }
        details.updateValues { id, cached ->
            if (id == item.id || cached.name != item.name && id != item.shadowedBy?.id)
                return@updateValues cached
            // A direct link can have a cached detail before any management list is available.
            val summary =
                rows?.firstOrNull { it.id == id }
                    ?: changes.summary(cached.toCatalogItem(), unresolved)
            cached.withSummary(summary)
        }
        return WorkflowMembership(rows, unresolved)
    }

    private suspend fun publishRule(
        detail: WorkflowDetail,
        rule: WorkflowAutomation,
        restoreFocus: Boolean,
    ) {
        currentCoroutineContext().ensureActive()
        if (!authorized()) return
        // A first rule can create its chat group after the user has left the detail.
        val owner = repository.state.value.snapshot?.commandFor(detail.id) ?: detail.toCommand()
        ruleStore.confirm(owner.chatOwner(), rule)
        val current = mutable.value
        publishRules(
            if (restoreFocus && selected == owner.id) current.copy(savedRuleId = rule.id)
            else current,
        )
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
            imports.close()
            repository.clear()
            if (catalogRead.job !== callerJob) catalogRead.invalidate()
            else {
                catalogRead.pendingRefresh = false
                catalogRead.receipt = null
            }
            if (rulesRead.job !== callerJob) rulesRead.invalidate()
            else {
                rulesRead.pendingRefresh = false
                rulesRead.receipt = null
            }
            if (connectionsRead.job !== callerJob) connectionsRead.invalidate()
            else {
                connectionsRead.pendingRefresh = false
                connectionsRead.receipt = null
            }
            if (detailLoad !== callerJob) cancelDetailRead() else pendingDetail = null
            cancelWriteUnlessCaller(callerJob)
            details.clear()
            ruleStore.clear()
            chatRead.cancel()
            chat.value = ChatAutomationState()
            mutable.value =
                mutable.value.copy(
                    membership = WorkflowMembership(),
                    catalogStartedAt = null,
                    rules = null,
                    connections = null,
                    detail = null,
                    detailReadStart = null,
                    catalogFailure = null,
                    rulesFailure = null,
                    connectionsFailure = null,
                    detailFailure = null,
                    writing = writeJob != null,
                    toggles = emptyMap(),
                    editing = null,
                    savedRuleId = null,
                    issue = null,
                )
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

private val workflowConnectors = RuleSource.entries.mapNotNull { it.connector }.toSet()
private val directoryScopes =
    setOf(WorkflowReadScope.Catalog, WorkflowReadScope.Rules, WorkflowReadScope.Connections)
private val catalogScope = setOf(WorkflowReadScope.Catalog)
private val allReadScopes = WorkflowReadScope.entries.toSet()

internal class WorkflowRangeRead {
    var receipt: TimedMemorySnapshot<Long>? = null
    val isFresh: Boolean
        get() = receipt?.isFresh() == true

    var job: Job? = null
    var retryWait: Job? = null
    var pending: WorkflowRangeAttempt? = null
    var pendingRefresh = false

    fun isNewerThan(sequence: Long): Boolean = (receipt?.value ?: 0L) > sequence

    fun cancel(keepScheduledRetry: Boolean = false) {
        val retiring = job
        pendingRefresh = false
        if (retiring == null) return
        if (keepScheduledRetry && retryWait === retiring) return
        retiring.cancel()
        job = null
        if (retryWait === retiring) retryWait = null
        pending = null
    }

    fun invalidate() {
        cancel()
        receipt = null
    }
}

internal class WorkflowRangeAttempt(val sequence: Long) {
    var invalidated = false
    val changes by lazy { WorkflowDirectoryChanges() }

    fun confirm(item: WorkflowCatalogItem, fromSequence: Long) {
        if (fromSequence > sequence) changes.confirm(item)
    }
}

private const val WORKFLOW_DETAIL_CACHE_CAPACITY = 8

internal fun WorkflowDetail.toCommand() = ComposerWorkflow(id, name, displayName, description)

private fun WorkflowDetail.toCatalogItem() =
    WorkflowCatalogItem(
        command = toCommand(),
        visibility =
            when (visibility) {
                WorkflowDetailVisibility.PUBLIC -> WorkflowVisibility.Public
                WorkflowDetailVisibility.PRIVATE -> WorkflowVisibility.Private
            },
        canManage = canManage,
        shadowedBy = shadowedBy?.let { WorkflowShadow(it.id, it.name, it.displayName) },
    )

private fun WorkflowDetail.chatOwner() = ChatWorkflow(id, name, displayName, description)

private fun WorkflowDetail.withCommand(command: ComposerWorkflow?) =
    if (command == null) this
    else
        copy(
            name = command.name,
            displayName = command.displayName,
            description = command.description,
            shadowedBy = null,
        )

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

private fun WorkflowState.retainedSharing(updated: WorkflowDetail?): WorkflowSharing? =
    sharing?.takeIf {
        updated != null &&
            updated.id == detail?.id &&
            updated.visibility == detail.visibility &&
            updated.canManage == detail.canManage
    }

private fun WorkflowState.confirmedSharing(updated: WorkflowDetail?): WorkflowSharing? =
    if (updated?.visibility == WorkflowDetailVisibility.PRIVATE) WorkflowSharing.Private
    else retainedSharing(updated)

private fun WorkflowDetail.withAccess(access: WorkflowAccess) =
    copy(
        visibility =
            if (access.visibility == WorkflowAccessVisibility.PRIVATE)
                WorkflowDetailVisibility.PRIVATE
            else WorkflowDetailVisibility.PUBLIC,
        canManage = access.canManage,
    )

private fun WorkflowDetail.withRules(rules: List<WorkflowAutomation>): WorkflowDetail =
    if (automations == rules) this else copy(automations = rules)

private fun Exception.workflowWriteRejected(): Boolean =
    writeDidNotExecute() || this is ApiFailure.Http && status == 409

private fun Exception.toggleOutcomeUnknown(): Boolean = this is ApiFailure && !writeDidNotExecute()

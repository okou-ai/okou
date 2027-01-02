package ai.okou.android.chat

import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.isAuthorizationLostOrNotFound
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.rerunWhileRetriesRemain
import ai.okou.android.settings.AssistantRecoveryService
import ai.okou.android.settings.ModelProvider
import ai.okou.android.settings.QuotaPeriod
import ai.okou.android.settings.RecoveryUsage
import ai.okou.android.settings.WorkspaceBillingSummary
import ai.okou.android.settings.isRecoveryReplacement
import ai.okou.android.settings.recoveryModel
import ai.okou.android.settings.recoveryUsage
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class FailureRecoveryData(
    val selection: RecoverySelection,
    val failure: AssistantFailure,
    val classification: FailureClassification,
    val billing: WorkspaceBillingSummary? = null,
    val usage: RecoveryUsage = RecoveryUsage(),
    val supportsPriorityTier: Boolean = false,
    val hasEligibleReplacement: Boolean = false,
    val hasQueuedMessage: Boolean = false,
) {
    val canSend: Boolean
        get() =
            classification.canContinue &&
                (classification.kind != FailureKind.Unavailable || hasEligibleReplacement)
}

data class FailureRecoveryState(
    val selection: RecoverySelection? = null,
    val phase: ChatReadPhase = ChatReadPhase.Idle,
    val data: FailureRecoveryData? = null,
)

/** Owns replaceable failure reads only. The shared composer owns every business mutation. */
class AssistantRecoveryModel(
    internal val service: AssistantRecoveryService,
    internal val history: ConversationHistoryModel,
    private val controls: RunControlsModel,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    retryWhenActive: Flow<Boolean> = flowOf(true),
    private val modelSaving: (String) -> Boolean = { false },
) : ViewModel() {
    private val mutable = MutableStateFlow(FailureRecoveryState())
    val uiState = mutable.asStateFlow()
    private val sync = ConversationHistorySync(history.service, dispatcher)
    private var foreground = (retryWhenActive as? StateFlow<Boolean>)?.value ?: true
    private var visible = true
    private val active: Boolean
        get() = foreground && visible

    private var wasActive = active
    private var revision = 0L
    private var dispatchedRevision = revision
    private var readTicket = 0L
    private var closed = false
    private val observedFailures = mutableMapOf<String, RecoverySelection>()
    private val reader =
        CoalescedRead(
            scope = viewModelScope,
            canRead = { active && hasCurrentSelection() },
            read = {
                dispatchedRevision = revision
                val selected = checkNotNull(mutable.value.selection)
                val checkpoint =
                    history.checkpoint(selected.threadId) ?: throw RecoveryUnavailable()
                resources(selected, checkpoint, dispatchedRevision)
            },
            // A confirmed plan change invalidates the old response. A retry dispatched after
            // the change already reads the new plan, so only a later change needs another read.
            rerunPendingOnFailure = { remaining ->
                dispatchedRevision != revision || rerunWhileRetriesRemain(remaining)
            },
            retryDelay = { error, retries ->
                if (retries < ChatDependencyRetryCount) dependencyRetryDelayMillis(error, retries)
                else null
            },
            onSuccess = { data ->
                mutable.value = FailureRecoveryState(data.selection, ChatReadPhase.Ready, data)
            },
            isAccessDenied = Throwable::isAuthorizationLostOrNotFound,
            onFailure = { error, denied ->
                val current = mutable.value
                if (current.data == null || denied)
                    mutable.value = FailureRecoveryState(current.selection, ChatReadPhase.Failed)
                if (error.isWorkspaceSessionFailure()) onFailure(error)
            },
        )

    internal val generation: Long
        get() = revision

    init {
        viewModelScope.launch {
            retryWhenActive.distinctUntilChanged().collect { nextForeground ->
                foreground = nextForeground
                updateActivity()
            }
        }
        viewModelScope.launch {
            history.uiState.collect {
                val selected = selection()
                if (mutable.value.selection != selected) refresh()
            }
        }
    }

    fun showConversation(visible: Boolean) {
        this.visible = visible
        updateActivity()
    }

    internal fun onChatChanges(changes: ChatChanges) {
        if (closed || !authorized() || !active) return
        if (!changes.resync && !changes.billing && !changes.runModels) return
        val current = mutable.value
        if (current.selection != selection()) {
            refresh()
            return
        }
        when (current.phase) {
            ChatReadPhase.Failed -> refresh()
            ChatReadPhase.Loading -> refreshDetails()
            ChatReadPhase.Ready -> {
                val data = current.data ?: return
                val relevant =
                    when {
                        changes.resync || changes.billing -> data.hasRefreshableDetails()
                        changes.runModels -> data.hasRunModelRefreshableDetails()
                        else -> false
                    }
                if (relevant) refreshDetails()
            }
            ChatReadPhase.Idle -> Unit
        }
    }

    private fun hasCurrentSelection(): Boolean {
        val selected = mutable.value.selection ?: return false
        return selected == selection()
    }

    private fun updateActivity() {
        val current = active
        if (current == wasActive) return
        wasActive = current
        if (!current) {
            stopRead(pause = hasCurrentSelection())
            return
        }
        val state = mutable.value
        val selected = selection()
        when {
            state.selection != selected -> refresh()
            state.phase == ChatReadPhase.Failed -> refresh()
            // A refresh queued during loading can still be retrying after details become ready.
            reader.running || state.phase == ChatReadPhase.Loading -> refreshDetails()
            state.phase == ChatReadPhase.Ready && state.data?.hasRefreshableDetails() == true ->
                refreshDetails()
        }
    }

    private fun refreshDetails() {
        // A validation started before this signal must not cancel the requested refresh.
        readTicket++
        reader.refresh()
    }

    private fun stopRead(pause: Boolean = false) {
        readTicket++
        if (pause) reader.pause() else reader.cancel()
    }

    fun selection(): RecoverySelection? {
        if (closed || !authorized()) return null
        val state = history.uiState.value
        val thread = state.thread ?: return null
        if (history.checkpoint(thread.id) == null) return null
        val failure = state.transcript?.latestAssistantFailure ?: return null
        return RecoverySelection(
            thread.id,
            failure.id,
            thread.selectedModel,
            thread.serviceTier == ChatArchiveChatThreadsItemServiceTier.PRIORITY,
        )
    }

    fun refresh() {
        if (closed || !authorized()) return
        val selected = selection()
        revision++
        // A confirmed plan change invalidates earlier composer validations, but a billing
        // notification may already have started the read for this same selection.
        if (selected != null && selected == mutable.value.selection && reader.running) {
            refreshDetails()
            return
        }
        stopRead()
        // Older turns lack a captured model. Record the first observation before
        // any reads so a concurrent confirmed model change cannot replace it.
        if (
            selected != null && observedFailures[selected.threadId]?.failureId != selected.failureId
        )
            observedFailures[selected.threadId] = selected
        mutable.value =
            FailureRecoveryState(
                selected,
                if (selected == null) ChatReadPhase.Idle else ChatReadPhase.Loading,
            )
        if (selected != null && active) reader.refresh()
    }

    private suspend fun requireCurrent(selected: RecoverySelection, generation: Long) {
        currentCoroutineContext().ensureActive()
        if (selection() != selected || revision != generation) throw RecoveryUnavailable()
    }

    internal suspend fun requireWritable(selected: RecoverySelection, generation: Long) {
        requireCurrent(selected, generation)
        if (
            modelSaving(selected.threadId) ||
                controls.uiState.value.pending.any { it.threadId == selected.threadId }
        )
            throw RecoveryUnavailable()
    }

    internal suspend fun hasNewerMessage(selected: RecoverySelection): Boolean {
        val checkpoint = history.checkpoint(selected.threadId) ?: return false
        return withContext(dispatcher) {
            hasNewerMessageAfterFailure(checkpoint, failureId = selected.failureId)
        }
    }

    internal suspend fun validate(
        selected: RecoverySelection,
        generation: Long = revision,
    ): FailureRecoveryData =
        ChatDependencyRetry().read(
            isCurrent = {
                !closed && authorized() && selection() == selected && revision == generation
            },
        ) {
            requireCurrent(selected, generation)
            val attemptTicket = readTicket
            val checkpoint = history.readBackgroundHistory(selected.threadId, sync)
            requireWritable(selected, generation)
            resources(selected, checkpoint, generation).also { validated ->
                requireWritable(selected, generation)
                publishValidated(selected, generation, attemptTicket, validated)
            }
        }

    private fun publishValidated(
        selected: RecoverySelection,
        generation: Long,
        attemptTicket: Long,
        validated: FailureRecoveryData,
    ) {
        if (
            closed ||
                !authorized() ||
                !active ||
                revision != generation ||
                readTicket != attemptTicket
        )
            return
        val current = mutable.value
        if (current.selection != selected || current.phase != ChatReadPhase.Ready) return
        stopRead()
        mutable.value = FailureRecoveryState(selected, ChatReadPhase.Ready, validated)
    }

    private data class FailureSnapshot(
        val failure: AssistantFailure,
        val initial: FailureClassification,
        val capturedModel: HistoryModelSelection?,
        val hasQueuedMessage: Boolean,
    )

    private suspend fun resources(
        selected: RecoverySelection,
        checkpoint: HistoryCheckpoint,
        generation: Long,
    ): FailureRecoveryData {
        val (failure, initial, capturedModel, hasQueuedMessage) =
            withContext(dispatcher) {
                val transcript =
                    projectHistory(checkpoint, allowCreditAdvice = financialActions != null)
                val failure =
                    transcript.latestAssistantFailure?.takeIf { it.id == selected.failureId }
                        ?: throw if (transcript.hasNewerMessageAfterFailure(selected.failureId))
                            RecoverySupersededByNewerMessage()
                        else RecoveryUnavailable()
                val classification = classifyFailure(failure, null)
                val captured =
                    if (
                        classification.kind == FailureKind.Unavailable ||
                            classification.kind == FailureKind.Usage
                    ) {
                        val failureRun =
                            transcript.messages.firstOrNull { it.id == failure.id }?.runId
                        failureRun?.let { runId ->
                            transcript.messages
                                .firstOrNull { it.runId == runId && it.isDeliveredInput() }
                                ?.runModel
                        }
                    } else null
                FailureSnapshot(
                    failure,
                    classification,
                    captured,
                    transcript.messages.any { it.queued },
                )
            }
        requireCurrent(selected, generation)
        if (initial.kind == FailureKind.Billing) {
            val billing = service.recoveryBilling()
            requireCurrent(selected, generation)
            return FailureRecoveryData(
                selected,
                failure,
                initial,
                billing = billing,
                hasQueuedMessage = hasQueuedMessage,
            )
        }
        if (!initial.canContinue && initial.kind != FailureKind.Unknown)
            return FailureRecoveryData(
                selected,
                failure,
                initial,
                hasQueuedMessage = hasQueuedMessage,
            )
        if (
            initial.kind == FailureKind.Unknown &&
                (failure is AssistantFailure.Run || selected.model == null)
        )
            return FailureRecoveryData(
                selected,
                failure,
                initial,
                hasQueuedMessage = hasQueuedMessage,
            )
        val userModels = service.userModels()
        requireCurrent(selected, generation)
        val model = userModels.recoveryModel(selected.model)
        val originalModel =
            if (capturedModel != null) capturedModel.selectedModel
            else
                (observedFailures[selected.threadId]?.takeIf { it.failureId == selected.failureId }
                        ?: selected)
                    .model
        // Only a model recorded on this run identifies the failed provider. Older
        // turns still use the current selection when the catalog changes.
        val failedProvider =
            if (initial.kind == FailureKind.Usage && capturedModel != null)
                userModels.recoveryModel(capturedModel.selectedModel).provider
            else model.provider
        val personal = RecoveryFramework.entries.firstOrNull { it.provider == failedProvider }
        val classification = classifyFailure(failure, personal)
        val hasEligibleReplacement =
            classification.kind == FailureKind.Unavailable &&
                !sameConversationModel(originalModel, selected.model) &&
                userModels.isRecoveryReplacement(selected.model)
        val usage =
            if (classification.kind == FailureKind.Usage)
                service.recoveryUsage(
                    model,
                    classification.framework?.provider,
                    classification.limit?.quotaPeriod,
                    classification.limitModel,
                )
            else RecoveryUsage()
        requireCurrent(selected, generation)
        return FailureRecoveryData(
            selected,
            failure,
            classification,
            usage = usage,
            supportsPriorityTier = selected.priority && model.supportsPriority,
            hasEligibleReplacement = hasEligibleReplacement,
            hasQueuedMessage = hasQueuedMessage,
        )
    }

    override fun onCleared() {
        closed = true
        revision++
        stopRead()
    }
}

private val RecoveryFramework.provider: ModelProvider
    get() =
        when (this) {
            RecoveryFramework.Codex -> ModelProvider.CODEX
            RecoveryFramework.Claude -> ModelProvider.CLAUDE
            RecoveryFramework.Antigravity -> ModelProvider.ANTIGRAVITY
            RecoveryFramework.Grok -> ModelProvider.GROK
        }

private val RecoveryLimit.quotaPeriod: QuotaPeriod
    get() =
        when (this) {
            RecoveryLimit.FiveHour -> QuotaPeriod.Short
            RecoveryLimit.Weekly -> QuotaPeriod.Week
            RecoveryLimit.Model -> QuotaPeriod.ModelWeek
            RecoveryLimit.Unknown -> QuotaPeriod.Unknown
        }

private fun FailureRecoveryData.hasRefreshableDetails(): Boolean =
    classification.kind == FailureKind.Billing || hasRunModelRefreshableDetails()

private fun FailureRecoveryData.hasRunModelRefreshableDetails(): Boolean =
    classification.kind == FailureKind.Unavailable ||
        classification.kind == FailureKind.Usage && selection.model != null ||
        failure is AssistantFailure.Output &&
            selection.model != null &&
            classifyFailure(failure, null).kind == FailureKind.Unknown

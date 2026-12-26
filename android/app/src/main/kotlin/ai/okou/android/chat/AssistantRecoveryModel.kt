package ai.okou.android.chat

import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.settings.ModelAccountFramework
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.ModelAccountType
import ai.okou.android.settings.ModelAvailability
import ai.okou.android.settings.ModelCatalogItem
import ai.okou.android.settings.ModelProvider
import ai.okou.android.settings.WorkspaceBillingSummary
import ai.okou.android.settings.parsedSubscriptionUsage
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    val models: List<ModelCatalogItem>? = null,
    val account: ModelAccountSubscription? = null,
    val billing: WorkspaceBillingSummary? = null,
    val resetTimes: List<String> = emptyList(),
    val hasEligibleReplacement: Boolean = false,
    val hasQueuedMessage: Boolean = false,
) {
    val canSend: Boolean
        get() =
            classification.canContinue &&
                (classification.kind != FailureKind.Unavailable || hasEligibleReplacement)

    val resetAccount: ModelAccountSubscription?
        get() = account?.takeIf {
            classification.kind == FailureKind.Usage &&
                classification.framework == RecoveryFramework.Codex &&
                classification.limit != RecoveryLimit.Model &&
                (it.subscriptionResetCredits?.let { credits -> credits > 0 } == true)
        }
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
    private var job: Job? = null
    private var revision = 0L
    private var readTicket = 0L
    private var closed = false
    private val observedFailures = mutableMapOf<String, RecoverySelection>()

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
        val selected = selection() ?: return
        if (current.selection != selected) {
            refresh()
            return
        }
        when (current.phase) {
            ChatReadPhase.Failed -> refresh()
            ChatReadPhase.Loading ->
                if (job?.isActive == true) {
                    refresh()
                } else if (current.data == null) {
                    launchRead(selected, revision, ++readTicket)
                }
            ChatReadPhase.Ready -> {
                val data = current.data ?: return
                val relevant =
                    when {
                        changes.resync || changes.billing -> data.hasRefreshableDetails()
                        changes.runModels -> data.hasRunModelRefreshableDetails()
                        else -> false
                    }
                if (relevant) refreshInPlace()
            }
            ChatReadPhase.Idle -> Unit
        }
    }

    private fun updateActivity() {
        val current = active
        if (current == wasActive) return
        wasActive = current
        if (!current) {
            cancelRead()
            return
        }
        val state = mutable.value
        val selected = selection()
        when {
            state.selection != selected -> refresh()
            state.phase == ChatReadPhase.Failed -> refresh()
            state.phase == ChatReadPhase.Loading &&
                state.data == null &&
                job?.isActive != true &&
                selected != null -> launchRead(selected, revision, ++readTicket)
            state.phase == ChatReadPhase.Ready && state.data?.hasRefreshableDetails() == true ->
                refreshInPlace()
        }
    }

    private fun cancelRead() {
        readTicket++
        job?.cancel()
        job = null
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
        val generation = ++revision
        val ticket = ++readTicket
        job?.cancel()
        job = null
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
        if (selected == null || !active) return
        launchRead(selected, generation, ticket)
    }

    private fun refreshInPlace() {
        if (closed || !authorized() || !active) return
        val current = mutable.value
        val selected = selection() ?: return
        if (
            current.selection != selected ||
                current.phase != ChatReadPhase.Ready ||
                current.data?.hasRefreshableDetails() != true
        )
            return
        val generation = revision
        val ticket = ++readTicket
        job?.cancel()
        job = null
        launchRead(selected, generation, ticket)
    }

    private fun launchRead(selected: RecoverySelection, generation: Long, ticket: Long) {
        job = viewModelScope.launch {
            try {
                val checkpoint =
                    history.checkpoint(selected.threadId) ?: throw RecoveryUnavailable()
                val data =
                    ChatDependencyRetry().read(
                        isCurrent = {
                            !closed &&
                                active &&
                                authorized() &&
                                ticket == readTicket &&
                                generation == revision
                        },
                    ) {
                        requireCurrent(selected, generation)
                        resources(selected, checkpoint, generation)
                    }
                requireCurrent(selected, generation)
                if (ticket == readTicket)
                    mutable.value = FailureRecoveryState(selected, ChatReadPhase.Ready, data)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (selection() == selected && ticket == readTicket && generation == revision) {
                    report(error)
                    if (
                        (mutable.value.data == null || error.isAuthorizationLostFailure()) &&
                            selection() == selected &&
                            ticket == readTicket &&
                            generation == revision
                    )
                        mutable.value = FailureRecoveryState(selected, ChatReadPhase.Failed)
                }
            }
        }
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
        readTicket++
        job?.cancel()
        job = null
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
                    if (classification.kind == FailureKind.Unavailable) {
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
        if (initial.kind == FailureKind.Billing)
            return FailureRecoveryData(
                selected,
                failure,
                initial,
                billing = service.recoveryBilling(),
                hasQueuedMessage = hasQueuedMessage,
            )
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
        val route =
            selected.model?.let { selectedModel ->
                userModels.models.firstOrNull { it.id == selectedModel }?.provider
            }
        val personal =
            when (route) {
                ModelProvider.CODEX -> RecoveryFramework.Codex
                ModelProvider.CLAUDE -> RecoveryFramework.Claude
                ModelProvider.ANTIGRAVITY -> RecoveryFramework.Antigravity
                else -> null
            }
        val classification = classifyFailure(failure, personal)
        val originalModel =
            if (capturedModel != null) capturedModel.selectedModel
            else
                (observedFailures[selected.threadId]?.takeIf { it.failureId == selected.failureId }
                        ?: selected)
                    .model
        val hasEligibleReplacement =
            classification.kind == FailureKind.Unavailable &&
                !sameConversationModel(originalModel, selected.model) &&
                (isAutoDefaultModel(selected.model) ||
                    userModels.models.any {
                        it.id == selected.model &&
                            (it.availability == null ||
                                it.availability == ModelAvailability.AVAILABLE)
                    })
        val account =
            if (
                classification.kind == FailureKind.Usage &&
                    personal != null &&
                    personal == classification.framework
            ) {
                service.recoverySubscriptions().subscriptions.firstOrNull {
                    !it.needsReconnect &&
                        when (personal) {
                            RecoveryFramework.Codex ->
                                it.isActive != false &&
                                    it.type == ModelAccountType.CODEX_OAUTH_TOKEN &&
                                    it.framework == ModelAccountFramework.CODEX
                            RecoveryFramework.Claude ->
                                it.isActive != false &&
                                    it.type == ModelAccountType.CLAUDE_CODE_OAUTH_TOKEN &&
                                    it.framework == ModelAccountFramework.CLAUDE_CODE
                            RecoveryFramework.Antigravity ->
                                it.isActive != false && it.type == ModelAccountType.ANTIGRAVITY
                        }
                }
            } else null
        requireCurrent(selected, generation)
        return FailureRecoveryData(
            selected,
            failure,
            classification,
            userModels.models,
            account,
            resetTimes = recoveryResetTimes(account, classification),
            hasEligibleReplacement = hasEligibleReplacement,
            hasQueuedMessage = hasQueuedMessage,
        )
    }

    private fun report(error: Exception) {
        if (error.isWorkspaceSessionFailure()) onFailure(error)
    }

    override fun onCleared() {
        closed = true
        revision++
        readTicket++
        job?.cancel()
    }
}

internal fun recoveryResetTimes(
    account: ModelAccountSubscription?,
    classification: FailureClassification,
): List<String> {
    val usage = account?.parsedSubscriptionUsage() ?: return emptyList()
    return when (classification.limit) {
        RecoveryLimit.FiveHour -> listOfNotNull(usage.fiveHour?.rawResetAt)
        RecoveryLimit.Weekly -> listOfNotNull(usage.weekly?.rawResetAt)
        RecoveryLimit.Model ->
            listOfNotNull(classification.limitModel?.let { usage.modelWindow(it)?.rawResetAt })
        RecoveryLimit.Unknown ->
            buildList {
                usage.fiveHour?.takeIf { it.isExhausted }?.rawResetAt?.let(::add)
                usage.weekly?.takeIf { it.isExhausted }?.rawResetAt?.let(::add)
            }
        null -> emptyList()
    }
}

private fun FailureRecoveryData.hasRefreshableDetails(): Boolean =
    classification.kind == FailureKind.Billing || hasRunModelRefreshableDetails()

private fun FailureRecoveryData.hasRunModelRefreshableDetails(): Boolean =
    classification.kind == FailureKind.Unavailable ||
        classification.kind == FailureKind.Usage && selection.model != null ||
        failure is AssistantFailure.Output &&
            selection.model != null &&
            classifyFailure(failure, null).kind == FailureKind.Unknown

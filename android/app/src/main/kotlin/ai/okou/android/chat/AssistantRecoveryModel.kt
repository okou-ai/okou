package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.RecoveryBilling
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemFramework
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import ai.okou.android.api.generated.UserModelsModelsItem
import ai.okou.android.api.generated.UserModelsModelsItemProvider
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
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class FailureRecoveryData(
    val selection: RecoverySelection,
    val failure: AssistantFailure,
    val classification: FailureClassification,
    val models: List<UserModelsModelsItem>? = null,
    val account: RecoverySubscriptionsSubscriptionsItem? = null,
    val billing: RecoveryBilling? = null,
    val resetTimes: List<String> = emptyList(),
) {
    val resetAccount: RecoverySubscriptionsSubscriptionsItem?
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

class RecoveryUnavailable : Exception("The original recovery context is no longer eligible")

/** Owns replaceable failure reads only. The shared composer owns every business mutation. */
class AssistantRecoveryModel(
    internal val service: AssistantRecoveryService,
    internal val history: ConversationHistoryModel,
    private val controls: RunControlsModel,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    retryWhenActive: Flow<Boolean> = flowOf(true),
) : ViewModel() {
    private val mutable = MutableStateFlow(FailureRecoveryState())
    val uiState = mutable.asStateFlow()
    private val conversationVisible = MutableStateFlow(true)
    private val sync = ConversationHistorySync(history.service, dispatcher)
    private var job: Job? = null
    private var revision = 0L
    private var readTicket = 0L
    private var closed = false

    internal val generation: Long
        get() = revision

    init {
        viewModelScope.launch {
            history.uiState.collect {
                val selected = selection()
                if (mutable.value.selection != selected) refresh()
            }
        }
        viewModelScope.launch {
            var wasActive: Boolean? = null
            combine(retryWhenActive, conversationVisible) { foreground, visible ->
                    foreground && visible
                }
                .distinctUntilChanged()
                .collect { active ->
                    if (active) {
                        val state = mutable.value
                        when {
                            state.phase == ChatReadPhase.Failed -> refresh()
                            wasActive == false &&
                                state.phase == ChatReadPhase.Ready &&
                                state.data?.hasRefreshableDetails() == true -> refreshInPlace()
                        }
                    }
                    wasActive = active
                }
        }
    }

    fun showConversation(visible: Boolean) {
        conversationVisible.value = visible
    }

    fun selection(): RecoverySelection? {
        if (closed || !authorized()) return null
        val state = history.uiState.value
        val thread = state.thread ?: return null
        val checkpoint = history.checkpoint(thread.id) ?: return null
        val transcript = state.transcript ?: return null
        val failure = latestAssistantFailure(checkpoint, transcript) ?: return null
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
        mutable.value =
            FailureRecoveryState(
                selected,
                if (selected == null) ChatReadPhase.Idle else ChatReadPhase.Loading,
            )
        if (selected == null) return
        job = viewModelScope.launch {
            try {
                val checkpoint =
                    history.checkpoint(selected.threadId) ?: throw RecoveryUnavailable()
                val data =
                    ChatDependencyRetry().read(
                        isCurrent = {
                            !closed &&
                                authorized() &&
                                ticket == readTicket &&
                                generation == revision
                        },
                    ) {
                        requireCurrent(selected, generation)
                        resources(selected, checkpoint)
                    }
                requireCurrent(selected, generation)
                if (ticket == readTicket)
                    mutable.value = FailureRecoveryState(selected, ChatReadPhase.Ready, data)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (selection() == selected && ticket == readTicket && generation == revision) {
                    report(error)
                    if (selection() == selected && ticket == readTicket && generation == revision)
                        mutable.value = FailureRecoveryState(selected, ChatReadPhase.Failed)
                }
            }
        }
    }

    private fun refreshInPlace() {
        if (closed || !authorized()) return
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
        job = viewModelScope.launch {
            try {
                val checkpoint =
                    history.checkpoint(selected.threadId) ?: throw RecoveryUnavailable()
                val data =
                    ChatDependencyRetry().read(
                        isCurrent = {
                            !closed &&
                                authorized() &&
                                ticket == readTicket &&
                                generation == revision
                        },
                    ) {
                        requireCurrent(selected, generation)
                        resources(selected, checkpoint)
                    }
                requireCurrent(selected, generation)
                if (ticket == readTicket)
                    mutable.value = FailureRecoveryState(selected, ChatReadPhase.Ready, data)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (selection() == selected && ticket == readTicket && generation == revision) {
                    report(error)
                }
            }
        }
    }

    internal suspend fun requireCurrent(selected: RecoverySelection, generation: Long = revision) {
        currentCoroutineContext().ensureActive()
        if (selection() != selected || revision != generation) throw RecoveryUnavailable()
    }

    internal suspend fun requireWritable(selected: RecoverySelection, generation: Long) {
        requireCurrent(selected, generation)
        if (controls.uiState.value.pending.any { it.threadId == selected.threadId })
            throw RecoveryUnavailable()
    }

    /** Fresh command prerequisites never acquire/complete the history owner's detail query. */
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
            val checkpoint =
                sync.synchronize(selected.threadId, history.checkpoint(selected.threadId))
            requireCurrent(selected, generation)
            val failure = withContext(dispatcher) { latestAssistantFailure(checkpoint) }
            if (failure?.id != selected.failureId) throw RecoveryUnavailable()
            val detail = history.service.threadDetail(selected.threadId)
            requireCurrent(selected, generation)
            if (detail.cancellationRecoveryPending) throw RecoveryUnavailable()
            requireWritable(selected, generation)
            resources(selected, checkpoint).also { requireWritable(selected, generation) }
        }

    private suspend fun resources(
        selected: RecoverySelection,
        checkpoint: HistoryCheckpoint,
    ): FailureRecoveryData {
        val failure =
            withContext(dispatcher) { latestAssistantFailure(checkpoint) }
                ?.takeIf { it.id == selected.failureId } ?: throw RecoveryUnavailable()
        val initial = classifyFailure(failure, null)
        if (initial.kind == FailureKind.Billing)
            return FailureRecoveryData(
                selected,
                failure,
                initial,
                billing = service.recoveryBilling(),
            )
        if (!initial.canContinue && initial.kind != FailureKind.Unknown)
            return FailureRecoveryData(selected, failure, initial)
        if (
            initial.kind == FailureKind.Unknown &&
                (failure is AssistantFailure.Run || selected.model == null)
        )
            return FailureRecoveryData(selected, failure, initial)
        val userModels = service.userModels()
        requireCurrent(selected)
        val route =
            selected.model?.let { selectedModel ->
                userModels.models.firstOrNull { it.id == selectedModel }?.provider
            }
        val personal =
            when (route) {
                UserModelsModelsItemProvider.CODEX -> RecoveryFramework.Codex
                UserModelsModelsItemProvider.CLAUDE -> RecoveryFramework.Claude
                UserModelsModelsItemProvider.ANTIGRAVITY -> RecoveryFramework.Antigravity
                else -> null
            }
        val classification = classifyFailure(failure, personal)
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
                                    it.type ==
                                        RecoverySubscriptionsSubscriptionsItemType
                                            .CODEX_OAUTH_TOKEN &&
                                    it.framework ==
                                        RecoverySubscriptionsSubscriptionsItemFramework.CODEX
                            RecoveryFramework.Claude ->
                                it.isActive != false &&
                                    it.type ==
                                        RecoverySubscriptionsSubscriptionsItemType
                                            .CLAUDE_CODE_OAUTH_TOKEN &&
                                    it.framework ==
                                        RecoverySubscriptionsSubscriptionsItemFramework.CLAUDE_CODE
                            RecoveryFramework.Antigravity ->
                                it.isActive != false &&
                                    it.type ==
                                        RecoverySubscriptionsSubscriptionsItemType.ANTIGRAVITY
                        }
                }
            } else null
        requireCurrent(selected)
        val usage = account?.subscriptionUsage
        val five = usage?.fiveHour
        val week = usage?.weekly
        val times = buildList {
            if (
                classification.limit == RecoveryLimit.FiveHour ||
                    classification.limit == RecoveryLimit.Unknown &&
                        (five?.remainingPercent == 0.0 ||
                            five?.usedPercent?.let { it >= 100 } == true)
            )
                five?.resetAt?.let(::add)
            if (
                classification.limit == RecoveryLimit.Weekly ||
                    classification.limit == RecoveryLimit.Unknown &&
                        (week?.remainingPercent == 0.0 ||
                            week?.usedPercent?.let { it >= 100 } == true)
            )
                week?.resetAt?.let(::add)
        }
        return FailureRecoveryData(
            selected,
            failure,
            classification,
            userModels.models,
            account,
            resetTimes = times,
        )
    }

    private fun report(error: Exception) {
        if (
            error is ApiFailure.Unauthenticated ||
                error is ApiFailure.UpdateRequired ||
                error is ApiFailure.Http && error.status == 401
        )
            onFailure(error)
    }

    override fun onCleared() {
        closed = true
        revision++
        readTicket++
        job?.cancel()
    }
}

private fun FailureRecoveryData.hasRefreshableDetails(): Boolean =
    classification.kind == FailureKind.Billing ||
        classification.kind == FailureKind.Usage && selection.model != null ||
        failure is AssistantFailure.Output &&
            selection.model != null &&
            classifyFailure(failure, null).kind == FailureKind.Unknown

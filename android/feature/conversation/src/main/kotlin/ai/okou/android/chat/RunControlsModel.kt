package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.auth.WorkspaceIdentity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

enum class RunControlPhase {
    Sending,
    Accepted,
    Unknown,
    Checking,
    Retryable,
    RecheckingStop,
}

data class RunControlsState(
    val pending: List<RunControlIntent> = emptyList(),
    val phases: Map<String, RunControlPhase> = emptyMap(),
    val settledQueueInputs: Map<String, Set<String>> = emptyMap(),
    val settledRuns: Map<String, Set<String>> = emptyMap(),
    val actionFailures: List<FeedbackReceipt<RunControlIntent>> = emptyList(),
)

internal fun RunControlsState.stopFor(threadId: String, runId: String?): RunControlIntent? =
    pending.lastOrNull {
        it.threadId == threadId && it.kind == RunControlKind.Interrupt && it.targetId == runId
    }

fun ConversationUiState.controlRunIds(output: RunOutputState): List<String> =
    transcript?.liveRunsIncluding(output.runIdsFor(thread?.id)).orEmpty()

internal fun ConversationUiState?.canSkipAutomation(threadId: String, eventId: String): Boolean =
    this?.takeIf { it.thread?.id == threadId && it.phase != HistoryPhase.Missing }
        ?.transcript
        ?.skippableAutomationIds
        ?.contains(eventId) == true

/** Presentation connection to shared commands and the existing independent conversation detail. */
class RunControlsModel(
    service: RunControlService,
    private val owners: RunControlOwners,
    private val identity: WorkspaceIdentity,
    history: ConversationHistoryModel,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val connection =
        RunControlsOwner.Connection(
            service,
            history,
            viewModelScope,
            authorized,
            onFailure,
            dispatcher,
        )
    private val owner = owners.attach(identity, connection)
    val uiState = owner.uiState

    init {
        viewModelScope.launch {
            history.uiState.collect { state ->
                state.thread?.id?.let { id ->
                    history.checkpoint(id)?.let { owner.reconcile(connection, it) }
                }
            }
        }
    }

    fun stop(threadId: String, displayedRunIds: List<String>) =
        owner.stop(connection, threadId, displayedRunIds)

    fun skip(threadId: String, eventId: String) = owner.skip(connection, threadId, eventId)

    fun retry(id: String) = owner.retry(connection, id)

    fun checkStop(id: String) = owner.checkStop(connection, id)

    /** The history visit owns detail refreshes. Only pending controls need outcome readback. */
    fun check(threadId: String) = owner.check(connection, threadId)

    fun checkUnknown(threadId: String) = owner.check(connection, threadId, unknownOnly = true)

    fun showActionFeedbackFor(threadId: String?) = owner.showActionFeedbackFor(connection, threadId)

    fun consumeActionFailure(receipt: FeedbackReceipt<RunControlIntent>) =
        owner.consumeActionFailure(connection, receipt)

    override fun onCleared() {
        connection.retired = true
        owners.detach(identity, connection, owner)
    }
}

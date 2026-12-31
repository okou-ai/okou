package ai.okou.android

import ai.okou.android.chat.ComposerPrefillResult
import ai.okou.android.state.WorkflowDraftAction
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkspaceNavigation
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch

internal data class WorkflowDraftHandoff(
    val requestId: Long,
    val workflowId: String?,
    val origin: WorkspaceNavigation,
    val useOriginTab: WorkflowTab?,
    val draftReturn: WorkflowDraftAction,
    val outcome: ComposerPrefillResult? = null,
)

/** Keep the request reserved until the workspace can apply the result, even across recreation. */
internal class WorkspaceWorkflowDrafts(private val authorized: () -> Boolean) : ViewModel() {
    private val mutable = MutableStateFlow<WorkflowDraftHandoff?>(null)
    val handoff = mutable.asStateFlow()
    private var nextRequestId = 0L
    private var prefillJob: Job? = null

    fun start(
        workflowId: String?,
        origin: WorkspaceNavigation,
        tab: WorkflowTab,
        draftReturn: WorkflowDraftAction,
        prefill: suspend () -> ComposerPrefillResult,
    ): Boolean {
        if (!authorized() || handoff.value != null) return false
        val request =
            WorkflowDraftHandoff(
                ++nextRequestId,
                workflowId,
                origin,
                tab.takeIf { draftReturn == WorkflowDraftAction.Use },
                draftReturn,
            )
        mutable.value = request
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val result = prefill()
                    currentCoroutineContext().ensureActive()
                    if (authorized()) mutable.compareAndSet(request, request.copy(outcome = result))
                } finally {
                    mutable.compareAndSet(request, null)
                    if (prefillJob === currentCoroutineContext()[Job]) prefillJob = null
                }
            }
        prefillJob = job
        job.start()
        return true
    }

    fun consume(requestId: Long): WorkflowDraftHandoff? {
        val current = handoff.value ?: return null
        if (current.requestId != requestId || current.outcome == null || !authorized()) return null
        return current.takeIf { mutable.compareAndSet(it, null) }
    }

    fun cancel(): WorkflowDraftHandoff? {
        val cancelled = mutable.getAndUpdate { null }
        prefillJob?.cancel()
        prefillJob = null
        return cancelled
    }

    override fun onCleared() {
        cancel()
    }
}

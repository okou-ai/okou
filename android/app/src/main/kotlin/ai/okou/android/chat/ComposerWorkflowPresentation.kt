package ai.okou.android.chat

import ai.okou.android.workflows.WorkflowDirectoryState

/** Owned by one catalog/query; only a visible candidate surface commits its presentation. */
internal class WorkflowSuggestionPresentation {
    private var retained: WorkflowDirectoryState? = null

    fun display(
        current: WorkflowDirectoryState,
        hasPendingInput: Boolean = false,
    ): WorkflowDirectoryState {
        val latest = current.snapshot ?: return current
        val previous =
            retained?.takeIf { it.accessGeneration == current.accessGeneration }?.snapshot
        return when {
            previous != null -> current.copy(snapshot = previous.refreshTargets(latest))
            hasPendingInput -> current.copy(snapshot = null)
            else -> current
        }
    }

    // The native consumer calls this after composition with its actual surface visibility.
    fun commit(displayed: WorkflowDirectoryState, visible: Boolean) {
        retained = displayed.takeIf { visible && it.snapshot != null }
    }
}

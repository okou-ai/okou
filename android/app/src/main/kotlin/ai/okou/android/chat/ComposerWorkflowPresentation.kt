package ai.okou.android.chat

import ai.okou.android.workflows.WorkflowDirectoryState

/** Owned by one catalog/query; only a visible candidate surface commits its presentation. */
internal class WorkflowSuggestionPresentation {
    private var retained: WorkflowDirectoryState? = null

    fun display(
        current: WorkflowDirectoryState,
        hasPendingInput: Boolean = false,
    ): WorkflowDirectoryState {
        val previous = retained
        return when {
            current.snapshot == null -> current
            previous != null && previous.accessGeneration == current.accessGeneration ->
                current.copy(snapshot = previous.snapshot)
            hasPendingInput -> current.copy(snapshot = null)
            else -> current
        }
    }

    // The native consumer calls this after composition with its actual surface visibility.
    fun commit(displayed: WorkflowDirectoryState, visible: Boolean) {
        retained = displayed.takeIf { visible && it.snapshot != null }
    }
}

package ai.okou.android.chat

/** Owned by one catalog/query; only a visible candidate surface commits its presentation. */
internal class WorkflowSuggestionPresentation {
    private var retained: ComposerWorkflowState? = null

    fun display(
        current: ComposerWorkflowState,
        hasPendingInput: Boolean = false,
    ): ComposerWorkflowState {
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
    fun commit(displayed: ComposerWorkflowState, visible: Boolean) {
        retained = displayed.takeIf { visible && it.snapshot != null }
    }
}

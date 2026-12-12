package ai.okou.android.chat

/** Owned by one catalog/query; only a visible candidate surface commits its presentation. */
internal class WorkflowSuggestionPresentation {
    private var snapshot: ComposerWorkflowSnapshot? = null

    fun display(
        current: ComposerWorkflowState,
        hasPendingInput: Boolean = false,
    ): ComposerWorkflowState =
        current.copy(
            snapshot =
                when {
                    current.snapshot == null && current.failed -> null
                    snapshot != null -> snapshot
                    hasPendingInput -> null
                    else -> current.snapshot
                },
        )

    // The native consumer calls this after composition with its actual surface visibility.
    fun commit(displayed: ComposerWorkflowState, visible: Boolean) {
        snapshot = if (visible) displayed.snapshot else null
    }
}

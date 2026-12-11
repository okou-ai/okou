package ai.okou.android.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember

private class DisplayedWorkflowSnapshot(var snapshot: ComposerWorkflowSnapshot?)

/** Call in a composition keyed by the catalog owner and the active query/visit. */
@Composable
internal fun retainWorkflowSuggestions(
    current: ComposerWorkflowState,
    hasPendingInput: Boolean = false,
): ComposerWorkflowState {
    val displayed = remember { DisplayedWorkflowSnapshot(current.snapshot) }
    val snapshot =
        when {
            // A denied catalog read clears its snapshot. Never retain that presentation.
            current.snapshot == null && current.failed -> null
            displayed.snapshot != null -> displayed.snapshot
            hasPendingInput -> null
            else -> current.snapshot
        }
    // Retain only a successfully composed presentation, not an abandoned render.
    SideEffect { displayed.snapshot = snapshot }
    return current.copy(snapshot = snapshot)
}

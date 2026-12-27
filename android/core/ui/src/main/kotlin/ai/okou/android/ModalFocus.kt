package ai.okou.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first

/** One detail and its adjacent list share focus gains. Never replay focus from behind a modal. */
class PaneFocus {
    private val gains = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    val observer = Modifier.onFocusChanged { if (it.hasFocus) onFocusGained() }

    internal fun onFocusGained() {
        gains.tryEmit(Unit)
    }

    internal suspend fun awaitMove() {
        gains.first()
    }
}

// Only the list reports through this modifier. The detail owns the pending return.
val LocalListPaneFocusObserver = compositionLocalOf<Modifier> { Modifier }
val LocalPaneFocus = compositionLocalOf<PaneFocus?> { null }

@Composable
internal fun YieldToFocusMove(onMove: () -> Unit) {
    if (!LocalWindowInfo.current.isWindowFocused) return
    val pane = LocalPaneFocus.current ?: return
    val move by rememberUpdatedState(onMove)
    LaunchedWhenInteractive(pane) {
        pane.awaitMove()
        move()
    }
}

/** A missing target retires the return. A disabled target waits until enabled or superseded. */
@Composable
fun RestoreModalFocus(
    pending: Boolean,
    target: FocusRequester?,
    targetEnabled: Boolean,
    onConsumed: () -> Unit,
) {
    if (!pending) return
    if (target != null && !targetEnabled) {
        YieldToFocusMove(onConsumed)
        return
    }
    val input = LocalInputModeManager.current
    LaunchedWhenInteractive(
        target,
        enabled = target == null || LocalWindowInfo.current.isWindowFocused,
    ) {
        target?.restoreFocusIfKeyboard(input)
        onConsumed()
    }
}

/** Only the control that opened a shared modal returns focus when its host is ready again. */
@Composable
fun rememberModalOpener(
    focus: FocusRequester,
    holdFocusReturn: Boolean,
    open: () -> Unit,
    enabled: Boolean = true,
): () -> Unit {
    var pending by remember(focus) { mutableStateOf(false) }
    RestoreModalFocus(pending && !holdFocusReturn, focus, enabled) { pending = false }
    return {
        pending = true
        open()
    }
}

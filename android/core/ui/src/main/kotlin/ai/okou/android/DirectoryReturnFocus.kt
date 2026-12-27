package ai.okou.android

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.relocation.BringIntoViewModifierNode
import kotlin.math.abs
import kotlinx.coroutines.flow.first

fun InputMode.isKeyboardFocus(focused: Boolean): Boolean = this == InputMode.Keyboard && focused

/** Owns one transient row return for the current directory visit. */
class DirectoryReturnFocus {
    data class RowPosition(val key: String, val index: Int)

    class Request(
        val rowKey: String,
        val inputMode: InputMode,
        val previousIndex: Int?,
        val revealItemSize: Int?,
        val rowOffset: Int?,
    ) {
        var refreshRow by mutableStateOf<RowPosition?>(null)
            private set

        fun waitForRowRefresh(row: RowPosition) {
            refreshRow = row
        }
    }

    private val alternativeRows = mutableMapOf<Any, FocusRequester>()

    var pending by mutableStateOf<Request?>(null)
        private set

    fun returningFrom(
        rowKey: String?,
        inputMode: InputMode,
        keyboardOnly: Boolean = true,
        previousIndex: Int? = null,
        revealItemSize: Int? = null,
        rowOffset: Int? = null,
    ) {
        pending =
            rowKey
                ?.takeIf { !keyboardOnly || inputMode == InputMode.Keyboard }
                ?.let {
                    Request(it, inputMode, previousIndex, revealItemSize, rowOffset)
                }
    }

    fun cancel() {
        pending = null
    }

    fun finish(request: Request) {
        if (pending === request) cancel()
    }

    fun isCurrent(request: Request, inputMode: InputMode): Boolean =
        pending === request && request.inputMode == inputMode

    /** Attempts focus once the caller's targets are ready. */
    fun restore(
        request: Request,
        inputMode: InputMode,
        requestFocus: () -> Boolean,
        requestFallback: () -> Boolean = { false },
        refreshRow: RowPosition? = null,
    ) {
        if (!isCurrent(request, inputMode)) return
        // Touch returns still track the row across refreshes, without moving input focus.
        if (inputMode == InputMode.Touch || requestFocus()) {
            if (refreshRow == null) finish(request) else request.waitForRowRefresh(refreshRow)
        } else if (requestFallback()) {
            finish(request)
        }
    }

    @Composable
    fun Modifier.alternativeRow(key: Any): Modifier {
        val requester = remember { FocusRequester() }
        DisposableEffect(this@DirectoryReturnFocus, key, requester) {
            alternativeRows[key] = requester
            onDispose { alternativeRows.remove(key) }
        }
        return focusRequester(requester)
    }

    fun requestNearestVisibleRow(position: LazyListState, previousIndex: Int?): Boolean {
        val anchor = previousIndex ?: position.firstVisibleItemIndex
        val nearest =
            position.layoutInfo.visibleItemsInfo
                .filter { it.key in alternativeRows }
                .minByOrNull { abs(it.index - anchor) }
        return nearest?.let { alternativeRows[it.key]?.requestFocus() } == true
    }
}

@Composable
fun Modifier.observeReturnFocus(
    returnFocus: DirectoryReturnFocus,
    active: Boolean = true,
): Modifier {
    val request = returnFocus.pending.takeIf { active && rememberDestinationResumed() }
    val input = LocalInputModeManager.current
    if (request != null && input.inputMode != request.inputMode) {
        SideEffect { returnFocus.finish(request) }
    }
    // Attaching a focus group on return can report existing focus and consume the row request.
    val currentRequest by rememberUpdatedState(request)
    val observeFocus: (FocusState) -> Unit =
        remember(returnFocus) {
            { focus -> if (focus.hasFocus) currentRequest?.let(returnFocus::finish) }
        }
    return onFocusChanged(observeFocus).focusGroup()
}

/** Programmatic positioning and refreshes leave a pending return intact. */
suspend fun LazyListState.awaitUserDrag() {
    interactionSource.interactions.first { it is DragInteraction.Start }
}

/** Restores focus after placement, yielding to manual navigation while waiting for content. */
@Composable
fun Modifier.restoreDirectoryFocus(
    returnFocus: DirectoryReturnFocus,
    ready: Boolean,
    position: LazyListState,
    row: FocusRequester,
    fallback: FocusRequester,
    rowEnabled: Boolean,
    requestMissingRowAlternative: (DirectoryReturnFocus.Request) -> Boolean = { false },
    revealRow: DirectoryReturnFocus.RowPosition? = null,
    refreshInProgress: Boolean = false,
): Modifier {
    if (!rememberDestinationResumed()) return this
    val request = returnFocus.pending ?: return this
    // A touch return has no focused row to signal that the user has moved on.
    if (request.inputMode == InputMode.Touch) {
        LaunchedEffect(request, position) {
            position.awaitUserDrag()
            returnFocus.finish(request)
        }
    }
    if (!ready) return observeReturnFocus(returnFocus)
    val input = LocalInputModeManager.current
    if (input.inputMode != request.inputMode) {
        SideEffect { returnFocus.finish(request) }
        return this
    }
    val focusKey = revealRow?.key ?: request.rowKey
    val refreshRow = request.refreshRow
    if (rowEnabled && refreshRow != null && refreshRow == revealRow) {
        if (!refreshInProgress) SideEffect { returnFocus.finish(request) }
        return this
    }
    val rowOffset = request.rowOffset
    if (revealRow != null) {
        var scrolled by remember(request, revealRow) { mutableStateOf(false) }
        if (!scrolled) {
            LaunchedEffect(request, position, revealRow) {
                if (rowOffset != null && focusKey == request.rowKey) {
                    position.scrollToItem(revealRow.index, scrollOffset = -rowOffset)
                }
                // A shorter window or a different search can leave the return target offscreen.
                if (
                    position.layoutInfo.visibleItemsInfo.none {
                        it.key == revealRow.key && it.index == revealRow.index
                    }
                ) {
                    position.scrollToItem(revealRow.index)
                }
                scrolled = true
            }
            return this
        }
    }
    // Attaching a focus group here could immediately report existing focus in a retained list.
    return onGloballyPositioned {
        returnFocus.restore(
            request,
            input.inputMode,
            requestFocus = {
                rowEnabled &&
                    position.layoutInfo.visibleItemsInfo.any { it.key == focusKey } &&
                    row.requestFocus()
            },
            requestFallback = {
                (!rowEnabled && requestMissingRowAlternative(request)) || fallback.requestFocus()
            },
            refreshRow = revealRow.takeIf { refreshInProgress },
        )
    }
}

// Return targets are already revealed. Keep their position until the focus request is consumed.
data object PreserveReturnRowPosition : ModifierNodeElement<ReturnRowPositionNode>() {
    override fun create() = ReturnRowPositionNode()

    override fun update(node: ReturnRowPositionNode) = Unit
}

class ReturnRowPositionNode : Modifier.Node(), BringIntoViewModifierNode {
    override suspend fun bringIntoView(
        childCoordinates: LayoutCoordinates,
        boundsProvider: () -> Rect?,
    ) = Unit
}

/**
 * Attaches return-row focus handling for a directory item, clearing a pending refresh-return
 * request when focus leaves a row that is still present in the latest catalog.
 */
@Composable
fun Modifier.directoryReturnRowFocus(
    returnFocus: DirectoryReturnFocus,
    rowKey: String,
    returnRowKey: String?,
    requester: FocusRequester,
    canChooseAlternative: Boolean,
    request: DirectoryReturnFocus.Request? = returnFocus.pending,
    rowStillPresent: (() -> Boolean)? = null,
): Modifier {
    val row = then(LocalListPaneFocusObserver.current)
    return when {
        request != null && rowKey == returnRowKey -> {
            val base = row.then(PreserveReturnRowPosition).focusRequester(requester)
            if (rowStillPresent == null) {
                base
            } else {
                base.onFocusChanged {
                    if (!it.hasFocus && request.refreshRow?.key == rowKey && rowStillPresent()) {
                        returnFocus.finish(request)
                    }
                }
            }
        }
        canChooseAlternative ->
            row.then(with(returnFocus) { PreserveReturnRowPosition.alternativeRow(rowKey) })
        else -> row
    }
}

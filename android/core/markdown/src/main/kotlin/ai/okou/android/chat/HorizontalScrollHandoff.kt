package ai.okou.android.chat

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Velocity

/**
 * Horizontally scrolls [state] while cooperating with an ancestor horizontal pager:
 * - If a gesture starts where [state] can scroll in the drag direction, that entire gesture
 *   (including drag or fling past either limit) stays owned by this container so it cannot
 *   accidentally turn the outer pager.
 * - If a new gesture starts already at a horizontal scroll boundary and drags past that edge (or
 *   when content does not overflow), unconsumed horizontal deltas and fling velocity pass through
 *   to the ancestor pager.
 */
@Composable
fun Modifier.pagerAwareHorizontalScroll(state: ScrollState, enabled: Boolean = true): Modifier {
    val handoff = remember(state) { HorizontalScrollHandoffState(state, enabled) }
    SideEffect { handoff.enabled = enabled }
    return pointerInput(state) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (
                        event.changes.isNotEmpty() &&
                            event.changes.all { it.changedToDownIgnoreConsumed() }
                    ) {
                        handoff.ownedByChild = false
                    }
                }
            }
        }
        .nestedScroll(handoff.connection)
        .horizontalScroll(state, enabled = enabled)
}

private class HorizontalScrollHandoffState(private val state: ScrollState, enabled: Boolean) {
    var enabled: Boolean = enabled
    var ownedByChild: Boolean = false

    val connection: NestedScrollConnection =
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (!this@HorizontalScrollHandoffState.enabled || state.maxValue <= 0) {
                    return Offset.Zero
                }
                if (consumed.x != 0f) {
                    ownedByChild = true
                }
                return if (ownedByChild) Offset(available.x, 0f) else Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                val owned = ownedByChild
                ownedByChild = false
                if (!this@HorizontalScrollHandoffState.enabled || state.maxValue <= 0) {
                    return Velocity.Zero
                }
                return if (owned) Velocity(available.x, 0f) else Velocity.Zero
            }
        }
}

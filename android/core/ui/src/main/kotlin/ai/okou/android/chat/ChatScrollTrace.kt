package ai.okou.android.chat

import android.os.Build
import android.os.Trace
import androidx.annotation.RequiresApi
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Velocity
import kotlin.math.roundToLong

enum class ChatScrollSurface(internal val track: String) {
    Transcript("okou:transcript"),
    ChatList("okou:chatList"),
}

/** Observe both lists without replacing their platform fling or requesting additional frames. */
@Composable
fun Modifier.traceChatScroll(state: LazyListState, surface: ChatScrollSurface): Modifier {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return this
    if (!LocalContext.current.applicationInfo.isProfileableByShell) return this
    return nestedScroll(remember(state, surface) { ChatScrollTrace(state, surface.track) })
}

@RequiresApi(Build.VERSION_CODES.Q)
private class ChatScrollTrace(private val state: LazyListState, track: String) :
    NestedScrollConnection {
    private val velocity = "$track:velocityY"
    private val input = "$track:inputY"
    private val sideEffect = "$track:sideEffectY"
    private val index = "$track:index"
    private val offset = "$track:offset"

    override suspend fun onPreFling(available: Velocity): Velocity {
        sample(velocity, available.y)
        return Velocity.Zero
    }

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        // A zero step after release is important even when the list didn't need another layout.
        sample(if (source == NestedScrollSource.UserInput) input else sideEffect, consumed.y)
        return Offset.Zero
    }

    private fun sample(event: String, value: Float) {
        if (!Trace.isEnabled()) return
        Trace.setCounter(event, value.roundToLong())
        Trace.setCounter(index, state.firstVisibleItemIndex.toLong())
        Trace.setCounter(offset, state.firstVisibleItemScrollOffset.toLong())
    }
}

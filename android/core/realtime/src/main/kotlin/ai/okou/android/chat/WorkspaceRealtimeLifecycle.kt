package ai.okou.android.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

fun interface RealtimeForegroundController {
    fun foreground(value: Boolean)
}

@Composable
fun WorkspaceRealtimeLifecycle(controller: RealtimeForegroundController) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(controller, lifecycle) {
        var last: Boolean? = null
        fun update(next: Boolean) {
            if (last == next) return
            last = next
            controller.foreground(next)
        }
        val observer = LifecycleEventObserver { _, _ ->
            update(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        }
        lifecycle.addObserver(observer)
        update(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        onDispose {
            lifecycle.removeObserver(observer)
            update(false)
        }
    }
}

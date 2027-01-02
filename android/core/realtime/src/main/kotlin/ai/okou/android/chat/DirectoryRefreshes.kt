package ai.okou.android.chat

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Each directory keeps one pending refresh. A true value means several requests were combined, so
 * the workspace frontier may predate the last change and cannot skip the delta.
 */
fun directoryRefreshes(
    foreground: StateFlow<Boolean>,
    writes: Flow<*>,
    invalidations: Flow<*>,
): Flow<Boolean> = flow {
    coroutineScope {
        val requests = MutableStateFlow(0L)
        fun request() = requests.update { it + 1 }
        launch { foreground.collect { if (it) request() } }
        launch { writes.collect { request() } }
        launch { invalidations.collect { request() } }
        var handled = 0L
        requests.collect { latest ->
            if (latest == handled) return@collect
            emit(latest != handled + 1)
            handled = latest
        }
    }
}

package ai.okou.android.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class MarkdownLayoutRequest<Input, Layout>(
    val input: Input,
    val update: suspend (Input) -> Layout,
)

/** The first layout is needed during composition. Later updates can reuse its geometry. */
@Composable
fun <Input, Layout> rememberMarkdownLayout(
    input: Input,
    beforeUpdate: (() -> Unit)? = null,
    render: (Input) -> Layout,
): Layout =
    rememberCurrentMarkdownLayout(input, beforeUpdate, initial = render) { next ->
            withContext(Dispatchers.Default) { render(next) }
        }
        .first

@Composable
fun <Input, Layout> rememberCurrentMarkdownLayout(
    input: Input,
    beforeUpdate: (() -> Unit)? = null,
    initial: (Input) -> Layout,
    update: suspend (Input) -> Layout,
): Pair<Layout, Boolean> {
    var rendered by remember { mutableStateOf(input to initial(input)) }
    val onBeforeUpdate by rememberUpdatedState(beforeUpdate)
    val latest by rememberUpdatedState(MarkdownLayoutRequest(input, update))
    LaunchedEffect(Unit) {
        // A parse that has started always lands, then the newest input is next. Cancelling it for
        // each streamed update would hold the reply still until the stream paused.
        snapshotFlow { latest }
            .collect { (next, updateNext) ->
                if (rendered.first == next) return@collect
                val layout = updateNext(next)
                onBeforeUpdate?.invoke()
                rendered = next to layout
            }
    }
    return rendered.second to (rendered.first == input)
}

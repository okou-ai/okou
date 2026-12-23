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

/** The first layout is needed during composition. Later updates can reuse its geometry. */
@Composable
fun <Input, Layout> rememberMarkdownLayout(
    input: Input,
    beforeUpdate: (() -> Unit)? = null,
    render: (Input) -> Layout,
): Layout = rememberCurrentMarkdownLayout(input, beforeUpdate, render).first

@Composable
fun <Input, Layout> rememberCurrentMarkdownLayout(
    input: Input,
    beforeUpdate: (() -> Unit)? = null,
    render: (Input) -> Layout,
): Pair<Layout, Boolean> {
    var rendered by remember { mutableStateOf(input to render(input)) }
    val onBeforeUpdate by rememberUpdatedState(beforeUpdate)
    val latest by rememberUpdatedState(input to render)
    LaunchedEffect(Unit) {
        // A parse that has started always lands, then the newest input is next. Cancelling it for
        // each streamed update would hold the reply still until the stream paused.
        snapshotFlow { latest }
            .collect { (next, renderNext) ->
                if (rendered.first == next) return@collect
                val layout = withContext(Dispatchers.Default) { renderNext(next) }
                onBeforeUpdate?.invoke()
                rendered = next to layout
            }
    }
    return rendered.second to (rendered.first == input)
}

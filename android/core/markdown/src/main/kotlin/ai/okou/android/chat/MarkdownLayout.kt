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
    val render: (Input) -> Layout,
    val lookup: ((Input) -> Layout?)?,
    val store: ((Input, Layout) -> Unit)?,
)

/** The first layout is needed during composition. Later updates can reuse its geometry. */
@Composable
fun <Input, Layout> rememberMarkdownLayout(
    input: Input,
    beforeUpdate: (() -> Unit)? = null,
    render: (Input) -> Layout,
): Layout = rememberCurrentMarkdownLayout(input, beforeUpdate, render = render).first

@Composable
fun <Input, Layout> rememberCurrentMarkdownLayout(
    input: Input,
    beforeUpdate: (() -> Unit)? = null,
    lookup: ((Input) -> Layout?)? = null,
    store: ((Input, Layout) -> Unit)? = null,
    render: (Input) -> Layout,
): Pair<Layout, Boolean> {
    var rendered by remember {
        val cached = lookup?.invoke(input)
        val initial =
            if (cached != null) {
                cached
            } else {
                val parsed = render(input)
                store?.invoke(input, parsed)
                parsed
            }
        mutableStateOf(input to initial)
    }
    val onBeforeUpdate by rememberUpdatedState(beforeUpdate)
    val latest by rememberUpdatedState(MarkdownLayoutRequest(input, render, lookup, store))
    LaunchedEffect(Unit) {
        // A parse that has started always lands, then the newest input is next. Cancelling it for
        // each streamed update would hold the reply still until the stream paused.
        snapshotFlow { latest }
            .collect { (next, renderNext, lookupNext, storeNext) ->
                if (rendered.first == next) return@collect
                val cached = lookupNext?.invoke(next)
                val layout =
                    if (cached != null) {
                        cached
                    } else {
                        val parsed = withContext(Dispatchers.Default) { renderNext(next) }
                        storeNext?.invoke(next, parsed)
                        parsed
                    }
                onBeforeUpdate?.invoke()
                rendered = next to layout
            }
    }
    return rendered.second to (rendered.first == input)
}

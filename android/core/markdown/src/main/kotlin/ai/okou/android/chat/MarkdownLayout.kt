package ai.okou.android.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
    LaunchedEffect(input) {
        if (rendered.first == input) return@LaunchedEffect
        val layout = withContext(Dispatchers.Default) { render(input) }
        onBeforeUpdate?.invoke()
        rendered = input to layout
    }
    return rendered.second to (rendered.first == input)
}

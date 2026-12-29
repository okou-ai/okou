package ai.okou.android.chat

import ai.okou.android.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationHtmlPreviewTest {
    @get:Rule val compose = createComposeRule()

    private val placeholderTag = "conversation_html_placeholder"
    private val previewTag = "conversation_html_preview"

    private fun tag(value: String) = compose.onNodeWithTag(value)

    private fun waitText(value: String) = compose.waitUntilExactlyOneExists(hasText(value), 5_000)

    private fun setPreviewContent(content: @Composable () -> Unit) = compose.setContent {
        OkouTheme(dark = false) { content() }
    }

    private fun previewSource(html: String) =
        ConversationCodeSource("html-preview", html, closed = true)

    @Test
    fun restoringHeightRequiresTheSameWidthAndContentAndStartupFailureShowsSource() {
        val initial = "<p>Original</p>"
        val source = mutableStateOf(initial)
        val width = mutableStateOf(200.dp)
        val startup = CompletableDeferred<Boolean>()
        setPreviewContent {
            val density = LocalDensity.current
            val viewport = remember {
                ConversationHtmlViewport(LazyListState()) { startup }
                    .also { viewport ->
                        with(density) {
                            val key = HtmlSizeKey("reply", initial.hashCode(), 200.dp.roundToPx())
                            viewport.heights.put(key, 128.dp.roundToPx())
                        }
                    }
            }
            CompositionLocalProvider(LocalHtmlViewport provides viewport) {
                Box(Modifier.width(width.value).layoutBounds(viewport.bounds)) {
                    ConversationHtmlPreview(previewSource(source.value), "reply", null, Modifier) {
                        Text(source.value)
                    }
                }
            }
        }
        val slot = tag(placeholderTag)
        slot.assertHeightIsEqualTo(128.dp)
        compose.runOnIdle { width.value = 160.dp }
        slot.assertHeightIsEqualTo(96.dp)
        compose.runOnIdle { width.value = 200.dp }
        slot.assertHeightIsEqualTo(128.dp)
        compose.runOnIdle { source.value = "<p>Updated</p>" }
        slot.assertHeightIsEqualTo(96.dp)
        compose.runOnIdle { startup.complete(false) }
        waitText("<p>Updated</p>")
        compose.onNodeWithText("<p>Updated</p>").assertIsDisplayed()
        slot.assertDoesNotExist()
        tag(previewTag).assertDoesNotExist()
    }
}

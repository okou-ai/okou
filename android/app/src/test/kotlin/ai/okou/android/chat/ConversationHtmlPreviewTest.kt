package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import android.util.AndroidRuntimeException
import android.webkit.WebView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ConversationHtmlPreviewTest {
    @get:Rule val compose = createComposeRule()

    private val placeholderTag = "conversation_html_placeholder"
    private val previewTag = "conversation_html_preview"

    private fun tag(value: String) = compose.onNodeWithTag(value)

    private fun waitTag(value: String) = compose.waitUntilExactlyOneExists(hasTestTag(value), 5_000)

    @Test
    @Config(shadows = [MissingWebViewProvider::class])
    fun missingSystemProviderKeepsTheReplyReadableAsCode() {
        val enabled = mutableStateOf(true)
        compose.setContent {
            OkouTheme(dark = false) {
                val context = LocalContext.current
                val viewport = remember {
                    ConversationHtmlViewport(LazyListState()) { startChatWebView(context) }
                }
                val active = viewport.takeIf { enabled.value }
                CompositionLocalProvider(LocalHtmlViewport provides active) {
                    Box(Modifier.width(260.dp).height(200.dp).layoutBounds(viewport.bounds)) {
                        HistoryMarkdown(
                            source = "```html-preview\n<p>Sales</p>\n```",
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "reply",
                            artifactTurnKey = "reply",
                            actionContext =
                                ConversationActionContext("thread", htmlPreviewEnabled = true),
                        )
                    }
                }
            }
        }
        fun assertSourceOnly() {
            compose.onNodeWithText("<p>Sales</p>", substring = true).assertIsDisplayed()
            tag(placeholderTag).assertDoesNotExist()
            tag(previewTag).assertDoesNotExist()
        }
        waitTag("conversation_code_card")
        assertSourceOnly()
        // Withdraw the viewport while the previous enabled Markdown layout is still on screen.
        compose.runOnIdle { enabled.value = false }
        assertSourceOnly()
    }
}

@Implements(WebView::class)
class MissingWebViewProvider {
    companion object {
        @JvmStatic
        @Implementation
        fun getWebViewClassLoader(): ClassLoader = throw AndroidRuntimeException("Missing provider")
    }
}

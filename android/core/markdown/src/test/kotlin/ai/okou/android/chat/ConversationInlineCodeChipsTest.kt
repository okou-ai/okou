package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.designsystem.foundations.LocalOkouColors
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xxhdpi")
class ConversationInlineCodeChipsTest {
    @get:Rule val compose = createComposeRule()

    private var chipFill = Color.Unspecified

    private fun renderChips(content: @Composable (TextStyle) -> Unit) {
        compose.setContent {
            OkouTheme(dark = false) {
                chipFill = LocalOkouColors.current.tokens.gray200
                content(MaterialTheme.typography.bodyLarge)
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun findReceivesThePlainParagraphLayout() {
        val plainText = "Plain paragraph without code"
        val blocks = markdownBlocks(plainText)
        var searching by mutableStateOf(false)
        val findLayouts = mutableListOf<TextLayoutResult>()
        val find =
            object : MarkdownFind {
                @Composable
                override fun decorate(path: String, text: AnnotatedString): MarkdownFindDecoration =
                    remember(text) { MarkdownFindDecoration(text, Modifier) { findLayouts += it } }
            }

        renderChips { style ->
            CompositionLocalProvider(LocalMarkdownFind provides find.takeIf { searching }) {
                MarkdownBlocks(blocks, style, "plain")
            }
        }
        compose.onNodeWithText(plainText).assertIsDisplayed()
        compose.runOnIdle { searching = true }
        compose.runOnIdle { assertEquals(plainText, findLayouts.last().layoutInput.text.text) }
    }
}

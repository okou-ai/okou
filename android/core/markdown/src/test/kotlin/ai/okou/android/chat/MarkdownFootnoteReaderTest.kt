package ai.okou.android.chat

import ai.okou.android.OkouTheme
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h760dp")
class MarkdownFootnoteReaderTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun opensOnlyTheSelectedNoteFromANativeInlineLink() {
        val stream = render("First[^a] next[^b] and [site](https://example.org)\n\n[^b]: Detail")
        compose.onNodeWithText("First[^a] next[1] and site").performFirstLinkClick()
        compose.onNodeWithText("Footnote 1").assertIsDisplayed()
        compose.runOnIdle { stream.value += "\n[^a]: Other" }
        compose.onNodeWithText("Footnote 2").assertIsDisplayed()
        assertEquals(2, compose.onAllNodesWithText("Detail").fetchSemanticsNodes().size)
        assertEquals(1, compose.onAllNodesWithText("Other").fetchSemanticsNodes().size)
    }

    @Test
    fun footnoteShowsHtmlSourceWithoutReusingTheDocumentViewport() {
        val source = "Read[^a]\n\n[^a]: ~~~html-preview\n    <p>Detail</p>\n    ~~~"
        val blocks =
            markdownBlocks(source, interactiveLinks = true, showCode = true, htmlPreview = true)
        compose.setContent {
            OkouTheme {
                val scroll = rememberScrollState()
                val viewport = remember {
                    ConversationHtmlViewport(scroll) { CompletableDeferred<Boolean>() }
                }
                CompositionLocalProvider(LocalHtmlViewport provides viewport) {
                    MarkdownBlocks(
                        blocks,
                        MaterialTheme.typography.bodyLarge,
                        "reply",
                        Modifier.layoutBounds(viewport.bounds).verticalScroll(scroll),
                        links =
                            ConversationLinkActions(
                                { _, _ -> error("Unexpected navigation") },
                                null,
                                {},
                            ),
                    )
                }
            }
        }
        compose.onNodeWithTag("conversation_html_placeholder").assertExists()
        compose.onNodeWithText("Read[1]").performFirstLinkClick()
        compose.onNodeWithTag("conversation_code_card").assertIsDisplayed()
        compose.onNodeWithTag("conversation_html_placeholder").assertExists()
    }

    @Test
    fun firstStreamingDefinitionPreservesTheVisibleTableColumn() {
        // Wide enough that the fitted columns still run past the page.
        val wide = "W".repeat(150)
        val stream =
            render(
                "| $wide | $wide | $wide | Last |\n" + "| --- | --- | --- | --- |\n\nSee[^n]",
            )
        val last = compose.onNodeWithText("Last")
        last.assertIsNotDisplayed()
        last.performScrollTo().assertIsDisplayed()

        compose.runOnIdle { stream.value += "\n\n[^n]: Detail" }

        compose.onNodeWithText("See[1]").assertExists()
        last.assertIsDisplayed()
    }

    @Test
    fun eachReturnActionRevealsItsOwnOccurrence() {
        val gap = "Filler\n\n".repeat(12)
        render("First[^a]\n\n${gap}Second[^a]\n\n${gap}End\n\n[^a]: Detail")
        compose.onNodeWithText("Back to reference 2").performScrollTo().performClick()
        compose.onNodeWithText("Second[1]").assertIsDisplayed()
        compose.onNodeWithText("First[1]").assertIsNotDisplayed()
        compose.onNodeWithText("Back to reference 1").performScrollTo().performClick()
        compose.onNodeWithText("First[1]").assertIsDisplayed()
        compose.onNodeWithText("Second[1]").assertIsNotDisplayed()
    }

    @Test
    fun shareShowsTheNoteWithoutAnInteractiveTarget() {
        render("Read[^a]\n\n[^a]: Detail", interactive = false)
        val label =
            compose
                .onNodeWithText("Read[1]")
                .fetchSemanticsNode()
                .config[SemanticsProperties.Text]
                .single()
        assertTrue(label.getLinkAnnotations(0, label.length).isEmpty())
        compose.onNodeWithText("Detail").assertIsDisplayed()
        compose.onNodeWithText("Back to reference").assertDoesNotExist()
    }

    private fun render(source: String, interactive: Boolean = true): MutableState<String> {
        val current = mutableStateOf(source)
        compose.setContent {
            OkouTheme {
                MarkdownBlocks(
                    remember(current.value) {
                        markdownBlocks(current.value, interactiveLinks = interactive)
                    },
                    MaterialTheme.typography.bodyLarge,
                    "reply",
                    Modifier.width(300.dp).height(180.dp).verticalScroll(rememberScrollState()),
                    links =
                        if (interactive)
                            ConversationLinkActions(
                                { _, _ -> error("Unexpected navigation") },
                                null,
                                {},
                            )
                        else null,
                )
            }
        }
        return current
    }
}

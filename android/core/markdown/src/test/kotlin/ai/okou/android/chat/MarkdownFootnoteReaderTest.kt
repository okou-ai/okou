package ai.okou.android.chat

import ai.okou.android.OkouTheme
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h760dp")
class MarkdownFootnoteReaderTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun firstStreamingDefinitionPreservesTheVisibleTableColumn() {
        // Wide enough that the fitted columns still run past the page.
        val wide = "W".repeat(150)
        val stream =
            render("| $wide | $wide | $wide | Last |\n" + "| --- | --- | --- | --- |\n\nSee[^n]")
        val last = compose.onNodeWithText("Last")
        last.assertIsNotDisplayed()
        last.performScrollTo().assertIsDisplayed()

        compose.runOnIdle { stream.value += "\n\n[^n]: Detail" }

        compose.onNodeWithText("See[1]").assertExists()
        last.assertIsDisplayed()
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

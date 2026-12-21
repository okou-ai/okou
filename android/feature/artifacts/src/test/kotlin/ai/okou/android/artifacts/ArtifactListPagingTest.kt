package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import ai.okou.android.chat.ConversationCodeTarget
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactListPagingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun headingsAndFollowingSectionsDoNotAdvanceTheArtifactPage() {
        var grouped by mutableStateOf(false)
        val page = ArtifactPage(artifactRows(8), "next")
        var requests by mutableIntStateOf(0)
        compose.setContent {
            val position = rememberLazyListState()
            LoadNextArtifactPage(position, page) { requests++ }
            LazyColumn(Modifier.height(60.dp).testTag("list"), state = position) {
                page.items.forEachIndexed { index, artifact ->
                    if (grouped) {
                        item(key = "heading-$index") {
                            Text("Heading $index", Modifier.height(30.dp))
                        }
                    }
                    item(key = artifact.id) { PagingTestRow(artifact.title) }
                }
                items(4, key = { "related-$it" }) { PagingTestRow("Related $it") }
            }
        }

        val list = compose.onNodeWithTag("list")
        list.performScrollToKey("artifact-6")
        compose.onNodeWithText("Artifact 6").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, requests)
            grouped = true
        }
        list.performScrollToKey("heading-7")
        compose.onNodeWithText("Artifact 7").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, requests) }
        list.performScrollToKey("related-0")
        compose.onNodeWithText("Related 0").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, requests) }

        list.performScrollToKey("artifact-7")
        compose.waitUntil(5_000) { requests == 1 }
        list.performScrollToKey("artifact-0")
        list.performScrollToKey("artifact-7")
        compose.runOnIdle { assertEquals(1, requests) }
    }

    @Test
    fun emptyPageContinuesAndAShortPageWithoutACursorStops() {
        var page by mutableStateOf(ArtifactPage(emptyList(), "next"))
        var requests by mutableIntStateOf(0)
        compose.setContent {
            val position = rememberLazyListState()
            LoadNextArtifactPage(position, page) { requests++ }
            LazyColumn(Modifier.height(60.dp), state = position) {
                if (page.items.isEmpty()) item(key = "empty") { PagingTestRow("No artifacts yet") }
                items(page.items, key = { it.id }) { PagingTestRow(it.title) }
            }
        }

        compose.waitUntil(5_000) { requests == 1 }
        compose.runOnIdle { page = ArtifactPage(artifactRows(1), null) }
        compose.onNodeWithText("Artifact 0").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun artifactTextPreviewBodyWiresSelectionModifierAndResetsSelectionStateOnKeyChange() {
        val observedStates = mutableListOf<SelectionState>()
        val keyState = mutableStateOf("art-1")
        val markdownState = mutableStateOf<ArtifactMarkdownContent?>(null)
        val structuredState = mutableStateOf<ArtifactStructuredText?>(null)
        val truncationState = mutableStateOf<ArtifactTextTruncation?>(null)
        val fakeMarkdown =
            object : ArtifactMarkdownContent {
                override val revision: ByteString = "rev-1".encodeUtf8()
                override val images: List<Pair<String, ArtifactPreviewEntry>> = emptyList()
                override val hasInlineMedia: Boolean = false
                override val hasHtmlPreviews: Boolean = false

                override fun codeAt(target: ConversationCodeTarget) = null

                @Composable
                override fun Content(style: TextStyle, actions: ArtifactDocumentActions?) {
                    Text("Markdown body", style = style)
                }
            }

        compose.setContent {
            OkouTheme {
                ArtifactTextPreviewBody(
                    text = "Plain truncated log line",
                    markdown = markdownState.value,
                    interactiveActive = true,
                    documentActions = null,
                    structured = structuredState.value,
                    truncation = truncationState.value,
                    selectionKey = keyState.value,
                    selectionModifier = { state ->
                        if (observedStates.lastOrNull() !== state) observedStates += state
                        Modifier.testTag("artifact_selection_hook")
                    },
                )
            }
        }

        // Plain text
        compose.onNodeWithTag("artifact_selection_hook").assertIsDisplayed()
        compose.onNodeWithText("Plain truncated log line").assertIsDisplayed()
        val firstState = observedStates.single()

        // Truncated plain text keeps notice outside SelectionContainer while keeping same state key
        compose.runOnIdle {
            truncationState.value = ArtifactTextTruncation(MAX_TEXT_BYTES, 900_000L)
        }
        compose.onNodeWithTag("artifact_text_truncation_notice").assertIsDisplayed()
        compose.onNodeWithTag("artifact_selection_hook").assertIsDisplayed()
        assertSame(firstState, observedStates.last())

        // Structured CSV/Code/JSON & Markdown all use the same hook
        compose.runOnIdle {
            truncationState.value = null
            structuredState.value =
                ArtifactStructuredText.Table(
                    formatLabel = "CSV",
                    rows = listOf(listOf("Metric", "Value"), listOf("Latency", "42ms")),
                )
        }
        compose.onNodeWithTag("artifact_selection_hook").assertIsDisplayed()
        compose.onNodeWithText("42ms").assertIsDisplayed()

        compose.runOnIdle {
            structuredState.value =
                ArtifactStructuredText.Code(
                    language = "kt",
                    label = "Kotlin",
                    displayText = "val answer = 42",
                    copyText = "val answer = 42",
                )
        }
        compose.onNodeWithText("val answer = 42").assertIsDisplayed()

        compose.runOnIdle {
            structuredState.value = ArtifactStructuredText.FormattedJson("{\n  \"ok\": true\n}")
        }
        compose.onNodeWithTag("artifact_json_preview").assertIsDisplayed()

        compose.runOnIdle {
            structuredState.value = null
            markdownState.value = fakeMarkdown
        }
        compose.onNodeWithText("Markdown body").assertIsDisplayed()

        // Changing selectionKey allocates a fresh SelectionState
        compose.runOnIdle { keyState.value = "art-2" }
        compose.waitForIdle()
        assertTrue(observedStates.size >= 2)
        assertNotSame(firstState, observedStates.last())
    }

    private fun artifactRows(count: Int) =
        List(count) { ArtifactItem("artifact-$it", "Artifact $it", ArtifactKind.File, null) }
}

@Composable
private fun PagingTestRow(label: String) {
    Text(label, Modifier.height(60.dp))
}

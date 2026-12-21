package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.MessageLinkAnchor
import ai.okou.android.feature.artifacts.R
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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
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

    private val previewActions =
        ArtifactPreviewActions(
            attachmentsLabel = R.string.artifact_title,
            replyContentLabel = R.string.artifact_title,
            unavailableChatLabel = R.string.artifact_title,
            returnPreviewLabel = R.string.artifact_title,
            resolveSourceChat = { error("Unexpected preview") },
            onSource = null,
            chatReturn = null,
            markdown = { error("Unexpected preview") },
            forwardQuoteToDocumentOverlay = false,
            textSelectionModifier = { _, _ -> error("Unexpected preview") },
            pdfSelectionQuote = { _, _ -> error("Unexpected preview") },
        )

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
            TestArtifactMarkdownContent("rev-1") { style -> Text("Markdown body", style = style) }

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

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun emptyCatalogWaitsForHistoryAndHidesAForwardedChatWhenItLeavesTheVisibleList() {
        ArtifactsTestApi().use { api ->
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(api.artifacts) {
                                throw AssertionError("Unexpected session failure", it)
                            }
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            var history by
                mutableStateOf(ChatResourceHistory(ChatResourceHistory.Status.Pending, null))
            var visible by mutableStateOf(mapOf(TEST_CHAT_IN_PROJECT to "Original chat"))
            var opened: Pair<ConversationLink, String>? = null
            compose.setContent {
                OkouTheme {
                    ChatResourcesScreen(
                        model = model,
                        threadId = TEST_CHAT_PERSONAL,
                        wide = false,
                        onClose = {},
                        history = history,
                        resourceFocusKey = null,
                        availableRelatedChats = visible,
                        onResourceFocusTaken = {},
                        onOpenLink = { link, key -> opened = link to key },
                        actions = previewActions,
                    )
                }
            }
            val query = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    val state = model.observeCatalog(query).value
                    val related = state.relatedChats.confirmed
                    state.page != null && related?.created != null && related.communicating != null
                }
            }
            compose.onNodeWithText("No artifacts yet").assertIsDisplayed()
            compose.onNodeWithText("No chat resources yet").assertDoesNotExist()

            val forwarded =
                ConversationLink.Chat(
                    TEST_CHAT_IN_PROJECT,
                    MessageLinkAnchor("event", isRun = false),
                )
            compose.runOnIdle {
                history =
                    ChatResourceHistory(
                        ChatResourceHistory.Status.Available,
                        ChatResourceHistory.References(
                            external = null,
                            forwarded = forwarded,
                            workflows = null,
                        ),
                    )
            }
            compose.onNodeWithText("Original chat").performClick()
            compose.runOnIdle {
                assertEquals(forwarded to "related:$TEST_CHAT_IN_PROJECT", opened)
                visible = emptyMap()
            }
            compose.onNodeWithText("Original chat").assertDoesNotExist()
            compose.onNodeWithText("No chat resources yet").assertIsDisplayed()
        }
    }

    private fun artifactRows(count: Int) =
        List(count) { ArtifactItem("artifact-$it", "Artifact $it", ArtifactKind.File, null) }
}

@Composable
private fun PagingTestRow(label: String) {
    Text(label, Modifier.height(60.dp))
}

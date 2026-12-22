package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.MessageLinkAnchor
import ai.okou.android.feature.artifacts.R
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = ArtifactsTestApplication::class,
    qualifiers = "en-rUS-w400dp-h800dp",
)
class ChatResourcesScreenTest {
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
}

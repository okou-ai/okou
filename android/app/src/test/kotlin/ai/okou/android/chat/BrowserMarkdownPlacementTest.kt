package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.jsonResponse
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class BrowserMarkdownPlacementTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun streamingAndTableLinksKeepTheirBoundariesAndCurrentThreadOpensOriginalUrl() {
        ChatListApiFixture().use { api ->
            api.commandResponse = { request ->
                if (request.path == "/api/chat-threads/$CHAT_PERSONAL/browser")
                    jsonResponse(browserSessionWire())
                else null
            }
            val source = mutableStateOf("/browsers/$CHAT_PERSONAL")
            val streaming = mutableStateOf(true)
            val store = ViewModelStore()
            val owner =
                object : ViewModelStoreOwner {
                    override val viewModelStore = store
                }
            try {
                compose.setContent {
                    val cards =
                        androidx.lifecycle.viewmodel.compose.viewModel(
                            viewModelStoreOwner = owner,
                        ) {
                            ConversationActionCards.forTesting { scope ->
                                ConversationActionCardStores(
                                    browserSessions =
                                        BrowserSessionModel(
                                            checkNotNull(api.service.browserSessions),
                                            { throw it },
                                            scope,
                                            allowLoopbackCleartext = BuildConfig.DEBUG,
                                        ),
                                )
                            }
                        }
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(LocalConversationActionCards provides cards) {
                            Column {
                                HistoryMarkdown(
                                    source.value,
                                    MaterialTheme.typography.bodyLarge,
                                    artifacts = null,
                                    messageId = "browser",
                                    artifactTurnKey = "browser",
                                    requireUrlTerminator = streaming.value,
                                    links =
                                        ConversationLinkActions(
                                            open = { _, _ -> },
                                            restoreKey = null,
                                            restored = {},
                                        ),
                                    actionContext = ConversationActionContext(CHAT_PERSONAL),
                                )
                            }
                        }
                    }
                }
                compose.onAllNodesWithTag("browser-session-card").assertCountEquals(0)
                compose.runOnIdle { source.value += " " }
                compose.waitUntilAtLeastOneExists(hasText("Live"), 5_000)
                compose.onNodeWithText("Research browser").assertIsDisplayed()
                compose.onNodeWithTag("browser-session-card").performClick()
                assertEquals(
                    "${BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL",
                    shadowOf(compose.activity).nextStartedActivity.dataString,
                )
                compose.runOnIdle {
                    streaming.value = false
                    source.value = "| Browser |\n| --- |\n| [Open](/browsers/$CHAT_PERSONAL) |"
                }
                compose.waitUntilNodeCount(hasTestTag("browser-session-card"), 0, 5_000)
                compose.runOnIdle { source.value = "[Open](/browsers/$CHAT_PERSONAL)" }
                compose.waitUntilAtLeastOneExists(hasText("Live"), 5_000)
                compose.onAllNodesWithTag("browser-session-card").assertCountEquals(1)
            } finally {
                compose.runOnUiThread { store.clear() }
            }
        }
    }

    @Test
    fun onlyStandaloneCurrentChatLinksPromoteAndTableLinkRemainsNavigable() {
        BrowserUserActionFixture().use { api ->
            val opened = mutableListOf<ConversationLink>()
            val store = ViewModelStore()
            val owner =
                object : ViewModelStoreOwner {
                    override val viewModelStore = store
                }
            try {
                compose.setContent {
                    val cards =
                        androidx.lifecycle.viewmodel.compose.viewModel(
                            viewModelStoreOwner = owner,
                        ) {
                            ConversationActionCards.forTesting { scope ->
                                ConversationActionCardStores(
                                    browserUserActions =
                                        BrowserUserActionModel(
                                            api.service,
                                            ChatActionContinuation(api.composer.service),
                                            {},
                                            { throw it },
                                            scope,
                                        ),
                                )
                            }
                        }
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(LocalConversationActionCards provides cards) {
                            HistoryMarkdown(
                                source =
                                    """
                                    | Request |
                                    | --- |
                                    | [Open in browser]($browserInputLink) |

                                    $browserInputLink
                                """
                                        .trimIndent(),
                                style = MaterialTheme.typography.bodyLarge,
                                artifacts = null,
                                messageId = "request-link",
                                artifactTurnKey = "request-link",
                                links =
                                    ConversationLinkActions(
                                        open = { link, _ -> opened += link },
                                        restoreKey = null,
                                        restored = {},
                                    ),
                                actionContext =
                                    ConversationActionContext(browserInputRequest.threadId),
                            )
                            ConversationCardOverlayHost(cards)
                        }
                    }
                }
                compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
                assertEquals(
                    1,
                    compose
                        .onAllNodesWithTag("browser-user-action-card")
                        .fetchSemanticsNodes()
                        .size,
                )
                compose
                    .onNodeWithText("Open in browser")
                    .assertIsDisplayed()
                    .performFirstLinkClick()
                assertTrue(opened.single() is ConversationLink.Web)
                assertEquals(1, api.requests.count { it.method == "GET" })
            } finally {
                compose.runOnUiThread { store.clear() }
            }
        }
    }
}

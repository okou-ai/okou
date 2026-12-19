package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class BankingConversationIntegrationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun withBankingSession(
        configure: (BankingApiFixture) -> Unit = {},
        block: (BankingApiFixture, ViewModelStore) -> Unit,
    ) {
        BankingApiFixture().use { api ->
            configure(api)
            val store = ViewModelStore()
            try {
                block(api, store)
            } finally {
                compose.runOnUiThread { store.clear() }
            }
        }
    }

    private fun renderActionCards(
        api: BankingApiFixture,
        store: ViewModelStore,
        content: @Composable (ConversationActionCards) -> Unit,
    ) {
        val owner =
            object : ViewModelStoreOwner {
                override val viewModelStore = store
            }
        compose.setContent {
            val cards =
                viewModel(viewModelStoreOwner = owner) {
                    ConversationActionCards.forTesting { scope ->
                        ConversationActionCardStores(
                            bankingActions =
                                BankingActionModel(
                                    api.service,
                                    ChatActionContinuation(api.composer.service),
                                    {},
                                    { throw it },
                                    scope,
                                ),
                        )
                    }
                }
            OkouTheme(dark = false) { content(cards) }
        }
    }

    @Test
    fun dismissingAccountReviewReturnsKeyboardFocusToOriginatingAction() =
        compose.withKeyboardInput {
            withBankingSession { api, store ->
                renderActionCards(api, store) { cards ->
                    CompositionLocalProvider(
                        LocalLifecycleOwner provides compose.activity,
                        LocalConversationActionCards provides cards,
                        LocalConversationBrowserUnavailable provides {},
                    ) {
                        ConversationCardOverlayHost(cards)
                        BankingConversationCard(bankingBlock, "message")
                    }
                }
                compose.waitUntilAtLeastOneExists(hasText("Select accounts"), 5_000)
                compose.onNodeWithText("Select accounts").performSemanticsAction(
                    SemanticsActions.RequestFocus,
                ) {
                    assertTrue(it())
                }
                compose.onNodeWithText("Select accounts").assertIsFocused()
                compose.onNodeWithText("Select accounts").performKeyInput { pressKey(Key.Enter) }
                compose.waitUntilAtLeastOneExists(hasText("Allow access"), 5_000)
                compose.onNodeWithText("Cancel").performSemanticsAction(SemanticsActions.OnClick)
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText("Allow access").fetchSemanticsNodes().isEmpty()
                }
                compose.onNodeWithText("Select accounts").assertIsFocused()
            }
        }

    @Test
    fun bankingLinksStayInlineInTablesAndPromoteInProse() = withBankingSession { api, store ->
        val opened = mutableListOf<ConversationLink>()
        val validUrl = bankingBlock.originalUrl
        val crossThreadUrl = validUrl.replace(bankingRequest.threadId, BANK_ACCOUNT)
        val source =
            """
            | Valid | Invalid |
            | --- | --- |
            | [Open bank]($validUrl) | [Other chat]($crossThreadUrl) |

            $validUrl
            """
                .trimIndent()
        renderActionCards(api, store) { cards ->
            CompositionLocalProvider(LocalConversationActionCards provides cards) {
                HistoryMarkdown(
                    source = source,
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "table-banking",
                    artifactTurnKey = "table-banking",
                    links =
                        ConversationLinkActions(
                            open = { link, _ -> opened += link },
                            restoreKey = null,
                            restored = {},
                        ),
                    actionContext = ConversationActionContext(bankingRequest.threadId),
                )
            }
        }
        compose.waitUntilAtLeastOneExists(hasText("Select accounts"), 5_000)
        assertEquals(
            1,
            compose.onAllNodes(hasTestTag("banking-action-card")).fetchSemanticsNodes().size,
        )
        assertEquals(
            0,
            compose
                .onAllNodes(hasTestTag("conversation_unavailable_action_card"))
                .fetchSemanticsNodes()
                .size,
        )
        compose.onNodeWithText("Open bank").assertIsDisplayed().performFirstLinkClick()
        assertEquals(1, opened.size)
        assertTrue(opened.single() is ConversationLink.Web)
        compose.onNodeWithText("Other chat").assertIsDisplayed()
        assertEquals(
            0,
            compose
                .onNodeWithText("Other chat")
                .fetchSemanticsNode()
                .config
                .getOrElse(SemanticsProperties.Text, ::emptyList)
                .sumOf { text -> text.getLinkAnnotations(0, text.length).size },
        )
    }

    @Test
    fun sheetRepairReportsBrowserUnavailableThroughOverlayHostCallback() =
        withBankingSession({
            it.status = bankingStatusFixture(granted = true, repair = true)
            it.connectUrl = "https://credential@connect.finicity.com/fixture"
        }) { api, store ->
            val visible = mutableStateOf(true)
            val reported = CopyOnWriteArrayList<String>()
            renderActionCards(api, store) { cards ->
                CompositionLocalProvider(
                    LocalLifecycleOwner provides compose.activity,
                    LocalConversationActionCards provides cards,
                ) {
                    ConversationCardOverlayHost(cards, onBrowserUnavailable = { reported += it })
                    if (visible.value) BankingConversationCard(bankingBlock, "message")
                }
            }
            compose.waitUntilAtLeastOneExists(hasText("Manage"), 5_000)
            compose.onNodeWithText("Manage").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Repair"), 5_000)
            compose.runOnIdle { visible.value = false }
            compose.onNodeWithTag("banking-action-card").assertDoesNotExist()
            compose.onNodeWithText("Repair").performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Couldn’t start bank connection. Try again."),
                5_000,
            )
            compose.waitUntil(5_000) { reported == listOf(bankingRequest.threadId) }
            assertNull(shadowOf(compose.activity).nextStartedActivity)
        }
}

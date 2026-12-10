package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlInputType as InputType
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class BrowserUserActionCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun protectedSheetMasksPasswordsAndDropsEditsOnDismissal() {
        BrowserUserActionFixture().use { api ->
            api.response =
                browserInputResponse(
                    fields =
                        listOf(
                            browserInputField(
                                "password",
                                FieldKind.PASSWORD,
                                InputType.PASSWORD,
                                label = "Site password",
                            ),
                        ),
                )
            render(api) { BrowserUserActionCard(browserInputRequest, "card") }
            compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
            compose.onNodeWithText("Enter input").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Site password (required)"), 5_000)
            compose.runOnIdle {
                val dialog = checkNotNull(ShadowDialog.getLatestDialog())
                assertTrue(
                    checkNotNull(dialog.window).attributes.flags and
                        WindowManager.LayoutParams.FLAG_SECURE != 0,
                )
            }
            compose.onNode(hasSetTextAction()).performTextInput("fixture password")
            compose.onNodeWithText("Cancel").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
            compose.onNodeWithText("Enter input").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Site password (required)"), 5_000)
            val apply = compose.onNodeWithText("Apply input")
            apply.assertIsDisplayed()
            apply.assertIsNotEnabled()
            assertTrue(api.requests.none { it.path.orEmpty().endsWith("/apply") })
        }
    }

    @Test
    fun onlyStandaloneCurrentChatLinksPromoteAndTableLinkRemainsNavigable() {
        BrowserUserActionFixture().use { api ->
            val opened = mutableListOf<ConversationLink>()
            render(api) {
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
                    actionContext = ConversationActionContext(browserInputRequest.threadId),
                )
            }
            compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
            assertEquals(
                1,
                compose.onAllNodesWithTag("browser-user-action-card").fetchSemanticsNodes().size,
            )
            compose.onNodeWithText("Open in browser").assertIsDisplayed().performFirstLinkClick()
            assertTrue(opened.single() is ConversationLink.Web)
            assertEquals(1, api.requests.count { it.method == "GET" })
        }
    }

    private fun render(api: BrowserUserActionFixture, content: @Composable () -> Unit) {
        val owner = ViewModelStore()
        compose.activity.lifecycle.addObserver(
            androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_DESTROY) owner.clear()
            },
        )
        compose.setContent {
            val model =
                androidx.lifecycle.viewmodel.compose.viewModel<BrowserUserActionModel>(
                    viewModelStoreOwner =
                        object : androidx.lifecycle.ViewModelStoreOwner {
                            override val viewModelStore = owner
                        },
                ) {
                    BrowserUserActionModel(
                        api.service,
                        api.composer.service,
                        emptyFlow(),
                        {},
                        { throw it },
                    )
                }
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalBrowserUserActions provides model, content = content)
            }
        }
    }
}

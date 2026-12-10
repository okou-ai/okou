package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlInputType as InputType
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlOptionsItem
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import ai.okou.android.api.generated.BrowserUserActionResponseState
import ai.okou.android.jsonResponse
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
            compose.onNodeWithContentDescription("Show password").performClick()
            compose.onNodeWithContentDescription("Hide password").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
            compose.onNodeWithText("Enter input").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Site password (required)"), 5_000)
            compose.onNodeWithContentDescription("Show password").assertIsDisplayed()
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

    @Test
    fun sheetShowsReasonAndMultiSelectDropsPreselectedDisabledOption() {
        val fingerprint = "a".repeat(64)
        val applyEntered = CountDownLatch(1)
        val releaseApply = CountDownLatch(1)
        BrowserUserActionFixture().use { api ->
            api.response =
                browserInputResponse(
                    fields =
                        listOf(
                            browserInputField(
                                "plans",
                                FieldKind.SELECT,
                                InputType.SELECT_MULTIPLE,
                                label = "Plans",
                            ) {
                                it.copy(
                                    multiple = true,
                                    optionSetFingerprint = fingerprint,
                                    options =
                                        listOf(
                                            BrowserUserActionResponseFieldsItemControlOptionsItem(
                                                0L,
                                                "Legacy plan",
                                                disabled = true,
                                                selected = true,
                                                empty = false,
                                            ),
                                            BrowserUserActionResponseFieldsItemControlOptionsItem(
                                                1L,
                                                "Standard plan",
                                                disabled = false,
                                                selected = false,
                                                empty = false,
                                            ),
                                        ),
                                )
                            },
                        ),
                )
            api.apply = {
                applyEntered.countDown()
                assertTrue(releaseApply.await(5, TimeUnit.SECONDS))
                api.response = api.response.copy(state = BrowserUserActionResponseState.SUCCEEDED)
                jsonResponse(Json.encodeToString(api.response))
            }
            try {
                render(api) { BrowserUserActionCard(browserInputRequest, "card") }
                compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
                compose.onNodeWithText("Enter input").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Standard plan"), 5_000)
                compose
                    .onNode(
                        hasText("Enter the requested details to continue.") and
                            hasAnyAncestor(hasTestTag("browser-input-sheet")),
                    )
                    .assertIsDisplayed()
                compose.onNodeWithText("Legacy plan").assertIsNotEnabled()
                compose.onNodeWithText("Standard plan").performClick()
                compose.onNodeWithText("Apply input").assertIsEnabled().performClick()
                assertTrue(applyEntered.await(5, TimeUnit.SECONDS))
                compose.waitUntilAtLeastOneExists(
                    hasText("Applying input…") and
                        hasAnyAncestor(hasTestTag("browser-input-sheet")),
                    5_000,
                )
                releaseApply.countDown()
                compose.waitUntilAtLeastOneExists(hasText("Follow-up sent"), 5_000)
                val applyBody =
                    api.requests
                        .last { it.path.orEmpty().endsWith("/apply") }
                        .body
                        .readUtf8()
                        .let { Json.parseToJsonElement(it).jsonObject }
                val indexes =
                    applyBody
                        .getValue("values")
                        .jsonArray
                        .single()
                        .jsonObject
                        .getValue("optionIndexes")
                        .jsonArray
                        .map { it.jsonPrimitive.content }
                assertEquals(listOf("1"), indexes)
            } finally {
                releaseApply.countDown()
            }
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

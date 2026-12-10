package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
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
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class ElicitationActionCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = ViewModelStore()
    private val api = ElicitationTestComposer()

    @After
    fun dispose() {
        compose.runOnIdle { store.clear() }
    }

    @Test
    fun sheetValidatesBeforeSubmittingAndCancelDiscardsTheDraft() {
        val form =
            elicitationFixtureRequest(
                """"name":{"type":"string","title":"Display name"}""",
                """"name"""",
            )
        render { ElicitationActionCard(form, "card") }
        await("Answer")
        compose.onNodeWithText("Answer").performClick()
        compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()
        compose.onNodeWithText("Submit").performClick()
        await("This field is required")
        compose.onNode(hasSetTextAction()).performTextInput("Discard")
        compose.onNodeWithText("Cancel").performClick()
        await("Answer")
        compose.onNodeWithText("Answer").performClick()
        compose.onNodeWithText("Submit").performClick()
        await("This field is required")
        compose.onNode(hasSetTextAction()).performTextInput("Ada")
        compose.onNodeWithText("Submit").performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertTrue(api.writes.single().prompt.orEmpty().contains(""""name":"Ada""""))
        }
    }

    @Test
    fun validTableLinkStaysNavigableAndStreamingBareLinkWaitsForABoundary() {
        val link = elicitationFixtureLink()
        val otherThread = elicitationFixtureLink(thread = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        val final = mutableStateOf(false)
        val opened = mutableListOf<ConversationLink>()
        render {
            HistoryMarkdown(
                source =
                    "| Request |\n| --- |\n| [Open request]($link) |\n| [Other chat]($otherThread) |\n\n$link",
                style = MaterialTheme.typography.bodyLarge,
                artifacts = null,
                messageId = "elicitation-test",
                artifactTurnKey = "elicitation-test",
                links =
                    ConversationLinkActions(
                        open = { link, _ -> opened += link },
                        restoreKey = null,
                        restored = {},
                    ),
                actionContext = ConversationActionContext(CHAT_PERSONAL),
                requireUrlTerminator = !final.value,
            )
        }
        compose.onNodeWithTag("elicitation-action-card").assertDoesNotExist()
        val inertTexts =
            compose
                .onNodeWithText("Other chat")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .config[SemanticsProperties.Text]
        assertTrue(
            inertTexts.all { text ->
                text.getLinkAnnotations(0, text.length).isEmpty() &&
                    text.getStringAnnotations(ConversationLinkAnnotation, 0, text.length).isEmpty()
            },
        )
        compose.onNodeWithText("Open request").performFirstLinkClick()
        compose.runOnIdle {
            assertEquals(1, opened.size)
            final.value = true
        }
        await("Submit")
        compose.onNodeWithTag("elicitation-action-card").assertIsDisplayed()
        compose.onNodeWithText("Decline").performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertTrue(api.writes.single().prompt.orEmpty().contains(""""action":"decline"}"""))
        }
    }

    @Test
    fun cancelReturnsKeyboardFocusToTheAnswerButton() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val form = elicitationFixtureRequest(""""name":{"type":"string"}""")
            render { ElicitationActionCard(form, "card") }
            await("Answer")
            val answer = compose.onNodeWithText("Answer")
            answer.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            answer.performKeyInput { pressKey(Key.Enter) }
            await("Cancel")
            compose.onNodeWithText("Cancel").performSemanticsAction(SemanticsActions.OnClick)
            await("Answer")
            answer.assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    private fun render(content: @Composable () -> Unit) {
        val model =
            ElicitationActionModel(
                api,
                { true },
                MutableStateFlow(ConversationUiState()),
                {},
                { throw it },
            )
        store.put("elicitation", model)
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalElicitationActions provides model, content = content)
            }
        }
    }

    private fun await(label: String) {
        compose.waitUntilAtLeastOneExists(hasText(label), 5_000)
    }
}

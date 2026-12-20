package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class ElicitationQuestionAnswerUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = ViewModelStore()
    private val api = ElicitationTestComposer()

    @After
    fun dispose() {
        compose.runOnUiThread { store.clear() }
    }

    @Test
    fun nonMemberCardShowsCheckingSkeletonThenUnavailableOn404() {
        val gate = CompletableDeferred<InputObservation>()
        api.observe = { _, _ -> gate.await() }
        val form =
            elicitationFixtureRequest(
                """"env":{"type":"string","title":"Environment","enum":["dev","prod"]}""",
                """"env"""",
            )

        renderCard { ElicitationActionCard(form) }
        compose.waitUntilAtLeastOneExists(hasTestTag("elicitation-action-loading"), 5_000)
        compose.onNodeWithText("Submit").assertDoesNotExist()

        gate.completeExceptionally(ApiFailure.Http(404, null, null, null))
        compose.waitUntilAtLeastOneExists(hasText("Action unavailable"), 5_000)
        compose.onNodeWithText("Action unavailable").assertIsDisplayed()
    }

    @Test
    fun nonMemberCardShowsNonErrorReadFailureNoteWhileKeepingSubmitInteractive() {
        api.observe = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
        val form =
            elicitationFixtureRequest(
                """"env":{"type":"string","title":"Environment","enum":["dev","prod"]}""",
                """"env"""",
            )

        renderCard { ElicitationActionCard(form) }
        compose.waitUntilAtLeastOneExists(
            hasText("Couldn’t check this request. You can still submit."),
            5_000,
        )
        compose.onNodeWithText("prod").performClick()
        compose.onNodeWithText("Submit").assertIsEnabled().performClick()
        compose.waitUntilAtLeastOneExists(hasText("Response submitted"), 5_000)
        compose.runOnIdle { assertEquals(1, api.writes.size) }
    }

    @Test
    fun userMessageBlocksRendersStructuredQuestionAnswersInLightAndDarkAndShare() {
        val qa =
            HistoryQuestionAnswer(
                elicitationId = ElicitationTestId,
                items =
                    listOf(
                        HistoryQuestionAnswerItem(
                            key = "env",
                            question = "Target environment",
                            answers = listOf("Staging"),
                        ),
                        HistoryQuestionAnswerItem(
                            key = "tags",
                            question = "Included areas",
                            answers = listOf("API", "Mobile"),
                        ),
                    ),
            )
        val block =
            HistoryBlock(
                kind = HistoryBlockKind.QuestionAnswer,
                text = formatQuestionAnswerText(qa.items),
                questionAnswer = qa,
            )
        val message =
            HistoryMessage(
                id = ElicitationTestId,
                runId = "22222222-2222-4222-8222-222222222222",
                role = HistoryRole.User,
                blocks = listOf(block),
                sourceSeqId = 1,
            )

        var renderShare by mutableStateOf(false)
        compose.setContent {
            if (!renderShare) {
                OkouTheme(dark = true) {
                    UserMessageBlocks(
                        blocks = listOf(block),
                        style = MaterialTheme.typography.bodyLarge,
                        foreground = MaterialTheme.colorScheme.onSurface,
                        mutedForeground = MaterialTheme.colorScheme.onSurfaceVariant,
                        quoteBorderColor = MaterialTheme.colorScheme.outlineVariant,
                        trigger = null,
                    )
                }
            } else {
                OkouTheme(dark = false) { ConversationShareMessage(message = message) }
            }
        }
        compose.onNodeWithTag("user_question_answer").assertIsDisplayed()
        compose.onNodeWithText("Target environment").assertIsDisplayed()
        compose.onNodeWithText("Staging").assertIsDisplayed()
        compose.onNodeWithText("Included areas").assertIsDisplayed()
        compose.onNodeWithText("API\nMobile").assertIsDisplayed()

        // Share preview renders the same structured block cleanly in light mode.
        compose.runOnUiThread { renderShare = true }
        compose.onNodeWithTag("user_question_answer").assertIsDisplayed()
        compose.onNodeWithText("Target environment").assertIsDisplayed()
        compose.onNodeWithText("API\nMobile").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun questionAnswerAndReadFailureCardRemainReadableAtCompact320dpAnd200PercentFontScale() {
        api.observe = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
        val form =
            elicitationFixtureRequest(
                """"env":{"type":"string","title":"Environment","enum":["dev","prod"]}""",
                """"env"""",
            )
        val qa =
            HistoryQuestionAnswer(
                elicitationId = ElicitationTestId,
                items =
                    listOf(
                        HistoryQuestionAnswerItem(
                            key = "deploy",
                            question = "Deployment region",
                            answers = listOf("us-east-1"),
                        ),
                    ),
            )
        val block =
            HistoryBlock(
                kind = HistoryBlockKind.QuestionAnswer,
                text = formatQuestionAnswerText(qa.items),
                questionAnswer = qa,
            )
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                elicitationActions =
                    ElicitationActionModel(
                        api,
                        MutableStateFlow(ConversationUiState()),
                        {},
                        { throw it },
                        scope,
                    ),
            )
        }
        store.put("compact-cards", cards)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale = 2f),
                LocalConversationActionCards provides cards,
            ) {
                OkouTheme(dark = false) {
                    Column {
                        ElicitationActionCard(form)
                        UserMessageBlocks(
                            blocks = listOf(block),
                            style = MaterialTheme.typography.bodyLarge,
                            foreground = MaterialTheme.colorScheme.onSurface,
                            mutedForeground = MaterialTheme.colorScheme.onSurfaceVariant,
                            quoteBorderColor = MaterialTheme.colorScheme.outlineVariant,
                            trigger = null,
                        )
                    }
                }
            }
        }
        compose.waitUntilAtLeastOneExists(
            hasText("Couldn’t check this request. You can still submit."),
            5_000,
        )
        compose.onNodeWithTag("user_question_answer").assertIsDisplayed()
        compose.onNodeWithText("Deployment region").assertIsDisplayed()
        compose.onNodeWithText("us-east-1").assertIsDisplayed()
    }

    private fun renderCard(
        history: MutableStateFlow<ConversationUiState> = MutableStateFlow(ConversationUiState()),
        content: @Composable () -> Unit,
    ) {
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                elicitationActions = ElicitationActionModel(api, history, {}, { throw it }, scope),
            )
        }
        store.put("cards", cards)
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalConversationActionCards provides cards) {
                    content()
                    ConversationCardOverlayHost(cards)
                }
            }
        }
    }
}

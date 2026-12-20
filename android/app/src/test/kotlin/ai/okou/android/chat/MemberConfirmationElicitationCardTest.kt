package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.connectors.MemberConfirmationCallback
import ai.okou.android.connectors.MemberConfirmationForm
import ai.okou.android.connectors.MemberConfirmationSource
import ai.okou.android.resolvePalette
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MemberConfirmationElicitationCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = ViewModelStore()
    private val composer = ElicitationTestComposer()
    private val backend = FakeMemberConfirmationBackend()
    private val request = memberConfirmationFixtureRequest()
    private val inCard = hasAnyAncestor(hasTestTag("elicitation-action-card"))
    private val inSheet = hasAnyAncestor(hasTestTag("elicitation-action-sheet"))

    @After
    fun dispose() {
        compose.runOnUiThread { store.clear() }
    }

    @Test
    fun unloadedCardHidesUntrustedUrlFieldsAndMakesZeroReadsOnMount() {
        render { ElicitationActionCard(request) }
        await("View details")
        compose.onNodeWithText("Action required").assertIsDisplayed()
        compose.onNodeWithText("View details").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Spoofed title").assertDoesNotExist()
        compose.onNodeWithText("Spoofed source").assertDoesNotExist()
        compose.onNodeWithText("Spoofed message").assertDoesNotExist()
        compose.runOnIdle { assertTrue(backend.reads.isEmpty()) }
    }

    @Test
    fun viewDetailsLoadsToolContextAndInlineChoiceAndSubmitsAfterReverify() {
        val gate = CompletableDeferred<Unit>()
        backend.onRead = { _, _ ->
            gate.await()
            MemberConfirmationForm.Pending(
                payload = memberPayload(),
                token = MemberConfirmationTestToken,
                source = MemberConfirmationSource.Okou,
            )
        }
        render { ElicitationActionCard(request) }
        await("View details")
        compose.onNodeWithText("View details").performClick()
        try {
            await("Checking request…")
            compose.onNodeWithText("Checking request…").assertIsNotEnabled()
        } finally {
            gate.complete(Unit)
        }

        await("Share file?")
        compose.onNodeWithText("google-drive").assertIsDisplayed()
        val contextBounds =
            compose
                .onNodeWithText("google-drive · share · user@example.com")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val messageBounds =
            compose
                .onNodeWithText("Share launch plan with team@example.com?")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue(contextBounds.bottom <= messageBounds.top)

        compose.onNodeWithText("Submit").assertIsNotEnabled()
        compose.onNodeWithText("Always allow this file").performClick()
        compose.onNodeWithText("Submit").assertIsEnabled().performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertEquals(1, backend.reverifyCount)
            assertEquals(1, backend.answers.size)
            assertEquals(1, composer.writes.size)
        }
    }

    @Test
    fun loadFailureUsesSupportingColorAndAllowsRetry() {
        backend.onRead = { _, _ -> throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0L) }
        render { ElicitationActionCard(request) }
        await("View details")
        compose.onNodeWithText("View details").performClick()

        await("Could not load this request.")
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose
            .onNode(hasText("Could not load this request.") and inCard, useUnmergedTree = true)
            .assertTextColor(colors.onSurfaceVariant)

        backend.onRead = { _, _ ->
            MemberConfirmationForm.Pending(
                payload = memberPayload(fields = "", required = ""),
                token = MemberConfirmationTestToken,
                source = MemberConfirmationSource.Provider,
            )
        }
        compose.onNodeWithText("View details").assertIsEnabled().performClick()
        await("Share file?")
        compose.onNodeWithText("Submit").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun notFoundLoadRendersUnavailableActionCard() {
        backend.onRead = { _, _ -> throw ApiFailure.Http(404, null, null, null) }
        render { ElicitationActionCard(request) }
        await("View details")
        compose.onNodeWithText("View details").performClick()
        await("Action unavailable")
        compose.onNodeWithTag("conversation_unavailable_action_card").assertIsDisplayed()
    }

    @Test
    fun multiFieldSheetShowsToolContextAndRecoversWhenChatSendFails() {
        val formPayload =
            memberPayload(
                fields = """"reason":{"type":"string","title":"Reason"}""",
                required = """"reason"""",
            )
        backend.onRead = { _, _ ->
            MemberConfirmationForm.Pending(
                payload = formPayload,
                token = MemberConfirmationTestToken,
                source = MemberConfirmationSource.Okou,
            )
        }
        backend.onAnswer = { _, _, _, _ ->
            MemberConfirmationCallback("Saved approval message", refused = false)
        }
        composer.send = { throw ApiFailure.Network(IOException("chat offline")) }
        render { ElicitationActionCard(request) }
        await("View details")
        compose.onNodeWithText("View details").performClick()
        await("Answer")
        compose.onNodeWithText("Answer").performClick()
        compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()
        compose
            .onNode(hasText("google-drive · share · user@example.com") and inSheet)
            .assertIsDisplayed()

        compose.onNode(hasSetTextAction()).performTextInput("Audit")
        compose.onNode(hasText("Submit") and inSheet).performClick()

        await("Send saved approval to chat")
        compose.onNodeWithTag("elicitation-action-sheet").assertDoesNotExist()
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose
            .onNode(
                hasText("Couldn’t send the follow-up.") and inCard,
                useUnmergedTree = true,
            )
            .assertTextColor(colors.error)
        compose.onNodeWithText("Couldn’t submit your response. Try again.").assertDoesNotExist()
        compose.onNodeWithText("Decline to answer").assertDoesNotExist()

        val retryGate = CompletableDeferred<Unit>()
        composer.send = { retryGate.await() }
        compose.onNodeWithText("Send saved approval to chat").performClick()
        try {
            await("Sending…")
            compose.onNodeWithText("Sending…").assertIsNotEnabled()
            compose.onNodeWithText("Submitting…").assertDoesNotExist()
        } finally {
            retryGate.complete(Unit)
        }
        await("Response submitted")
        compose.runOnIdle {
            assertEquals(1, backend.reverifyCount)
            assertEquals(1, backend.answers.size)
            assertEquals("Saved approval message", composer.writes.last().prompt)
        }
    }

    @Test
    fun alreadyRefusedFormRendersSendSavedRefusalButton() {
        backend.onRead = { _, _ ->
            MemberConfirmationForm.Answered(
                payload = memberPayload(),
                callback = MemberConfirmationCallback("Saved refusal", refused = true),
            )
        }
        render { ElicitationActionCard(request) }
        await("View details")
        compose.onNodeWithText("View details").performClick()

        await("Send saved refusal to chat")
        compose.onNodeWithText("Allow once").assertDoesNotExist()
        compose.onNodeWithText("Decline to answer").assertDoesNotExist()
        compose.onNodeWithText("Send saved refusal to chat").performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertTrue(backend.answers.isEmpty())
            assertEquals("Saved refusal", composer.writes.single().prompt)
        }
    }

    @Test
    fun reverificationCancelKeepsSelectionAndAllowsRetryWithoutError() {
        backend.onReverify = { throw CancellationException("cancelled") }
        render { ElicitationActionCard(request) }
        await("View details")
        compose.onNodeWithText("View details").performClick()
        await("Allow once")
        compose.onNodeWithText("Allow once").performClick()
        compose.onNodeWithText("Submit").performClick()

        compose.waitUntilAtLeastOneExists(hasText("Submit") and isEnabled(), 5_000)
        compose.onNodeWithText("Submit").assertIsEnabled()
        compose.onNodeWithText("Couldn’t submit your response. Try again.").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, backend.reverifyCount)
            assertTrue(backend.answers.isEmpty())
        }

        backend.onReverify = {}
        compose.onNodeWithText("Submit").performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertEquals(2, backend.reverifyCount)
            assertEquals(1, backend.answers.size)
        }
    }

    @Test
    fun lostPostReconcilesToSavedDecisionWithoutAutoSending() {
        val payload = memberPayload(fields = "", required = "")
        backend.onRead = { _, _ ->
            MemberConfirmationForm.Pending(
                payload = payload,
                token = MemberConfirmationTestToken,
                source = MemberConfirmationSource.Okou,
            )
        }
        backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Network(IOException("response lost")) }
        render { ElicitationActionCard(request) }
        await("View details")
        compose.onNodeWithText("View details").performClick()
        await("Submit")
        compose.onNodeWithText("Submit").performClick()
        await("Couldn’t submit your response. Try again.")

        backend.onRead = { _, _ ->
            MemberConfirmationForm.Answered(
                payload = payload,
                callback = MemberConfirmationCallback("Recovered approval", refused = false),
            )
        }
        compose.onNodeWithText("Submit").performClick()
        await("Send saved approval to chat")
        compose.runOnIdle { assertTrue(composer.writes.isEmpty()) }
    }

    @Test
    fun passiveTranscriptReceiptShortCircuitsUnloadedCardWithZeroReads() {
        val history = MutableStateFlow(historyWithInput(request.threadId, request.requestId))
        render(history = history) { ElicitationActionCard(request) }
        await("Response submitted")
        compose.onNodeWithText("Action required").assertIsDisplayed()
        compose.onNodeWithText("View details").assertDoesNotExist()
        compose.onNodeWithText("Spoofed title").assertDoesNotExist()
        compose.runOnIdle { assertTrue(backend.reads.isEmpty()) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp")
    fun narrowViewportAt200PercentFontScaleKeepsButtonsWithinBounds() {
        backend.onRead = { _, _ ->
            MemberConfirmationForm.Answered(
                payload = memberPayload(fields = "", required = ""),
                callback = MemberConfirmationCallback("Saved approval", refused = false),
            )
        }
        render(fontScale = 2f) { ElicitationActionCard(request) }
        await("View details")
        val rootWidth = compose.onRoot().getUnclippedBoundsInRoot().right
        val viewDetailsBounds =
            compose.onNodeWithText("View details").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(viewDetailsBounds.right <= rootWidth)

        compose.onNodeWithText("View details").performClick()
        await("Send saved approval to chat")
        val notifyBounds =
            compose
                .onNodeWithText("Send saved approval to chat")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue(notifyBounds.right <= rootWidth)
    }

    @Test
    fun keyboardSheetTransitionToSavedDecisionMovesFocusToNotifyButton() =
        compose.withKeyboardInput {
            val formPayload =
                memberPayload(
                    fields = """"reason":{"type":"string","title":"Reason"}""",
                    required = """"reason"""",
                )
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Pending(
                    payload = formPayload,
                    token = MemberConfirmationTestToken,
                    source = MemberConfirmationSource.Provider,
                )
            }
            backend.onAnswer = { _, _, _, _ ->
                MemberConfirmationCallback("Saved approval", refused = false)
            }
            composer.send = { throw ApiFailure.Network(IOException("chat offline")) }
            render { ElicitationActionCard(request) }
            await("View details")
            compose.onNodeWithText("View details").performClick()
            await("Answer")

            val answer = compose.onNodeWithText("Answer")
            answer.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            answer.performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()

            compose.onNode(hasSetTextAction()).performTextInput("Audit")
            compose.onNode(hasText("Submit") and inSheet).performClick()

            await("Send saved approval to chat")
            compose.onNodeWithTag("elicitation-action-sheet").assertDoesNotExist()
            compose.onNodeWithText("Send saved approval to chat").assertIsFocused()
        }

    private fun render(
        history: MutableStateFlow<ConversationUiState> = MutableStateFlow(ConversationUiState()),
        fontScale: Float = 1f,
        content: @Composable () -> Unit,
    ) {
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                elicitationActions =
                    ElicitationActionModel(
                        composer = composer,
                        history = history,
                        onAccepted = {},
                        onSessionFailure = { throw it },
                        scope = scope,
                        memberConfirmations = backend.service(),
                    ),
            )
        }
        store.put("cards", cards)
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale),
                LocalConversationActionCards provides cards,
            ) {
                OkouTheme(dark = false) {
                    content()
                    ConversationCardOverlayHost(cards)
                }
            }
        }
    }

    private fun await(label: String) {
        compose.waitUntilAtLeastOneExists(hasText(label), 5_000)
    }
}

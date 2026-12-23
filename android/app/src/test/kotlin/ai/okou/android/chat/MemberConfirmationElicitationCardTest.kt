package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.RecordingChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.connectors.MemberConfirmationCallback
import ai.okou.android.connectors.MemberConfirmationForm
import ai.okou.android.connectors.MemberConfirmationSource
import ai.okou.android.resolvePalette
import ai.okou.android.textLayoutResult
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal abstract class ConversationActionCardTestFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = ViewModelStore()

    protected val composer = RecordingChatComposerService()

    protected val backend = FakeMemberConfirmationBackend()

    @After
    fun dispose() {
        compose.runOnUiThread { store.clear() }
    }

    protected fun render(
        history: MutableStateFlow<ConversationUiState> = MutableStateFlow(ConversationUiState()),
        fontScale: Float = 1f,
        onFollowup: ((String) -> Unit)? = null,
        switches: MutableStateFlow<FeatureSwitchSnapshot> =
            MutableStateFlow(FeatureSwitchSnapshot()),
        content: @Composable () -> Unit,
    ): ConversationActionCards {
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
                        featureSwitches = switches,
                    ),
                optionsActions =
                    OptionsActionModel(
                        composer = composer,
                        history = history,
                        onAccepted = {},
                        onSessionFailure = { throw it },
                        scope = scope,
                    ),
            )
        }
        store.put("cards", cards)
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale),
                LocalConversationActionCards provides cards,
                LocalConversationFollowup provides onFollowup,
            ) {
                OkouTheme(dark = false) {
                    content()
                    ConversationCardOverlayHost(cards)
                }
            }
        }
        return cards
    }

    protected fun await(label: String) {
        compose.waitUntilAtLeastOneExists(hasText(label), 5_000)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class MemberConfirmationElicitationCardTest : ConversationActionCardTestFixture() {
    private val request = memberConfirmationFixtureRequest()

    private val inCard = hasAnyAncestor(hasTestTag("elicitation-action-card"))

    private val openableCard = hasTestTag("elicitation-action-card") and hasClickAction()

    private val inSheet = hasAnyAncestor(hasTestTag("elicitation-action-sheet"))

    @Test
    fun grantShowsItsScopeWhileWaitingForTheVerifiedFormAndOnlySubmitsOnTap() {
        val grant = memberGrantRequest()
        val gate = CompletableDeferred<Unit>()
        backend.onRead = { _, _ ->
            gate.await()
            memberGrantForm()
        }
        render { ElicitationActionCard(grant) }
        try {
            await("Allow “Create a label” in Gmail?")
            compose.onNodeWithText("Allow “Create a label” in Gmail?").assertIsDisplayed()
            compose.onNodeWithText("Allow and continue").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(1, backend.reads.size)
                assertEquals(0, backend.reverifyCount)
                assertTrue(backend.answers.isEmpty())
            }
        } finally {
            gate.complete(Unit)
        }
        await("Allow and continue")
        compose.onNodeWithText("Allow and continue").performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertEquals(1, backend.reverifyCount)
            val response = backend.answers.single().response as ElicitationResponse.Accept
            assertEquals(grant.payload.grant, backend.answers.single().grant)
            assertEquals(JsonPrimitive("1h"), response.content["duration"])
        }
    }

    @Test
    fun activationLoadsProviderContextAndSubmitsTheChoiceWithoutReverification() {
        val gate = CompletableDeferred<Unit>()
        backend.onRead = { _, _ ->
            gate.await()
            MemberConfirmationForm.Pending(
                payload = memberPayload(),
                token = MemberConfirmationTestToken,
                source = MemberConfirmationSource.Provider,
            )
        }
        render { ElicitationActionCard(request) }
        try {
            compose.waitUntilAtLeastOneExists(hasTestTag("elicitation-action-loading"), 5_000)
            compose.onNodeWithText("Submit").assertDoesNotExist()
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
            assertEquals(0, backend.reverifyCount)
            val response = backend.answers.single().response as ElicitationResponse.Accept
            assertEquals(
                JsonPrimitive("ALLOW_RESOURCE_ALWAYS"),
                response.content["approval_choice"],
            )
            assertEquals(1, composer.writes.size)
        }
    }

    private fun gmailRead(account: String, includeOwner: Boolean = false) {
        val ownerChoice = if (includeOwner) "\"ALLOW_OWNER_ALWAYS\"," else ""
        val ownerLabel = if (includeOwner) "\"Always allow for this owner\"," else ""
        backend.onRead = { _, _ ->
            MemberConfirmationForm.Pending(
                memberPayload(
                    source = "google-gmail-mcp",
                    toolContext = "google-gmail-mcp · get_thread · primary · $account",
                    message = "Check the latest reply?",
                    fields =
                        """"approval_choice":{"type":"string","title":"Allow Okou to use get_thread?","enum":["DENY_ONCE",${ownerChoice}"ALLOW_TOOL_ALWAYS","ALLOW_ONCE"],"enumNames":["Don't allow",${ownerLabel}"Always allow this tool","Allow once"]}""",
                ),
                MemberConfirmationTestToken,
                MemberConfirmationSource.Provider,
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun longGmailAccountWrapsAtLargeTextWithoutHidingActions() {
        val account = "project-updates-and-notifications@example.org"
        gmailRead(account, includeOwner = true)
        render(fontScale = 2f) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ElicitationActionCard(request)
            }
        }
        await("Read email conversations")
        val address = compose.onNodeWithText("Gmail · $account").textLayoutResult()
        assertTrue(
            "Expected the Gmail account to wrap at ${address.size.width}px",
            address.lineCount > 1,
        )
        assertFalse("Gmail account clipped at ${address.size}", address.hasVisualOverflow)
        compose.onNodeWithText("Check the latest reply?").performScrollTo().assertIsDisplayed()
        compose
            .onNodeWithText("Always allow access to items owned by this person")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("Always allow").assertDoesNotExist()
        val permission =
            compose
                .onNodeWithText("Always allow Okou to read email conversations")
                .performScrollTo()
                .assertIsDisplayed()
                .textLayoutResult()
        assertTrue("Expected the permission label to wrap", permission.lineCount > 1)
        assertFalse("Permission clipped at ${permission.size}", permission.hasVisualOverflow)
        compose
            .onNodeWithText("Don't allow")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
    }

    @Test
    fun gmailReadShowsAccountAndSubmitsDenialAsTheSelectedProviderValue() {
        gmailRead("inbox@example.org")
        backend.onAnswer = { _, _, _, _ ->
            MemberConfirmationCallback("Refused by the member.", refused = true)
        }
        render { ElicitationActionCard(request) }
        await("Read email conversations")
        val title =
            compose
                .onNodeWithText("Read email conversations")
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
                .getUnclippedBoundsInRoot()
        val account =
            compose
                .onNodeWithText("Gmail · inbox@example.org")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val reason =
            compose
                .onNodeWithText("Check the latest reply?")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(title.left, account.left)
        assertEquals(title.left, reason.left)
        assertTrue(title.bottom <= account.top && account.bottom < reason.top)
        val once = compose.onNodeWithText("Allow once").getUnclippedBoundsInRoot()
        assertTrue(reason.bottom <= once.top)
        compose.onNodeWithText("Always allow this tool").assertDoesNotExist()
        compose.onNodeWithText("Always allow Okou to read email conversations").assertDoesNotExist()
        val always =
            compose
                .onNodeWithText("Always allow")
                .assertIsDisplayed()
                .assertIsEnabled()
                .getUnclippedBoundsInRoot()
        val deny = compose.onNodeWithText("Don't allow")
        assertTrue(
            once.bottom <= always.top && always.bottom <= deny.getUnclippedBoundsInRoot().top,
        )
        deny.assertIsEnabled().performClick()
        await("Response submitted")
        compose.runOnIdle {
            val answer = backend.answers.single()
            assertEquals(MemberConfirmationTestToken, answer.token)
            val response = answer.response as ElicitationResponse.Accept
            assertEquals(JsonPrimitive("DENY_ONCE"), response.content["approval_choice"])
            assertEquals("Refused by the member.", composer.writes.single().prompt)
            assertEquals(
                questionAnswerDocument("Refused by the member.", "I declined this request."),
                composer.writes.single().userMessage,
            )
            assertEquals(request.requestId, composer.writes.single().clientEventId)
        }
    }

    @Test
    fun workspaceSwitchEnablesDirectActionsForTheScopesOfferedByThisForm() {
        val switches = MutableStateFlow(FeatureSwitchSnapshot())
        render(switches = switches) { ElicitationActionCard(request) }
        await("Share file?")
        compose.onNodeWithText("Submit").assertIsNotEnabled()
        switches.value = FeatureSwitchSnapshot(full = setOf("_googleOAuthRemediation"))
        compose.waitUntilDoesNotExist(hasText("Submit"), 5_000)
        compose.onNodeWithText("Always allow this file").performClick()
        await("Response submitted")
        compose.runOnIdle {
            val answer = backend.answers.single().response as ElicitationResponse.Accept
            assertEquals(JsonPrimitive("ALLOW_RESOURCE_ALWAYS"), answer.content["approval_choice"])
        }
    }

    @Test
    fun loadFailureUsesSupportingColorAndRecoversOnResyncWithoutManualRetry() {
        backend.onRead = { _, _ -> throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0L) }
        val cards = render { ElicitationActionCard(request) }

        await("Couldn’t load this request.")
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose
            .onNode(hasText("Couldn’t load this request.") and inCard, useUnmergedTree = true)
            .assertTextColor(colors.onSurfaceVariant)
        compose.onNodeWithText("Try again").assertDoesNotExist()

        backend.onRead = { _, _ ->
            MemberConfirmationForm.Pending(
                payload = memberPayload(fields = "", required = ""),
                token = MemberConfirmationTestToken,
                source = MemberConfirmationSource.Provider,
            )
        }
        compose.runOnIdle { cards.onChatChanges(ChatChanges(resync = true)) }
        await("Share file?")
        compose.onNodeWithText("Submit").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun notFoundLoadRendersUnavailableActionCard() {
        backend.onRead = { _, _ -> throw ApiFailure.Http(404, null, null, null) }
        render { ElicitationActionCard(request) }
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
                source = MemberConfirmationSource.Provider,
            )
        }
        backend.onAnswer = { _, _, _, _ ->
            MemberConfirmationCallback("Saved approval message", refused = false)
        }
        composer.send = { throw ApiFailure.Network(IOException("chat offline")) }
        render { ElicitationActionCard(request) }
        compose.waitUntilAtLeastOneExists(openableCard, 5_000)
        compose.onNode(openableCard).performClick()
        compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()
        compose
            .onNode(
                hasText("google-drive · share · user@example.com", substring = true) and inSheet,
            )
            .assertIsDisplayed()

        compose.onNode(hasSetTextAction()).performTextInput("Audit")
        compose.onNode(hasText("Submit") and inSheet).performClick()

        await("Tell Okou I approved")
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
        compose.onNodeWithText("Tell Okou I approved").performClick()
        try {
            await("Sending…")
            compose.onNodeWithText("Sending…").assertIsNotEnabled()
            compose.onNodeWithText("Submitting…").assertDoesNotExist()
        } finally {
            retryGate.complete(Unit)
        }
        await("Response submitted")
        compose.runOnIdle {
            assertEquals(0, backend.reverifyCount)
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

        await("Tell Okou I declined")
        compose.onNodeWithText("Allow once").assertDoesNotExist()
        compose.onNodeWithText("Decline to answer").assertDoesNotExist()
        compose.onNodeWithText("Tell Okou I declined").performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertTrue(backend.answers.isEmpty())
            assertEquals("Saved refusal", composer.writes.single().prompt)
        }
    }

    @Test
    fun grantMenuStaysOpenAcrossLoadingAndSelectionSurvivesCancelledVerification() {
        val gate = CompletableDeferred<Unit>()
        backend.onRead = { _, _ ->
            gate.await()
            memberGrantForm()
        }
        backend.onReverify = { throw CancellationException("cancelled") }
        val grant = memberGrantRequest()
        render { ElicitationActionCard(grant) }
        try {
            compose.onNodeWithText("1 hour").performClick()
            compose.onNodeWithText("24 hours").assertIsDisplayed()
        } finally {
            gate.complete(Unit)
        }
        await("Allow and continue")
        compose.onNodeWithText("24 hours").performClick()
        compose.onNodeWithText("Allow and continue").performClick()

        compose.waitUntilAtLeastOneExists(hasText("Allow and continue") and isEnabled(), 5_000)
        compose.onNodeWithText("24 hours").assertIsDisplayed()
        compose.onNodeWithText("Couldn’t submit your response. Try again.").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, backend.reverifyCount)
            assertTrue(backend.answers.isEmpty())
        }

        backend.onReverify = {}
        compose.onNodeWithText("Allow and continue").performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertEquals(2, backend.reverifyCount)
            val answer = backend.answers.single()
            assertEquals(grant.payload.grant, answer.grant)
            assertEquals(
                JsonPrimitive("24h"),
                (answer.response as ElicitationResponse.Accept).content["duration"],
            )
        }
    }

    @Test
    fun lostPostReconcilesToSavedDecisionWithoutAutoSending() {
        val payload = memberPayload(fields = "", required = "")
        backend.onRead = { _, _ ->
            MemberConfirmationForm.Pending(
                payload = payload,
                token = MemberConfirmationTestToken,
                source = MemberConfirmationSource.Provider,
            )
        }
        backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Network(IOException("response lost")) }
        render { ElicitationActionCard(request) }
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
        await("Tell Okou I approved")
        compose.runOnIdle { assertTrue(composer.writes.isEmpty()) }
    }

    @Test
    fun passiveTranscriptReceiptShortCircuitsUnloadedCardWithZeroReads() {
        val history = MutableStateFlow(historyWithInput(request.threadId, request.requestId))
        render(history = history) { ElicitationActionCard(request) }
        await("Response submitted")
        compose.runOnIdle {
            assertTrue(backend.reads.isEmpty())
            assertTrue(backend.answers.isEmpty())
            assertTrue(composer.writes.isEmpty())
        }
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
        val rootWidth = compose.onRoot().getUnclippedBoundsInRoot().right
        await("Tell Okou I approved")
        val notifyBounds =
            compose
                .onNodeWithText("Tell Okou I approved")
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
            compose.waitUntilAtLeastOneExists(openableCard, 5_000)

            val card = compose.onNode(openableCard)
            card.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            card.performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()

            compose.onNode(hasSetTextAction()).performTextInput("Audit")
            compose.onNode(hasText("Submit") and inSheet).performClick()

            await("Tell Okou I approved")
            compose.onNodeWithTag("elicitation-action-sheet").assertDoesNotExist()
            compose.onNodeWithText("Tell Okou I approved").assertIsFocused()
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class ConversationOptionsCardTest : ConversationActionCardTestFixture() {
    private val politeLiveRegion =
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    @Test
    fun switcherSheetDisplaysDescriptionsSwitchesPreviewAndPrefillsComposer() {
        val options = optionsFixtureRequest()
        val prefilled = mutableListOf<String>()
        render(onFollowup = { prefilled += it }) { OptionsActionCard(options) }

        compose.waitUntilAtLeastOneExists(
            hasTestTag("options-action-confirm") and isEnabled(),
            5_000,
        )
        compose.onNodeWithText("Choose outreach angle").assertIsDisplayed()
        compose.onNodeWithText("Variables can be refined after confirming.").assertIsDisplayed()
        compose.onNodeWithText("name", substring = true).assertIsDisplayed()
        compose.onNodeWithText("{{name}}", substring = true).assertDoesNotExist()
        compose.onNodeWithText("{{kept_in_code}}", substring = true).assertIsDisplayed()

        compose.onNodeWithTag("options-action-selector").performClick()
        await("Opens with mutual context")
        compose.onNodeWithText("Short value proposition for busy leads").assertIsDisplayed()
        compose.onNodeWithText("Warm intro").performClick()

        compose.waitUntilAtLeastOneExists(hasText("first_name", substring = true), 5_000)
        compose.onNodeWithText("topic", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("options-action-prefill").performClick()
        compose.runOnIdle {
            assertEquals(listOf("Tweak Warm intro to sound more casual"), prefilled)
            assertTrue(composer.writes.isEmpty())
        }
    }

    @Test
    fun previewKeepsRawHtmlLiteralAndHighlightsOnlyNonBlankTemplateVariables() {
        val payload =
            optionsFixturePayload(
                note = null,
                options =
                    """[{"id":"only","label":"Only","preview":"<b>Literal</b> {{recipient}} {{   }} `{{in_code}}`\n\n<div>Block {{company}}</div>"}]""",
                actions = """[{"type":"confirm","label":"Send"}]""",
            )
        val options = optionsFixtureRequest(payload)
        render { OptionsActionCard(options) }

        compose.waitUntilAtLeastOneExists(
            hasTestTag("options-action-confirm") and isEnabled(),
            5_000,
        )
        compose.onNodeWithTag("options-action-selector").assertDoesNotExist()
        compose.onNodeWithTag("options-action-prefill").assertDoesNotExist()
        compose.onNodeWithTag("options-action-note").assertDoesNotExist()
        compose.onNodeWithText("<b>Literal</b>", substring = true).assertIsDisplayed()
        compose.onNodeWithText("recipient", substring = true).assertIsDisplayed()
        compose.onNodeWithText("{{recipient}}", substring = true).assertDoesNotExist()
        compose.onNodeWithText("{{   }}", substring = true).assertIsDisplayed()
        compose.onNodeWithText("{{in_code}}", substring = true).assertIsDisplayed()
        compose.onNodeWithText("<div>Block ", substring = true).assertIsDisplayed()
        compose.onNodeWithText("company", substring = true).assertIsDisplayed()
        compose.onNodeWithText("{{company}}", substring = true).assertDoesNotExist()
    }

    @Test
    fun confirmSubmitsAndLocksCardWithConfirmedOptionLabel() {
        val options = optionsFixtureRequest()
        render(onFollowup = {}) { OptionsActionCard(options) }

        compose.waitUntilAtLeastOneExists(
            hasTestTag("options-action-confirm") and isEnabled(),
            5_000,
        )
        compose.onNodeWithTag("options-action-selector").performClick()
        await("Warm intro")
        compose.onNodeWithText("Warm intro").performClick()

        compose.onNodeWithTag("options-action-confirm").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("options-action-confirmed"), 5_000)
        compose.onNodeWithTag("options-action-confirmed").assert(hasText("Warm intro"))
        compose.onNodeWithTag("options-action-confirmed").assert(politeLiveRegion)
        compose.onNodeWithTag("options-action-confirm").assertDoesNotExist()
        compose.onNodeWithTag("options-action-prefill").assertDoesNotExist()
        compose.onNodeWithTag("options-action-selector").assertIsNotEnabled()
        compose.runOnIdle {
            val sent = composer.writes.single()
            assertEquals(options.requestId, sent.clientEventId)
            assertEquals(
                ChatOptionsSelection(options.requestId, "warm", "Warm intro"),
                parseChatOptionsSelectionMessage(sent.prompt.orEmpty(), options.requestId),
            )
        }
    }

    @Test
    fun writeFailureAnnouncesErrorAndAllowsRetryWithoutLosingSelection() {
        var shouldFail = true
        composer.send = { if (shouldFail) throw ApiFailure.Network(IOException("offline")) }
        val options = optionsFixtureRequest()
        render(onFollowup = {}) { OptionsActionCard(options) }

        compose.waitUntilAtLeastOneExists(
            hasTestTag("options-action-confirm") and isEnabled(),
            5_000,
        )
        compose.onNodeWithTag("options-action-confirm").performClick()
        await("Couldn’t submit your selection. Try again.")
        compose
            .onNodeWithText("Couldn’t submit your selection. Try again.")
            .assert(politeLiveRegion)
        compose.onNodeWithTag("options-action-confirm").assertIsEnabled()

        shouldFail = false
        compose.onNodeWithTag("options-action-confirm").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("options-action-confirmed"), 5_000)
        compose.onNodeWithTag("options-action-confirmed").assert(hasText("Direct pitch"))
    }

    @Test
    fun readFailureShowsNoteWhileKeepingControlsUsable() {
        composer.observe = { _, _ -> throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0) }
        val options = optionsFixtureRequest()
        render(onFollowup = {}) { OptionsActionCard(options) }

        await("Couldn’t check this request. You can still submit.")
        compose
            .onNodeWithText("Couldn’t check this request. You can still submit.")
            .assert(politeLiveRegion)
        compose.onNodeWithTag("options-action-confirm").assertIsEnabled()
        compose.onNodeWithTag("options-action-prefill").assertIsEnabled()
    }

    @Test
    fun unavailableOptionsRecoverAndDismissThePickerOnRenewedAccessLoss() {
        composer.observe = { _, _ -> throw ApiFailure.Http(404, null, "Not found", null) }
        val options = optionsFixtureRequest()
        val cards = render(onFollowup = {}) { OptionsActionCard(options) }

        compose.waitUntilAtLeastOneExists(hasTestTag("conversation_unavailable_action_card"), 5_000)
        compose.onNodeWithTag("options-action-card").assertDoesNotExist()
        compose.runOnIdle {
            composer.observe = { thread, event -> InputObservation(thread, event, null) }
            cards.onChatChanges(ChatChanges(resync = true))
        }
        await("Choose outreach angle")
        compose.onNodeWithTag("options-action-selector").performClick()
        await("Opens with mutual context")
        compose.runOnIdle {
            composer.observe = { _, _ -> throw ApiFailure.Http(410, null, null, null) }
            cards.onChatChanges(ChatChanges(resync = true))
        }
        await("Action unavailable")
        compose.onNodeWithText("Opens with mutual context").assertDoesNotExist()
        compose.onNodeWithTag("options-action-card").assertDoesNotExist()
        compose.runOnIdle {
            assertNull(cards.activeOverlay)
            assertTrue(composer.writes.isEmpty())
        }
    }

    @Test
    fun optionsFenceWaitsForClosureAndHonorsTheChatFormsSwitch() {
        val json = optionsFixturePayload().replaceFirst("\"v\":1,", "")
        val source = mutableStateOf("Choose a plan\n\n```okou-options\n$json")
        val enabled = mutableStateOf(true)
        render(onFollowup = {}) {
            HistoryMarkdown(
                source = source.value,
                style = MaterialTheme.typography.bodyLarge,
                artifacts = null,
                messageId = "msg-options",
                artifactTurnKey = "",
                actionContext =
                    ConversationActionContext(CHAT_PERSONAL, chatFormsEnabled = enabled.value),
                requireUrlTerminator = true,
                code =
                    ConversationCodeBody(
                        ConversationCodeActions(
                            open = { _, _ -> },
                            returning = null,
                            restored = {},
                            feedback = {},
                        ),
                        "msg-options",
                        0,
                        {},
                    ),
            )
        }
        await("Choose a plan")
        compose.onNodeWithTag("options-action-card").assertDoesNotExist()
        compose.onNodeWithTag("conversation_code_card").assertDoesNotExist()
        compose.runOnIdle { source.value += "\n```" }
        await("Choose outreach angle")
        compose.onNodeWithTag("options-action-card").assertIsDisplayed()
        compose.runOnIdle { enabled.value = false }
        compose.waitUntilAtLeastOneExists(hasTestTag("conversation_code_card"), 5_000)
        compose.onNodeWithTag("options-action-card").assertDoesNotExist()
    }

    @Test
    fun validTableLinkStaysInlineWhileStandaloneInvalidLinkShowsUnavailable() {
        val valid = optionsFixtureLink()
        val invalid = optionsFixtureLink(thread = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        val opened = mutableListOf<ConversationLink>()
        render(onFollowup = {}) {
            HistoryMarkdown(
                source = "| Plan |\n| --- |\n| [Inspect]($valid) |\n\n$invalid",
                style = MaterialTheme.typography.bodyLarge,
                artifacts = null,
                messageId = "msg-options",
                artifactTurnKey = "",
                actionContext = ConversationActionContext(CHAT_PERSONAL),
                links =
                    ConversationLinkActions(
                        open = { link, _ -> opened += link },
                        restoreKey = null,
                        restored = {},
                    ),
            )
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("conversation_unavailable_action_card"), 5_000)
        compose.onNodeWithText("Inspect").performFirstLinkClick()
        compose.runOnIdle { assertEquals(1, opened.size) }
    }

    @Test
    fun narrowWidthAt200PercentFontScaleWrapsControlsWithinBounds() {
        val options = optionsFixtureRequest()
        render(fontScale = 2f, onFollowup = {}) {
            OptionsActionCard(options, modifier = Modifier.width(320.dp))
        }
        compose.waitUntilAtLeastOneExists(
            hasTestTag("options-action-confirm") and isEnabled(),
            5_000,
        )
        val cardBounds = compose.onNodeWithTag("options-action-card").getUnclippedBoundsInRoot()
        val confirmBounds =
            compose
                .onNode(
                    hasTestTag("options-action-confirm") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("options-action-card")),
                )
                .getUnclippedBoundsInRoot()
        val prefillBounds =
            compose
                .onNode(
                    hasTestTag("options-action-prefill") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("options-action-card")),
                )
                .getUnclippedBoundsInRoot()
        assertTrue(confirmBounds.right <= cardBounds.right + 1.dp)
        assertTrue(prefillBounds.right <= cardBounds.right + 1.dp)
        assertFalse(
            confirmBounds.left < prefillBounds.right &&
                prefillBounds.left < confirmBounds.right &&
                confirmBounds.top < prefillBounds.bottom &&
                prefillBounds.top < confirmBounds.bottom,
        )
    }
}

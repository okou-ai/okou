package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.RecordingChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.assertDisplayed
import ai.okou.android.assertMissing
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.bounds
import ai.okou.android.connectors.MemberConfirmationCallback
import ai.okou.android.connectors.MemberConfirmationForm
import ai.okou.android.focus
import ai.okou.android.node
import ai.okou.android.press
import ai.okou.android.resolvePalette
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.textLayoutResult
import ai.okou.android.waitGone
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
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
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

internal abstract class ConversationActionCardTestFixture : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    private val store = ViewModelStore()
    protected val api = RecordingChatComposerService()
    protected val switches = MutableStateFlow(FeatureSwitchSnapshot())
    protected open val memberConfirmations: MemberConfirmationService? = null
    protected val inCard = hasAnyAncestor(hasTestTag("elicitation-action-card"))
    protected val inSheet = hasAnyAncestor(hasTestTag("elicitation-action-sheet"))
    protected val openableCard = hasTestTag("elicitation-action-card") and hasClickAction()
    protected val politeLiveRegion =
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    @After
    fun dispose() {
        compose.runOnUiThread { store.clear() }
    }

    @Composable
    protected fun RenderQaBlocks(blocks: List<HistoryBlock>) {
        UserMessageBlocks(
            blocks = blocks,
            style = MaterialTheme.typography.bodyLarge,
            foreground = MaterialTheme.colorScheme.onSurface,
            mutedForeground = MaterialTheme.colorScheme.onSurfaceVariant,
            quoteBorderColor = MaterialTheme.colorScheme.outlineVariant,
            trigger = null,
        )
    }

    protected fun openSheet() {
        await(openableCard)
        node(openableCard).performClick()
        tag("elicitation-action-sheet").assertIsDisplayed()
    }

    /** Swiping the sheet away or going back leaves the request unanswered. */
    protected fun closeSheet() {
        node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        waitGone(hasTestTag("elicitation-action-sheet"), 5_000)
        await(openableCard and isEnabled())
    }

    protected fun render(
        history: MutableStateFlow<ConversationUiState> = MutableStateFlow(ConversationUiState()),
        fontScale: Float = 1f,
        onFollowup: ((String) -> Unit)? = null,
        content: @Composable () -> Unit,
    ): ConversationActionCards {
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                elicitationActions =
                    ElicitationActionModel(
                        composer = api,
                        history = history,
                        onAccepted = {},
                        onSessionFailure = { throw it },
                        scope = scope,
                        memberConfirmations = memberConfirmations,
                        featureSwitches = switches,
                    ),
                optionsActions =
                    OptionsActionModel(
                        composer = api,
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

    protected fun await(label: String) = await(hasText(label))

    protected fun await(matcher: SemanticsMatcher) {
        compose.waitUntilAtLeastOneExists(matcher, 5_000)
    }

    /** A form's card puts its status and its source on one line. */
    protected fun awaitSubmitted() = await(hasText("Response submitted", substring = true))

    protected fun awaitEnabled(label: String) = await(hasText(label) and isEnabled())

    protected fun awaitIn(label: String, scope: SemanticsMatcher) = await(hasText(label) and scope)

    protected fun awaitTag(testTag: String) = await(hasTestTag(testTag))

    protected fun withHeldSend(block: () -> Unit) {
        val release = CompletableDeferred<Unit>()
        api.send = { release.await() }
        try {
            block()
        } finally {
            release.complete(Unit)
        }
    }

    protected fun resync(cards: ConversationActionCards, before: () -> Unit = {}) {
        compose.runOnIdle {
            before()
            cards.onChatChanges(ChatChanges(resync = true))
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class MemberConfirmationElicitationCardTest : ConversationActionCardTestFixture() {
    private val request = memberConfirmationFixtureRequest()
    private val backend = FakeMemberConfirmationBackend()
    override val memberConfirmations = backend.service()

    private fun withGatedRead(
        form: MemberConfirmationForm<McpElicitationPayload>,
        target: ElicitationActionRequest = request,
        block: () -> Unit,
    ) {
        val gate = CompletableDeferred<Unit>()
        backend.onRead = { _, _ ->
            gate.await()
            form
        }
        render { ElicitationActionCard(target) }
        try {
            block()
        } finally {
            gate.complete(Unit)
        }
    }

    private fun setupFailingReasonSheet(callbackMessage: String) {
        val formPayload =
            memberPayload(
                fields = """"reason":{"type":"string","title":"Reason"}""",
                required = """"reason"""",
            )
        backend.onRead = { _, _ -> pendingMemberForm(formPayload) }
        backend.onAnswer = { _, _, _, _ ->
            MemberConfirmationCallback(callbackMessage, refused = false)
        }
        api.send = { throw ApiFailure.Network(IOException("chat offline")) }
        render { ElicitationActionCard(request) }
        await(openableCard)
    }

    @Test
    fun grantShowsItsScopeWhileWaitingForTheVerifiedFormAndOnlySubmitsOnTap() {
        val grant = memberGrantRequest()
        withGatedRead(memberGrantForm(), grant) {
            await("Allow “Create a label” in Gmail?")
            text("Allow “Create a label” in Gmail?").assertIsDisplayed()
            text("Allow and continue").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(1, backend.reads.size)
                assertEquals(0, backend.reverifyCount)
                assertTrue(backend.answers.isEmpty())
            }
        }
        await("Allow and continue")
        text("Allow and continue").performClick()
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
        withGatedRead(pendingMemberForm()) {
            awaitTag("elicitation-action-loading")
            text("Submit").assertDoesNotExist()
        }
        await("Share file?")
        text("google-drive").assertIsDisplayed()
        val contextBounds =
            text("google-drive · share · user@example.com").assertIsDisplayed().bounds()
        val messageBounds =
            text("Share launch plan with team@example.com?").assertIsDisplayed().bounds()
        assertTrue(contextBounds.bottom <= messageBounds.top)
        text("Submit").assertIsNotEnabled()
        text("Always allow this file").performClick()
        text("Submit").assertIsEnabled().performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertEquals(0, backend.reverifyCount)
            val response = backend.answers.single().response as ElicitationResponse.Accept
            assertEquals(
                JsonPrimitive("ALLOW_RESOURCE_ALWAYS"),
                response.content["approval_choice"],
            )
            assertEquals(1, api.writes.size)
        }
    }

    private fun gmailRead(account: String, includeOwner: Boolean = false) {
        val ownerChoice = if (includeOwner) "\"ALLOW_OWNER_ALWAYS\"," else ""
        val ownerLabel = if (includeOwner) "\"Always allow for this owner\"," else ""
        backend.onRead = { _, _ ->
            pendingMemberForm(
                memberPayload(
                    source = "google-gmail-mcp",
                    toolContext = "google-gmail-mcp · get_thread · primary · $account",
                    message = "Check the latest reply?",
                    fields =
                        """"approval_choice":{"type":"string","title":"Allow Okou to use get_thread?","enum":["DENY_ONCE",${ownerChoice}"ALLOW_TOOL_ALWAYS","ALLOW_ONCE"],"enumNames":["Don't allow",${ownerLabel}"Always allow this tool","Allow once"]}""",
                ),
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
        val address = text("Gmail · $account").textLayoutResult()
        assertTrue(
            "Expected the Gmail account to wrap at ${address.size.width}px",
            address.lineCount > 1,
        )
        assertFalse("Gmail account clipped at ${address.size}", address.hasVisualOverflow)
        text("Check the latest reply?").performScrollTo().assertIsDisplayed()
        text("Always allow access to items owned by this person")
            .performScrollTo()
            .assertIsDisplayed()
        text("Always allow").assertDoesNotExist()
        val permission =
            text("Always allow Okou to read email conversations")
                .performScrollTo()
                .assertIsDisplayed()
                .textLayoutResult()
        assertTrue("Expected the permission label to wrap", permission.lineCount > 1)
        assertFalse("Permission clipped at ${permission.size}", permission.hasVisualOverflow)
        text("Don't allow").performScrollTo().assertIsDisplayed().assertIsEnabled()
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
            text("Read email conversations")
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
                .bounds()
        val account = text("Gmail · inbox@example.org").assertIsDisplayed().bounds()
        val reason = text("Check the latest reply?").assertIsDisplayed().bounds()
        assertEquals(title.left, account.left)
        assertEquals(title.left, reason.left)
        assertTrue(title.bottom <= account.top && account.bottom < reason.top)
        val once = text("Allow once").bounds()
        assertTrue(reason.bottom <= once.top)
        assertMissing(
            text("Always allow this tool"),
            text("Always allow Okou to read email conversations"),
        )
        val always = text("Always allow").assertIsDisplayed().assertIsEnabled().bounds()
        val deny = text("Don't allow")
        assertTrue(once.bottom <= always.top && always.bottom <= deny.bounds().top)
        deny.assertIsEnabled().performClick()
        await("Response submitted")
        compose.runOnIdle {
            val answer = backend.answers.single()
            assertEquals(MemberConfirmationTestToken, answer.token)
            val response = answer.response as ElicitationResponse.Accept
            assertEquals(JsonPrimitive("DENY_ONCE"), response.content["approval_choice"])
            val sent = api.writes.single()
            assertEquals("Refused by the member.", sent.prompt)
            assertEquals(
                questionAnswerDocument("Refused by the member.", "I declined this request."),
                sent.userMessage,
            )
            assertEquals(request.requestId, sent.clientEventId)
        }
    }

    @Test
    fun workspaceSwitchEnablesDirectActionsForTheScopesOfferedByThisForm() {
        render { ElicitationActionCard(request) }
        await("Share file?")
        text("Submit").assertIsNotEnabled()
        switches.value = FeatureSwitchSnapshot(full = setOf("_googleOAuthRemediation"))
        waitGone(hasText("Submit"), 5_000)
        text("Always allow this file").performClick()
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
        node(hasText("Couldn’t load this request.") and inCard, useUnmergedTree = true)
            .assertTextColor(colors.onSurfaceVariant)
        text("Try again").assertDoesNotExist()
        resync(cards) {
            backend.onRead = { _, _ ->
                pendingMemberForm(memberPayload(fields = "", required = ""))
            }
        }
        await("Share file?")
        text("Submit").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun notFoundLoadRendersUnavailableActionCard() {
        backend.onRead = { _, _ -> throw ApiFailure.Http(404, null, null, null) }
        render { ElicitationActionCard(request) }
        await("Action unavailable")
        tag("conversation_unavailable_action_card").assertIsDisplayed()
    }

    @Test
    fun multiFieldSheetShowsToolContextAndRecoversWhenChatSendFails() {
        setupFailingReasonSheet("Saved approval message")
        openSheet()
        node(hasText("google-drive · share · user@example.com", substring = true) and inSheet)
            .assertIsDisplayed()
        node(hasSetTextAction()).performTextInput("Audit")
        node(hasText("Submit") and inSheet).performClick()
        await("Tell Okou I approved")
        tag("elicitation-action-sheet").assertDoesNotExist()
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        node(hasText("Couldn’t send the follow-up.") and inCard, useUnmergedTree = true)
            .assertTextColor(colors.error)
        assertMissing(text("Couldn’t submit your response. Try again."), text("Decline to answer"))
        withHeldSend {
            text("Tell Okou I approved").performClick()
            await("Sending…")
            text("Sending…").assertIsNotEnabled()
            text("Submitting…").assertDoesNotExist()
        }
        await("Response submitted")
        compose.runOnIdle {
            assertEquals(0, backend.reverifyCount)
            assertEquals(1, backend.answers.size)
            assertEquals("Saved approval message", api.writes.last().prompt)
        }
    }

    @Test
    fun alreadyRefusedFormRendersSendSavedRefusalButton() {
        backend.onRead = { _, _ -> answeredMemberForm("Saved refusal", refused = true) }
        render { ElicitationActionCard(request) }
        await("Tell Okou I declined")
        assertMissing(text("Allow once"), text("Decline to answer"))
        text("Tell Okou I declined").performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertTrue(backend.answers.isEmpty())
            assertEquals("Saved refusal", api.writes.single().prompt)
        }
    }

    @Test
    fun grantMenuStaysOpenAcrossLoadingAndSelectionSurvivesCancelledVerification() {
        backend.onReverify = { throw CancellationException("cancelled") }
        val grant = memberGrantRequest()
        withGatedRead(memberGrantForm(), grant) {
            text("1 hour").performClick()
            text("24 hours").assertIsDisplayed()
        }
        await("Allow and continue")
        text("24 hours").performClick()
        text("Allow and continue").performClick()
        awaitEnabled("Allow and continue")
        text("24 hours").assertIsDisplayed()
        text("Couldn’t submit your response. Try again.").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, backend.reverifyCount)
            assertTrue(backend.answers.isEmpty())
        }
        backend.onReverify = {}
        text("Allow and continue").performClick()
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
        backend.onRead = { _, _ -> pendingMemberForm(payload) }
        backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Network(IOException("response lost")) }
        render { ElicitationActionCard(request) }
        await("Submit")
        text("Submit").performClick()
        await("Couldn’t submit your response. Try again.")
        backend.onRead = { _, _ -> answeredMemberForm("Recovered approval", false, payload) }
        text("Submit").performClick()
        await("Tell Okou I approved")
        compose.runOnIdle { assertTrue(api.writes.isEmpty()) }
    }

    @Test
    fun passiveTranscriptReceiptShortCircuitsUnloadedCardWithZeroReads() {
        val history = MutableStateFlow(historyWithInput(request.threadId, request.requestId))
        render(history = history) { ElicitationActionCard(request) }
        await("Response submitted")
        compose.runOnIdle {
            assertTrue(backend.reads.isEmpty())
            assertTrue(backend.answers.isEmpty())
            assertTrue(api.writes.isEmpty())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp")
    fun narrowViewportAt200PercentFontScaleKeepsButtonsWithinBounds() {
        backend.onRead = { _, _ ->
            answeredMemberForm("Saved approval", false, memberPayload(fields = "", required = ""))
        }
        render(fontScale = 2f) { ElicitationActionCard(request) }
        val rootWidth = compose.onRoot().bounds().right
        await("Tell Okou I approved")
        val notifyBounds = text("Tell Okou I approved").assertIsDisplayed().bounds()
        assertTrue(notifyBounds.right <= rootWidth)
    }

    @Test
    fun keyboardSheetTransitionToSavedDecisionMovesFocusToNotifyButton() =
        compose.withKeyboardInput {
            setupFailingReasonSheet("Saved approval")
            node(openableCard).focus().assertIsFocused().press(Key.Enter)
            tag("elicitation-action-sheet").assertIsDisplayed()
            node(hasSetTextAction()).performTextInput("Audit")
            node(hasText("Submit") and inSheet).performClick()
            await("Tell Okou I approved")
            tag("elicitation-action-sheet").assertDoesNotExist()
            text("Tell Okou I approved").assertIsFocused()
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class ConversationOptionsCardTest : ConversationActionCardTestFixture() {
    private fun awaitConfirmEnabled() = await(hasTestTag("options-action-confirm") and isEnabled())

    private fun subText(value: String) = text(value, substring = true)

    private fun renderOptions(
        request: OptionsActionRequest = optionsFixtureRequest(),
        onFollowup: ((String) -> Unit)? = {},
    ) = render(onFollowup = onFollowup) { OptionsActionCard(request) }

    private fun renderOptionsMarkdown(
        source: () -> String,
        chatFormsEnabled: () -> Boolean = { true },
        requireUrlTerminator: Boolean = false,
        links: ConversationLinkActions? = null,
        withCode: Boolean = false,
    ) {
        render(onFollowup = {}) {
            HistoryMarkdown(
                source = source(),
                style = MaterialTheme.typography.bodyLarge,
                artifacts = null,
                messageId = "msg-options",
                artifactTurnKey = "",
                actionContext =
                    ConversationActionContext(CHAT_PERSONAL, chatFormsEnabled = chatFormsEnabled()),
                requireUrlTerminator = requireUrlTerminator,
                links = links,
                code =
                    if (withCode) {
                        ConversationCodeBody(
                            ConversationCodeActions({ _, _ -> }, null, {}, {}),
                            "msg-options",
                            0,
                            {},
                        )
                    } else {
                        null
                    },
            )
        }
    }

    @Test
    fun switcherSheetDisplaysDescriptionsSwitchesPreviewAndPrefillsComposer() {
        val prefilled = mutableListOf<String>()
        renderOptions(onFollowup = { prefilled += it })
        awaitConfirmEnabled()
        assertDisplayed(
            text("Choose outreach angle"),
            text("Variables can be refined after confirming."),
            subText("name"),
            subText("{{kept_in_code}}"),
        )
        subText("{{name}}").assertDoesNotExist()
        tag("options-action-selector").performClick()
        await("Opens with mutual context")
        text("Short value proposition for busy leads").assertIsDisplayed()
        text("Warm intro").performClick()
        await(hasText("first_name", substring = true))
        subText("topic").assertIsDisplayed()
        tag("options-action-prefill").performClick()
        compose.runOnIdle {
            assertEquals(listOf("Tweak Warm intro to sound more casual"), prefilled)
            assertTrue(api.writes.isEmpty())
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
        renderOptions(optionsFixtureRequest(payload), onFollowup = null)
        awaitConfirmEnabled()
        assertMissing(
            tag("options-action-selector"),
            tag("options-action-prefill"),
            tag("options-action-note"),
            subText("{{recipient}}"),
            subText("{{company}}"),
        )
        assertDisplayed(
            subText("<b>Literal</b>"),
            subText("recipient"),
            subText("{{   }}"),
            subText("{{in_code}}"),
            subText("<div>Block "),
            subText("company"),
        )
    }

    @Test
    fun confirmSubmitsAndLocksCardWithConfirmedOptionLabel() {
        val options = optionsFixtureRequest()
        renderOptions(options)
        awaitConfirmEnabled()
        tag("options-action-selector").performClick()
        await("Warm intro")
        text("Warm intro").performClick()
        tag("options-action-confirm").performClick()
        awaitTag("options-action-confirmed")
        tag("options-action-confirmed").assert(hasText("Warm intro")).assert(politeLiveRegion)
        assertMissing(tag("options-action-confirm"), tag("options-action-prefill"))
        tag("options-action-selector").assertIsNotEnabled()
        compose.runOnIdle {
            val sent = api.writes.single()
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
        api.send = { if (shouldFail) throw ApiFailure.Network(IOException("offline")) }
        renderOptions()
        awaitConfirmEnabled()
        tag("options-action-confirm").performClick()
        await("Couldn’t submit your selection. Try again.")
        text("Couldn’t submit your selection. Try again.").assert(politeLiveRegion)
        tag("options-action-confirm").assertIsEnabled()
        shouldFail = false
        tag("options-action-confirm").performClick()
        awaitTag("options-action-confirmed")
        tag("options-action-confirmed").assert(hasText("Direct pitch"))
    }

    @Test
    fun readFailureShowsNoteWhileKeepingControlsUsable() {
        api.observe = { _, _ -> throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0) }
        renderOptions()
        await("Couldn’t check this request. You can still submit.")
        text("Couldn’t check this request. You can still submit.").assert(politeLiveRegion)
        tag("options-action-confirm").assertIsEnabled()
        tag("options-action-prefill").assertIsEnabled()
    }

    @Test
    fun unavailableOptionsRecoverAndDismissThePickerOnRenewedAccessLoss() {
        api.observe = { _, _ -> throw ApiFailure.Http(404, null, "Not found", null) }
        val cards = renderOptions()
        awaitTag("conversation_unavailable_action_card")
        tag("options-action-card").assertDoesNotExist()
        resync(cards) { api.observe = { thread, event -> InputObservation(thread, event, null) } }
        await("Choose outreach angle")
        tag("options-action-selector").performClick()
        await("Opens with mutual context")
        resync(cards) { api.observe = { _, _ -> throw ApiFailure.Http(410, null, null, null) } }
        await("Action unavailable")
        assertMissing(text("Opens with mutual context"), tag("options-action-card"))
        compose.runOnIdle {
            assertNull(cards.activeOverlay)
            assertTrue(api.writes.isEmpty())
        }
    }

    @Test
    fun optionsFenceWaitsForClosureAndHonorsTheChatFormsSwitch() {
        val json = optionsFixturePayload().replaceFirst("\"v\":1,", "")
        val source = mutableStateOf("Choose a plan\n\n```okou-options\n$json")
        val enabled = mutableStateOf(true)
        renderOptionsMarkdown(
            source = { source.value },
            chatFormsEnabled = { enabled.value },
            requireUrlTerminator = true,
            withCode = true,
        )
        await("Choose a plan")
        assertMissing(tag("options-action-card"), tag("conversation_code_card"))
        compose.runOnIdle { source.value += "\n```" }
        await("Choose outreach angle")
        tag("options-action-card").assertIsDisplayed()
        compose.runOnIdle { enabled.value = false }
        awaitTag("conversation_code_card")
        tag("options-action-card").assertDoesNotExist()
    }

    @Test
    fun validTableLinkStaysInlineWhileStandaloneInvalidLinkShowsUnavailable() {
        val valid = optionsFixtureLink()
        val invalid = optionsFixtureLink(thread = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        val opened = mutableListOf<ConversationLink>()
        renderOptionsMarkdown(
            source = { "| Plan |\n| --- |\n| [Inspect]($valid) |\n\n$invalid" },
            links = ConversationLinkActions({ link, _ -> opened += link }, null, {}),
        )
        awaitTag("conversation_unavailable_action_card")
        text("Inspect").performFirstLinkClick()
        compose.runOnIdle { assertEquals(1, opened.size) }
    }

    @Test
    fun narrowWidthAt200PercentFontScaleWrapsControlsWithinBounds() {
        render(fontScale = 2f, onFollowup = {}) {
            OptionsActionCard(optionsFixtureRequest(), modifier = Modifier.width(320.dp))
        }
        awaitConfirmEnabled()
        val cardBounds = tag("options-action-card").bounds()
        fun buttonBounds(testTag: String) =
            node(
                    hasTestTag(testTag) and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("options-action-card")),
                )
                .bounds()
        val confirmBounds = buttonBounds("options-action-confirm")
        val prefillBounds = buttonBounds("options-action-prefill")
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

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.connectors.*
import ai.okou.android.politeLiveRegion
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonPrimitive
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal abstract class ConversationActionCardTestFixture : ActivityComposeFixture() {
    private val store = ViewModelStore()
    protected val api = RecordingChatComposerService()
    protected val switches = MutableStateFlow(FeatureSwitchSnapshot())
    protected open val memberConfirmations: MemberConfirmationService? = null
    protected val inCard = inTag("elicitation-action-card")
    protected val inSheet = inTag("elicitation-action-sheet")
    protected val openableCard = hasTestTag("elicitation-action-card") and hasClickAction()

    @After fun dispose(): Unit = compose.runOnUiThread { store.clear() }

    @Composable
    protected fun RenderQaBlocks(blocks: List<HistoryBlock>) =
        UserMessageBlocks(
            blocks = blocks,
            style = MaterialTheme.typography.bodyLarge,
            foreground = MaterialTheme.colorScheme.onSurface,
            mutedForeground = MaterialTheme.colorScheme.onSurfaceVariant,
            quoteBorderColor = MaterialTheme.colorScheme.outlineVariant,
            trigger = null,
        )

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
        inputModeManager: InputModeManager? = null,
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
                        memberConfirmations = memberConfirmations?.elicitationClient,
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
                LocalInputModeManager provides (inputModeManager ?: LocalInputModeManager.current),
                *conversationActionCardLocals(cards),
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

    protected fun awaitCardText(label: String): SemanticsNodeInteraction {
        await(label)
        return text(label)
    }

    protected fun await(label: String) = await(hasText(label))

    protected fun await(matcher: SemanticsMatcher) =
        compose.waitUntilAtLeastOneExists(matcher, 5_000)

    /** A form's card puts its status and its source on one line. */
    protected fun awaitSubmitted() = await(hasText("Response submitted", substring = true))

    protected fun awaitEnabled(label: String) = await(hasText(label) and isEnabled())

    protected fun awaitIn(label: String, scope: SemanticsMatcher) = await(hasText(label) and scope)

    protected fun awaitTag(testTag: String) = await(hasTestTag(testTag))

    protected fun withHeldSend(block: () -> Unit) {
        val release = CompletableDeferred<Unit>()
        api.send = { release.await() }
        completeOnExit(release) { block() }
    }

    protected fun resync(cards: ConversationActionCards, before: () -> Unit = {}): Unit = onIdle {
        before()
        cards.onChatChanges(ChatChanges(resync = true))
    }
}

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
        completeOnExit(gate) { block() }
    }

    private fun setupFailingReasonSheet(callbackMessage: String) {
        val fields = """"reason":{"type":"string","title":"Reason"}"""
        val formPayload = memberPayload(fields = fields, required = """"reason"""")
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
            assertDisplayedWithout("Allow “Create a label” in Gmail?", "Allow and continue")
            onIdle {
                assertEquals(1, backend.reads.size)
                assertEquals(0, backend.reverifyCount)
                assertTrue(backend.answers.isEmpty())
            }
        }
        awaitCardText("Allow and continue").performClick()
        await("Response submitted")
        onIdle {
            assertEquals(1, backend.reverifyCount)
            val response = backend.answers.single().response as ElicitationResponse.Accept
            assertEquals(grant.payload.grant?.toMemberToolGrant(), backend.answers.single().grant)
            assertEquals(JsonPrimitive("1h"), response.content["duration"])
        }
    }

    @Test
    fun activationLoadsProviderContextAndSubmitsTheChoiceWithoutReverification() {
        withGatedRead(pendingMemberForm()) {
            awaitTag("elicitation-action-loading")
            assertMissing("Submit")
        }
        await("Share file?")
        assertDisplayed("google-drive")
        val contextBounds = text("google-drive · share · user@example.com").displayedBounds()
        val messageBounds = text("Share launch plan with team@example.com?").displayedBounds()
        assertTrue(contextBounds.bottom <= messageBounds.top)
        text("Submit").assertIsNotEnabled()
        text("Always allow this file").performClick()
        text("Submit").assertEnabledAndClick()
        await("Response submitted")
        onIdle {
            assertEquals(0, backend.reverifyCount)
            val response = backend.answers.single().response as ElicitationResponse.Accept
            val expected = JsonPrimitive("ALLOW_RESOURCE_ALWAYS")
            assertEquals(expected, response.content["approval_choice"])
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
        await("Allow Okou to read this thread?")
        val address = text("Gmail · $account").textLayoutResult()
        val diagnostic = "Expected the Gmail account to wrap at ${address.size.width}px"
        assertTrue(diagnostic, address.lineCount > 1)
        assertFalse("Gmail account clipped at ${address.size}", address.hasVisualOverflow)
        text("Check the latest reply?").scrollAndAssertDisplayed()
        text("Decline").scrollAndAssertDisplayed().assertIsEnabled()
        text("Allow once").scrollAndAssertDisplayed().assertIsEnabled()
        text("Always").scrollAndClick()
        awaitCardText("Always allow access to items owned by this person")
            .scrollAndAssertDisplayed()
        val permission =
            text("Always allow Okou to read email conversations")
                .scrollAndAssertDisplayed()
                .textLayoutResult()
        assertTrue("Expected the permission label to wrap", permission.lineCount > 1)
        assertFalse("Permission clipped at ${permission.size}", permission.hasVisualOverflow)
    }

    @Test
    fun gmailReadShowsAccountAndSubmitsDenialAsTheSelectedProviderValue() {
        gmailRead("inbox@example.org")
        backend.onAnswer = { _, _, _, _ ->
            MemberConfirmationCallback("Refused by the member.", refused = true)
        }
        render { ElicitationActionCard(request) }
        val title =
            awaitCardText("Allow Okou to read this thread?")
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
                .bounds()
        val account = text("Gmail · inbox@example.org").displayedBounds()
        val reason = text("Check the latest reply?").displayedBounds()
        assertEquals(title.left, account.left)
        assertTrue(title.bottom <= account.top && account.bottom < reason.top)
        val once = text("Allow once").bounds()
        assertTrue(reason.bottom <= once.top)
        assertMissing("Always allow this tool", "Always allow Okou to read email conversations")
        val always = text("Always").assertDisplayedAndEnabled().bounds()
        val deny = text("Decline")
        assertTrue(deny.bounds().right <= always.left && always.right <= once.left)
        deny.assertEnabledAndClick()
        await("Response submitted")
        onIdle {
            val answer = backend.answers.single()
            assertEquals(MemberConfirmationTestToken, answer.token)
            val response = answer.response as ElicitationResponse.Accept
            assertEquals(JsonPrimitive("DENY_ONCE"), response.content["approval_choice"])
            val sent = api.writes.single()
            assertEquals("Refused by the member.", sent.prompt)
            val expected =
                questionAnswerDocument("Refused by the member.", "I declined this request.")
            assertEquals(expected, sent.userMessage)
            assertEquals(request.requestId, sent.clientEventId)
        }
    }

    @Test
    fun gmailThreadOffersTheOriginalSingleEmailScopeWithoutGrantingOnMenuOpen() {
        backend.onRead = { _, _ ->
            pendingMemberForm(
                memberPayload(
                    source = "google-gmail-mcp",
                    toolContext = "google-gmail-mcp · get_thread · primary · reader@example.org",
                    message =
                        """This agent wants to read **\"Re: Budget\"** from an external user. Do you want to allow this?""",
                    fields =
                        """"approval_choice":{"type":"string","title":"Allow okou-cli to use get_thread for this email?","enum":["ALLOW_RESOURCE_ALWAYS","DENY_ONCE","ALLOW_ONCE","ALLOW_TOOL_ALWAYS"],"enumNames":["Always allow for this email","Don't allow","Allow once","Always allow this tool"]}""",
                ),
            )
        }
        render { ElicitationActionCard(request) }
        await("Allow Okou to read this thread?")
        text("External sender · Re: Budget").assertIsDisplayed()
        assertMissing(
            "Always allow for this email",
            "Allow okou-cli to use get_thread for this email?",
        )
        text("Always").performClick()
        await("Always allow Okou to read email conversations")
        onIdle { assertTrue(backend.answers.isEmpty()) }
        text("Always allow for this email").performClick()
        awaitSubmitted()
        onIdle {
            val answer = backend.answers.single().response as ElicitationResponse.Accept
            assertEquals(JsonPrimitive("ALLOW_RESOURCE_ALWAYS"), answer.content["approval_choice"])
        }
    }

    @Test
    fun gmailSearchDisclosesAllExternalSubjectsBeforeAnExplicitOneTimeDecision() {
        backend.onRead = { _, _ ->
            pendingMemberForm(
                memberPayload(
                    source = "google-gmail-mcp",
                    toolContext =
                        "google-gmail-mcp · search_threads · primary · reader@example.org",
                    message =
                        """To answer your request, this agent needs permission to read **3 external items**: **\"Re: Budget, Q1\"**, **\"[Plan](example.org)\"**, **\"会議\"**. Do you want to allow this?""",
                    fields =
                        """"approval_choice":{"type":"string","title":"Allow okou-cli to use search_threads?","enum":["DENY_ONCE","ALLOW_ONCE"],"enumNames":["Don't allow","Allow once"]}""",
                ),
            )
        }
        render { ElicitationActionCard(request) }
        await("Allow Okou to search your email?")
        assertMissing("Re: Budget, Q1", "Always")
        text("External results (3)").performClick()
        text("Re: Budget, Q1").assertIsDisplayed()
        text("[Plan](example.org)").assertIsDisplayed()
        text("会議").assertIsDisplayed()
        text("External results (3)").performClick()
        assertMissing("Re: Budget, Q1", "会議")
        onIdle { assertTrue(backend.answers.isEmpty()) }
        text("Allow once").performClick()
        awaitSubmitted()
        onIdle {
            val answer = backend.answers.single().response as ElicitationResponse.Accept
            assertEquals(JsonPrimitive("ALLOW_ONCE"), answer.content["approval_choice"])
        }
    }

    @Test
    fun workspaceSwitchEnablesDirectActionsForTheScopesOfferedByThisForm() {
        render { ElicitationActionCard(request) }
        await("Share file?")
        text("Submit").assertIsNotEnabled()
        switches.value = FeatureSwitchSnapshot(full = setOf("_googleOAuthRemediation"))
        waitGone(hasText("Submit"), 5_000)
        text("Always").performClick()
        awaitCardText("Always allow this file").performClick()
        await("Response submitted")
        onIdle {
            val answer = backend.answers.single().response as ElicitationResponse.Accept
            assertEquals(JsonPrimitive("ALLOW_RESOURCE_ALWAYS"), answer.content["approval_choice"])
        }
    }

    @Test
    fun loadFailureUsesSupportingColorAndRecoversOnResyncWithoutManualRetry() {
        backend.onRead = { _, _ -> throw httpError(503, retryAfter = 0L) }
        val cards = render { ElicitationActionCard(request) }
        await("Couldn’t load this request.")
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        unmergedNode(hasText("Couldn’t load this request.") and inCard)
            .assertTextColor(colors.onSurfaceVariant)
        assertMissing("Try again")
        resync(cards) {
            backend.onRead = { _, _ ->
                pendingMemberForm(memberPayload(fields = "", required = ""))
            }
        }
        await("Share file?")
        text("Submit").assertDisplayedAndEnabled()
    }

    @Test
    fun notFoundLoadRendersUnavailableActionCard() {
        backend.onRead = { _, _ -> throw httpError(404) }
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
        unmergedNode(hasText("Couldn’t send the follow-up.") and inCard)
            .assertTextColor(colors.error)
        assertMissing("Couldn’t submit your response. Try again.", "Decline to answer")
        withHeldSend {
            text("Tell Okou I approved").performClick()
            awaitCardText("Sending…").assertIsNotEnabled()
            assertMissing("Submitting…")
        }
        await("Response submitted")
        onIdle {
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
        assertMissing("Allow once", "Decline to answer")
        text("Tell Okou I declined").performClick()
        await("Response submitted")
        onIdle {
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
            assertDisplayed("24 hours")
        }
        await("Allow and continue")
        clickThrough("24 hours", "Allow and continue")
        awaitEnabled("Allow and continue")
        assertDisplayedWithout("24 hours", "Couldn’t submit your response. Try again.")
        onIdle {
            assertEquals(1, backend.reverifyCount)
            assertTrue(backend.answers.isEmpty())
        }
        backend.onReverify = {}
        text("Allow and continue").performClick()
        await("Response submitted")
        onIdle {
            assertEquals(2, backend.reverifyCount)
            val answer = backend.answers.single()
            assertEquals(grant.payload.grant?.toMemberToolGrant(), answer.grant)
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
        awaitCardText("Submit").performClick()
        await("Couldn’t submit your response. Try again.")
        backend.onRead = { _, _ -> answeredMemberForm("Recovered approval", false, payload) }
        text("Submit").performClick()
        await("Tell Okou I approved")
        onIdle { assertTrue(api.writes.isEmpty()) }
    }

    @Test
    fun passiveTranscriptReceiptShortCircuitsUnloadedCardWithZeroReads() {
        val history = MutableStateFlow(historyWithInput(request.threadId, request.requestId))
        render(history = history) { ElicitationActionCard(request) }
        await("Response submitted")
        onIdle {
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
        assertTrue(awaitCardText("Tell Okou I approved").displayedBounds().right <= rootWidth)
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

    @Test
    fun foregroundReturnRechecksPendingFormPreservesDraftAndDismissesOpenSheetOn410() {
        val formPayload =
            memberPayload(
                fields = """"reason":{"type":"string","title":"Reason"}""",
                required = """"reason"""",
            )
        backend.onRead = { _, _ -> pendingMemberForm(formPayload) }
        val cards = render { ElicitationActionCard(request) }
        openSheet()
        node(hasSetTextAction()).performTextInput("Audit")

        compose.reenterForeground()
        compose.waitUntil(timeoutMillis = 5_000) { backend.reads.size == 2 }
        tag("elicitation-action-sheet").assertIsDisplayed()
        node(hasSetTextAction()).assert(hasText("Audit"))

        backend.onRead = { _, _ -> throw httpError(410) }
        compose.reenterForeground()
        await("Action unavailable")
        assertMissing(tag("elicitation-action-sheet"), tag("elicitation-action-card"))
        tag("conversation_unavailable_action_card").assertIsDisplayed()
        onIdle {
            assertEquals(3, backend.reads.size)
            assertNull(cards.activeOverlay)
            assertTrue(backend.answers.isEmpty())
            assertTrue(api.writes.isEmpty())
        }
    }

    @Test
    fun resyncOnPendingMemberCardAdoptsSavedDecisionFromAnotherClient() {
        backend.onRead = { _, _ -> pendingMemberForm(memberPayload(fields = "", required = "")) }
        val cards = render { ElicitationActionCard(request) }
        await("Submit")

        resync(cards) {
            backend.onRead = { _, _ ->
                answeredMemberForm(
                    "Approved on web",
                    refused = false,
                    memberPayload(fields = "", required = ""),
                )
            }
        }
        await("Tell Okou I approved")
        assertMissing("Submit", "Decline")
        onIdle {
            assertEquals(2, backend.reads.size)
            assertTrue(backend.answers.isEmpty())
            assertTrue(api.writes.isEmpty())
        }
    }
}

internal class ConversationOptionsCardTest : ConversationActionCardTestFixture() {
    private fun awaitConfirmEnabled() = await(hasTestTag("options-action-confirm") and isEnabled())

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
                        val conversationCodeActions =
                            ConversationCodeActions({ _, _ -> }, null, {}, {})
                        ConversationCodeBody(conversationCodeActions, "msg-options", 0, {})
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
            partialText("name"),
            partialText("{{kept_in_code}}"),
        )
        partialText("{{name}}").assertDoesNotExist()
        tag("options-action-selector").performClick()
        await("Opens with mutual context")
        assertDisplayed("Short value proposition for busy leads")
        text("Warm intro").performClick()
        await(hasText("first_name", substring = true))
        partialText("topic").assertIsDisplayed()
        tag("options-action-prefill").performClick()
        onIdle {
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
            partialText("{{recipient}}"),
            partialText("{{company}}"),
        )
        assertDisplayed(
            partialText("<b>Literal</b>"),
            partialText("recipient"),
            partialText("{{   }}"),
            partialText("{{in_code}}"),
            partialText("<div>Block "),
            partialText("company"),
        )
    }

    @Test
    fun confirmSubmitsAndLocksCardWithConfirmedOptionLabel() {
        val options = optionsFixtureRequest()
        renderOptions(options)
        awaitConfirmEnabled()
        tag("options-action-selector").performClick()
        awaitCardText("Warm intro").performClick()
        tag("options-action-confirm").performClick()
        awaitTag("options-action-confirmed")
        tag("options-action-confirmed").assert(hasText("Warm intro")).assert(politeLiveRegion)
        assertMissing(tag("options-action-confirm"), tag("options-action-prefill"))
        tag("options-action-selector").assertIsNotEnabled()
        onIdle {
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
        awaitCardText("Couldn’t submit your selection. Try again.").assert(politeLiveRegion)
        tag("options-action-confirm").assertIsEnabled()
        shouldFail = false
        tag("options-action-confirm").performClick()
        awaitTag("options-action-confirmed")
        tag("options-action-confirmed").assert(hasText("Direct pitch"))
    }

    @Test
    fun readFailureShowsNoteWhileKeepingControlsUsable() {
        api.observe = { _, _ -> throw httpError(503, retryAfter = 0) }
        renderOptions()

        awaitCardText("Couldn’t check this request. You can still submit.").assert(politeLiveRegion)
        tag("options-action-confirm").assertIsEnabled()
        tag("options-action-prefill").assertIsEnabled()
    }

    @Test
    fun deferredReadFailureHoldsNoticeDuringFollowUpAndAnnouncesAfterFinalExhaustion() {
        val firstFinalGate = SuspendGate()
        val recoveryFollowUpGate = SuspendGate()
        val secondFinalGate = SuspendGate()
        val failingFollowUpGate = SuspendGate()
        var reads = 0
        api.observe = { thread, event ->
            when (++reads) {
                1,
                2 -> throw httpError(503, retryAfter = 0)
                3 -> {
                    firstFinalGate.hold()
                    throw httpError(503, retryAfter = 0)
                }
                4 -> {
                    recoveryFollowUpGate.hold()
                    InputObservation(thread, event, disposition = null)
                }
                5,
                6 -> throw httpError(503, retryAfter = 0)
                7 -> {
                    secondFinalGate.hold()
                    throw httpError(503, retryAfter = 0)
                }
                8 -> {
                    failingFollowUpGate.hold()
                    throw httpError(503, retryAfter = 0)
                }
                else -> throw httpError(503, retryAfter = 0)
            }
        }
        val notice = "Couldn’t check this request. You can still submit."
        val cards = renderOptions()
        completeOnExit(
            firstFinalGate.release,
            recoveryFollowUpGate.release,
            secondFinalGate.release,
            failingFollowUpGate.release,
        ) {
            compose.waitUntil(5_000) { firstFinalGate.started.isCompleted }
            resync(cards)
            onIdle { firstFinalGate.release.complete(Unit) }
            compose.waitUntil(5_000) { recoveryFollowUpGate.started.isCompleted }
            assertMissing(notice)
            tag("options-action-confirm").assertDoesNotExist()

            onIdle { recoveryFollowUpGate.release.complete(Unit) }
            awaitConfirmEnabled()
            assertMissing(notice)

            tag("options-action-selector").performClick()
            awaitCardText("Warm intro").performClick()
            resync(cards)
            compose.waitUntil(5_000) { secondFinalGate.started.isCompleted }
            resync(cards)
            onIdle { secondFinalGate.release.complete(Unit) }
            compose.waitUntil(5_000) { failingFollowUpGate.started.isCompleted }
            assertMissing(notice)

            onIdle { failingFollowUpGate.release.complete(Unit) }
            awaitCardText(notice).assert(politeLiveRegion)
            tag("options-action-confirm").assertIsEnabled().performClick()
            awaitTag("options-action-confirmed")
            tag("options-action-confirmed").assert(hasText("Warm intro"))
        }
    }

    @Test
    fun unavailableOptionsRecoverAndDismissThePickerOnRenewedAccessLoss() {
        api.observe = { _, _ -> throw httpError(404, message = "Not found") }
        val cards = renderOptions()
        awaitTag("conversation_unavailable_action_card")
        tag("options-action-card").assertDoesNotExist()
        resync(cards) { api.observe = { thread, event -> InputObservation(thread, event, null) } }
        await("Choose outreach angle")
        tag("options-action-selector").performClick()
        await("Opens with mutual context")
        resync(cards) { api.observe = { _, _ -> throw httpError(410) } }
        await("Action unavailable")
        assertMissing(text("Opens with mutual context"), tag("options-action-card"))
        onIdle {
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
        onIdle { source.value += "\n```" }
        await("Choose outreach angle")
        tag("options-action-card").assertIsDisplayed()
        onIdle { enabled.value = false }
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
            links = testLinkActions { link, _ -> opened += link },
        )
        awaitTag("conversation_unavailable_action_card")
        text("Inspect").performFirstLinkClick()
        onIdle { assertEquals(1, opened.size) }
    }

    @Test
    fun narrowWidthAt200PercentFontScaleWrapsControlsWithinBounds() {
        render(fontScale = 2f, onFollowup = {}) {
            OptionsActionCard(optionsFixtureRequest(), modifier = Modifier.width(320.dp))
        }
        awaitConfirmEnabled()
        val cardBounds = tag("options-action-card").bounds()
        fun buttonBounds(testTag: String) =
            node(hasTestTag(testTag) and hasClickAction() and inTag("options-action-card")).bounds()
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

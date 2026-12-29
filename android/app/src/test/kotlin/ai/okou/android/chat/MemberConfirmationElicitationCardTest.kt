package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.connectors.*
import ai.okou.android.politeLiveRegion
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonPrimitive
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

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
        text("Submit").assertIsEnabled().clickAndExpect { await("Response submitted") }
        onIdle {
            assertEquals(0, backend.reverifyCount)
            val response = backend.answers.single().response as ElicitationResponse.Accept
            val expected = JsonPrimitive("ALLOW_RESOURCE_ALWAYS")
            assertEquals(expected, response.content["approval_choice"])
            assertEquals(1, api.writes.size)
        }
    }

    private fun gmailForm(tool: String, account: String, message: String, fields: String) {
        switches.value = FeatureSwitchSnapshot(full = setOf("_googleOAuthRemediation"))
        backend.onRead = { _, _ ->
            pendingMemberForm(
                memberPayload(
                    source = "google-gmail-mcp",
                    toolContext = "google-gmail-mcp · $tool · primary · $account",
                    message = message,
                    fields = fields,
                ),
            )
        }
    }

    private fun gmailRead(account: String, includeOwner: Boolean = false) {
        val ownerChoice = if (includeOwner) "\"ALLOW_OWNER_ALWAYS\"," else ""
        val ownerLabel = if (includeOwner) "\"Always allow for this owner\"," else ""
        gmailForm(
            "get_thread",
            account,
            message = "Check the latest reply?",
            fields =
                """"approval_choice":{"type":"string","title":"Allow Okou to use get_thread?","enum":["DENY_ONCE",${ownerChoice}"ALLOW_TOOL_ALWAYS","ALLOW_ONCE"],"enumNames":["Don't allow",${ownerLabel}"Always allow this tool","Allow once"]}""",
        )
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
        deny.assertIsEnabled().clickAndExpect { await("Response submitted") }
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
    fun alreadyRefusedFormRendersSendSavedRefusalButton() {
        backend.onRead = { _, _ -> answeredMemberForm("Saved refusal", refused = true) }
        render { ElicitationActionCard(request) }
        await("Tell Okou I declined")
        assertMissing("Allow once", "Decline to answer")
        text("Tell Okou I declined").clickAndExpect { await("Response submitted") }
        onIdle {
            assertTrue(backend.answers.isEmpty())
            assertEquals("Saved refusal", api.writes.single().prompt)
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
        text("Submit").clickAndExpect { await("Tell Okou I approved") }
        onIdle { assertTrue(api.writes.isEmpty()) }
    }

    @Test
    fun passiveTranscriptReceiptShortCircuitsUnloadedCardWithZeroReads() {
        val history = MutableStateFlow(historyWithInput(request.threadId, request.requestId))
        render(history = history) { ElicitationActionCard(request) }
        await("Response submitted")
        onIdle {
            assertAllTrue(backend.reads.isEmpty(), backend.answers.isEmpty(), api.writes.isEmpty())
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
}

internal class WorkspaceApprovalCardTest : ConversationActionCardTestFixture() {
    private val request = memberConfirmationFixtureRequest()
    private val backend = FakeMemberConfirmationBackend()
    override val memberConfirmations = backend.service()

    @Test
    fun driveMcpSharesOnlyAfterTheSelectedProviderDecision() {
        val payload =
            memberPayload(
                source = "google-workspace-drive-mcp",
                toolContext = "google-workspace-drive-mcp · share_file · drive · user@example.com",
            )
        backend.onRead = { _, _ -> pendingMemberForm(payload) }
        switches.value = FeatureSwitchSnapshot(full = setOf("_googleDriveOAuthRemediation"))
        render { ElicitationActionCard(request) }
        awaitCardText("Allow once").clickAndExpect { await("Response submitted") }
        onIdle {
            val answer = backend.answers.single().response as ElicitationResponse.Accept
            assertEquals(JsonPrimitive("ALLOW_ONCE"), answer.content["approval_choice"])
        }
    }

    @Test
    fun workspaceSwitchEnablesDirectActionsForTheScopesOfferedByThisForm() {
        switches.value = FeatureSwitchSnapshot(full = setOf("_googleOAuthRemediation"))
        render { ElicitationActionCard(request) }
        await("Share file?")
        text("Submit").assertIsNotEnabled()
        switches.value = FeatureSwitchSnapshot(full = setOf("_googleDriveOAuthRemediation"))
        waitGone(hasText("Submit"), 5_000)
        text("Always").performClick()
        awaitCardText("Always allow this file").clickAndExpect { await("Response submitted") }
        onIdle {
            val answer = backend.answers.single().response as ElicitationResponse.Accept
            assertEquals(JsonPrimitive("ALLOW_RESOURCE_ALWAYS"), answer.content["approval_choice"])
        }
    }
}

internal class ConversationOptionsCardTest : ConversationActionCardTestFixture() {
    private fun awaitConfirmEnabled() = await(hasTestTag("options-action-confirm") and isEnabled())

    private fun renderOptions(
        request: OptionsActionRequest = optionsFixtureRequest(),
        onFollowup: ((String) -> Unit)? = {},
    ) = render(onFollowup = onFollowup) { OptionsActionCard(request) }

    @Test
    fun confirmSubmitsAndLocksCardWithConfirmedOptionLabel() {
        val options = optionsFixtureRequest()
        renderOptions(options)
        awaitConfirmEnabled()
        tag("options-action-selector").performClick()
        clickThrough(awaitCardText("Warm intro"), tag("options-action-confirm"))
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
    fun rejectedChoiceReturnsToTheDefaultPreviewOnTheCardClipboardAndSharePreview() {
        val reply = testReply("Choose\n\n$PlanOptionsFence")
        val request =
            checkNotNull(parseOptionsFence(PlanOptionsJson, CHAT_PERSONAL, "${reply.id}/0", 0))
        val history = MutableStateFlow(ConversationUiState())
        api.send = {
            history.value =
                historyWithInput(request.threadId, request.requestId, FollowupDelivery.Rejected)
        }
        val clipboard = RecordingClipboard()
        var sharing by mutableStateOf(false)
        render(history = history) {
            val options = checkNotNull(LocalConversationBuiltInCards.current?.optionsActions)
            if (sharing) {
                ConversationShareMessage(
                    reply,
                    optionsText = options.textSnapshot(request.threadId),
                )
            } else {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    Column {
                        OptionsActionCard(request)
                        ConversationReplyActions(
                            ResolvedTurnActions(copyReply = listOf(reply)),
                            optionsText = { options.textSnapshot(request.threadId) },
                        )
                    }
                }
            }
        }
        awaitConfirmEnabled()
        tag("options-action-selector").performClick()
        awaitCardText("Long").clickAndExpect { await("Hidden detail") }
        tag("options-action-confirm").clickAndExpect { await("Follow-up rejected") }
        tag("options-action-selector").assertIsNotEnabled()
        text("First preview").assertIsDisplayed()
        assertMissing(text("Hidden detail"), tag("options-action-confirmed"))

        desc("Copy reply").clickAndExpect { waitIdle { clipboard.attempts == 1 } }
        assertEquals("Choose\n\nPlan\nBrief\nFirst preview", clipboard.clipText())
        onIdle { sharing = true }
        awaitCardText("Plan\nBrief\nFirst preview").assertIsDisplayed().assertHasNoClickAction()
        assertDisplayed("Choose")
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
        tag("options-action-confirm").clickAndExpect { awaitTag("options-action-confirmed") }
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
    fun unavailableOptionsRecoverAndDismissThePickerOnRenewedAccessLoss() {
        api.observe = { _, _ -> throw httpError(404, message = "Not found") }
        val cards = renderOptions()
        awaitTag("conversation_unavailable_action_card")
        tag("options-action-card").assertDoesNotExist()
        resync(cards) { api.observe = { thread, event -> InputObservation(thread, event, null) } }
        await("Choose outreach angle")
        tag("options-action-selector").clickAndExpect { await("Opens with mutual context") }
        resync(cards) { api.observe = { _, _ -> throw httpError(410) } }
        await("Action unavailable")
        assertMissing(text("Opens with mutual context"), tag("options-action-card"))
        onIdle {
            assertNull(cards.activeOverlay)
            assertTrue(api.writes.isEmpty())
        }
    }
}

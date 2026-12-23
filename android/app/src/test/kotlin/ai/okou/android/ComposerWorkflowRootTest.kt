package ai.okou.android

import ai.okou.android.chat.ComposerInlineMention
import ai.okou.android.chat.ComposerMentionTarget
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.plainDraftDocument
import android.view.KeyEvent
import android.view.View
import androidx.activity.ComponentDialog
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

private const val POPUP_TAG = "composer-workflow-popup"
private const val SEARCH_TAG = "composer-workflow-search"
private const val OPTIONS_BTN = "chat-options-button"
private const val OPTIONS_WF = "chat-options-workflows"

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerWorkflowRootTest : ChatComposerRootTestFixture() {
    private val mentionPopup = hasTestTag("composer-mention-popup")
    private val mentionSearch = hasTestTag("composer-mention-search")
    private val mentionResearch = hasContentDescription("Research, Project")
    private val mentionPersonal = hasContentDescription("Personal chat, chat")

    private fun absentTags(vararg names: String) = names.forEach { tag(it).assertDoesNotExist() }

    private fun await(label: String) = waitExists(hasText(label), 8_000)

    private fun awaitNode(matcher: SemanticsMatcher) = waitExists(matcher, 8_000)

    private fun awaitClick(label: String) {
        await(label)
        text(label).performClick()
    }

    private fun inDialog(matcher: SemanticsMatcher) = matcher and hasAnyAncestor(isDialog())

    private fun latestDialog() = compose.runOnIdle { ShadowDialog.getLatestDialog() }

    private fun startWorkflows(
        releaseContext: Boolean = true,
        releaseSend: Boolean = false,
        configure: (ComposerWorkflowApiFixture) -> Unit = {},
    ): Pair<ComposerRootApplication, ComposerWorkflowApiFixture> {
        val app = compose.activity.application as ComposerRootApplication
        val workflows = ComposerWorkflowApiFixture(app.fixture)
        configure(workflows)
        if (releaseContext) app.contextGate.countDown()
        if (releaseSend) app.sendGate.countDown()
        return app to workflows
    }

    private fun openChat(personal: Boolean = false): SemanticsNodeInteraction {
        if (personal) awaitClick("Personal chat") else text("New chat").performClick()
        val input = hasTestTag("message_input") and isEnabled()
        awaitNode(input)
        return node(input)
    }

    private fun awaitRecentLoaded() {
        captureOwners()
        awaitConversation {
            editor?.workflowCatalog?.state?.value?.snapshot?.recent?.isNotEmpty() == true
        }
    }

    private fun dispatchImeInset(visibleHeightDp: Int, decorView: () -> View): Unit =
        compose.runOnIdle {
            val decor = decorView()
            val height = decor.height - with(compose.density) { visibleHeightDp.dp.roundToPx() }
            dispatchImeInsets(decor, height, visible = true)
        }

    @Test
    fun composerWorkflowSuggestionsTakeBackBeforeTheConversation() {
        val _ = startWorkflows()
        val input = openChat(personal = true)
        input.performClick().performTextInput("/rel")
        val popup = tag(POPUP_TAG)
        await("/release-check")
        val conversation = tag("conversation")
        val bounds = conversation.bounds()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, conversation.bounds())
        tag("chat_list", useUnmergedTree = true).assertDoesNotExist()
        popup.assertIsDisplayed()
        back.commit()
        popup.assertDoesNotExist()
        input.assertTextContains("/rel")
    }

    @Test
    fun composerTouchKeepsSuggestionsAndTranscriptTouchDismissesThem() {
        val _ = startWorkflows()
        awaitClick("Personal chat")
        val emptyTranscript = "No messages yet"
        await(emptyTranscript)
        val inputMatcher = hasTestTag("message_input") and isEnabled()
        awaitNode(inputMatcher)
        val input = node(inputMatcher)
        input.performClick().performTextInput("/rel")
        await("/release-check")
        tag("chat_input_card").performTouchInput { click(Offset(centerX, 2f)) }
        tag(POPUP_TAG).assertIsDisplayed()
        text(emptyTranscript).performTouchInput { click() }
        absentTags(POPUP_TAG)
        input.assertTextContains("/rel")
    }

    @Test
    fun catalogFailureLeavesTheDraftAndNormalSendAvailable() {
        val (app, workflows) = startWorkflows(releaseSend = true) { it.catalogStatus = 403 }
        val input = openChat()
        input.performTextInput("/missing")
        await("Workflows are temporarily unavailable")
        input.assertTextContains("/missing").performTextReplacement("Ordinary message")
        absentTags(POPUP_TAG)
        desc("Send").performClick()
        awaitConversation { app.fixture.inputs.size == 1 }
        assertEquals(
            "Ordinary message",
            app.fixture.inputs.values.single()["prompt"]?.jsonPrimitive?.content,
        )
        assertTrue(workflows.recentWrites.isEmpty())
    }

    @Test
    fun completionEditsTheDraftAndOnlyAcceptedSendChangesRecency() {
        val catalog = CountDownLatch(1)
        val (app, workflows) =
            startWorkflows(releaseContext = false) { it.beforeCatalog = { catalog.await() } }
        val sendStarted = CountDownLatch(1)
        val sendGate = app.sendGate
        app.fixture.beforeCreateReturn = {
            sendStarted.countDown()
            sendGate.await()
        }
        releaseLatches(catalog) {
            app.contextGate.countDown()
            val input = openChat()
            input.performClick().performTextInput("Please run /release-c")
            await("Loading workflows")
            catalog.countDown()
            await("/release-check")
            assertEquals(1, workflows.catalogReads.size)
            text("/release-check").performClick()
            input.assertIsFocused().assertTextContains("Please run /release-check ")
            absentTags(POPUP_TAG)
            assertTrue(app.fixture.inputs.isEmpty())
            assertTrue(workflows.recentWrites.isEmpty())
            desc("Send").performClick()
            awaitConversation { sendStarted.count == 0L }
            assertTrue(app.fixture.inputs.isEmpty())
            assertTrue(workflows.recentWrites.isEmpty())
            app.sendGate.countDown()
            awaitConversation { workflows.recentWrites.isNotEmpty() }
            assertEquals(
                "Please run /release-check ",
                app.fixture.inputs.values.single()["prompt"]?.jsonPrimitive?.content,
            )
            assertEquals(
                listOf(listOf(ComposerWorkflowApiFixture.ReleaseId)),
                workflows.recentWrites,
            )
        }
    }

    @Test
    fun choosingACommandBeforeANewlineClosesSuggestionsUntilTheCaretReturns() {
        val _ = startWorkflows()
        val input = openChat()
        input.performTextInput("/rel\nKeep this line")
        input.performTextInputSelection(TextRange(4))
        awaitClick("/release-check")
        input.assertIsFocused().assertTextContains("/release-check\nKeep this line")
        absentTags(POPUP_TAG)
        val end = "/release-check".length
        input.performTextInputSelection(TextRange(end + 1))
        absentTags(POPUP_TAG)
        input.performTextInputSelection(TextRange(end))
        assertDisplayed("/release-check")
        input.performTextInput("s")
        input.assertTextContains("/release-checks\nKeep this line")
        assertDisplayed("No matching workflows")
    }

    @Test
    fun keyboardCompletionAndExplicitPickerShareTheCatalogInAnExistingChat() =
        compose.withKeyboardInput {
            val recent = CountDownLatch(1)
            releaseLatches(recent) {
                val (app, _) =
                    startWorkflows(releaseSend = true) { it.beforeRecent = { recent.await() } }
                val input = openChat(personal = true)
                input.performClick().performTextInput("/")
                await("/daily-digest")
                val initialBounds = text("/daily-digest").bounds()
                recent.countDown()
                awaitRecentLoaded()
                text("Recently used").assertDoesNotExist()
                assertEquals(initialBounds, text("/daily-digest").bounds())
                input.performTextInput("r")
                input.performTextReplacement("/")
                await("Recently used")
                input.performKeyInput {
                    pressKey(Key.DirectionDown)
                    pressKey(Key.Enter)
                }
                input.assertTextContains("/review-changes ").assertIsFocused()
                input.performTextInput("Keep this text")
                val start = "/review-changes Keep ".length
                input.performTextInputSelection(TextRange(start + "this".length, start))
                tag(OPTIONS_BTN).performClick()
                tag(OPTIONS_WF).performClick()
                val query = tag(SEARCH_TAG)
                query.performClick().assertIsFocused().performTextInput("release")
                assertDisplayed("/release-check")
                text("/daily-digest").assertDoesNotExist()
                desc("Clear search")
                    .assertWidthIsEqualTo(40.dp)
                    .assertHeightIsEqualTo(40.dp)
                    .assertTouchWidthIsEqualTo(48.dp)
                    .assertTouchHeightIsEqualTo(48.dp)
                    .performClick()
                query.assertIsFocused()
                assertDisplayed("Recently used")
                query.performTextInput("daily")
                await("/daily-digest")
                text("/daily-digest").assertIsDisplayed().performClick()
                input
                    .assertTextContains("/review-changes Keep this /daily-digest text")
                    .assertIsFocused()
                assertTrue(app.fixture.inputs.isEmpty())
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun workflowCanBeSelectedWithLittleSpaceAboveTheKeyboard() {
        val _ = startWorkflows()
        val input = openChat()
        tag(OPTIONS_BTN).performClick()
        tag(OPTIONS_WF).performScrollTo().performClick()
        val search = tag(SEARCH_TAG)
        awaitRecentLoaded()
        // Grouped rows require a new query after the initial read completes.
        search.performClick().performTextInput("d")
        search.performTextReplacement("")
        await("Recently used")
        val searchBounds = search.bounds()
        node(inDialog(hasScrollToIndexAction())).performScrollToNode(hasText("/weekly-plan"))
        assertDisplayed("/weekly-plan")
        assertEquals(searchBounds, search.bounds())
        search.performClick().performTextInput("daily")
        await("/daily-digest")
        dispatchImeInset(132) { checkNotNull(ShadowDialog.getLatestDialog().window).decorView }
        search.performTouchInput { swipeUp() }
        text("/daily-digest").assertIsDisplayed().performTouchInput { click() }
        input.assertTextContains("/daily-digest ")
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun slashOpensTheFullScreenPickerWhenInlineRowsCannotFit() {
        val (_, workflows) = startWorkflows()
        val input = openChat()
        val draft = "Run /rel later"
        val caret = TextRange(draft.lastIndexOf(' '))
        input.performClick().performTextInput(draft)
        input.performTextInputSelection(caret)
        val searchTag = hasTestTag(SEARCH_TAG)
        val inlineTag = hasTestTag(POPUP_TAG)
        awaitNode(searchTag or inlineTag)
        node(inlineTag).assertDoesNotExist()
        node(searchTag).assertIsDisplayed().assertTextContains("rel")
        awaitNode(inDialog(hasText("/release-check")))
        compose.runOnIdle {
            val dialog = ShadowDialog.getLatestDialog()
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE))
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
        }
        absentTags(SEARCH_TAG)
        input.assertIsFocused().assertTextContains(draft)
        assertEquals(caret, input.selectionRange())
        assertEquals(1, workflows.catalogReads.size)
        input.performTextReplacement("Run /dai")
        val daily = inDialog(hasText("/daily-digest"))
        awaitNode(daily)
        node(daily).performClick()
        absentTags(SEARCH_TAG)
        input.assertTextContains("Run /daily-digest ")
    }

    @Test
    fun fullScreenSlashPickerShowsConversationFeedbackThatArrivesAfterOpening() {
        val (app, _) = startWorkflows()
        val input = openChat(personal = true)
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        val api = app.fixture.chats
        val respond = api.commandResponse
        api.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_PERSONAL/mark-read",
                "/api/chat-threads/$CHAT_PERSONAL/mark-unread" -> {
                    requested.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    httpStatusResponse(400)
                }
                else -> respond(request)
            }
        }
        releaseLatches(release) {
            desc("Chat actions").performClick()
            text("Manage chat").performClick()
            node(hasText("Mark as read") or hasText("Mark as unread")).performClick()
            compose.waitUntil(8_000) { requested.count == 0L }
            input.performClick().assertIsFocused()
            dispatchImeInset(200) { compose.activity.window.decorView }
            input.performTextInput("Run /rel")
            val search = inDialog(hasTestTag(SEARCH_TAG))
            awaitNode(search)
            release.countDown()
            val feedback = hasText("Couldn’t update the read status.")
            awaitNode(feedback)
            node(inDialog(feedback)).assertIsDisplayed()
            node(search).assertExists()
            node(inDialog(hasContentDescription("Back"))).performClick()
            node(search).assertDoesNotExist()
            val convFeedback = feedback and hasAnyAncestor(hasTestTag("conversation_feedback"))
            awaitNode(convFeedback)
            node(convFeedback).assertIsDisplayed()
            input.assertTextContains("Run /rel").assertIsFocused()
        }
    }

    @Test
    fun workflowBackReturnsToChatOptionsInSameWindowAndDismissClosesToEditor() {
        val _ = startWorkflows()
        compose.withKeyboardInput {
            val input = openChat(personal = true)
            input.performClick().assertIsFocused().performTextInput("Draft note")
            input.performTextInputSelection(TextRange(5))
            tag(OPTIONS_BTN).performClick()
            awaitNode(hasTestTag(OPTIONS_WF))
            val dialog = latestDialog()
            tag(OPTIONS_WF).performClick()
            awaitNode(hasTestTag(SEARCH_TAG))
            assertSame(dialog, latestDialog())
            node(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("connector-sheet")))
                .performClick()
            compose.waitUntil(8_000) {
                compose
                    .onAllNodes(hasTestTag(OPTIONS_WF) and isFocused())
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            tag(OPTIONS_WF).assertIsDisplayed().assertIsFocused()
            assertSame(dialog, latestDialog())
            tag(OPTIONS_WF).performClick()
            awaitNode(hasTestTag(SEARCH_TAG))
            node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("connector-sheet").fetchSemanticsNodes().isEmpty()
            }
            absentTags(SEARCH_TAG, OPTIONS_WF)
            input.assertTextContains("Draft note").assertIsFocused()
            assertEquals(TextRange(5), input.selectionRange())
        }
    }

    @Test
    fun newChatFiltersAndSendsAnInlineProjectAsStructuredContent() {
        val app = compose.activity.application as ComposerRootApplication
        app.sendGate.countDown()
        val input = openMentionComposer()
        input.performClick().performTextInput("Read @research later")
        input.performTextInputSelection(TextRange(10))
        waitExists(mentionResearch, 8_000)
        node(mentionPopup).assertIsDisplayed()
        node(mentionPersonal).assertDoesNotExist()
        node(mentionResearch).performClick()
        input.assertRawDraft("Read @Research later")
        node(mentionPopup).assertDoesNotExist()
        sendButton().performClick()

        awaitConversation { app.fixture.inputs.size == 1 }
        val document = app.fixture.inputs.values.single().getValue("userMessage").jsonObject
        val parts = document.getValue("parts").jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("text", "project", "text"),
            parts.map { it.getValue("type").jsonPrimitive.content },
        )
        assertEquals(CHAT_PROJECT, parts[1].getValue("projectId").jsonPrimitive.content)
    }

    @Test
    fun keyboardSelectsCrossesAndDeletesAChatMentionEndingInEmoji() = withTouchModeDisabled {
        val title = "Personal chat🚀"
        val app = compose.activity.application as ComposerRootApplication
        app.fixture.additionalCreatedChatListEvent = { _, since ->
            if (since < 24) chatEventWire(HISTORY_LAST_EVENT, 24, kind = "renamed", title = title)
            else null
        }
        recreate()
        val input = openMentionComposer(title)
        input.performClick().performTextInput("@pers")
        waitExists(hasContentDescription("$title, chat"), 8_000)
        input.performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.Enter)
        }
        input.assertIsFocused().assertRawDraft("@$title ")
        val visualEnd = input.textLayoutResult().layoutInput.text.length - 1
        fun pressAndCheckCaret(key: Key, offset: Int) {
            input.performKeyInput { pressKey(key) }
            assertEquals(TextRange(offset), input.selectionRange())
        }
        pressAndCheckCaret(Key.DirectionLeft, visualEnd)
        pressAndCheckCaret(Key.DirectionLeft, 0)
        pressAndCheckCaret(Key.DirectionRight, visualEnd)
        input.performKeyInput { pressKey(Key.Backspace) }
        input.assertTextEquals(" ")
        node(mentionPopup).assertDoesNotExist()
    }

    @Test
    fun emailSelectionsAndSlashKeepAtSignSuggestionsClosedAndOutsideTapDismisses() {
        val app = compose.activity.application as ComposerRootApplication
        ComposerWorkflowApiFixture(app.fixture)
        val input = openMentionComposer("Personal chat")
        input.performClick().performTextInput("person@example.org")
        node(mentionPopup).assertDoesNotExist()
        input.performTextReplacement("@personal")
        waitExists(mentionPersonal, 8_000)
        input.performTextInputSelection(TextRange(1, 4))
        node(mentionPopup).assertDoesNotExist()

        input.performTextReplacement("/rel")
        waitExists(hasText("/release-check"), 8_000)
        node(mentionPopup).assertDoesNotExist()
        input.performTextReplacement("@pers")
        waitExists(mentionPersonal, 8_000)
        tag(POPUP_TAG).assertDoesNotExist()
        text("No messages yet").performTouchInput { click() }
        node(mentionPopup).assertDoesNotExist()
        input.assertTextContains("@pers")
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun compactPickerPreservesQueryAndCaretOnBackAndSupportsSelection() {
        val input = openMentionComposer()
        val draft = "Read @rese later"
        val caret = TextRange(10)
        input.performClick().performTextInput(draft)
        input.performTextInputSelection(caret)
        waitExists(mentionSearch, 8_000)
        node(mentionPopup).assertDoesNotExist()
        node(mentionSearch).assertIsDisplayed().assertTextContains("rese")
        compose.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog)
                .onBackPressedDispatcher
                .onBackPressed()
        }
        node(mentionSearch).assertDoesNotExist()
        input.assertIsFocused().assertTextContains(draft)
        assertEquals(caret, input.selectionRange())

        input.performTextReplacement("@rese")
        val option = inDialog(mentionResearch)
        waitExists(option, 8_000)
        node(option).performClick()
        node(mentionSearch).assertDoesNotExist()
        input.assertRawDraft("@Research ")
    }

    @Test
    fun aLongerRemoteDraftClosesTheMentionPopupAndAllowsCompletionBeforeItsArtifact() {
        val app = compose.activity.application as ComposerRootApplication
        ComposerWorkflowApiFixture(app.fixture)
        val path = "/api/chat-drafts/composer"
        app.fixture.drafts[path] = plainDraftDocument("@re")
        val input = openMentionComposer()
        captureOwners()
        val model = checkNotNull(editor)
        val target = ComposerTarget()
        awaitConversation { model.uiState.value.entry(target).text == "@re" }
        input.performSemanticsAction(SemanticsActions.RequestFocus)
        waitExists(mentionResearch, 8_000)

        val draft = "Compare Report"
        val artifact = ComposerMentionTarget.Artifact(CHAT_PROJECT, "Report")
        val binding = ComposerInlineMention(8, draft.length, artifact)
        app.fixture.drafts[path] = plainDraftDocument(draft, mentions = listOf(binding))
        compose.runOnIdle { model.open(target) }
        awaitConversation { model.uiState.value.mentions(target) == listOf(binding) }
        waitGone(mentionPopup, 8_000)
        input.assertIsFocused().assertRawDraft(draft)
        input
            .assertTextContains("Artifact", substring = true)
            .assertTextContains("Report", substring = true)
        input.performTextInputSelection(TextRange(binding.start))
        input.performTextInput("/rel")
        awaitClick("/release-check")
        input.performTextInput("this ")
        val inserted = "/release-check this "
        input.assertRawDraft("Compare ${inserted}Report")
        assertEquals(
            listOf(binding.shiftedBy(inserted.length)),
            model.uiState.value.mentions(target),
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun aRemoteFolderBindingClosesTheFullScreenMentionPicker() {
        val app = compose.activity.application as ComposerRootApplication
        val path = "/api/chat-drafts/composer"
        val label = "@Research"
        app.fixture.drafts[path] = plainDraftDocument(label)
        val input = openMentionComposer()
        captureOwners()
        val model = checkNotNull(editor)
        val target = ComposerTarget()
        awaitConversation { model.uiState.value.entry(target).text == label }
        input.performSemanticsAction(SemanticsActions.RequestFocus)
        waitExists(mentionSearch, 8_000)

        val folder = ComposerMentionTarget.WorkspaceFile(CHAT_PROJECT, "Research", "directory")
        val binding = ComposerInlineMention(0, label.length, folder)
        app.fixture.drafts[path] = plainDraftDocument(label, mentions = listOf(binding))
        compose.runOnIdle { model.open(target) }
        awaitConversation { model.uiState.value.mentions(target) == listOf(binding) }
        waitGone(mentionSearch, 8_000)
        input.assertIsFocused().performTextInput("!")
        input.assertRawDraft("$label!")
        input
            .assertTextContains("Folder", substring = true)
            .assertTextContains(label, substring = true)
        assertEquals(listOf(binding), model.uiState.value.mentions(target))
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h760dp-night")
    fun narrowDarkComposerKeepsAnAccessibleCandidateAtLargeTextSize() =
        withTestFontScale(2f, recreate = { recreate() }) { verifyVisibleMention(dark = true) }

    @Test fun lightComposerRendersTheBoundMentionInline() = verifyVisibleMention(dark = false)

    @Test
    fun selectionFromThePreviousFramePreservesAReplacedDraft() {
        text("New chat").performClick()
        val input = input()
        input.performTextReplacement("Earlier text")
        captureOwners()
        val select =
            checkNotNull(input.fetchSemanticsNode().config[SemanticsActions.SetSelection].action)
        val target = ComposerTarget()
        val composer = checkNotNull(editor)
        compose.runOnIdle {
            composer.edit(target, "Restored draft")
            assertTrue(select(1, 1, false))
            assertEquals("Restored draft", composer.uiState.value.entry(target).text)
        }
        input.assertTextContains("Restored draft")
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun nextDraftStaysEditableUntilTheAcceptedChatAppearsInTheList() {
        val app = compose.activity.application as ComposerRootApplication
        val listRequested = CountDownLatch(1)
        val releaseList = CountDownLatch(1)
        app.fixture.beforeListReturn = { created ->
            if (created) {
                listRequested.countDown()
                releaseList.await()
            }
        }
        app.contextGate.countDown()
        releaseLatches(releaseList) {
            text("New chat").performClick()
            val input = input().assertIsDisplayed()
            val send = sendButton()
            captureOwners()
            awaitConversation { editor?.uiState?.value?.journal != null }

            val selector = hasTestTag("chat-model-selector")
            val auto = selector and hasContentDescription("Model, Okou")
            waitExists(
                selector and hasContentDescription("Model, GPT 5.6 Sol") and isEnabled(),
                8_000,
            )
            node(selector).performClick()
            val picker = hasTestTag("model-picker")
            waitExists(picker, 8_000)
            node(hasText("Okou") and hasAnyAncestor(picker)).performClick()
            clickPickerBack()
            waitGone(picker, 8_000)
            node(auto).assertIsEnabled()

            val first = "The first message"
            val next = "Draft while sending"
            val updated = "Draft after receipt"
            input.performTextInput(first)
            send.assertIsEnabled().performClick()
            awaitConversation { app.fixture.inputs.size == 1 }
            val pending = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
            messageDelivery(pending.eventId, "Sending…").assertIsDisplayed()
            node(auto).assertIsNotEnabled()
            desc(app.getString(R.string.voice_record)).assertIsDisplayed().assertIsEnabled()
            input.assertIsDisplayed().assertIsEnabled().performTextReplacement(next)
            send.assertIsNotEnabled()

            app.sendGate.countDown()
            awaitConversation {
                listRequested.count == 0L &&
                    editor?.uiState?.value?.entry(ComposerTarget())?.createdThreadId ==
                        pending.threadId
            }
            messageDelivery(pending.eventId, "Sending…").assertDoesNotExist()
            messageText(pending.eventId, first).assertIsDisplayed()
            // Keep the accepted chat's submitted override visible and disabled until list sync.
            node(auto).assertIsDisplayed().assertIsNotEnabled()
            tag(OPTIONS_BTN).performClick()
            val row = hasTestTag("chat-options-model")
            waitExists(row, 8_000)
            node(row).assertIsDisplayed().assertIsNotEnabled().assertTextContains("Okou")
            node(row and hasText("GPT 5.6 Sol")).assertDoesNotExist()
            dismissSheet()
            waitGone(row, 8_000)
            input.assertIsDisplayed().assertIsEnabled().assertTextContains(next)
            send.assertIsNotEnabled()
            input.performTextReplacement(updated)
            assertEquals(
                updated,
                editor?.uiState?.value?.entry(ComposerTarget(pending.threadId))?.text,
            )

            releaseList.countDown()
            waitExists(hasText("New conversation"))
            waitExists(auto and isEnabled(), 8_000)
            input.assertIsDisplayed().assertIsEnabled().assertTextContains(updated)
            send.assertIsEnabled()
            assertEquals(1, app.fixture.created.size)
            assertEquals(1, app.fixture.inputs.size)
        }
    }

    private fun SemanticsNodeInteraction.assertRawDraft(expected: String) {
        assertEquals(expected, fetchSemanticsNode().config[SemanticsProperties.InputText].text)
    }

    private fun verifyVisibleMention(dark: Boolean) {
        val input = openMentionComposer()
        input.performClick().performTextInput("@rese")
        waitExists(mentionResearch, 8_000)
        node(mentionResearch).assertIsDisplayed().assertHeightIsAtLeast(56.dp)
        node(mentionResearch).performClick()
        input.assertIsDisplayed().assertRawDraft("@Research ")
        val text = input.textLayoutResult().layoutInput.text
        assertTrue(text.text.contains("Project"))
        assertTrue(text.text.contains("Research"))
        val span = text.spanStyles.single { it.start == 0 && it.end == text.length - 1 }
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark)
        assertEquals(Color.Unspecified, span.item.background)
        assertEquals(colors.onPrimaryContainer, span.item.color)
        assertEquals(FontWeight.Medium, span.item.fontWeight)

        val fill = colors.primaryContainer
        assertTrue(input.captureToImage().toPixelMap().containsColor(fill, tolerance = .01f))
        input.performTextInputSelection(TextRange(0, "@Research ".length))
        val selection = colors.primary.copy(alpha = if (dark) .20f else .30f)
        val selected = selection.compositeOver(fill)
        assertTrue(input.captureToImage().toPixelMap().containsColor(selected, tolerance = .01f))
        val ink = span.item.color.luminance()
        val background = selected.luminance()
        val contrast = (maxOf(ink, background) + .05f) / (minOf(ink, background) + .05f)
        assertTrue("Selected reference text contrast was $contrast", contrast >= 4.5f)
        input.assertRawDraft("@Research ")
    }

    private fun openMentionComposer(name: String = "New chat"): SemanticsNodeInteraction {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        awaitClick(name)
        val input = hasTestTag("message_input") and isEnabled()
        waitExists(input, 8_000)
        return node(input)
    }
}

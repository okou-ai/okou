package ai.okou.android

import android.graphics.Insets
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowInsets
import androidx.activity.ComponentDialog
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerWorkflowRootTest : ChatComposerRootTestFixture() {
    @Test
    fun composerWorkflowSuggestionsTakeBackBeforeTheConversation() {
        val app = compose.activity.application as ComposerRootApplication
        ComposerWorkflowApiFixture(app.fixture)
        app.contextGate.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 8_000)
        compose.onNodeWithText("Personal chat").performClick()
        val input = readyInput()
        input.performClick().performTextInput("/rel")
        val popup = compose.onNodeWithTag("composer-workflow-popup")
        compose.waitUntilExactlyOneExists(hasText("/release-check"), 8_000)
        val conversation = compose.onNodeWithTag("conversation")
        val bounds = conversation.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, conversation.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("chat_list", useUnmergedTree = true).assertDoesNotExist()
        popup.assertIsDisplayed()
        back.commit()
        popup.assertDoesNotExist()
        input.assertTextContains("/rel")
    }

    @Test
    fun composerTouchKeepsSuggestionsAndTranscriptTouchDismissesThem() {
        val app = compose.activity.application as ComposerRootApplication
        ComposerWorkflowApiFixture(app.fixture)
        app.contextGate.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 8_000)
        compose.onNodeWithText("Personal chat").performClick()
        val emptyTranscript = "No messages yet"
        compose.waitUntilExactlyOneExists(hasText(emptyTranscript), 8_000)
        val input = readyInput()
        input.performClick().performTextInput("/rel")
        compose.waitUntilExactlyOneExists(hasText("/release-check"), 8_000)
        compose.onNodeWithTag("chat_input_card").performTouchInput { click(Offset(centerX, 2f)) }
        compose.onNodeWithTag("composer-workflow-popup").assertIsDisplayed()

        compose.onNodeWithText(emptyTranscript).performTouchInput { click() }
        compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
        input.assertTextContains("/rel")
    }

    @Test
    fun catalogFailureLeavesTheDraftAndNormalSendAvailable() {
        val app = compose.activity.application as ComposerRootApplication
        val workflows = ComposerWorkflowApiFixture(app.fixture)
        workflows.catalogStatus = 403
        app.contextGate.countDown()
        app.sendGate.countDown()
        compose.onNodeWithText("New chat").performClick()
        val input = readyInput()
        input.performTextInput("/missing")
        compose.waitUntilExactlyOneExists(hasText("Workflows are temporarily unavailable"), 8_000)
        input.assertTextContains("/missing").performTextReplacement("Ordinary message")
        compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
        compose.onNodeWithContentDescription("Send").performClick()
        awaitConversation { app.fixture.inputs.size == 1 }
        assertEquals(
            "Ordinary message",
            app.fixture.inputs.values.single()["prompt"]?.jsonPrimitive?.content,
        )
        assertTrue(workflows.recentWrites.isEmpty())
    }

    @Test
    fun completionEditsTheDraftAndOnlyAcceptedSendChangesRecency() {
        val app = compose.activity.application as ComposerRootApplication
        val workflows = ComposerWorkflowApiFixture(app.fixture)
        val catalog = CountDownLatch(1)
        workflows.beforeCatalog = { catalog.await() }
        // History can confirm a published input before the send response arrives.
        val sendStarted = CountDownLatch(1)
        app.fixture.beforeCreateReturn = {
            sendStarted.countDown()
            app.sendGate.await()
        }
        try {
            app.contextGate.countDown()
            compose.onNodeWithText("New chat").performClick()
            val input = readyInput()
            input.performClick().performTextInput("Please run /release-c")
            compose.waitUntilExactlyOneExists(hasText("Loading workflows"), 8_000)
            catalog.countDown()
            compose.waitUntilExactlyOneExists(hasText("/release-check"), 8_000)
            assertEquals(1, workflows.catalogReads.size)
            compose.onNodeWithText("/release-check").performClick()
            input.assertIsFocused().assertTextContains("Please run /release-check ")
            compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
            assertTrue(app.fixture.inputs.isEmpty())
            assertTrue(workflows.recentWrites.isEmpty())
            compose.onNodeWithContentDescription("Send").performClick()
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
        } finally {
            catalog.countDown()
        }
    }

    @Test
    fun choosingACommandBeforeANewlineClosesSuggestionsUntilTheCaretReturns() {
        val app = compose.activity.application as ComposerRootApplication
        ComposerWorkflowApiFixture(app.fixture)
        app.contextGate.countDown()
        compose.onNodeWithText("New chat").performClick()
        val input = readyInput()
        input.performTextInput("/rel\nKeep this line")
        input.performTextInputSelection(TextRange(4))
        compose.waitUntilExactlyOneExists(hasText("/release-check"), 8_000)
        compose.onNodeWithText("/release-check").performClick()
        input.assertIsFocused().assertTextContains("/release-check\nKeep this line")
        compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()

        val commandEnd = "/release-check".length
        input.performTextInputSelection(TextRange(commandEnd + 1))
        compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
        input.performTextInputSelection(TextRange(commandEnd))
        compose.onNodeWithText("/release-check").assertIsDisplayed()

        input.performTextInput("s")
        input.assertTextContains("/release-checks\nKeep this line")
        compose.onNodeWithText("No matching workflows").assertIsDisplayed()
    }

    @Test
    fun keyboardCompletionAndExplicitPickerShareTheCatalogInAnExistingChat() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val recent = CountDownLatch(1)
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val app = compose.activity.application as ComposerRootApplication
            val workflows = ComposerWorkflowApiFixture(app.fixture)
            workflows.beforeRecent = { recent.await() }
            app.contextGate.countDown()
            app.sendGate.countDown()
            compose.waitUntilExactlyOneExists(hasText("Personal chat"), 8_000)
            compose.onNodeWithText("Personal chat").performClick()
            val input = readyInput()
            input.performClick().performTextInput("/")
            compose.waitUntilExactlyOneExists(hasText("/daily-digest"), 8_000)
            val initialBounds = compose.onNodeWithText("/daily-digest").getUnclippedBoundsInRoot()
            captureOwners()
            recent.countDown()
            awaitConversation {
                editor?.workflowCatalog?.state?.value?.snapshot?.recent?.isNotEmpty() == true
            }
            compose.onNodeWithText("Recently used").assertDoesNotExist()
            assertEquals(
                initialBounds,
                compose.onNodeWithText("/daily-digest").getUnclippedBoundsInRoot(),
            )
            input.performTextInput("r")
            input.performTextReplacement("/")
            compose.waitUntilExactlyOneExists(hasText("Recently used"), 8_000)
            input.performKeyInput {
                pressKey(Key.DirectionDown)
                pressKey(Key.Enter)
            }
            input.assertTextContains("/review-changes ").assertIsFocused()
            input.performTextInput("Keep this text")
            val selectedStart = "/review-changes Keep ".length
            input.performTextInputSelection(TextRange(selectedStart + "this".length, selectedStart))
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-workflows").performClick()
            val query = compose.onNodeWithTag("composer-workflow-search")
            query.performClick().assertIsFocused().performTextInput("release")
            compose.onNodeWithText("/release-check").assertIsDisplayed()
            compose.onNodeWithText("/daily-digest").assertDoesNotExist()
            compose
                .onNodeWithContentDescription("Clear search")
                .assertWidthIsEqualTo(40.dp)
                .assertHeightIsEqualTo(40.dp)
                .assertTouchWidthIsEqualTo(48.dp)
                .assertTouchHeightIsEqualTo(48.dp)
                .performClick()
            query.assertIsFocused()
            compose.onNodeWithText("Recently used").assertIsDisplayed()
            query.performTextInput("daily")
            compose.waitUntilExactlyOneExists(hasText("/daily-digest"), 8_000)
            compose.onNodeWithText("/daily-digest").assertIsDisplayed().performClick()
            input
                .assertTextContains("/review-changes Keep this /daily-digest text")
                .assertIsFocused()
            assertTrue(app.fixture.inputs.isEmpty())
        } finally {
            recent.countDown()
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun workflowCanBeSelectedWithLittleSpaceAboveTheKeyboard() {
        val app = compose.activity.application as ComposerRootApplication
        ComposerWorkflowApiFixture(app.fixture)
        app.contextGate.countDown()
        compose.onNodeWithText("New chat").performClick()
        val input = readyInput()
        compose.onNodeWithTag("chat-options-button").performClick()
        compose.onNodeWithTag("chat-options-workflows").performScrollTo().performClick()
        val search = compose.onNodeWithTag("composer-workflow-search")
        captureOwners()
        awaitConversation {
            editor?.workflowCatalog?.state?.value?.snapshot?.recent?.isNotEmpty() == true
        }
        // This journey needs grouped rows. Start a new query after the initial read completes.
        search.performClick().performTextInput("d")
        search.performTextReplacement("")
        compose.waitUntilExactlyOneExists(hasText("Recently used"), 8_000)
        val searchBounds = search.getUnclippedBoundsInRoot()
        compose
            .onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
            .performScrollToNode(hasText("/weekly-plan"))
        compose.onNodeWithText("/weekly-plan").assertIsDisplayed()
        assertEquals(searchBounds, search.getUnclippedBoundsInRoot())

        search.performClick().performTextInput("daily")
        compose.waitUntilExactlyOneExists(hasText("/daily-digest"), 8_000)
        compose.runOnIdle {
            val decor = checkNotNull(ShadowDialog.getLatestDialog().window).decorView
            val keyboardHeight = decor.height - with(compose.density) { 132.dp.roundToPx() }
            val ime = WindowInsets.Type.ime()
            decor.dispatchApplyWindowInsets(
                WindowInsets.Builder()
                    .setInsets(ime, Insets.of(0, 0, 0, keyboardHeight))
                    .setVisible(ime, true)
                    .build(),
            )
        }
        search.performTouchInput { swipeUp() }
        compose.onNodeWithText("/daily-digest").assertIsDisplayed().performTouchInput { click() }
        input.assertTextContains("/daily-digest ")
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun slashOpensTheFullScreenPickerWhenInlineRowsCannotFit() {
        val app = compose.activity.application as ComposerRootApplication
        val workflows = ComposerWorkflowApiFixture(app.fixture)
        app.contextGate.countDown()
        compose.onNodeWithText("New chat").performClick()
        val input = readyInput()
        val draft = "Run /rel later"
        val caret = TextRange(draft.lastIndexOf(' '))
        input.performClick().performTextInput(draft)
        input.performTextInputSelection(caret)
        val searchTag = hasTestTag("composer-workflow-search")
        val inlineTag = hasTestTag("composer-workflow-popup")
        compose.waitUntilExactlyOneExists(searchTag or inlineTag, 8_000)
        compose.onNode(inlineTag).assertDoesNotExist()
        compose.onNode(searchTag).assertIsDisplayed().assertTextContains("rel")
        compose.waitUntilExactlyOneExists(
            hasText("/release-check") and hasAnyAncestor(isDialog()),
            8_000,
        )
        compose.runOnIdle {
            val dialog = ShadowDialog.getLatestDialog()
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE))
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
        }
        compose.onNode(searchTag).assertDoesNotExist()
        input.assertIsFocused().assertTextContains(draft)
        assertEquals(
            caret,
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        assertEquals(1, workflows.catalogReads.size)

        input.performTextReplacement("Run /dai")
        compose.waitUntilExactlyOneExists(
            hasText("/daily-digest") and hasAnyAncestor(isDialog()),
            8_000,
        )
        compose.onNode(hasText("/daily-digest") and hasAnyAncestor(isDialog())).performClick()
        compose.onNode(searchTag).assertDoesNotExist()
        input.assertTextContains("Run /daily-digest ")
    }

    @Test
    fun fullScreenSlashPickerShowsConversationFeedbackThatArrivesAfterOpening() {
        val app = compose.activity.application as ComposerRootApplication
        ComposerWorkflowApiFixture(app.fixture)
        app.contextGate.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 8_000)
        compose.onNodeWithText("Personal chat").performClick()
        val input = readyInput()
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
                    MockResponse().setResponseCode(400)
                }
                else -> respond(request)
            }
        }
        try {
            compose.onNodeWithContentDescription("Chat actions").performClick()
            compose.onNode(hasText("Mark as read") or hasText("Mark as unread")).performClick()
            compose.waitUntil(8_000) { requested.count == 0L }

            input.performClick().assertIsFocused()
            compose.runOnIdle {
                val decor = compose.activity.window.decorView
                val keyboardHeight = decor.height - with(compose.density) { 200.dp.roundToPx() }
                val ime = WindowInsets.Type.ime()
                decor.dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(ime, Insets.of(0, 0, 0, keyboardHeight))
                        .setVisible(ime, true)
                        .build(),
                )
            }
            input.performTextInput("Run /rel")
            val search = hasTestTag("composer-workflow-search") and hasAnyAncestor(isDialog())
            compose.waitUntilExactlyOneExists(search, 8_000)

            release.countDown()
            val feedback = hasText("Couldn’t update the read status.")
            compose.waitUntilExactlyOneExists(feedback, 8_000)
            compose.onNode(feedback and hasAnyAncestor(isDialog())).assertIsDisplayed()
            compose.onNode(search).assertExists()

            compose
                .onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog()))
                .performClick()
            compose.onNode(search).assertDoesNotExist()
            val conversationFeedback =
                feedback and hasAnyAncestor(hasTestTag("conversation_feedback"))
            compose.waitUntilExactlyOneExists(conversationFeedback, 8_000)
            compose.onNode(conversationFeedback).assertIsDisplayed()
            input.assertTextContains("Run /rel").assertIsFocused()
        } finally {
            release.countDown()
        }
    }

    @Test
    fun workflowBackReturnsToChatOptionsInSameWindowAndDismissClosesToEditor() {
        val app = compose.activity.application as ComposerRootApplication
        ComposerWorkflowApiFixture(app.fixture)
        app.contextGate.countDown()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            compose.waitUntilExactlyOneExists(hasText("Personal chat"), 8_000)
            compose.onNodeWithText("Personal chat").performClick()
            val input = readyInput()
            input.performClick().assertIsFocused().performTextInput("Draft note")
            input.performTextInputSelection(TextRange(5))

            compose.onNodeWithTag("chat-options-button").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("chat-options-workflows"), 8_000)
            val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
            compose.onNodeWithTag("chat-options-workflows").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("composer-workflow-search"), 8_000)
            compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }

            compose
                .onNode(
                    hasContentDescription("Back") and hasAnyAncestor(hasTestTag("connector-sheet")),
                )
                .performClick()
            compose.waitUntil(8_000) {
                compose
                    .onAllNodes(hasTestTag("chat-options-workflows") and isFocused())
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithTag("chat-options-workflows").assertIsDisplayed().assertIsFocused()
            compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }

            compose.onNodeWithTag("chat-options-workflows").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("composer-workflow-search"), 8_000)
            compose
                .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("connector-sheet").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithTag("composer-workflow-search").assertDoesNotExist()
            compose.onNodeWithTag("chat-options-workflows").assertDoesNotExist()
            input.assertTextContains("Draft note").assertIsFocused()
            assertEquals(
                TextRange(5),
                input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
            )
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideWorkflowDialogSeparatesOutsideDismissFromSystemBack() {
        val app = compose.activity.application as ComposerRootApplication
        ComposerWorkflowApiFixture(app.fixture)
        app.contextGate.countDown()
        val input = readyInput()
        input.performClick().assertIsFocused().performTextInput("Wide workflow")
        input.performTextInputSelection(TextRange(4))

        compose.onNodeWithTag("chat-options-button").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat-options-workflows"), 8_000)
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        compose.onNodeWithTag("chat-options-workflows").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("composer-workflow-search"), 8_000)
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }

        // System Back returns to Chat options in the same centered Dialog.
        compose.runOnIdle { (dialog as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(hasTestTag("chat-options-workflows"), 8_000)
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }

        // Outside click closes Workflow directly to the composer.
        compose.onNodeWithTag("chat-options-workflows").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("composer-workflow-search"), 8_000)
        compose.runOnIdle {
            val decor = checkNotNull(dialog.window).decorView
            val downTime = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(downTime, downTime, action, 1f, decor.height / 2f, 0)
                try {
                    decor.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
        }
        compose.waitUntil(8_000) {
            compose.onAllNodesWithTag("connector-sheet").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag("composer-workflow-search").assertDoesNotExist()
        compose.onNodeWithTag("chat-options-workflows").assertDoesNotExist()
        input.assertTextContains("Wide workflow").assertIsFocused()
        assertEquals(
            TextRange(4),
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
    }

    private fun readyInput(): SemanticsNodeInteraction {
        val input = hasTestTag("message_input") and isEnabled()
        compose.waitUntilExactlyOneExists(input, 8_000)
        return compose.onNode(input)
    }
}

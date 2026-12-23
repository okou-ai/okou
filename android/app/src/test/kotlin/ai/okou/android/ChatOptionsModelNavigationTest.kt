package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.settings.DefaultModelPreference
import ai.okou.android.settings.DefaultModelRecord
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentDialog
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

class HeldModelDefaultApplication : DraftModelRootApplication() {
    val defaultRequested = CountDownLatch(1)
    val releaseDefault = CountDownLatch(1)

    override fun onCreate() {
        super.onCreate()
        modelFixture.beforeCatalogReturn = {
            defaultRequested.countDown()
            releaseDefault.await()
        }
    }
}

class CachedAutoModelApplication : DraftModelRootApplication() {
    @Volatile var failModels = true

    override fun onCreate() {
        super.onCreate()
        // Earlier installations can have a saved Auto selection without a refresh time.
        defaultModelStore.save(
            WorkspaceIdentity(
                BuildConfig.API_ORIGIN,
                "user-a",
                "session-a",
                "org-a",
                scopeHash(listOf("org:member")),
            ),
            DefaultModelRecord(confirmed = DefaultModelPreference("auto", null, emptyMap())),
        )
        val previous = fixture.chats.commandResponse
        fixture.chats.commandResponse = { request ->
            if (failModels && request.requestUrl?.encodedPath == "/api/v2/models")
                jsonResponse("""{"code":"BAD_REQUEST","message":"Unavailable"}""")
                    .setResponseCode(400)
            else previous(request)
        }
    }
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = DraftModelRootApplication::class,
)
internal class ChatOptionsModelNavigationTest : ChatComposerRootTestFixture() {
    @Test
    @Config(application = CachedAutoModelApplication::class)
    fun failedCatalogShowsCachedAutoUntilReopenConfirmsTheNewServerSelection() {
        val app = startApp<CachedAutoModelApplication>()
        text("New Message").performClick()
        tag("message_input").performClick()
        val mark = hasTestTag("composer-model")
        waitExists(mark and isEnabled())
        node(modelMark("Okou")).assertIsDisplayed().performClick()
        waitTag("model-picker")
        waitExists(politeLiveRegion and hasText("Couldn’t load") and inTag("model-picker"))
        tag("chat-model-list").assertDoesNotExist()
        modelPickerBack().performClick()
        waitGone(hasTestTag("model-picker"))
        app.failModels = false
        node(mark).performClick()
        waitExists(modelRow("GPT 5.6 Sol"))
        modelPickerBack().performClick()
        waitExists(modelMark("GPT 5.6 Sol") and isEnabled())
    }

    @Test
    @Config(application = HeldModelDefaultApplication::class)
    fun newChatConfirmsTheDefaultFromItsOwnReadAndPreservesAnExplicitAutoChoice() {
        val app = startApp<HeldModelDefaultApplication>()
        val releasePage = CountDownLatch(1)
        releaseLatches(app.releaseDefault, releasePage) {
            awaitConversation { app.defaultRequested.count == 0L }
            app.modelFixture.beforeCatalogReturn = { releasePage.await() }
            text("New Message").performClick()
            tag("message_input").assertIsDisplayed().performClick()
            node(modelMark("GPT 5.6 Sol")).assertDoesNotExist()
            releasePage.countDown()
            val picker = hasTestTag("model-picker")
            waitExists(modelMark("GPT 5.6 Sol") and isEnabled())
            tag("composer-model").performClick()
            waitExists(picker)
            chooseModel("Okou")
            app.releaseDefault.countDown()
            app.modelFixture.gptFastAvailable = false
            val defaults = compose.runOnIdle {
                val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
                checkNotNull(session.uiState.value.ready).settings.defaultModel.also {
                    it.invalidateRealtime()
                }
            }
            awaitConversation {
                defaults.state.value.selected?.let {
                    it.id == "gpt-test" && it.fastMultiplier == null
                } == true
            }
            node(modelRow("Okou")).assertIsDisplayed()
            assertTrue(app.modelFixture.writes.isEmpty())
            modelPickerBack().performClick()
            waitGone(picker)
            node(modelMark("Okou")).assertIsDisplayed()
        }
    }

    @Test
    fun modelMarkOpensModelDirectlyAndRestoresTheDraftOnBack() {
        val app = startDraftApp()
        text("New Message").performClick()
        val editor = tag("message_input")
        editor.performClick().performTextInput("Model draft")
        editor.performTextInputSelection(TextRange(5))
        waitExists(modelMark("GPT 5.6 Sol") and isEnabled())
        tag("composer-model").performClick()
        waitTag("model-picker")
        chooseModel("Claude Sonnet 5")
        modelPickerBack().performClick()
        waitGone(hasTestTag("model-picker"))
        tag("chat-options-files").assertDoesNotExist()
        node(modelMark("Claude Sonnet 5") and isEnabled()).assertIsDisplayed()
        assertDraftPreserved(editor, "Model draft", TextRange(5))
        assertEquals(0, app.modelFixture.writes.size)
    }

    @Test
    fun keyboardReturnsToTheEditorWhenTheModelMarkDisappears() {
        val _ = startDraftApp { it.modelFixture.planRestricted = true }
        compose.withKeyboardInput {
            waitExists(hasText("Personal chat"))
            text("New Message").performSemanticsAction(SemanticsActions.OnClick)
            val picker = hasTestTag("model-picker")
            tag("message_input").performClick().assertIsFocused()
            val mark = hasTestTag("composer-model") and isEnabled()
            waitExists(mark)
            node(mark).performSemanticsAction(SemanticsActions.OnClick)
            waitExists(picker)
            tag("chat-model-list").performSemanticsAction(SemanticsActions.OnClick)
            val okou = hasText("Okou") and isSelectable()
            waitExists(okou)
            node(okou).performSemanticsAction(SemanticsActions.OnClick)
            waitExists(modelRow("Okou"))
            modelPickerBack().performSemanticsAction(SemanticsActions.OnClick)
            waitGone(picker)
            tag("composer-model").assertDoesNotExist()
            tag("message_input").assertIsFocused()
        }
    }

    @Test
    fun switchFailureClearsTheDraftComposerAndKeepsItsDeadlineInTheModelPicker() {
        val _ = startDraftApp()
        text("New Message").performClick()
        tag("message_input").performClick()
        val picker = hasTestTag("composer-model") and isEnabled()
        waitExists(picker)
        val failure = hasText(str(R.string.auth_switch_workspace_failed))
        tapUnavailableWorkspaceNotification()
        waitExists(failure and hasAnyAncestor(hasTestTag("conversation_feedback")))
        val feedback = tag("conversation_feedback").assertIsDisplayed().bounds()
        assertTrue(feedback.bottom + 8.dp <= tag("chat_composer").bounds().top)
        advance(2_000)
        node(picker).performClick()
        val inPicker = failure and hasAnyAncestor(hasTestTag("model-picker"))
        waitExists(inPicker)
        node(inPicker).assertIsDisplayed()
        compose.onAllNodes(failure).assertCountEquals(1)
        node(
                hasContentDescription("Drag handle") and
                    SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss),
            )
            .performSemanticsAction(SemanticsActions.Dismiss)
        waitGone(hasTestTag("model-picker"))
        node(failure and hasAnyAncestor(hasTestTag("conversation_feedback"))).assertIsDisplayed()
        compose.onAllNodes(failure).assertCountEquals(1)
        advance(3_500)
        node(failure).assertDoesNotExist()
        tag("chat_composer").assertIsDisplayed()
    }

    @Test
    fun modelBackStaysInSameSheetAndDismissClosesDirectlyWithSnackbarHandoff() {
        val _ =
            startDraftApp(releaseSend = true) { app ->
                val previous = app.fixture.chats.commandResponse
                app.fixture.chats.commandResponse = { request ->
                    if (
                        request.requestUrl?.encodedPath ==
                            "/api/chat-threads/$CHAT_PERSONAL/model-selection"
                    )
                        jsonResponse("""{"code":"BAD_REQUEST","message":"Unavailable"}""")
                            .setResponseCode(400)
                    else previous(request)
                }
            }
        compose.withKeyboardInput {
            waitExists(hasText("Personal chat"))
            text("Personal chat").performClick()
            val input = hasTestTag("message_input") and isEnabled()
            waitExists(input)
            val editor = node(input)
            editor.performClick().assertIsFocused().performTextInput("Model draft")
            editor.performTextInputSelection(TextRange(5))
            val mark = hasTestTag("composer-model") and isEnabled()
            waitExists(mark)
            node(mark).performClick()
            waitExists(hasTestTag("chat-model-list") and isEnabled())
            val sheetDialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
            tag("chat-model-list").performClick()
            val choice = hasText("GPT 5.6 Sol") and isSelectable()
            waitExists(choice)
            compose.runOnIdle { assertSame(sheetDialog, ShadowDialog.getLatestDialog()) }
            // Header Back returns from the list to the settings page in the same sheet.
            modelPickerBack().performClick()
            waitExists(hasTestTag("chat-model-list"))
            waitGone(choice)
            compose.runOnIdle { assertSame(sheetDialog, ShadowDialog.getLatestDialog()) }
            // Trigger a save failure, then dismiss Model directly to the composer.
            val saveFailure = hasText("Couldn’t save the model change for this chat.")
            val inModelPicker = inTag("model-picker")
            tag("chat-model-list").performClick()
            waitExists(choice)
            node(choice).performClick()
            waitExists(saveFailure and inModelPicker)
            waitExists(saveFailure and inModelPicker)
            compose.runWithManualClock {
                node(
                        hasContentDescription("Drag handle") and
                            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss),
                    )
                    .performSemanticsAction(SemanticsActions.Dismiss)
                advance(500)
                assertMissing(tag("model-picker"))
                node(saveFailure and hasAnyAncestor(hasTestTag("conversation_feedback")))
                    .assertIsDisplayed()
                compose.onAllNodes(saveFailure).assertCountEquals(1)
            }
            node(modelMark("Okou")).assertIsDisplayed()
            assertDraftPreserved(editor, "Model draft", TextRange(5))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCenteredModelDialogSeparatesOutsideDismissFromSystemBack() {
        val _ = startDraftApp(releaseSend = true)
        val input = hasTestTag("message_input") and isEnabled()
        waitExists(input)
        val editor = node(input)
        editor.performClick().assertIsFocused().performTextInput("Wide model")
        editor.performTextInputSelection(TextRange(4))
        val mark = hasTestTag("composer-model") and isEnabled()
        waitExists(mark)
        node(mark).performClick()
        val row = hasTestTag("chat-model-list") and isEnabled()
        waitExists(row)
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        node(row).performClick()
        val choice = hasText("GPT 5.6 Sol") and isSelectable()
        waitExists(choice)
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }
        // System Back returns to the settings page inside the same centered Dialog.
        compose.runOnIdle { (dialog as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        waitExists(row)
        waitGone(choice)
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }
        // Outside click closes Model directly to the composer.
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
        waitGone(hasTestTag("model-picker"))
        assertDraftPreserved(editor, "Wide model", TextRange(4))
    }

    @Test
    fun addToChatOffersFilesAndClearDraftAndLeavesTheModelToTheComposer() {
        val app = startDraftApp()
        text("New Message").performClick()
        waitExists(hasTestTag("chat-options-button") and isEnabled())
        tag("chat-options-button").performClick()
        waitExists(hasTestTag("chat-options-files") and isEnabled())
        text(str(R.string.chat_options_title)).assertIsDisplayed()
        val row = tag("chat-options-files").assertIsDisplayed().getUnclippedBoundsInRoot()
        val title =
            text(str(R.string.chat_attachment_files), useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        // 16 dp row edge, the 28 dp icon slot and the 12 dp gap after it.
        assertEquals(56.dp, title.left - row.left)
        tag("chat-options-model").assertDoesNotExist()
        tag("chat-options-clear").assertDoesNotExist()
        dismissSheet()
        waitGone(hasTestTag("connector-sheet"))
        val editor = tag("message_input")
        editor.performClick().performTextInput("Nothing to keep")
        tag("chat-options-button").performClick()
        waitExists(hasTestTag("chat-options-clear") and isEnabled())
        tag("chat-options-clear").performClick()
        waitGone(hasTestTag("connector-sheet"))
        waitExists(
            hasTestTag("message_input") and hasSetTextAction() and !hasText("Nothing to keep"),
        )
        assertTrue(app.fixture.created.isEmpty())
    }

    @Test
    fun visualizationEditsTheSameDraftAndRestoresTheCaretWithoutSending() {
        val app = startDraftApp()
        text("New Message").performClick()
        waitExists(hasTestTag("chat-options-button") and isEnabled())
        val editor = tag("message_input")
        editor.performClick().performTextInput("Quarterly results")
        editor.performTextInputSelection(TextRange(4))
        tag("chat-options-button").performClick()
        waitExists(hasText("Visualization") and isEnabled())
        text("Visualization").performScrollTo().performClick()
        waitExists(hasText("Report"))
        val inSheet = inTag("connector-sheet")
        node(hasText("Report") and inSheet).performScrollTo().performClick().assertIsSelected()
        node(hasText("Line chart") and inSheet).performScrollTo().performClick().assertIsOn()
        dismissSheet()
        waitGone(hasTestTag("connector-sheet"))
        assertDraftPreserved(editor, "Quarterly results", TextRange(4))
        text("Report · Line chart").performClick()
        waitExists(hasText("No preference"))
        text("No preference").performScrollTo().performClick()
        node(hasText("Line chart") and inSheet).performScrollTo().assertIsOn()
        node(hasContentDescription("Back") and inSheet).performClick()
        waitGone(hasTestTag("connector-sheet"))
        text("Line chart").assertIsDisplayed()
        desc("Clear selections").performClick()
        text("Line chart").assertDoesNotExist()
        assertDraftPreserved(editor, "Quarterly results", TextRange(4))
        assertTrue(app.fixture.created.isEmpty())
    }

    @Test
    fun visualizationRemainsAvailableWhileTheModelMarkStaysHidden() {
        val _ = startDraftApp {
            it.modelFixture.onlyAuto = true
            it.modelFixture.selectAutoElsewhere()
        }
        compose.activityRule.scenario.recreate()
        waitExists(hasText("Personal chat"))
        text("New Message").performClick()
        waitExists(hasTestTag("chat-options-button") and isEnabled())
        tag("message_input").performClick()
        waitGone(hasTestTag("composer-model"))
        tag("chat-options-button").performClick()
        waitExists(hasTestTag("chat-options-files") and isEnabled())
        waitGone(hasTestTag("chat-options-model"))
        text(str(R.string.chat_options_title)).assertIsDisplayed()
        text(str(R.string.visualization_title)).assertIsEnabled()
    }

    private inline fun <reified A : DraftModelRootApplication> startApp(
        releaseSend: Boolean = false,
        configure: (A) -> Unit = {},
    ): A =
        (compose.activity.application as A).also { app ->
            cleanupApplication = app
            configure(app)
            app.contextGate.countDown()
            if (releaseSend) app.sendGate.countDown()
        }

    private fun startDraftApp(
        releaseSend: Boolean = false,
        configure: (DraftModelRootApplication) -> Unit = {},
    ): DraftModelRootApplication = startApp(releaseSend, configure)

    private fun assertDraftPreserved(
        editor: SemanticsNodeInteraction,
        text: String,
        range: TextRange,
    ) {
        editor.assertTextContains(text).assertIsFocused()
        assertEquals(range, editor.selectionRange())
    }

    private fun inTag(name: String) = hasAnyAncestor(hasTestTag(name))

    private fun modelPickerBack() =
        node(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("model-picker")))
}

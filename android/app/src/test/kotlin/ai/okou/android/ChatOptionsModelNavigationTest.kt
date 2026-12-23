package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.settings.DefaultModelPreference
import ai.okou.android.settings.DefaultModelRecord
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentDialog
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.performClick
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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

@RunWith(RobolectricTestRunner::class)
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
        text("New chat").performClick()
        val trigger = hasTestTag("chat-model-selector") and hasContentDescription("Model, Okou")
        waitExists(trigger)
        compose.onNode(trigger).assertIsNotEnabled()

        val row = hasTestTag("chat-options-model")
        val failure = row and hasText("Okou · Couldn’t load")
        val polite =
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        tag("chat-options-button").performClick()
        waitExists(failure and polite)
        node(failure).assertIsNotEnabled().assertIsDisplayed()
        dismissSheet()
        waitGone(row)

        app.failModels = false
        tag("chat-options-button").performClick()
        waitExists(row and isEnabled())
        compose.onNode(row).assertTextContains("GPT 5.6 Sol")
        compose
            .onNode(
                hasTestTag("chat-model-selector") and hasContentDescription("Model, GPT 5.6 Sol"),
            )
            .assertIsEnabled()
    }

    @Test
    @Config(application = HeldModelDefaultApplication::class)
    fun newChatConfirmsTheDefaultFromItsOwnReadAndPreservesAnExplicitAutoChoice() {
        val app = startApp<HeldModelDefaultApplication>()
        val releasePage = CountDownLatch(1)
        releaseLatches(app.releaseDefault, releasePage) {
            awaitConversation { app.defaultRequested.count == 0L }
            app.modelFixture.beforeCatalogReturn = { releasePage.await() }
            text("New chat").performClick()
            tag("message_input").assertIsDisplayed().performClick()
            compose.onNode(modelMark("GPT 5.6 Sol")).assertDoesNotExist()
            releasePage.countDown()
            val picker = hasTestTag("model-picker")
            waitExists(modelMark("GPT 5.6 Sol") and isEnabled())
            tag("chat-model-selector").performClick()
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
            compose.onNode(modelRow("Okou")).assertIsDisplayed()
            assertTrue(app.modelFixture.writes.isEmpty())
            modelPickerBack().performClick()
            waitGone(picker)
            compose.onNode(modelMark("Okou")).assertIsDisplayed()
        }
    }

    @Test
    fun modelMarkOpensModelDirectlyAndRestoresTheDraftOnBack() {
        val app = startDraftApp()
        text("New chat").performClick()
        val editor = tag("message_input")
        editor.performClick().performTextInput("Model draft")
        editor.performTextInputSelection(TextRange(5))
        waitExists(modelMark("GPT 5.6 Sol") and isEnabled())
        tag("chat-model-selector").performClick()
        waitExists(hasTestTag("model-picker"))
        chooseModel("Claude Sonnet 5")
        modelPickerBack().performClick()
        waitGone(hasTestTag("model-picker"))
        tag("chat-options-files").assertDoesNotExist()
        compose.onNode(modelMark("Claude Sonnet 5") and isEnabled()).assertIsDisplayed()
        assertDraftPreserved(editor, "Model draft", TextRange(5))
        assertEquals(0, app.modelFixture.writes.size)
    }

    @Test
    fun keyboardReturnsToTheEditorWhenTheModelMarkDisappears() {
        val _ = startDraftApp { it.modelFixture.planRestricted = true }
        compose.withKeyboardInput {
            waitExists(hasText("Personal chat"))
            text("New chat").performSemanticsAction(SemanticsActions.OnClick)
            val picker = hasTestTag("model-picker")
            tag("message_input").performClick().assertIsFocused()
            val mark = hasTestTag("chat-model-selector") and isEnabled()
            waitExists(mark)
            compose.onNode(mark).performSemanticsAction(SemanticsActions.OnClick)
            waitExists(picker)
            tag("chat-model-list").performSemanticsAction(SemanticsActions.OnClick)
            val okou = hasText("Okou") and isSelectable()
            waitExists(okou)
            compose.onNode(okou).performSemanticsAction(SemanticsActions.OnClick)
            waitExists(modelRow("Okou"))
            modelPickerBack().performSemanticsAction(SemanticsActions.OnClick)
            waitGone(picker)
            tag("chat-model-selector").assertDoesNotExist()
            tag("message_input").assertIsFocused()
        }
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
            val editor = compose.onNode(input)
            editor.performClick().assertIsFocused().performTextInput("Model draft")
            editor.performTextInputSelection(TextRange(5))

            val mark = hasTestTag("chat-model-selector") and isEnabled()
            waitExists(mark)
            compose.onNode(mark).performClick()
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
            val saveFailure = hasText("Couldn’t confirm the model change for this chat.")
            val inModelPicker = inTag("model-picker")
            tag("chat-model-list").performClick()
            waitExists(choice)
            compose.onNode(choice).performClick()
            waitExists(saveFailure and inModelPicker)
            waitExists(saveFailure and inModelPicker)

            compose.runWithManualClock {
                compose
                    .onNode(
                        hasContentDescription("Drag handle") and
                            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss),
                    )
                    .performSemanticsAction(SemanticsActions.Dismiss)
                advance(500)
                tag("model-picker").assertDoesNotExist()
                compose
                    .onNode(saveFailure and hasAnyAncestor(hasTestTag("conversation_feedback")))
                    .assertIsDisplayed()
                compose.onAllNodes(saveFailure).assertCountEquals(1)
            }
            compose.onNode(modelMark("Okou")).assertIsDisplayed()
            assertDraftPreserved(editor, "Model draft", TextRange(5))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCenteredModelDialogSeparatesOutsideDismissFromSystemBack() {
        val _ = startDraftApp(releaseSend = true)
        val input = hasTestTag("message_input") and isEnabled()
        waitExists(input)
        val editor = compose.onNode(input)
        editor.performClick().assertIsFocused().performTextInput("Wide model")
        editor.performTextInputSelection(TextRange(4))

        val mark = hasTestTag("chat-model-selector") and isEnabled()
        waitExists(mark)
        compose.onNode(mark).performClick()
        val row = hasTestTag("chat-model-list") and isEnabled()
        waitExists(row)
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        compose.onNode(row).performClick()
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
    fun chatOptionsHeadingsAndRowsAlignAtSixteenDpInset() {
        val _ = startDraftApp()
        text("New chat").performClick()
        waitExists(hasTestTag("chat-options-button") and isEnabled())
        tag("chat-options-button").performClick()
        waitExists(hasTestTag("chat-options-model") and isEnabled())

        val settingsHeading = str(R.string.chat_options_settings)
        val heading = text(settingsHeading).assertIsDisplayed().bounds()
        val modelRow = tag("chat-options-model").assertIsDisplayed().bounds()
        val modelLabel = text(str(R.string.chat_options_model), useUnmergedTree = true).bounds()
        // ChatOptionsHeading has 16dp start inset, matching ConnectorOptionRow's 16dp start padding
        // before its 20dp leading icon + 12dp gap (= 48dp text start).
        assertEquals(16.dp, heading.left - modelRow.left)
        assertEquals(48.dp, modelLabel.left - modelRow.left)
        assertTrue((modelRow.bottom - modelRow.top) >= 56.dp)
    }

    @Test
    fun chatOptionsHidesConversationSettingsWhenNoSelectableModelIsAvailable() {
        val _ = startDraftApp {
            it.modelFixture.onlyAuto = true
            it.modelFixture.selectAutoElsewhere()
        }
        recreate()
        waitExists(hasText("Personal chat"))
        text("New chat").performClick()
        waitExists(hasTestTag("chat-options-button") and isEnabled())
        tag("chat-options-button").performClick()
        waitExists(hasTestTag("chat-options-files") and isEnabled())
        waitGone(hasTestTag("chat-options-model"))
        text(str(R.string.chat_options_settings)).assertDoesNotExist()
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

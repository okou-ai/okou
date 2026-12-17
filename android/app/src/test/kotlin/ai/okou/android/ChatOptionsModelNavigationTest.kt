package ai.okou.android

import ai.okou.android.api.generated.DefaultModelPreference
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.settings.DefaultModelRecord
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentDialog
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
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
        // A settings write can confirm Auto before the first periodic preference read.
        defaultModelStore.save(
            WorkspaceIdentity(BuildConfig.API_ORIGIN, "user-a", "session-a", "org-a"),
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
    fun failedCatalogAnnouncesTheErrorBesideCachedAutoAndRecoversOnReopen() {
        val app = compose.activity.application as CachedAutoModelApplication
        cleanupApplication = app
        app.contextGate.countDown()
        compose.onNodeWithText("New chat").performClick()
        val trigger = hasTestTag("chat-model-selector") and hasContentDescription("Model, Okou")
        compose.waitUntilExactlyOneExists(trigger, 8_000)
        compose.onNode(trigger).assertIsNotEnabled()

        val row = hasTestTag("chat-options-model")
        val failure = row and hasText("Okou · Couldn’t load")
        val polite =
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        compose.onNodeWithTag("chat-options-button").performClick()
        compose.waitUntilExactlyOneExists(failure and polite, 8_000)
        compose.onNode(failure).assertIsNotEnabled().assertIsDisplayed()
        compose
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitUntilDoesNotExist(row, 8_000)

        app.failModels = false
        compose.onNodeWithTag("chat-options-button").performClick()
        compose.waitUntilExactlyOneExists(row and isEnabled(), 8_000)
        compose.onNode(row).assertTextContains("Okou")
        compose.onNode(trigger).assertIsEnabled()
    }

    @Test
    @Config(application = HeldModelDefaultApplication::class)
    fun unknownDefaultIsNotAutoAndAnExplicitAutoChoiceSurvivesTheLateDefault() {
        val app = compose.activity.application as HeldModelDefaultApplication
        cleanupApplication = app
        app.contextGate.countDown()
        try {
            // The list reads the member default. Let New Chat load its choices independently.
            awaitConversation { app.defaultRequested.count == 0L }
            app.modelFixture.beforeCatalogReturn = null
            compose.onNodeWithText("New chat").performClick()
            compose.onNodeWithTag("message_input").assertIsDisplayed()
            compose.onNodeWithTag("chat-options-button").performClick()
            val row = hasTestTag("chat-options-model")
            compose.waitUntilExactlyOneExists(row and isEnabled(), 8_000)
            compose.onNodeWithTag("chat-model-selector").assertDoesNotExist()
            compose.onNode(row and hasText("Okou")).assertDoesNotExist()
            compose.onNode(row).performClick()
            val picker = hasTestTag("model-picker")
            compose.waitUntilExactlyOneExists(picker, 8_000)
            val auto = compose.onNode(hasText("Okou") and hasAnyAncestor(picker))
            auto.assertIsNotSelected().performClick().assertIsSelected()

            val defaults = compose.runOnIdle {
                val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
                checkNotNull(session.uiState.value.ready).settings.defaultModel
            }
            app.releaseDefault.countDown()
            awaitConversation {
                defaults.state.value.record?.confirmed?.selectedModel == "gpt-test"
            }
            auto.assertIsSelected()
            compose.onNode(hasContentDescription("Back") and hasAnyAncestor(picker)).performClick()
            compose.onNode(row).assertTextContains("Okou")
            compose
                .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
            compose
                .onNode(hasTestTag("chat-model-selector") and hasContentDescription("Model, Okou"))
                .assertIsDisplayed()
        } finally {
            app.releaseDefault.countDown()
        }
    }

    @Test
    fun newChatTitleOpensModelDirectlyAndRestoresTheDraftOnBack() {
        val app = compose.activity.application as DraftModelRootApplication
        cleanupApplication = app
        app.contextGate.countDown()
        compose.onNodeWithText("New chat").performClick()
        val trigger = hasTestTag("chat-model-selector") and isEnabled()
        compose.waitUntilExactlyOneExists(
            trigger and hasContentDescription("Model, GPT 5.6 Sol"),
            8_000,
        )
        val editor = compose.onNodeWithTag("message_input")
        editor.performClick().performTextInput("Model draft")
        editor.performTextInputSelection(TextRange(5))
        compose.onNode(trigger).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("model-picker"), 8_000)
        compose.onNodeWithText("Claude Sonnet 5").performClick()
        compose
            .onNode(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("model-picker")))
            .performClick()
        compose.waitUntilDoesNotExist(hasTestTag("model-picker"), 8_000)
        compose.onNodeWithTag("chat-options-model").assertDoesNotExist()
        compose
            .onNode(trigger and hasContentDescription("Model, Claude Sonnet 5"))
            .assertIsDisplayed()
        compose
            .onNode(
                hasText("Claude Sonnet 5") and hasAnyAncestor(hasTestTag("chat-model-selector")),
                useUnmergedTree = true,
            )
            .assertIsDisplayed()
        editor.assertTextContains("Model draft").assertIsFocused()
        assertEquals(
            TextRange(5),
            editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        assertEquals(0, app.modelFixture.writes.size)
    }

    @Test
    fun keyboardReturnsToTheModelButtonOrChatOptionsIfTheButtonDisappears() {
        val app = compose.activity.application as DraftModelRootApplication
        cleanupApplication = app
        app.modelFixture.planRestricted = true
        app.contextGate.countDown()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            compose.waitUntilExactlyOneExists(hasText("Personal chat"), 8_000)
            compose.onNodeWithText("New chat").performSemanticsAction(SemanticsActions.OnClick)
            val trigger = hasTestTag("chat-model-selector")
            val picker = hasTestTag("model-picker")
            compose.waitUntilExactlyOneExists(trigger and isEnabled(), 8_000)
            val button = compose.onNode(trigger)
            fun openModel() {
                button.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                compose.waitUntilExactlyOneExists(picker, 8_000)
            }
            fun closeModel() {
                compose
                    .onNode(hasContentDescription("Back") and hasAnyAncestor(picker))
                    .performSemanticsAction(SemanticsActions.OnClick)
                compose.waitUntilDoesNotExist(picker, 8_000)
            }

            button.performSemanticsAction(SemanticsActions.RequestFocus)
            openModel()
            closeModel()
            openModel()
            compose.onNodeWithText("Okou").performSemanticsAction(SemanticsActions.OnClick)
            closeModel()
            button.assertDoesNotExist()
            compose.onNodeWithTag("chat-options-button").assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun modelBackStaysInSameSheetAndDismissClosesDirectlyWithSnackbarHandoff() {
        val app = compose.activity.application as DraftModelRootApplication
        cleanupApplication = app
        app.contextGate.countDown()
        app.sendGate.countDown()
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
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            compose.waitUntilExactlyOneExists(hasText("Personal chat"), 8_000)
            compose.onNodeWithText("Personal chat").performClick()
            val input = hasTestTag("message_input") and isEnabled()
            compose.waitUntilExactlyOneExists(input, 8_000)
            val editor = compose.onNode(input)
            editor.performClick().assertIsFocused().performTextInput("Model draft")
            editor.performTextInputSelection(TextRange(5))

            val modelRow = hasTestTag("chat-options-model") and isEnabled()
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.waitUntilExactlyOneExists(modelRow, 8_000)
            val sheetDialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
            compose.onNode(modelRow).performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("model-picker"), 8_000)
            compose.runOnIdle { assertSame(sheetDialog, ShadowDialog.getLatestDialog()) }

            // Header Back returns to Chat options in the same sheet and restores row focus.
            compose
                .onNode(
                    hasContentDescription("Back") and hasAnyAncestor(hasTestTag("model-picker")),
                )
                .performClick()
            compose.waitUntil(8_000) {
                compose
                    .onAllNodes(hasTestTag("chat-options-model") and isFocused())
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNode(modelRow).assertIsDisplayed().assertIsFocused()
            compose.runOnIdle { assertSame(sheetDialog, ShadowDialog.getLatestDialog()) }

            // Trigger a save failure, then dismiss Model directly to the composer.
            compose.onNode(modelRow).performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("model-picker"), 8_000)
            val saveFailure = hasText("Couldn’t confirm the model change for this chat.")
            val inModelPicker = hasAnyAncestor(hasTestTag("model-picker"))
            compose.onNodeWithText("GPT 5.6 Sol").performClick()
            compose.waitUntilExactlyOneExists(saveFailure and inModelPicker, 8_000)

            compose.mainClock.autoAdvance = false
            try {
                compose
                    .onNode(
                        hasContentDescription("Drag handle") and
                            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss),
                    )
                    .performSemanticsAction(SemanticsActions.Dismiss)
                compose.mainClock.advanceTimeBy(500)
                compose.onNodeWithTag("model-picker").assertDoesNotExist()
                compose.onNodeWithTag("chat-options-model").assertDoesNotExist()
                compose
                    .onNode(saveFailure and hasAnyAncestor(hasTestTag("conversation_feedback")))
                    .assertIsDisplayed()
                compose.onAllNodes(saveFailure).assertCountEquals(1)
            } finally {
                compose.mainClock.autoAdvance = true
            }
            editor.assertTextContains("Model draft").assertIsFocused()
            compose
                .onNode(hasTestTag("chat-model-selector") and hasContentDescription("Model, Okou"))
                .assertIsDisplayed()
            assertEquals(
                TextRange(5),
                editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
            )
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCenteredModelDialogSeparatesOutsideDismissFromSystemBack() {
        val app = compose.activity.application as DraftModelRootApplication
        cleanupApplication = app
        app.contextGate.countDown()
        app.sendGate.countDown()
        val input = hasTestTag("message_input") and isEnabled()
        compose.waitUntilExactlyOneExists(input, 8_000)
        val editor = compose.onNode(input)
        editor.performClick().assertIsFocused().performTextInput("Wide model")
        editor.performTextInputSelection(TextRange(4))

        val modelRow = hasTestTag("chat-options-model") and isEnabled()
        compose.onNodeWithTag("chat-options-button").performClick()
        compose.waitUntilExactlyOneExists(modelRow, 8_000)
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        compose.onNode(modelRow).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("model-picker"), 8_000)
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }

        // System Back returns to Chat options inside the same centered Dialog.
        compose.runOnIdle { (dialog as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(modelRow, 8_000)
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }

        // Outside click closes Model directly to the composer.
        compose.onNode(modelRow).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("model-picker"), 8_000)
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
            compose.onAllNodesWithTag("model-picker").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag("chat-options-model").assertDoesNotExist()
        editor.assertTextContains("Wide model").assertIsFocused()
        assertEquals(
            TextRange(4),
            editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
    }

    @Test
    fun chatOptionsHeadingsAndRowsAlignAtSixteenDpInsetWithoutConnectors() {
        val app = compose.activity.application as DraftModelRootApplication
        cleanupApplication = app
        app.contextGate.countDown()
        compose.onNodeWithText("New chat").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat-options-button") and isEnabled(), 8_000)
        compose.onNodeWithTag("chat-options-button").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat-options-model") and isEnabled(), 8_000)
        compose.onNodeWithTag("chat-options-connectors").assertDoesNotExist()

        val settingsHeading = compose.activity.getString(R.string.chat_options_settings)
        val heading =
            compose.onNodeWithText(settingsHeading).assertIsDisplayed().getUnclippedBoundsInRoot()
        val modelRow =
            compose
                .onNodeWithTag("chat-options-model")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val modelLabel =
            compose
                .onNodeWithText(
                    compose.activity.getString(R.string.chat_options_model),
                    useUnmergedTree = true,
                )
                .getUnclippedBoundsInRoot()
        // ChatOptionsHeading has 16dp start inset, matching ConnectorOptionRow's 16dp start padding
        // before its 24dp leading icon + 12dp gap (= 52dp text start).
        assertEquals(16.dp, heading.left - modelRow.left)
        assertEquals(52.dp, modelLabel.left - modelRow.left)
        assertTrue((modelRow.bottom - modelRow.top) >= 56.dp)
    }

    @Test
    fun chatOptionsHidesConversationSettingsWhenNoSelectableModelIsAvailable() {
        val app = compose.activity.application as DraftModelRootApplication
        cleanupApplication = app
        app.modelFixture.onlyAuto = true
        app.modelFixture.selectAutoElsewhere()
        app.contextGate.countDown()
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 8_000)
        compose.onNodeWithText("New chat").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat-options-button") and isEnabled(), 8_000)
        compose.onNodeWithTag("chat-options-button").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat-options-files") and isEnabled(), 8_000)
        compose.waitUntilDoesNotExist(hasTestTag("chat-options-model"), 8_000)
        compose.onNodeWithTag("chat-options-connectors").assertDoesNotExist()
        compose
            .onNodeWithText(compose.activity.getString(R.string.chat_options_settings))
            .assertDoesNotExist()
    }
}

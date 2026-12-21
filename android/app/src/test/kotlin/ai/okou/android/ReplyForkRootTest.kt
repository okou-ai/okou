package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.DraftInput
import ai.okou.android.chat.encodeVoiceWav
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class ReplyForkTestApplication : TestOkouApplication() {
    internal val fixture = ComposerApiFixture(simulateHistory = false)
    val readDrafts = CountDownLatch(1)

    override fun onCreate() {
        val disk = Dispatchers.IO.limitedParallelism(1)
        disk.dispatch(EmptyCoroutineContext) { readDrafts.await() }
        journalStore = ComposerJournalStore(this, dispatcher = disk)
        DefaultModelApiFixture(fixture.chats)
        SettingsApiFixture(fixture.chats)
        chatService = fixture.service
        recoveryService = fixture.service
        composerService = fixture.service
        super.onCreate()
    }
}

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h780dp",
    application = ReplyForkTestApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReplyForkRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app
        get() = compose.activity.application as ReplyForkTestApplication

    @After
    fun close() {
        app.readDrafts.countDown()
        val api = app.fixture
        compose.activityRule.scenario.close()
        api.close()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun settingsBackPreviewsTheForkActionWithoutExposingItToInput() {
        app.readDrafts.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        val fork = hasContentDescription("Fork from here")
        compose.waitUntilExactlyOneExists(fork, 10_000)
        val model = hasTestTag("chat-model-selector")
        compose.waitUntilExactlyOneExists(model and isEnabled(), 10_000)
        compose.openChatListSettings()
        val settings = compose.onNodeWithText("Settings").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(settings)
        compose.onNode(hasContentDescription("Copy reply"), useUnmergedTree = true).assertExists()
        compose.onNode(fork, useUnmergedTree = true).assertExists()
        compose.onNode(fork).assertDoesNotExist()
        compose.onNode(model, useUnmergedTree = true).assertExists()
        compose.onNode(model).assertDoesNotExist()
        back.cancel()
        settings.assertIsDisplayed()
        back.assertSlides(settings)
        back.commit()
        compose.onNode(model).assertIsDisplayed()
        compose.onNode(fork).assertIsDisplayed().performClick()
        compose.onNodeWithText("Forked from Personal chat").assertIsDisplayed()
    }

    @Test
    fun forkVoiceDraftCanBePlayedInTheSheet() {
        app.readDrafts.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        val fork = hasContentDescription("Fork from here")
        compose.waitUntilExactlyOneExists(fork, 10_000)
        compose.onNode(fork).performClick()
        compose.onNodeWithText("Fork chat").assertIsDisplayed()
        compose.runOnIdle {
            val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
            val composer = checkNotNull(session.uiState.value.ready).composer
            val key = checkNotNull(composer.replyFork).key
            checkNotNull(composer.addVoice(DraftInput(key), encodeVoiceWav(ShortArray(3200), 3200)))
        }
        val play =
            hasContentDescription(app.getString(R.string.voice_play)) and
                hasAnyAncestor(isDialog()) and
                isEnabled()
        compose.waitUntilExactlyOneExists(play, 10_000)
        compose.onNode(play).assertIsDisplayed()
    }

    @Test
    fun forkUsesSelectedReplyAndStaysWithOriginalDraftUntilOpen() {
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        val fork = hasContentDescription("Fork from here")
        compose.waitUntilExactlyOneExists(hasContentDescription("Copy reply"), 10_000)
        compose.onNode(fork).assertDoesNotExist()
        val editor = hasTestTag("message_input") and hasSetTextAction()
        compose.onNode(editor).performTextInput("Keep my notes")
        app.readDrafts.countDown()
        compose.waitUntilExactlyOneExists(fork, 10_000)
        val card = hasTestTag("chat_input_card")
        val sourceBounds = compose.onNode(card).getUnclippedBoundsInRoot()
        compose.onNode(fork).performClick()
        val sheet = hasAnyAncestor(isDialog())
        compose.onNodeWithText("Fork chat").assertIsDisplayed()
        compose.onNode(hasText("Forked from Personal chat") and sheet).assertIsDisplayed()
        val forkBounds = compose.onNode(card and sheet).getUnclippedBoundsInRoot()
        assertEquals(sourceBounds.left, forkBounds.left)
        assertEquals(sourceBounds.right, forkBounds.right)
        assertTrue(app.fixture.created.isEmpty())
        compose
            .onNode(
                hasContentDescription(app.getString(R.string.voice_record)) and
                    sheet and
                    isEnabled(),
            )
            .assertIsDisplayed()
        compose.onNode(editor and sheet).performTextInput("Try another approach")
        compose.onNode(hasTestTag("chat-options-button") and sheet).performClick()
        val row = hasTestTag("chat-options-model") and isEnabled()
        compose.waitUntilExactlyOneExists(row, 10_000)
        compose.onNode(hasTestTag("chat-options-voice") and isEnabled()).assertIsDisplayed()
        compose.onNode(row).performClick()
        val picker = hasTestTag("model-picker")
        val choice = hasText("Claude Sonnet 5") and hasAnyAncestor(picker)
        compose.waitUntilExactlyOneExists(choice, 10_000)
        compose.onNode(choice).performClick()
        compose
            .onNode(
                SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                    hasAnyAncestor(hasAnyDescendant(picker)),
            )
            .performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitUntilDoesNotExist(picker, 10_000)
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(
            editor and sheet and hasText("Try another approach"),
            10_000,
        )
        val releaseList = CountDownLatch(1)
        app.fixture.beforeListReturn = { if (it) releaseList.await() }
        val send = hasContentDescription("Send")
        try {
            compose.onNode(send and sheet).performClick()
            compose.waitUntilExactlyOneExists(hasText("New chat created"), 10_000)
            val wire = app.fixture.created.single()
            assertEquals(JsonPrimitive(HISTORY_RUN), wire["sourceRunId"])
            assertEquals(JsonPrimitive("output"), wire["sourceEventId"])
            assertEquals(JsonPrimitive("Try another approach"), wire["prompt"])
            assertEquals(JsonPrimitive("claude-test"), wire["model"])
            compose.onNode(editor).assertTextContains("Keep my notes")
            compose.onNodeWithText("Native history reply").assertIsDisplayed()
            compose.onNodeWithText("Open").performClick()
            compose.waitUntilExactlyOneExists(hasText("Try another approach"), 10_000)
            val mic = hasContentDescription(app.getString(R.string.voice_record)) and isEnabled()
            compose.onNode(mic).assertIsDisplayed()
            compose.onNode(editor).performTextInput("Follow up")
            compose.onNode(send).assertIsNotEnabled()
        } finally {
            releaseList.countDown()
        }
        compose.waitUntilExactlyOneExists(send and isEnabled(), 10_000)
        compose.onNode(editor).assertTextContains("Follow up")
        assertEquals(1, app.fixture.inputs.size)
    }

    @Test
    fun phoneChatExitRetainsTopBarChromeAndReplyForkIcon() {
        app.readDrafts.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        val fork = hasContentDescription("Fork from here")
        val model = hasTestTag("chat-model-selector")
        val modelSubtitle = hasContentDescription("Model, Okou")
        val actions = hasContentDescription("Chat actions")
        compose.waitUntilExactlyOneExists(fork, 10_000)
        compose.waitUntilExactlyOneExists(model and isEnabled(), 10_000)
        compose.onNode(modelSubtitle, useUnmergedTree = true).assertExists()
        compose.onNode(actions).assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        try {
            compose.onNode(hasContentDescription("Back")).performClick()
            compose.mainClock.advanceTimeBy(32)
            compose.waitForIdle()
            // Keep top-bar chrome and reply fork action visually intact during exit,
            // while removing them from merged semantics so the exiting page stays inert.
            compose.onNode(model, useUnmergedTree = true).assertExists()
            compose.onNode(modelSubtitle, useUnmergedTree = true).assertExists()
            compose.onNode(actions, useUnmergedTree = true).assertExists()
            compose.onNode(fork, useUnmergedTree = true).assertExists()
            compose.onNode(model).assertDoesNotExist()
            compose.onNode(actions).assertDoesNotExist()
            compose.onNode(fork).assertDoesNotExist()
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNode(hasTestTag("chat_list")).assertIsDisplayed()
        compose.onNode(hasTestTag("conversation"), useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun outsideTapInForkSheetDismissesMentionSuggestionPopup() {
        app.readDrafts.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        val fork = hasContentDescription("Fork from here")
        compose.waitUntilExactlyOneExists(fork, 10_000)
        compose.onNode(fork).performClick()

        val sheet = hasAnyAncestor(isDialog())
        val editor = hasTestTag("message_input") and hasSetTextAction() and sheet
        compose.waitUntilExactlyOneExists(editor, 10_000)
        compose.onNode(editor).performTextInput("@")

        val popup = hasTestTag("composer-mention-popup")
        compose.waitUntilExactlyOneExists(popup, 10_000)

        // Tapping the sheet header outside the composer card dismisses the suggestion popup.
        compose.onNode(hasText("Forked from Personal chat") and sheet).performClick()
        compose.waitUntilDoesNotExist(popup, 10_000)
        compose.onNodeWithText("Fork chat").assertIsDisplayed()
        compose.onNode(editor).assertTextContains("@")
    }
}

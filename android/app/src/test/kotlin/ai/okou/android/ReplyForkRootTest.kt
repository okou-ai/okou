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
internal class ReplyForkRootTest : MainActivityComposeFixture {
    @get:Rule override val compose = createAndroidComposeRule<MainActivity>()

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
        waitExists(hasText("Personal chat"))
        text("Personal chat").performClick()
        val fork = hasContentDescription("Fork from here")
        waitExists(fork)
        val model = hasTestTag("chat-model-selector")
        waitExists(model and isEnabled())
        compose.openChatListSettings()
        val settings = text("Settings").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(settings)
        desc("Copy reply", useUnmergedTree = true).assertExists()
        node(fork, useUnmergedTree = true).assertExists()
        node(fork).assertDoesNotExist()
        node(model, useUnmergedTree = true).assertExists()
        node(model).assertDoesNotExist()
        back.cancel()
        settings.assertIsDisplayed()
        back.assertSlides(settings)
        back.commit()
        node(model).assertIsDisplayed()
        node(fork).assertIsDisplayed().performClick()
        text("Forked from Personal chat").assertIsDisplayed()
    }

    @Test
    fun forkVoiceDraftCanBePlayedInTheSheet() {
        app.readDrafts.countDown()
        waitExists(hasText("Personal chat"))
        text("Personal chat").performClick()
        val fork = hasContentDescription("Fork from here")
        waitExists(fork)
        node(fork).performClick()
        text("Fork chat").assertIsDisplayed()
        compose.runOnIdle {
            val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
            val composer = checkNotNull(session.uiState.value.ready).composer
            val key = checkNotNull(composer.replyFork).key
            checkNotNull(composer.addVoice(DraftInput(key), encodeVoiceWav(ShortArray(3200), 3200)))
        }
        val play =
            hasContentDescription(str(R.string.voice_play)) and
                hasAnyAncestor(isDialog()) and
                isEnabled()
        waitExists(play)
        node(play).assertIsDisplayed()
    }

    @Test
    fun forkUsesSelectedReplyAndStaysWithOriginalDraftUntilOpen() {
        waitExists(hasText("Personal chat"))
        text("Personal chat").performClick()
        val fork = hasContentDescription("Fork from here")
        waitDesc("Copy reply")
        node(fork).assertDoesNotExist()
        val editor = hasTestTag("message_input") and hasSetTextAction()
        node(editor).performTextInput("Keep my notes")
        app.readDrafts.countDown()
        waitExists(fork)
        val card = hasTestTag("chat_input_card")
        val sourceBounds = node(card).getUnclippedBoundsInRoot()
        node(fork).performClick()
        val sheet = hasAnyAncestor(isDialog())
        text("Fork chat").assertIsDisplayed()
        node(hasText("Forked from Personal chat") and sheet).assertIsDisplayed()
        val forkBounds = node(card and sheet).getUnclippedBoundsInRoot()
        assertEquals(sourceBounds.left, forkBounds.left)
        assertEquals(sourceBounds.right, forkBounds.right)
        assertTrue(app.fixture.created.isEmpty())
        node(hasContentDescription(str(R.string.voice_record)) and sheet and isEnabled())
            .assertIsDisplayed()
        node(editor and sheet).performTextInput("Try another approach")
        node(hasTestTag("chat-options-button") and sheet).performClick()
        val row = hasTestTag("chat-options-model") and isEnabled()
        waitExists(row)
        node(hasTestTag("chat-options-voice") and isEnabled()).assertIsDisplayed()
        node(row).performClick()
        val picker = hasTestTag("model-picker")
        val choice = hasText("Claude Sonnet 5") and hasAnyAncestor(picker)
        waitExists(choice)
        node(choice).performClick()
        node(
                SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                    hasAnyAncestor(hasAnyDescendant(picker)),
            )
            .performSemanticsAction(SemanticsActions.Dismiss)
        waitGone(picker)
        recreate()
        waitExists(editor and sheet and hasText("Try another approach"))
        val releaseList = CountDownLatch(1)
        app.fixture.beforeListReturn = { if (it) releaseList.await() }
        val send = hasContentDescription("Send")
        releaseLatches(releaseList) {
            node(send and sheet).performClick()
            waitExists(hasText("New chat created"))
            val wire = app.fixture.created.single()
            assertEquals(JsonPrimitive(HISTORY_RUN), wire["sourceRunId"])
            assertEquals(JsonPrimitive("output"), wire["sourceEventId"])
            assertEquals(JsonPrimitive("Try another approach"), wire["prompt"])
            assertEquals(JsonPrimitive("claude-test"), wire["model"])
            node(editor).assertTextContains("Keep my notes")
            text("Native history reply").assertIsDisplayed()
            text("Open").performClick()
            waitExists(hasText("Try another approach"))
            val mic = hasContentDescription(str(R.string.voice_record)) and isEnabled()
            node(mic).assertIsDisplayed()
            node(editor).performTextInput("Follow up")
            node(send).assertIsNotEnabled()
        }
        waitExists(send and isEnabled())
        node(editor).assertTextContains("Follow up")
        assertEquals(1, app.fixture.inputs.size)
    }

    @Test
    fun phoneChatExitRetainsTopBarChromeAndReplyForkIcon() {
        app.readDrafts.countDown()
        waitExists(hasText("Personal chat"))
        text("Personal chat").performClick()
        val fork = hasContentDescription("Fork from here")
        val model = hasTestTag("chat-model-selector")
        val modelSubtitle = hasContentDescription("Model, Okou")
        val actions = hasContentDescription("Chat actions")
        waitExists(fork)
        waitExists(model and isEnabled())
        node(modelSubtitle, useUnmergedTree = true).assertExists()
        node(actions).assertIsDisplayed()

        compose.runWithManualClock {
            desc("Back").performClick()
            advance(32)
            compose.waitForIdle()
            // Keep top-bar chrome and reply fork action visually intact during exit,
            // while removing them from merged semantics so the exiting page stays inert.
            node(model, useUnmergedTree = true).assertExists()
            node(modelSubtitle, useUnmergedTree = true).assertExists()
            node(actions, useUnmergedTree = true).assertExists()
            node(fork, useUnmergedTree = true).assertExists()
            node(model).assertDoesNotExist()
            node(actions).assertDoesNotExist()
            node(fork).assertDoesNotExist()
            advance(300)
            compose.waitForIdle()
        }
        tag("chat_list").assertIsDisplayed()
        tag("conversation", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun outsideTapInForkSheetDismissesMentionSuggestionPopup() {
        app.readDrafts.countDown()
        waitExists(hasText("Personal chat"))
        text("Personal chat").performClick()
        val fork = hasContentDescription("Fork from here")
        waitExists(fork)
        node(fork).performClick()

        val sheet = hasAnyAncestor(isDialog())
        val editor = hasTestTag("message_input") and hasSetTextAction() and sheet
        waitExists(editor)
        node(editor).performTextInput("@")

        val popup = hasTestTag("composer-mention-popup")
        waitExists(popup)

        // Tapping the sheet header outside the composer card dismisses the suggestion popup.
        node(hasText("Forked from Personal chat") and sheet).performClick()
        waitGone(popup)
        text("Fork chat").assertIsDisplayed()
        node(editor).assertTextContains("@")
    }
}

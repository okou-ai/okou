package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.DraftInput
import ai.okou.android.chat.encodeVoiceWav
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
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
        runAllCleanups({ closeAndDrainReadyJobs() }, { api.close() })
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun settingsBackPreviewsTheForkActionWithoutExposingItToInput() {
        app.readDrafts.countDown()
        waitExists(hasText("Personal chat"))
        text("Personal chat").performClick()
        val fork = hasContentDescription("More reply actions")
        waitExists(fork)
        val actions = hasContentDescription("Chat actions")
        waitExists(actions)
        compose.openChatListSettings()
        val settings = text("Settings").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(settings)
        desc("Copy reply", useUnmergedTree = true).assertExists()
        node(fork, useUnmergedTree = true).assertExists()
        node(fork).assertDoesNotExist()
        node(actions, useUnmergedTree = true).assertExists()
        node(actions).assertDoesNotExist()
        back.cancel()
        settings.assertIsDisplayed()
        back.assertSlides(settings)
        back.commit()
        node(actions).assertIsDisplayed()
        node(fork).assertIsDisplayed().performClick()
        text("Fork from here").performClick()
        text("Forked from Personal chat").assertIsDisplayed()
    }

    /** A clip that failed to upload offers to try again instead of playing. */
    private fun acceptUploads() {
        val chats = app.fixture.chats
        val upload = chats.server.url("/put/voice")
        val meta =
            """"id":"$CHAT_EVENT","filename":"voice.wav","contentType":"audio/wav","size":6444,"url":"/artifacts/66666666666646668666666666666666.wav""""
        val respond = chats.commandResponse
        chats.commandResponse = { request ->
            when (request.path) {
                "/api/uploads/prepare" ->
                    jsonResponse("""{$meta,"uploadUrl":"$upload","uploadHeaders":{}}""")
                "/put/voice" -> jsonResponse("")
                "/api/uploads/complete" -> jsonResponse("{$meta}")
                else -> respond(request)
            }
        }
    }

    @Test
    fun forkVoiceDraftCanBePlayedInTheSheet() {
        app.readDrafts.countDown()
        waitExists(hasText("Personal chat"))
        text("Personal chat").performClick()
        val fork = hasContentDescription("More reply actions")
        waitExists(fork)
        node(fork).performClick()
        text("Fork from here").performClick()
        text("Fork chat").assertIsDisplayed()
        acceptUploads()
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
        val fork = hasContentDescription("More reply actions")
        waitDesc("Copy reply")
        node(fork).assertDoesNotExist()
        val editor = hasTestTag("message_input") and hasSetTextAction()
        node(editor).performTextInput("Keep my notes")
        app.readDrafts.countDown()
        waitExists(fork)
        val card = hasTestTag("chat_input_card")
        val sourceBounds = node(card).bounds()
        node(fork).performClick()
        text("Fork from here").performClick()
        val sheet = hasAnyAncestor(isDialog())
        text("Fork chat").assertIsDisplayed()
        node(hasText("Forked from Personal chat") and sheet).assertIsDisplayed()
        val forkBounds = node(card and sheet).bounds()
        assertEquals(sourceBounds.left, forkBounds.left)
        assertEquals(sourceBounds.right, forkBounds.right)
        assertTrue(app.fixture.created.isEmpty())
        node(hasContentDescription(str(R.string.voice_record)) and sheet and isEnabled())
            .assertIsDisplayed()
        node(editor and sheet).performTextInput("Try another approach")
        val model = hasTestTag("composer-model") and sheet and isEnabled()
        waitExists(model)
        node(model).performClick()
        val picker = hasTestTag("model-picker")
        val row = hasTestTag("chat-model-list") and isEnabled()
        waitExists(row)
        node(row).performClick()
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
        val fork = hasContentDescription("More reply actions")
        val actions = hasContentDescription("Chat actions")
        waitExists(fork)
        node(actions).assertIsDisplayed()

        compose.runWithManualClock {
            desc("Back").performClick()
            advance(32)
            compose.waitForIdle()
            // Keep top-bar chrome and reply fork action visually intact during exit,
            // while removing them from merged semantics so the exiting page stays inert.
            node(actions, useUnmergedTree = true).assertExists()
            node(fork, useUnmergedTree = true).assertExists()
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
        val fork = hasContentDescription("More reply actions")
        waitExists(fork)
        node(fork).performClick()
        text("Fork from here").performClick()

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

    private fun openPersonalChatWithFork(openFork: Boolean = false): SemanticsMatcher {
        app.readDrafts.countDown()
        waitExists(hasText("Personal chat"))
        text("Personal chat").performClick()
        val fork = hasContentDescription("Fork from here")
        waitExists(fork)
        if (openFork) node(fork).performClick()
        return fork
    }
}

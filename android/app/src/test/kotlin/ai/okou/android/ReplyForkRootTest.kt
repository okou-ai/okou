package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.feature.composer.R as ComposerR
import ai.okou.android.feature.conversation.R as ConversationR
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonPrimitive
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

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

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h780dp",
    application = ReplyForkTestApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ReplyForkRootTest : MainActivityFixture() {

    private val app
        get() = compose.activity.application as ReplyForkTestApplication

    private fun openChatForFork(): SemanticsMatcher {
        app.readDrafts.countDown()
        awaitLabel("Personal chat").performClick()
        return hasContentDescription("More reply actions")
    }

    @After
    fun close() {
        app.readDrafts.countDown()
        val api = app.fixture
        runAllCleanups({ closeAndDrainReadyJobs() }, { api.close() })
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun settingsBackPreviewsTheForkActionWithoutExposingItToInput() {
        val fork = openChatForFork()
        waitExists(fork)
        val actions = hasContentDescription("Chat actions")
        waitExists(actions)
        compose.openChatListSettings()
        val settings = text("Settings").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(settings)
        assertExists(desc("Copy reply", useUnmergedTree = true), unmergedNode(fork))
        node(fork).assertDoesNotExist()
        unmergedNode(actions).assertExists()
        node(actions).assertDoesNotExist()
        back.cancel()
        settings.assertIsDisplayed()
        back.assertSlides(settings)
        back.commit()
        node(actions).assertIsDisplayed()
        node(fork).assertDisplayedAndClick()
        text("Fork from here").clickAndExpect { assertDisplayed("Forked from Personal chat") }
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
                    """{$meta,"uploadUrl":"$upload","uploadHeaders":{}}""".toJsonResponse()
                "/put/voice" -> "".toJsonResponse()
                "/api/uploads/complete" -> "{$meta}".toJsonResponse()
                else -> respond(request)
            }
        }
    }

    @Test
    fun forkVoiceDraftCanBePlayedInTheSheet() {
        val fork = openChatForFork()
        waitExists(fork)
        clickThrough(node(fork), text("Fork from here"))
        assertDisplayed("Fork chat")
        acceptUploads()
        compose.runOnIdle {
            val session = compose.activity.sessionModel()
            val composer = checkNotNull(session.uiState.value.ready).composer
            val key = checkNotNull(composer.replyFork).key
            checkNotNull(composer.addVoice(DraftInput(key), encodeVoiceWav(ShortArray(3200), 3200)))
        }
        val play =
            hasContentDescription(str(ConversationR.string.voice_play)) and
                hasAnyAncestor(isDialog()) and
                isEnabled()
        awaitMatch(play).assertIsDisplayed()
    }

    @Test
    fun forkUsesSelectedReplyAndStaysWithOriginalDraftUntilOpen() {
        awaitLabel("Personal chat").performClick()
        val fork = hasContentDescription("More reply actions")
        waitDesc("Copy reply")
        node(fork).assertDoesNotExist()
        val editor = hasTestTag("message_input") and hasSetTextAction()
        node(editor).performTextInput("Keep my notes")
        app.readDrafts.signalAndAwait { waitExists(fork) }
        val card = hasTestTag("chat_input_card")
        val sourceBounds = node(card).bounds()
        clickThrough(node(fork), text("Fork from here"))
        val sheet = hasAnyAncestor(isDialog())
        assertDisplayed(text("Fork chat"), node(hasText("Forked from Personal chat") and sheet))
        val forkBounds = node(card and sheet).bounds()
        assertEquals(sourceBounds.left, forkBounds.left)
        assertEquals(sourceBounds.right, forkBounds.right)
        assertTrue(app.fixture.created.isEmpty())
        node(hasContentDescription(str(ComposerR.string.voice_record)) and sheet and isEnabled())
            .assertIsDisplayed()
        node(editor and sheet).performTextInput("Try another approach")
        val model = hasTestTag("composer-model") and sheet and isEnabled()
        awaitMatch(model).performClick()
        val picker = hasTestTag("model-picker")
        awaitMatch(hasTestTag("chat-model-list") and isEnabled()).performClick()
        awaitMatch(hasText("Claude Sonnet 5") and hasAnyAncestor(picker)).performClick()
        val matcher =
            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                hasAnyAncestor(hasAnyDescendant(picker))
        node(matcher).performSemanticsAction(SemanticsActions.Dismiss)
        waitGone(picker)
        recreate()
        waitExists(editor and sheet and hasText("Try another approach"))
        val releaseList = CountDownLatch(1)
        app.fixture.beforeListReturn = { if (it) releaseList.await() }
        val send = hasContentDescription("Send")
        releaseLatches(releaseList) {
            node(send and sheet).clickAndExpect { waitExists(hasText("New chat created")) }
            val wire = app.fixture.created.single()
            assertEquals(JsonPrimitive(HISTORY_RUN), wire["sourceRunId"])
            assertEquals(JsonPrimitive("output"), wire["sourceEventId"])
            assertEquals(JsonPrimitive("Try another approach"), wire["prompt"])
            assertEquals(JsonPrimitive("claude-test"), wire["model"])
            node(editor).assertTextContains("Keep my notes")
            assertDisplayed("Native history reply")
            text("Open").clickAndExpect { waitExists(hasText("Try another approach")) }
            val mic = hasContentDescription(str(ComposerR.string.voice_record)) and isEnabled()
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
        val fork = openChatForFork()
        val actions = hasContentDescription("Chat actions")
        waitExists(fork)
        node(actions).assertIsDisplayed()

        compose.runWithManualClock {
            clickBack()
            advanceAndSettle(32)
            // Keep top-bar chrome and reply fork action visually intact during exit,
            // while removing them from merged semantics so the exiting page stays inert.
            assertExists(unmergedNode(actions), unmergedNode(fork))
            assertMissing(node(actions), node(fork))
            advanceAndSettle(300)
        }
        assertDisplayedWithout(tag("chat_list"), unmergedTag("conversation"))
    }

    @Test
    fun outsideTapInForkSheetDismissesMentionSuggestionPopup() {
        val fork = openChatForFork()
        waitExists(fork)
        clickThrough(node(fork), text("Fork from here"))

        val sheet = hasAnyAncestor(isDialog())
        val editor = hasTestTag("message_input") and hasSetTextAction() and sheet
        awaitMatch(editor).performTextInput("@")

        val popup = hasTestTag("composer-mention-popup")
        waitExists(popup)

        // Tapping the sheet header outside the composer card dismisses the suggestion popup.
        node(hasText("Forked from Personal chat") and sheet).clickAndExpect { waitGone(popup) }
        assertDisplayed("Fork chat")
        node(editor).assertTextContains("@")
    }
}

package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
        SettingsApiFixture(fixture.chats).enabledFeatureSwitches = listOf("chatThreadFork")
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
        compose.openChatListSettings()
        val settings = compose.onNodeWithText("Settings").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.assertShrinks(settings)
        compose.onNode(hasContentDescription("Copy reply"), useUnmergedTree = true).assertExists()
        compose.onNode(fork, useUnmergedTree = true).assertExists()
        compose.onNode(fork).assertDoesNotExist()
        back.cancel()
        settings.assertIsDisplayed()
        back.assertShrinks(settings)
        back.commit()
        compose.onNode(fork).assertIsDisplayed().performClick()
        compose.onNodeWithText("Forked from Personal chat").assertIsDisplayed()
    }

    @Test
    fun forkUsesSelectedReplyAndStaysWithOriginalDraftUntilOpen() {
        val session = compose.runOnIdle {
            ViewModelProvider(compose.activity)[SessionModel::class.java]
        }
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        val fork = hasContentDescription("Fork from here")
        compose.waitUntilExactlyOneExists(hasContentDescription("Copy reply"), 10_000)
        compose.waitUntil(10_000) {
            session.uiState.value.ready?.settings?.conversationSwitches?.value?.fork == true
        }
        compose.onNode(fork).assertDoesNotExist()
        val editor = hasTestTag("message_input") and hasSetTextAction()
        compose.onNode(editor).performTextInput("Keep my notes")
        app.readDrafts.countDown()
        compose.waitUntilExactlyOneExists(fork, 10_000)
        compose.onNode(fork).performClick()
        val sheet = hasAnyAncestor(isDialog())
        compose.onNodeWithText("Forked from Personal chat").assertIsDisplayed()
        assertTrue(app.fixture.created.isEmpty())
        compose.onNode(editor and sheet).performTextInput("Try another approach")
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(
            editor and sheet and hasText("Try another approach"),
            10_000,
        )
        compose.onNode(hasContentDescription("Send") and sheet).performClick()
        compose.waitUntilExactlyOneExists(hasText("New chat created"), 10_000)
        val wire = app.fixture.created.single()
        assertEquals(JsonPrimitive(HISTORY_RUN), wire["sourceRunId"])
        assertEquals(JsonPrimitive("output"), wire["sourceEventId"])
        assertEquals(JsonPrimitive("Try another approach"), wire["prompt"])
        compose.onNode(editor).assertTextContains("Keep my notes")
        compose.onNodeWithText("Native history reply").assertIsDisplayed()
        compose.onNodeWithText("Open").performClick()
        compose.waitUntilExactlyOneExists(hasText("Try another approach"), 10_000)
    }
}

package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.test.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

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
}

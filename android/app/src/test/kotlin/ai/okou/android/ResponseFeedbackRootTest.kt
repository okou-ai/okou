package ai.okou.android

import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ResponseFeedback
import ai.okou.android.chat.ResponseFeedbackService
import ai.okou.android.designsystem.foundations.okouColors
import androidx.compose.ui.test.*
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

class FeedbackStorageApplication : ChatListApplication() {
    @Volatile var beforeRead: () -> Unit = {}
    @Volatile var beforeWrite: () -> Unit = {}

    internal override fun createResponseFeedback(
        identity: WorkspaceIdentity,
    ): ResponseFeedbackService {
        val local = super.createResponseFeedback(identity)
        return object : ResponseFeedbackService {
            override suspend fun ratings(threadId: String) =
                withContext(Dispatchers.IO) {
                    beforeRead()
                    local.ratings(threadId)
                }

            override suspend fun update(
                threadId: String,
                runId: String,
                feedback: ResponseFeedback?,
            ) {
                withContext(Dispatchers.IO) { beforeWrite() }
                local.update(threadId, runId, feedback)
            }
        }
    }
}

@Config(qualifiers = "en-rUS-w412dp-h780dp", application = FeedbackStorageApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
internal class ResponseFeedbackRootTest : ArtifactCatalogRootTestFixture() {
    private val storage
        get() = app as FeedbackStorageApplication

    private val good = hasContentDescription("Good response")
    private val bad = hasContentDescription("Bad response")
    private val sheet = hasTestTag("response_feedback_sheet")
    private val comment = hasSetTextAction() and hasAnyAncestor(sheet)

    private fun open() {
        ConversationUsageApiFixture(app.fixture)
        app.responseGate.countDown()
        awaitAnyMatch(hasText("Personal chat")).clickAndExpect { awaitText(USAGE_REPLY) }
    }

    private fun openForm() {
        waitExists(bad and isEnabled() and isOff())
        node(bad).clickAndExpect { awaitText("What could be better?") }
    }

    @Test
    fun restoredVoteSurvivesDismissalAndRejectedSubmissionThenCanBeChangedAndRemoved() {
        val readGate = LatchGate()
        storage.beforeRead = { readGate.hold(15) }
        releaseLatchesResult(readGate.release) {
            open()
            waitMainIdle { readGate.started.count == 0L }
            text(USAGE_REPLY).assertIsDisplayed()
            val up = node(good).assertIsNotEnabled().pixels()
            assertTrue(up.containsColor(okouColors(dark = false).placeholder))
        }
        storage.beforeRead = {}
        waitExists(good and isOff() and isEnabled())
        node(good).clickAndExpect { waitExists(good and isOn() and isEnabled()) }
        back()
        awaitAnyMatch(hasTestTag("chat_$CHAT_PERSONAL")).performClick()
        waitExists(good and isOn() and isEnabled())
        openForm()
        clickThrough("Other", "Cancel")
        waitGone(sheet)
        node(good and isOn()).assertIsDisplayed()
        storage.beforeWrite = { throw IOException("Storage full") }

        openForm()
        clickThrough("Incomplete content", "Other")
        node(comment).performTextInput("Keep the checklist.")
        val submit = text("Submit feedback")
        submit.clickAndExpect { awaitText("Couldn’t save feedback.") }
        text("Incomplete content").assertIsSelected()
        text("Other").assertIsSelected()
        node(comment).assertTextContains("Keep the checklist.")
        storage.beforeWrite = {}
        submit.clickAndExpect { waitExists(bad and isOn() and isEnabled()) }
        back()
        awaitAnyMatch(hasTestTag("chat_$CHAT_PERSONAL")).performClick()
        waitExists(bad and isOn() and isEnabled())
        node(good).clickAndExpect { waitExists(good and isOn() and isEnabled()) }
        node(good).clickAndExpect { waitExists(good and isOff() and isEnabled()) }
        node(bad and isOff()).assertIsDisplayed()
        back()
        awaitAnyMatch(hasTestTag("chat_$CHAT_PERSONAL")).performClick()
        waitExists(good and isOff() and isEnabled())
        node(bad and isOff()).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun downvoteAllowsEmptyDetailsAndTappingItAgainRemovesWithoutOpeningAnEditor() {
        open()
        openForm()
        text("Submit feedback").assertDisplayedAndClick()
        waitExists(bad and isOn() and isEnabled())
        node(bad).clickAndExpect { waitExists(bad and isOff() and isEnabled()) }
        node(sheet).assertDoesNotExist()
    }
}

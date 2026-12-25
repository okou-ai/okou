package ai.okou.android

import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ResponseFeedback
import ai.okou.android.chat.ResponseFeedbackService
import ai.okou.android.designsystem.foundations.okouColors
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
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
        awaitAnyMatch(hasText("Personal chat")).performClick()
        awaitText(USAGE_REPLY)
    }

    private fun openForm() {
        waitExists(bad and isEnabled() and isOff())
        node(bad).performClick()
        awaitText("What could be better?")
    }

    @Test
    fun ratingAndRemovalAnnounceSavingOnOnlyThePendingToggleUntilConfirmed() {
        open()
        val saving = stateDesc("Saving…")
        val selected = resolvePalette(OkouColorPalette.DEFAULT, dark = false).secondaryContainer
        fun change(removing: Boolean) {
            val before = if (removing) isOn() else isOff()
            val after = if (removing) isOff() else isOn()
            val gate = LatchGate()
            storage.beforeWrite = { gate.hold(15) }
            releaseLatches(gate.release) {
                // A touch ripple can still tint the fill when the saving announcement appears.
                node(good and before and isEnabled())
                    .assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.OnClick)
                awaitLatch(gate.started, "local rating write started")
                waitExists(good and saving and politeLiveRegion)
                val toggle = node(good and before).assertIsNotEnabled()
                // Sample inside the checked circle, above the progress indicator.
                val pixels = toggle.pixels()
                val fill = pixels[pixels.width / 2, pixels.height / 8].toArgb()
                if (removing) assertEquals(selected.toArgb(), fill)
                else assertNotEquals(selected.toArgb(), fill)
                node(bad and saving).assertDoesNotExist()
            }
            waitExists(good and after and isEnabled())
            node(good and saving).assertDoesNotExist()
        }

        waitExists(good and isOff() and isEnabled())
        change(removing = false)
        change(removing = true)
    }

    @Test
    fun reopeningPreservesBothRatingColorsUntilTheRefreshFails() {
        open()
        waitExists(good and isOff() and isEnabled())
        node(good).performClick()
        waitExists(good and isOn() and isEnabled())
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        fun assertRatingColors() {
            val up = node(good and isOn()).pixels()
            val down = node(bad and isOff()).pixels()
            assertTrue(up.containsColor(colors.secondaryContainer))
            assertTrue(up.containsColor(colors.onSecondaryContainer))
            assertTrue(down.containsColor(okouColors(dark = false).placeholder))
        }
        assertRatingColors()
        back()
        val row = hasTestTag("chat_$CHAT_PERSONAL")
        waitExists(row)
        val read = LatchGate()
        storage.beforeRead = {
            read.hold(15)
            throw IOException("Unable to read local ratings")
        }
        releaseLatches(read.release) {
            node(row).performClick()
            waitMainIdle { read.started.count == 0L }
            node(good).assertIsNotEnabled()
            node(bad).assertIsNotEnabled()
            assertRatingColors()
        }
        awaitText("Couldn’t load feedback.")
        val up = node(good and isOn()).assertIsNotEnabled().pixels()
        assertTrue(up.containsColor(colors.secondaryContainer))
        assertFalse(up.containsColor(colors.onSecondaryContainer))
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
        node(good).performClick()
        waitExists(good and isOn() and isEnabled())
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
        submit.performClick()
        awaitText("Couldn’t save feedback.")
        text("Incomplete content").assertIsSelected()
        text("Other").assertIsSelected()
        node(comment).assertTextContains("Keep the checklist.")
        storage.beforeWrite = {}
        submit.performClick()
        waitExists(bad and isOn() and isEnabled())
        back()
        awaitAnyMatch(hasTestTag("chat_$CHAT_PERSONAL")).performClick()
        waitExists(bad and isOn() and isEnabled())
        node(good).performClick()
        waitExists(good and isOn() and isEnabled())
        node(good).performClick()
        waitExists(good and isOff() and isEnabled())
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
        node(bad).performClick()
        waitExists(bad and isOff() and isEnabled())
        node(sheet).assertDoesNotExist()
    }
}

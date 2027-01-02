package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.feature.workspaceselection.R as SelectionR
import ai.okou.android.settings.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.time.Duration
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatListFeedbackRootTest : ChatListRootTestFixture() {
    @Test
    fun notificationSwitchFailurePausesOnlyTheRemainingListUndoTime() {
        archivePersonalChatForUndo()
        advanceUndoTimeBy(2_000)
        val failure = str(SelectionR.string.auth_switch_workspace_failed)
        tapUnavailableWorkspaceNotification()
        waitExists(listFeedback(failure))
        assertDisplayedWithout(text(failure), text("Undo"))
        advanceAndExpect(FEEDBACK_TIMEOUT_MILLIS) { node(listFeedback("Undo")).assertIsDisplayed() }
        advanceAndExpect(1_250) { assertDisplayed("Undo") }
        advanceAndExpect(2_750) { assertMissing("Undo") }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun notificationSwitchFailureLeavesTheAdjacentListUndoRunning() {
        archivePersonalChatForUndo()
        setResearchExpanded(true)
        chatRow(CHAT_IN_PROJECT).clickAndExpect { waitTag("conversation") }
        advanceUndoTimeBy(2_000)
        val failure = str(SelectionR.string.auth_switch_workspace_failed)
        tapUnavailableWorkspaceNotification()
        waitExists(conversationFeedback(failure))
        text(failure).assertIsDisplayed()
        node(listFeedback("Undo")).assertIsDisplayed()
        advanceAndExpect(3_500) { assertMissing("Undo") }
        node(conversationFeedback(failure)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun notificationSwitchFailureDoesNotFollowTheSharedHostToAnotherChat() {
        startList()
        setResearchExpanded(true)
        chatRow().clickAndExpect { waitTag("conversation") }
        val failure = str(SelectionR.string.auth_switch_workspace_failed)
        tapUnavailableWorkspaceNotification()
        waitExists(conversationFeedback(failure))
        chatRow(CHAT_IN_PROJECT).clickAndExpect { awaitHistoryPhase(HistoryPhase.Ready) }
        text(failure).assertDoesNotExist()
        chatRow().clickAndExpect { assertDisplayedWithout(tag("conversation"), text(failure)) }
    }

    @Test
    fun allRejectedBatchReadsTemporarilyReplaceTheListUndo() {
        chatApp.fixture.installArchiveCommands { request ->
            if (request.lastSegment() == "mark-read") httpStatusResponse(409) else null
        }
        startList()
        chooseRowAction("Archive chat")
        val undo = hasText("Undo")
        waitExists(undo)
        openFilter("Mark all as read")
        val failure = hasText("Couldn’t mark chats as read.")
        waitExists(failure)
        node(undo).assertDoesNotExist()
        text("Research").assert(stateDesc("Unread 1"))
        advanceAndExpect(FEEDBACK_TIMEOUT_MILLIS) { node(failure).assertDoesNotExist() }
        node(undo).clickAndExpect { waitExists(hasChatRow()) }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun archiveUndoExpiresAfterFiveSecondsAndReplacementRestartsFullTimeout() {
        archivePersonalChatForUndo()
        val undo = text("Undo")
        advanceAndExpect(4_500) { undo.assertIsDisplayed() }
        advanceAndExpect(800) { assertMissing(undo, chatRow()) }
        openFilter("Archived")
        waitExists(hasChatRow())
        chooseRowAction("Unarchive chat")
        waitText("Chat unarchived")
        advanceUndoTimeBy(2_000)

        openFilter("Chats")
        waitExists(hasChatRow() and keyDefined(SemanticsActions.OnLongClick))
        chooseRowAction("Archive chat")
        val replacement = awaitLabel("Chat archived")
        advanceAndExpect(3_600) { replacement.assertIsDisplayed() }
        advanceAndExpect(1_800) { replacement.assertDoesNotExist() }
    }

    private fun archivePersonalChatForUndo() {
        chatApp.fixture.installArchiveCommands()
        startList()
        chooseRowAction("Archive chat")
        waitExists(hasText("Undo") and isEnabled())
    }

    private fun advanceUndoTimeBy(millis: Long) {
        // The Compose test clock advances coroutines, while elapsed Android uptime tracks pauses.
        compose.runOnIdle { ShadowSystemClock.advanceBy(Duration.ofMillis(millis)) }
        advance(millis)
    }
}

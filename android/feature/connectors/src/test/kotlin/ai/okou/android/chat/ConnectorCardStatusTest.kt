package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorCardStatusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val shown = mutableStateOf<ConnectorCardStatus?>(null)

    @Before
    fun showStatusLine() = compose.setContent {
        OkouTheme(dark = false) {
            shown.value?.let { Text(it.label(), Modifier.testTag("connector-status")) }
        }
    }

    private fun status(
        phase: Phase,
        followup: FollowupState = FollowupState.Idle,
        @StringRes button: Int? = R.string.chat_connector_review,
        hasDetails: Boolean = true,
        enabled: Boolean = true,
    ) =
        connectorCardStatus(
            phase = phase,
            followup = followup,
            hasDetails = hasDetails,
            applied = R.string.chat_connector_saved,
            button = button,
            enabled = enabled,
        )

    /** Checks the card's status line, the action it offers, and whether that can be pressed. */
    private fun ConnectorCardStatus.assertShows(
        label: String,
        @StringRes action: Int?,
        enabled: Boolean,
    ) {
        compose.runOnIdle { shown.value = this }
        compose.onNodeWithTag("connector-status").assertTextEquals(label)
        assertEquals(label, action, this.action)
        assertEquals(label, enabled, this.enabled)
    }

    @Test
    fun sendingFollowupKeepsContinuePendingAndCannotBePressedAgain() {
        val continues = CardsR.string.conversation_action_continue
        val idle = status(Phase.Ready, button = continues)
        idle.assertShows("Continue", continues, enabled = true)
        assertNull(idle.note)
        assertFalse(idle.pending)
        // A saved review also continues the chat, so its card waits on the same action.
        for (phase in listOf(Phase.Ready, Phase.Applied)) {
            val sending = status(phase, FollowupState.Sending)
            sending.assertShows("Sending…", continues, enabled = false)
            assertTrue(sending.pending)
            assertNull(sending.note)
        }
    }

    @Test
    fun failedFollowupKeepsContinueDisabledUntilPermissionCheckSucceeds() {
        val continues = CardsR.string.conversation_action_continue
        val checking = status(Phase.Reading, FollowupState.Failed)
        checking.assertShows("Checking request…", continues, enabled = false)
        assertFalse(checking.loading)
        status(Phase.ReadFailed, FollowupState.Failed)
            .assertShows("Couldn’t check this request.", continues, enabled = false)
        val failed = status(Phase.Applied, FollowupState.Failed)
        failed.assertShows("Couldn’t send the follow-up.", continues, enabled = true)
        assertFalse(failed.pending)
        assertEquals(ConversationNoteTone.Error, failed.note?.tone)
        // Sending the message again does not wait for the card's own action.
        assertTrue(status(Phase.Applied, FollowupState.Failed, enabled = false).enabled)
    }

    @Test
    fun applyingShowsItsProgressAndLocksTheActionItKeeps() {
        for (button in listOf(UiR.string.access_allow, R.string.chat_connector_review)) {
            val applying = status(Phase.Applying, button = button)
            applying.assertShows("Saving request…", button, enabled = false)
            assertFalse(applying.loading)
            assertFalse(applying.pending)
        }
    }

    @Test
    fun readingLoadsWithoutDetailsAndRechecksKnownDetailsWithTheActionLocked() {
        val review = R.string.chat_connector_review
        for (phase in listOf(Phase.Initial, Phase.Reading)) {
            val first = status(phase, hasDetails = false)
            first.assertShows("Loading request…", null, enabled = false)
            assertTrue(first.loading)
        }
        val refreshing = status(Phase.Reading)
        refreshing.assertShows("Checking request…", review, enabled = false)
        assertFalse(refreshing.loading)
        val failed = status(Phase.ReadFailed)
        failed.assertShows("Couldn’t check this request.", review, enabled = false)
        assertEquals(ConversationNoteTone.Muted, failed.note?.tone)
        status(Phase.ReadFailed, hasDetails = false)
            .assertShows("Couldn’t check this request.", null, enabled = false)
    }

    @Test
    fun failedSaveCanBeTriedAgainAndASavedRequestHasNothingToPress() {
        val failed = status(Phase.ApplyFailed)
        val message = "Couldn’t save the request."
        failed.assertShows(message, R.string.chat_connector_review, enabled = true)
        assertEquals(ConversationNoteTone.Error, failed.note?.tone)
        val saved = status(Phase.Applied)
        saved.assertShows("Request saved", null, enabled = false)
        assertEquals(ConversationNoteTone.Success, saved.note?.tone)
        status(Phase.Applied, FollowupState.Sent)
            .assertShows("Follow-up sent", null, enabled = false)
    }

    @Test
    fun readyRequestOffersItsActionOnlyWhileItCanOpen() {
        val review = R.string.chat_connector_review
        status(Phase.Ready).assertShows("Review", review, enabled = true)
        status(Phase.Ready, enabled = false).assertShows("Review", review, enabled = false)
        status(Phase.Ready, button = null)
            .assertShows("Waiting for your confirmation", null, enabled = false)
    }
}

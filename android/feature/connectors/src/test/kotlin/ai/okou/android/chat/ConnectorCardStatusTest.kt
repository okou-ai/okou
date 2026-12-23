package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorCardStatusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val shown = mutableStateOf<ConnectorCardStatus?>(null)

    @Before
    fun showStatusLine() {
        compose.setContent {
            OkouTheme(dark = false) {
                shown.value?.let { Text(it.label(), Modifier.testTag("connector-status")) }
            }
        }
    }

    private fun status(
        phase: ConnectorCardPhase,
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
        val continues = UiR.string.conversation_action_continue
        val idle = status(ConnectorCardPhase.Ready, button = continues)
        idle.assertShows("Continue", continues, enabled = true)
        assertNull(idle.note)
        assertFalse(idle.pending)
        // A saved review also continues the chat, so its card waits on the same action.
        for (phase in listOf(ConnectorCardPhase.Ready, ConnectorCardPhase.Applied)) {
            val sending = status(phase, FollowupState.Sending)
            sending.assertShows("Sending…", continues, enabled = false)
            assertTrue(sending.pending)
            assertNull(sending.note)
        }
    }

    @Test
    fun failedFollowupKeepsContinueDisabledUntilPermissionCheckSucceeds() {
        val continues = UiR.string.conversation_action_continue
        val checking = status(ConnectorCardPhase.Reading, FollowupState.Failed)
        checking.assertShows("Checking request…", continues, enabled = false)
        assertFalse(checking.loading)
        status(ConnectorCardPhase.ReadFailed, FollowupState.Failed)
            .assertShows("Couldn’t check this request.", continues, enabled = false)
        val failed = status(ConnectorCardPhase.Applied, FollowupState.Failed)
        failed.assertShows("Couldn’t send the follow-up.", continues, enabled = true)
        assertFalse(failed.pending)
        assertEquals(ConversationNoteTone.Error, failed.note?.tone)
        // Sending the message again does not wait for the card's own action.
        assertTrue(
            status(ConnectorCardPhase.Applied, FollowupState.Failed, enabled = false).enabled,
        )
    }

    @Test
    fun applyingShowsItsProgressAndLocksTheActionItKeeps() {
        for (button in listOf(UiR.string.access_allow, R.string.chat_connector_review)) {
            val applying = status(ConnectorCardPhase.Applying, button = button)
            applying.assertShows("Saving request…", button, enabled = false)
            assertFalse(applying.loading)
            assertFalse(applying.pending)
        }
    }

    @Test
    fun readingLoadsWithoutDetailsAndRechecksKnownDetailsWithTheActionLocked() {
        val review = R.string.chat_connector_review
        for (phase in listOf(ConnectorCardPhase.Initial, ConnectorCardPhase.Reading)) {
            val first = status(phase, hasDetails = false)
            first.assertShows("Loading request…", null, enabled = false)
            assertTrue(first.loading)
        }
        val refreshing = status(ConnectorCardPhase.Reading)
        refreshing.assertShows("Checking request…", review, enabled = false)
        assertFalse(refreshing.loading)
        val failed = status(ConnectorCardPhase.ReadFailed)
        failed.assertShows("Couldn’t check this request.", review, enabled = false)
        assertEquals(ConversationNoteTone.Muted, failed.note?.tone)
        status(ConnectorCardPhase.ReadFailed, hasDetails = false)
            .assertShows("Couldn’t check this request.", null, enabled = false)
    }

    @Test
    fun failedSaveCanBeTriedAgainAndASavedRequestHasNothingToPress() {
        val failed = status(ConnectorCardPhase.ApplyFailed)
        failed.assertShows(
            "Couldn’t save the request.",
            R.string.chat_connector_review,
            enabled = true,
        )
        assertEquals(ConversationNoteTone.Error, failed.note?.tone)
        val saved = status(ConnectorCardPhase.Applied)
        saved.assertShows("Request saved", null, enabled = false)
        assertEquals(ConversationNoteTone.Success, saved.note?.tone)
        status(ConnectorCardPhase.Applied, FollowupState.Sent)
            .assertShows("Follow-up sent", null, enabled = false)
    }

    @Test
    fun readyRequestOffersItsActionOnlyWhileItCanOpen() {
        val review = R.string.chat_connector_review
        status(ConnectorCardPhase.Ready).assertShows("Review", review, enabled = true)
        status(ConnectorCardPhase.Ready, enabled = false)
            .assertShows("Review", review, enabled = false)
        status(ConnectorCardPhase.Ready, button = null)
            .assertShows("Waiting for your confirmation", null, enabled = false)
    }
}

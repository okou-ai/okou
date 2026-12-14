package ai.okou.android.chat

import ai.okou.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConversationActionCardComponentsTest {
    @Test
    fun followupStatusCopyReturnsNullForPreSendStates() {
        val preSend =
            listOf(
                FollowupState.Idle,
                FollowupState.Checking,
                FollowupState.CheckFailed,
                FollowupState.Ready,
            )
        for (state in preSend) {
            assertNull(
                followupStatusCopy(
                    state,
                    sendingRes = R.string.conversation_action_access_sending_followup,
                    unconfirmedRes = R.string.conversation_action_access_followup_unconfirmed,
                ),
            )
        }
    }

    @Test
    fun followupStatusCopyUsesOptionalResourcesForSendingAndUnconfirmed() {
        assertNull(followupStatusCopy(FollowupState.Sending))
        assertNull(followupStatusCopy(FollowupState.Unconfirmed))
        assertEquals(
            ActionStatusNote(R.string.conversation_action_access_sending_followup, error = false),
            followupStatusCopy(
                FollowupState.Sending,
                sendingRes = R.string.conversation_action_access_sending_followup,
            ),
        )
        assertEquals(
            ActionStatusNote(R.string.banking_followup_unconfirmed, error = false),
            followupStatusCopy(
                FollowupState.Unconfirmed,
                unconfirmedRes = R.string.banking_followup_unconfirmed,
            ),
        )
    }

    @Test
    fun followupStatusCopyMapsSettledOutcomesWithExpectedErrorFlags() {
        assertEquals(
            ActionStatusNote(R.string.conversation_action_followup_sent, error = false),
            followupStatusCopy(FollowupState.Sent),
        )
        assertEquals(
            ActionStatusNote(R.string.chat_followup_rejected, error = true),
            followupStatusCopy(FollowupState.Refused),
        )
        assertEquals(
            ActionStatusNote(R.string.chat_followup_rejected, error = true),
            followupStatusCopy(FollowupState.Rejected),
        )
        assertEquals(
            ActionStatusNote(R.string.chat_followup_revoked, error = true),
            followupStatusCopy(FollowupState.Revoked),
        )
    }
}

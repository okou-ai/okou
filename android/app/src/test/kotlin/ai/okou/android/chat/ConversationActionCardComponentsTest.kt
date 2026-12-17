package ai.okou.android.chat

import ai.okou.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConversationActionCardComponentsTest {
    @Test
    fun followupStatusCopyReturnsNullForIdleAndSending() {
        assertNull(
            followupStatusCopy(
                FollowupState.Idle,
                failedRes = R.string.conversation_action_access_followup_failed,
            ),
        )
        assertNull(
            followupStatusCopy(
                FollowupState.Sending,
                failedRes = R.string.conversation_action_access_followup_failed,
            ),
        )
    }

    @Test
    fun followupStatusCopyUsesOptionalResourceForFailed() {
        assertNull(followupStatusCopy(FollowupState.Failed))
        assertEquals(
            ActionStatusNote(R.string.chat_connector_followup_failed, error = true),
            followupStatusCopy(
                FollowupState.Failed,
                failedRes = R.string.chat_connector_followup_failed,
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
            followupStatusCopy(FollowupState.Rejected),
        )
        assertEquals(
            ActionStatusNote(R.string.chat_followup_revoked, error = true),
            followupStatusCopy(FollowupState.Revoked),
        )
    }
}

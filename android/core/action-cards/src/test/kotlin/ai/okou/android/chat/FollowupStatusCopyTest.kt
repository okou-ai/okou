package ai.okou.android.chat

import ai.okou.android.core.actioncards.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FollowupStatusCopyTest {
    @Test
    fun followupStatusCopyMapsAllStatesAndOptionalFailureResource() {
        val failedRes = R.string.conversation_action_access_followup_failed
        assertNull(followupStatusCopy(FollowupState.Idle, failedRes = failedRes))
        assertNull(followupStatusCopy(FollowupState.Sending, failedRes = failedRes))
        assertNull(followupStatusCopy(FollowupState.Failed))
        assertEquals(
            ActionStatusNote(failedRes, error = true),
            followupStatusCopy(FollowupState.Failed, failedRes = failedRes),
        )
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

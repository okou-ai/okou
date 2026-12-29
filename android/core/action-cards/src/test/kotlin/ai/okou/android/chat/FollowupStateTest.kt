package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowupStateTest {
    @Test
    fun reconcilePreservesFinalDispositionOverOlderQueuedReceipt() {
        assertEquals(FollowupState.Sent, FollowupState.Idle.reconcile(FollowupDelivery.Sent))
        assertEquals(FollowupState.Sent, FollowupState.Failed.reconcile(FollowupDelivery.Sent))
        assertEquals(
            FollowupState.Rejected,
            FollowupState.Sent.reconcile(FollowupDelivery.Rejected),
        )
        assertEquals(
            FollowupState.Rejected,
            FollowupState.Rejected.reconcile(FollowupDelivery.Sent),
        )
        assertEquals(FollowupState.Revoked, FollowupState.Revoked.reconcile(FollowupDelivery.Sent))
    }

    @Test
    fun onlyIdleAndFailedFollowupsCanBeSent() {
        assertTrue(FollowupState.Idle.canSend)
        assertTrue(FollowupState.Failed.canSend)
        assertFalse(FollowupState.Sending.canSend)
        assertFalse(FollowupState.Sent.canSend)
        assertFalse(FollowupState.Rejected.canSend)
        assertFalse(FollowupState.Revoked.canSend)
    }
}

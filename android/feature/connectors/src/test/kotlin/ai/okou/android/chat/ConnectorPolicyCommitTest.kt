package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.connectors.ConnectorAccountPolicyChoice
import ai.okou.android.connectors.PermissionDuration
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ConnectorPolicyCommitTest {
    private val id = "30000000-0000-4000-8000-000000000052"
    private val thread = "11111111-1111-4111-8111-111111111111"
    private val gmail = Permission("gmail", "读取邮件")
    private val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
    private val batch =
        ConnectorConversationAction.Permissions(
            listOf(gmail, calendar),
            allow = true,
            duration = PermissionDuration.Hour,
            batch = true,
        )
    private val member =
        ConnectorConversationAction.MemberApproval(
            CONNECTOR_CALENDAR,
            false,
            CONNECTOR_CALENDAR_PRIMARY,
            id,
        )

    private fun withReview(
        action: ConnectorConversationAction.Policy,
        clock: Clock = Clock.System,
        receipts: MutableStateFlow<FollowupDelivery?>? = null,
        verify:
            suspend ConnectorPolicyApprovalStore.(
                ConnectorApiFixture,
                ConnectorTestContinuation,
                ConnectorPolicyApprovalStore.Entry,
            ) -> Unit,
    ) =
        runTest(timeout = 10.seconds) {
            ConnectorApiFixture().use { fixture ->
                fixture.authorizeGmail()
                if (action == member) fixture.setMemberAccess(ConnectorAccountPolicyChoice.Deny)
                val continuation = ConnectorTestContinuation(receipts)
                val store =
                    ConnectorPolicyApprovalStore(
                        fixture.service,
                        continuation,
                        {},
                        { throw it },
                        backgroundScope,
                        clock = clock,
                    )
                store.activate(id, ConnectorConversationRequest(thread, "Continue", action))
                store.verify(fixture, continuation, store.awaitPhase(Phase.Ready))
            }
        }

    private suspend fun ConnectorPolicyApprovalStore.awaitPhase(phase: Phase) =
        entries.first { it[id]?.phase == phase }.getValue(id)

    private suspend fun ConnectorApiFixture.setMemberAccess(choice: ConnectorAccountPolicyChoice) =
        service.setAccountPolicy(member.connector, member.connectionId, choice)

    @Test
    fun lateReceiptSettlesBothCopiesOfAFailedCardAcrossChatSwitches() {
        val receipts = MutableStateFlow<FollowupDelivery?>(null)
        withReview(member, receipts = receipts) { fixture, messages, review ->
            val request = review.request
            activate(id, request)
            messages.rejectSend = true
            confirmPolicy(id, review)
            val _ = entries.first { it[id]?.followup == FollowupState.Failed }
            deactivate(id)
            assertEquals(1, receipts.subscriptionCount.value)

            receipts.value = FollowupDelivery.Rejected
            val _ = observeEntry(id, request).first { it?.followup == FollowupState.Rejected }
            receipts.value = null
            deactivate(id)
            assertEquals(FollowupState.Rejected, currentEntry(id)?.followup)
            val _ = receipts.subscriptionCount.first { it == 0 }

            messages.rejectSend = false
            activate(id, request)
            retryFollowup(id)
            assertEquals(FollowupState.Rejected, currentEntry(id)?.followup)
            assertTrue(messages.accepted.isEmpty())
            assertEquals(listOf(member.connectionId), fixture.memberApprovals.toList())
        }
    }

    @Test
    fun accountChangeRestoresMemberReviewAfterDenialBeforeApproval() =
        withReview(member) { fixture, messages, _ ->
            val change = ChatChanges(connectorAccountAccess = true)
            fixture.denyPolicyReads = true
            onChatChanges(change)
            awaitPhase(Phase.Unavailable)

            fixture.denyPolicyReads = false
            onChatChanges(change)
            val restored = entries.first { it[id]?.phase != Phase.Reading }.getValue(id)
            assertEquals(Phase.Ready, restored.phase)
            assertTrue(restored.needsPolicyChange)
            assertTrue(fixture.memberApprovals.isEmpty())
            assertTrue(messages.accepted.isEmpty())
        }

    @Test
    fun returningToAnUnavailableMemberRestoresTheReceiptAfterGrantRevocation() {
        val receipts = MutableStateFlow<FollowupDelivery?>(null)
        withReview(member, receipts = receipts) { fixture, messages, review ->
            messages.rejectSend = true
            confirmPolicy(id, review)
            val _ = entries.first { it[id]?.followup == FollowupState.Failed }
            val change = ChatChanges(connectorAccountAccess = true)
            fixture.setMemberAccess(ConnectorAccountPolicyChoice.Deny)
            onChatChanges(change)
            awaitPhase(Phase.Ready)

            fixture.rejectPolicyReadStatus = 404
            onChatChanges(change)
            awaitPhase(Phase.Unavailable)
            deactivate(id)
            messages.rejectSend = false
            receipts.value = FollowupDelivery.Sent
            fixture.rejectPolicyReadStatus = null
            activate(id, review.request)
            val restored = entries.first { it[id]?.phase != Phase.Reading }.getValue(id)
            assertEquals(Phase.Applied, restored.phase)
            assertEquals(FollowupState.Sent, restored.followup)
            assertEquals(listOf(member.connectionId), fixture.memberApprovals.toList())
            assertTrue(messages.accepted.isEmpty())
        }
    }

    @Test
    fun deniedMemberStaysUnavailableUntilTheAccessCheckCompletes() =
        withReview(member) { fixture, messages, review ->
            messages.rejectSend = true
            confirmPolicy(id, review)
            val _ = entries.first { it[id]?.followup == FollowupState.Failed }
            val change = ChatChanges(connectorAccountAccess = true)
            fixture.denyPolicyReads = true
            onChatChanges(change)
            awaitPhase(Phase.Unavailable)

            fixture.denyPolicyReads = false
            val release = CompletableDeferred<Unit>()
            fixture.onToken = { release.await() }
            try {
                onChatChanges(change)
                assertEquals(Phase.Unavailable, currentEntry(id)?.phase)
                assertEquals(Phase.Unavailable, observeEntry(id, review.request).first()?.phase)
                confirmPolicy(id, review)
            } finally {
                release.complete(Unit)
            }
            val restored = entries.first { it[id]?.phase != Phase.Reading }.getValue(id)
            assertEquals(Phase.Applied, restored.phase)
            assertEquals(FollowupState.Failed, restored.followup)
            assertEquals(listOf(member.connectionId), fixture.memberApprovals.toList())
            assertTrue(messages.accepted.isEmpty())
        }

    @Test
    fun aLateSendReceiptSurvivesAChatSwitchWhileThePermissionIsMissing() =
        receiptWhileUnavailable(404, FollowupDelivery.Sent)

    @Test
    fun revocationDuringAccessLossPreventsAnotherGrantAndMessage() =
        receiptWhileUnavailable(403, FollowupDelivery.Revoked)

    private fun receiptWhileUnavailable(status: Int, delivery: FollowupDelivery) =
        runTest(timeout = 10.seconds) {
            ConnectorApiFixture().use { fixture ->
                val receipts = MutableStateFlow<FollowupDelivery?>(null)
                val messages = ConnectorTestContinuation(receipts)
                val store =
                    ConnectorPolicyApprovalStore(
                        fixture.service,
                        messages,
                        {},
                        { throw it },
                        backgroundScope,
                    )
                val action = batch.copy(items = listOf(calendar), batch = false)
                val request = ConnectorConversationRequest(thread, "Continue", action)
                suspend fun afterRefresh() =
                    store.entries.first { it[id]?.phase != Phase.Reading }.getValue(id)

                store.activate(id, request)
                messages.rejectSend = true
                store.confirmPolicy(id, store.awaitPhase(Phase.Ready))
                val _ = store.entries.first { it[id]?.followup == FollowupState.Failed }

                fixture.firewallGrantReadStatus = status
                store.onChatChanges(ChatChanges(connectorPermissions = true))
                assertEquals(Phase.Unavailable, afterRefresh().phase)
                receipts.value = delivery
                testScheduler.runCurrent()
                assertEquals(Phase.Unavailable, store.currentEntry(id)?.phase)
                receipts.value = null
                store.deactivate(id)
                val _ = receipts.subscriptionCount.first { it == 0 }

                // Neither a transient error nor a repeated denial confirms access.
                fixture.firewallGrantReadStatus = 500
                store.activate(id, request)
                assertEquals(Phase.Unavailable, afterRefresh().phase)
                fixture.firewallGrantReadStatus = status
                store.onChatChanges(ChatChanges(connectorPermissions = true))
                assertEquals(Phase.Unavailable, afterRefresh().phase)
                fixture.firewallGrantReadStatus = null
                if (delivery == FollowupDelivery.Revoked) {
                    fixture.setFirewallGrant(calendar.slug, calendar.name, "deny")
                }
                messages.rejectSend = false
                store.onChatChanges(ChatChanges(connectorPermissions = true))
                val restored = afterRefresh()
                assertEquals(Phase.Applied, restored.phase)
                assertEquals(delivery.toFollowupState(), restored.followup)
                store.retryFollowup(id)
                store.confirmPolicy(id, restored)
                assertEquals(restored, store.currentEntry(id))
                assertEquals(1, fixture.firewallWrites.size)
                assertTrue(messages.accepted.isEmpty())
            }
        }

    @Test
    fun preservesAnotherWritersShorterGrantDuringReverification() =
        concurrentGrant(PermissionDuration.Always)

    @Test
    fun preservesAnotherWritersPermanentGrantDuringReverification() =
        concurrentGrant(PermissionDuration.Hour)

    private fun concurrentGrant(duration: PermissionDuration) =
        withReview(batch) { fixture, messages, review ->
            val expiry =
                if (duration == PermissionDuration.Always) Clock.System.now() + 1.hours else null
            fixture.onReverify = {
                if (fixture.firewallWrites.size == 1) {
                    fixture.setFirewallGrant(calendar.slug, calendar.name, "allow", expiry)
                    onChatChanges(ChatChanges(connectorPermissions = true))
                }
            }
            confirmPolicy(id, review, duration)
            val applied = entries.first { it[id]?.followup == FollowupState.Sent }.getValue(id)
            assertEquals(1, fixture.firewallWrites.size)
            assertEquals(expiry, checkNotNull(applied.permissions.last().grant).expiresAt)
            assertEquals(listOf(id), messages.accepted)
        }

    @Test
    fun revocationWhileGettingTheTokenStopsTheNextWriteEvenOffscreen() =
        withReview(batch) { fixture, messages, review ->
            val waiting = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            fixture.onReverify = {
                if (fixture.firewallWrites.size == 1) {
                    fixture.onToken = {
                        waiting.complete(Unit)
                        release.await()
                    }
                }
            }
            try {
                confirmPolicy(id, review)
                waiting.await()
                deactivate(id)
                fixture.setFirewallGrant(gmail.slug, gmail.name, "deny")
                onChatChanges(ChatChanges(connectorPermissions = true))
            } finally {
                release.complete(Unit)
            }
            val result = entries.first { it[id]?.phase != Phase.Applying }[id]
            assertTrue(result == null || result.phase == Phase.Ready)
            assertEquals(1, fixture.firewallWrites.size)
            assertTrue(messages.accepted.isEmpty())
        }

    @Test
    fun memberGrantedElsewhereDuringVerificationDoesNotNeedAnotherApproval() =
        withReview(member) { fixture, messages, review ->
            fixture.onReverify = {
                fixture.onReverify = null
                fixture.setMemberAccess(ConnectorAccountPolicyChoice.AllowAlways)
                onChatChanges(ChatChanges(connectorAccountAccess = true))
            }
            confirmPolicy(id, review)
            val _ = entries.first { it[id]?.followup == FollowupState.Sent }
            assertTrue(fixture.memberApprovals.isEmpty())
            assertEquals(listOf(id), messages.accepted)
        }

    @Test
    fun manualRetryChecksTheMemberEvenWithoutANotification() =
        withReview(member) { fixture, messages, review ->
            messages.rejectSend = true
            confirmPolicy(id, review)
            val _ = entries.first { it[id]?.followup == FollowupState.Failed }
            fixture.setMemberAccess(ConnectorAccountPolicyChoice.Deny)
            messages.rejectSend = false
            retryFollowup(id)
            val checked = entries.first { it[id]?.phase != Phase.Reading }.getValue(id)
            assertEquals(Phase.Ready, checked.phase)
            assertEquals(FollowupState.Idle, checked.followup)
            assertEquals(listOf(member.connectionId), fixture.memberApprovals.toList())
            assertTrue(messages.accepted.isEmpty())
        }

    @Test
    fun expiredMemberApprovalRequiresReviewEvenWithoutANotification() {
        var now = Clock.System.now()
        val clock =
            object : Clock {
                override fun now() = now
            }
        withReview(member, clock) { fixture, messages, review ->
            messages.rejectSend = true
            confirmPolicy(id, review)
            val failed = entries.first { it[id]?.followup == FollowupState.Failed }.getValue(id)
            now = checkNotNull(failed.member?.expiresAt)
            messages.rejectSend = false
            retryFollowup(id)
            val expired = entries.value.getValue(id)
            assertEquals(Phase.Ready, expired.phase)
            assertTrue(expired.needsPolicyChange)
            assertEquals(FollowupState.Idle, expired.followup)
            assertEquals(listOf(member.connectionId), fixture.memberApprovals.toList())
            assertTrue(messages.accepted.isEmpty())
        }
    }

    @Test
    fun lostApprovalReplyIsCheckedBeforeSavingAgain() =
        withReview(member) { fixture, messages, review ->
            fixture.loseMemberApprovalReply = true
            confirmPolicy(id, review)
            val failed = awaitPhase(Phase.ApplyFailed)
            fixture.loseMemberApprovalReply = false
            confirmPolicy(id, failed)
            val _ = entries.first { it[id]?.followup == FollowupState.Sent }
            assertEquals(listOf(member.connectionId), fixture.memberApprovals.toList())
            assertEquals(listOf(id), messages.accepted)
        }

    @Test
    fun memberDenialAfterFailedMessageRestoresReviewWithoutResending() =
        withReview(member) { fixture, messages, review ->
            messages.rejectSend = true
            confirmPolicy(id, review)
            val _ = entries.first { it[id]?.followup == FollowupState.Failed }
            fixture.setMemberAccess(ConnectorAccountPolicyChoice.Deny)
            messages.rejectSend = false
            onChatChanges(ChatChanges(connectorAccountAccess = true))
            val changed = entries.first { it[id]?.phase != Phase.Reading }.getValue(id)
            assertEquals(Phase.Ready, changed.phase)
            assertTrue(changed.needsPolicyChange)
            assertEquals(FollowupState.Idle, changed.followup)
            retryFollowup(id)
            assertEquals(listOf(member.connectionId), fixture.memberApprovals.toList())
            assertTrue(messages.accepted.isEmpty())
        }
}

package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.workflows.GmailTriggerReview
import ai.okou.android.api.generated.workflows.GmailTriggerReviewEventConfigVariant1
import ai.okou.android.api.generated.workflows.GmailTriggerReviewEventConfigVariant1Event.NEW_MESSAGE
import ai.okou.android.api.generated.workflows.GmailTriggerReviewEventConfigVariant1Provider.GMAIL
import ai.okou.android.api.generated.workflows.GmailTriggerReviewMailboxesItem as Account
import ai.okou.android.api.generated.workflows.GmailTriggerReviewMailboxesItemAction as Action
import ai.okou.android.chat.GmailTriggerState.Checking
import ai.okou.android.chat.GmailTriggerState.Created
import ai.okou.android.chat.GmailTriggerState.RefreshFailed
import ai.okou.android.chat.GmailTriggerState.Review
import ai.okou.android.chat.GmailTriggerState.Unavailable
import ai.okou.android.jsonBody
import ai.okou.android.requireRequest
import ai.okou.android.toJsonResponse
import ai.okou.android.withMockApiTransport
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class GmailTriggerStateTest {
    private val thread = "cbd331ef-5ecf-4623-994c-53bf22525557"
    private val event = "42618d4d-105b-44ce-a9da-ab89ef5365ea"
    private val url = "/chats/$thread#gmail-trigger?workflowId=demo"
    private val card = requireNotNull(GmailTriggerRequest.parse(thread, event, url))
    private val work =
        Account("76c95621-2609-4026-881a-e9cafe5d234f", "work@example.org", Action.USE)
    private val home =
        Account("db4ed18e-0102-4fc8-934c-a02b0bdb63b7", "home@example.org", Action.USE)

    private fun proposal(vararg accounts: Account, created: Boolean = false) =
        GmailTriggerProposal(
            GmailTriggerReview(
                sourceUrl = url,
                workflowName = "Invoices",
                eventConfig = GmailTriggerReviewEventConfigVariant1(GMAIL, NEW_MESSAGE),
                mailboxes = accounts.toList(),
                created = created,
            ),
        )

    @Test
    fun emptyReviewRequiresConnectionAndASoleMailboxIsSelected() {
        val empty = Review(proposal())
        assertNull(empty.selected)
        assertTrue(empty.canApprove)
        assertTrue(empty.needsConnection)
        val single = empty.reviewed(proposal(work), pending = false) as Review
        assertSame(single.proposal.mailboxes.single(), single.selected)
        assertTrue(single.canApprove)
        assertFalse(single.needsConnection)
    }

    @Test
    fun onlyTheDisplayedEligibleChoiceCanStartApproval() {
        val initial = Review(proposal(work, home))
        assertNull(initial.selected)
        assertNull(initial.beginApproval(initial))
        val (first, second) = initial.proposal.mailboxes
        val selected = initial.select(second)
        assertEquals(selected, selected.select(proposal(work).mailboxes.single()))
        assertNull(selected.select(first).beginApproval(selected))
        val submitting = requireNotNull(selected.beginApproval(selected))
        assertTrue(submitting.busy)
        assertSame(second, submitting.select(first).selected)
        assertNull(submitting.beginApproval(selected))
        assertNull(submitting.beginApproval(submitting))
    }

    @Test
    fun onlyTheLatestCheckCanRebindOrEnableTheSelectedMailbox() {
        val initial = Review(proposal(home, work))
        val selected = initial.select(initial.proposal.mailboxes.last())
        val checking = selected.checking() as Review
        assertFalse(checking.canApprove)
        assertNull(checking.beginApproval(selected))
        assertEquals(checking, checking.reviewed(proposal(home), pending = true))

        val reconnect = work.copy(email = work.email.uppercase(), action = Action.RECONNECT)
        val fresh = checking.reviewed(proposal(reconnect, home), pending = false) as Review
        assertSame(fresh.proposal.mailboxes.first(), fresh.selected)
        assertTrue(fresh.needsConnection)
        assertTrue(fresh.canApprove)
        assertNull(fresh.beginApproval(selected))
        val created = checking.reviewed(proposal(work, created = true), pending = true) as Created
        assertEquals(FollowupState.Idle, created.followup)
    }

    @Test
    fun changedEmailOrIdDropsTheChoiceAndRemovalUsesTheNewDefault() {
        val initial = Review(proposal(work, home))
        val selected = initial.select(initial.proposal.mailboxes.first())
        for (changed in listOf(work.copy(email = "new@example.org"), work.copy(id = event))) {
            val fresh = selected.reviewed(proposal(changed, home), pending = false) as Review
            assertNull(fresh.selected)
            assertFalse(fresh.canApprove)
        }
        val remaining = selected.reviewed(proposal(home), pending = false) as Review
        assertEquals(home.id, remaining.selected?.id)
    }

    @Test
    fun signInRecoveryKeepsTheSelectionAndClearsTheErrorOnceUsable() {
        val reconnect = work.copy(action = Action.RECONNECT)
        val ready = Review(proposal(reconnect))
        val submitting = requireNotNull(ready.beginApproval(ready))
        assertEquals(ready, submitting.signInCancelled())
        val failed = submitting.signInFailed()
        assertSame(ready.selected, failed.selected)
        val retry = failed.reviewed(proposal(home, reconnect), pending = false) as Review
        assertEquals(Review.Phase.SignInFailed, retry.phase)
        assertEquals(work.id, retry.selected?.reconnectId)
        val usable = retry.reviewed(proposal(home, work), pending = false) as Review
        assertEquals(Review.Phase.Ready, usable.phase)
        assertFalse(usable.needsConnection)

        val empty = Review(proposal()).signInFailed()
        val resumed = empty.reviewed(proposal(), pending = false) as Review
        assertEquals(Review.Phase.SignInFailed, resumed.phase)
    }

    @Test
    fun transientFailureKeepsAChoiceForRecoveryAndDenialDiscardsIt() {
        val initial = Review(proposal(work, home))
        val selected = initial.select(initial.proposal.mailboxes.first())
        val failed = selected.checking().checkFailed(ApiFailure.Http(503, null, null, null))
        assertNull(failed.beginApproval(selected))
        val retry = failed.checking() as RefreshFailed
        assertTrue(retry.retrying)
        val fresh = retry.reviewed(proposal(home, work), pending = false) as Review
        assertEquals(work.id, fresh.selected?.id)
        val denied = retry.checkFailed(ApiFailure.Http(403, null, null, null))
        assertEquals(Unavailable.CheckFailed, denied)
        assertNull((denied.reviewed(proposal(home, work), pending = false) as Review).selected)
        assertEquals(
            Unavailable.CheckFailed,
            Checking.checkFailed(ApiFailure.Http(503, null, null, null)),
        )
    }

    @Test
    fun confirmationDistinguishesTheSourceFromTheAuthorizedConnection() =
        withMockApiTransport { server, transport ->
            runTest {
                val service = GmailTriggerService(transport)
                suspend fun confirm(
                    review: Review,
                    authorized: String?,
                    connection: String,
                    source: String?,
                ) {
                    server.enqueue("""{"id":"${card.id}"}""".toJsonResponse(201))
                    val submitting = requireNotNull(review.beginApproval(review))
                    val created = service.confirm(card, submitting, authorized) as Created
                    assertSame(review.proposal, created.proposal)
                    assertEquals(FollowupState.Idle, created.followup)
                    val post =
                        server.requireRequest(
                            "POST",
                            "/api/chat-threads/$thread/events/$event/gmail-trigger",
                        )
                    val expected = buildJsonObject {
                        put("sourceUrl", url)
                        put("gmailConnectionId", connection)
                        if (source != null) put("gmailSourceId", source)
                    }
                    assertEquals(expected, post.jsonBody())
                }
                confirm(Review(proposal()), home.id, home.id, null)
                confirm(Review(proposal(work)), null, work.id, work.id)
                confirm(Review(proposal(work.copy(action = Action.ADD))), home.id, home.id, work.id)
                val reconnect = Review(proposal(work.copy(action = Action.RECONNECT)))
                confirm(reconnect, work.id.uppercase(), work.id.uppercase(), work.id)
                assertEquals(4, server.requestCount)
            }
        }

    @Test
    fun invalidOrMismatchedConnectionNeverPosts() = withMockApiTransport { server, transport ->
        runTest {
            val service = GmailTriggerService(transport)
            suspend fun rejected(review: Review, connection: String?) {
                val submitting = requireNotNull(review.beginApproval(review))
                assertEquals(
                    Unavailable.WrongMailbox,
                    service.confirm(card, submitting, connection),
                )
            }
            rejected(Review(proposal(work.copy(action = Action.RECONNECT))), home.id)
            rejected(Review(proposal(work.copy(action = Action.ADD))), "invalid")
            rejected(Review(proposal()), null)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun rejectionRequiresReviewAndAnUncertainWriteRequiresStatus() {
        fun outcome(status: Int, code: String? = null) =
            ApiFailure.Http(status, code, null, null).gmailTriggerConfirmationFailure()
        assertEquals(Unavailable.WrongMailbox, outcome(400, "GMAIL_MAILBOX_REQUIRED"))
        assertEquals(Unavailable.MissingLabel, outcome(400, "GMAIL_LABEL_NOT_FOUND"))
        assertEquals(Unavailable.ReviewRequired, outcome(403))
        assertEquals(Unavailable.ReviewRequired, outcome(409))
        assertEquals(Unavailable.Unconfirmed, outcome(503))
        assertEquals(
            Unavailable.Unconfirmed,
            ApiFailure.IncompatibleResponse().gmailTriggerConfirmationFailure(),
        )
    }
}

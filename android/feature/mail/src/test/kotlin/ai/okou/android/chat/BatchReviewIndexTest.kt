package ai.okou.android.chat

import ai.okou.android.chat.MailDraftModel.AccessLoss
import ai.okou.android.chat.MailDraftModel.BatchMemberReview
import ai.okou.android.chat.MailDraftModel.Entry
import ai.okou.android.chat.MailDraftModel.Write
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchReviewIndexTest {
    @Test
    fun coalescedReviewsReplaceTheRightRowsAndKeepTheDisplayedActionTargets() {
        // Aa and BB have the same hash. Delivery order differs from batch order.
        val first = outlookDraft("First")
        val second = outlookDraft("Second")
        val third = outlookDraft("Third")
        val members = mailBatch(mapOf("Aa" to first, "BB" to second, "C" to third)).drafts
        val index =
            BatchReviewIndex(
                members,
                members.associateBy { it.mailDraftId },
                mapOf("Aa" to Entry(first)),
            )
        val selected = setOf("C", "Aa")
        val empty = BatchMemberReviewMap.empty()
        val initial = index.snapshot(empty, selected, MailBatchFilter.Drafts)
        assertEquals(listOf("Aa"), initial.readyIds())
        assertEquals(1, initial.selectedCount)

        val firstPage =
            empty
                .put("C", BatchMemberReview(third.toReviewDraft()))
                .put("BB", BatchMemberReview(accessLoss = AccessLoss.Draft))
        val shown = index.snapshot(firstPage, selected, MailBatchFilter.Drafts)
        assertEquals(listOf("Aa", "C"), shown.filteredMembers.map { it.mailDraftId })
        assertEquals(2, shown.draftCount)
        assertEquals(2, shown.readyCount)
        assertEquals(2, shown.selectedCount)

        // A lost row and a restored row cancel in the totals, but change the filter and selection.
        val replacement =
            firstPage
                .put("BB", BatchMemberReview(second.toReviewDraft()))
                .put("Aa", BatchMemberReview(accessLoss = AccessLoss.Draft))
                .put("C", BatchMemberReview(third.toReviewDraft(), writing = Write.Send))
        val next = index.snapshot(replacement, selected, MailBatchFilter.Drafts)
        assertEquals(listOf("BB", "C"), next.filteredMembers.map { it.mailDraftId })
        assertEquals(2, next.draftCount)
        assertEquals(1, next.readyCount)
        assertEquals(0, next.selectedCount)
        assertEquals(listOf("BB"), next.readyIds())
        assertEquals(listOf("Aa", "C"), shown.readyIds())
        assertEquals(listOf("First", "Third"), shown.selectedDrafts().map { it.second.subject })

        val reset = index.snapshot(empty, selected, MailBatchFilter.Drafts)
        assertEquals(3, reset.draftCount)
        assertEquals(1, reset.readyCount)
        assertEquals(initial.selectedDrafts(), reset.selectedDrafts())
    }

    @Test
    fun failedAndQueuedDraftsCannotBeSelectedAndTerminalRowsKeepTheirStatus() {
        val draft = outlookDraft()
        val members =
            mailBatch(
                    mapOf(
                        "sent" to draft.copy(status = MailDraftStatus.SENT),
                        "queued" to draft.copy(status = MailDraftStatus.QUEUED),
                        "failed" to draft,
                        "missing" to null,
                    ),
                )
                .drafts
        val index = BatchReviewIndex(members, members.associateBy { it.mailDraftId }, emptyMap())
        val review = BatchMemberReview(draft.toReviewDraft())
        val reviews =
            BatchMemberReviewMap.empty()
                .put("sent", review)
                .put("queued", review)
                .put("failed", review.copy(failed = true))
                .put("missing", review)
        val rows = index.snapshot(reviews, emptySet(), MailBatchFilter.Sent)
        assertEquals(1, rows.draftCount)
        assertEquals(1, rows.sentCount)
        assertEquals(listOf("sent"), rows.filteredMembers.map { it.mailDraftId })
        assertEquals(0, rows.readyCount)
        assertFalse(rows.allTerminal)
        val recovered = reviews.put("failed", review)
        val drafts = index.snapshot(recovered, setOf("failed"), MailBatchFilter.Drafts)
        assertEquals(listOf("failed"), drafts.readyIds())
        assertEquals(1, drafts.selectedCount)
        assertTrue(
            index.snapshot(recovered, emptySet(), MailBatchFilter.All).selectedDrafts().isEmpty(),
        )
    }
}

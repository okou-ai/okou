package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.httpError
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

internal fun gmailPrompt(id: String = "first") =
    GmailSendResult.Approval(
        requestId = id,
        message = "Send this email?",
        title = "Gmail access",
        description = "Approve in Google Workspace",
        allow = GmailChoice("ALLOW_ONCE", "Allow once"),
        deny = GmailChoice("DENY_ONCE", "Deny"),
        persistent = listOf(GmailChoice("ALLOW_TOOL_ALWAYS", "Always allow this tool")),
    )

class GmailReviewedSendTest {
    private val reviewed =
        mailDraft()
            .copy(
                gmailMessageId = "revision-1",
                attachments = listOf(MailDraftAttachment("report.pdf", "application/pdf", 30)),
                inlineImages = listOf(MailDraftImage("logo", "1", "Logo")),
            )

    private fun MailTestScope.enable() {
        fixture[firstMailId] = reviewed
        fixture.onSwitches = { setOf("_googleOAuthRemediation") }
    }

    private suspend fun MailTestScope.sendBatchForReview() {
        activateWithBatch(firstMailId, secondMailId, reviewingBatch = true)
        idle {
            model.openBatchConfirmation(
                mailBatchId,
                MailDraftModel.Write.Send,
                fixture.drafts.map { it.key to it.value.toReviewDraft() },
            )
            model.confirmAndSendBatch(mailBatchId)
        }
    }

    private suspend fun MailTestScope.startGmailReview() {
        enable()
        fixture.onReviewed = { _, _, answer ->
            check(answer == null)
            gmailPrompt()
        }
        activate(firstMailId)
        sendCurrent(firstMailId)
    }

    private suspend fun MailTestScope.activatePendingRead(): MailDraft {
        enable()
        val pending =
            reviewed.copy(gmailReview = GmailReviewState.APPROVAL, detailAvailable = false)
        fixture[firstMailId] = pending
        activateReviewing(firstMailId)
        return pending
    }

    @Test
    fun deniedReadAccessCancelsARefreshAndItsQueuedChange() = mailTest {
        val pending = activatePendingRead()
        val denied = CompletableDeferred<Unit>()
        fixture.onReviewed = { _, _, _ ->
            denied.await()
            throw httpError(403)
        }
        step { model.requestRead(firstMailId, pending) }
        withHeldRead({ fixture.emitDraftChange(firstMailId) }) {
            step { fixture.emitDraftChange(firstMailId) }
            step { denied.complete(Unit) }
            assertTrue(entryOf(firstMailId).unavailable)
        }
        assertEquals(2, fixture.reads.size)
        assertNull(entryOf(firstMailId).draft)

        idle { fixture.emitDraftChange(firstMailId) }
        assertEquals(pending, entryOf(firstMailId).draft)
    }

    @Test
    fun sessionLossOnRefreshRetiresThePendingReadPromptAndItsResync() = mailTest {
        val pending = activatePendingRead()
        val release = CompletableDeferred<Unit>()
        fixture.onReviewed = { _, _, _ ->
            // The response can arrive even after the request was cancelled.
            withContext(NonCancellable) { release.await() }
            gmailPrompt()
        }
        fixture.onSessionFailure = {}
        try {
            step { model.requestRead(firstMailId, pending) }
            fixture.readFailure = httpError(401)
            step { fixture.emitDraftChange(firstMailId) }
        } finally {
            fixture.readFailure = null
            release.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(1, fixture.sessionFailures.size)
        assertTrue(model.gmailReviews.value.isEmpty())
        assertEquals(2, fixture.reads.size)
        assertNull(entryOf(firstMailId).draft)

        idle { fixture.emitDraftChange(firstMailId) }
        idle { model.requestRead(firstMailId, pending) }
        assertTrue(firstMailId in model.gmailReviews.value)
    }

    @Test
    fun missingBatchMemberRetiresTheReadPromptWithoutSubmittingAnAnswer() = mailTest {
        val pending = activatePendingRead()
        fixture.onReviewed = { _, _, _ -> gmailPrompt() }
        idle { model.requestRead(firstMailId, pending) }
        val prompt = model.gmailReviews.value.getValue(firstMailId)

        fixture.unavailableBatchMembers = setOf(firstMailId)
        idle { model.activateBatch(mailBatchId) }
        assertTrue(model.gmailReviews.value.isEmpty())
        assertTrue(entryOf(firstMailId).unavailable)
        assertNull(entryOf(firstMailId).draft)
        idle { model.chooseGmail(prompt, prompt.approval.allow) }
        assertEquals(listOf(GmailAction.Read), fixture.reviewActions)
        assertEquals(listOf(firstMailId), fixture.reads)
    }

    @Test
    fun oneTimeReadEnablesReviewAndDecliningTrashKeepsTheDraft() = mailTest {
        val pending = activatePendingRead()
        val ready = reviewed.copy(gmailReview = GmailReviewState.READY)
        fixture.onReviewed = { id, message, answer ->
            assertEquals("revision-1", message)
            when (answer) {
                null -> gmailPrompt()
                GmailAnswer("first", "ALLOW_ONCE") -> {
                    fixture[id] = ready
                    GmailSendResult.Updated(ready)
                }
                GmailAnswer("first", "DENY_ONCE") -> GmailSendResult.Declined
                else -> error("Unexpected answer")
            }
        }
        idle { model.requestRead(firstMailId, pending) }
        val read = model.gmailReviews.value.getValue(firstMailId)
        idle { model.chooseGmail(read, read.approval.allow) }
        assertTrue(entryOf(firstMailId).canDelete)
        idle { model.delete(firstMailId, ready) }
        val trash = model.gmailReviews.value.getValue(firstMailId)
        idle { model.chooseGmail(trash, trash.approval.deny) }
        assertTrue(entryOf(firstMailId).canDelete)
        val expected =
            listOf(GmailAction.Read, GmailAction.Read, GmailAction.Trash, GmailAction.Trash)
        assertEquals(expected, fixture.reviewActions)
        assertTrue(fixture.deletes.isEmpty())
        assertTrue(fixture.sends.isEmpty())
    }

    @Test
    fun batchTrashCountsOnlyConfirmedMovesAndStopsWhenClosed() = mailTest {
        enable()
        val ready = reviewed.copy(gmailReview = GmailReviewState.READY)
        fixture[firstMailId] = ready
        fixture[secondMailId] = ready.copy(gmailMessageId = "revision-2")
        fixture.onReviewed = { id, _, answer ->
            if (answer == null) gmailPrompt(id)
            else {
                val moved =
                    fixture[id].copy(
                        status = MailDraftStatus.DELETED,
                        gmailReview = GmailReviewState.TRASHED,
                        detailAvailable = false,
                    )
                fixture[id] = moved
                GmailSendResult.Updated(moved)
            }
        }
        activateWithBatch(firstMailId, secondMailId, reviewingBatch = true)
        idle {
            model.discardBatch(
                mailBatchId,
                fixture.drafts.keys.toList(),
                fixture.drafts.mapValues { it.value.toReviewDraft() },
            )
        }
        val first = model.gmailReviews.value.getValue(firstMailId)
        idle { model.chooseGmail(first, first.approval.allow) }
        assertTrue(secondMailId in model.gmailReviews.value)
        idle { model.closeBatchReview(mailBatchId) }
        assertTrue(model.gmailReviews.value.isEmpty())
        assertEquals(GmailReviewState.TRASHED, fixture[firstMailId].gmailReview)
        assertEquals(MailDraftStatus.DRAFT, fixture[secondMailId].status)
        assertEquals(List(3) { GmailAction.Trash }, fixture.reviewActions)
        assertTrue(fixture.deletes.isEmpty())
    }

    @Test
    fun onlyCurrentChallengeCanResumeOriginalRevisionAndPartsSurvive() = mailTest {
        enable()
        val answers = mutableListOf<GmailAnswer?>()
        fixture.onReviewed = { id, message, answer ->
            assertEquals("revision-1", message)
            answers += answer
            when (answer) {
                null -> gmailPrompt()
                GmailAnswer("first", "ALLOW_TOOL_ALWAYS") -> gmailPrompt("second")
                GmailAnswer("second", "ALLOW_ONCE") -> {
                    val sent = reviewed.copy(status = MailDraftStatus.SENT)
                    fixture[id] = sent
                    GmailSendResult.Updated(
                        sent.copy(attachments = emptyList(), inlineImages = null),
                    )
                }
                else -> error("Unexpected answer")
            }
        }
        activate(firstMailId)
        sendCurrent(firstMailId)
        val first = model.gmailReviews.value.getValue(firstMailId)
        idle {
            model.chooseGmail(first, first.approval.persistent.single())
            model.chooseGmail(first, first.approval.allow)
        }
        val second = model.gmailReviews.value.getValue(firstMailId)
        idle {
            model.chooseGmail(first, first.approval.deny)
            model.chooseGmail(second, second.approval.allow)
        }
        val gmailAnswer = GmailAnswer("first", "ALLOW_TOOL_ALWAYS")
        assertEquals(listOf(null, gmailAnswer, GmailAnswer("second", "ALLOW_ONCE")), answers)
        assertEquals(fixture[firstMailId], entryOf(firstMailId).draft)
        assertTrue(model.gmailReviews.value.isEmpty())
        assertTrue(fixture.sends.isEmpty())
    }

    @Test
    fun changedOrExternallySentDraftRetiresThePromptWithoutAnAnswer() = mailTest {
        startGmailReview()
        val stale = model.gmailReviews.value.getValue(firstMailId)
        fixture[firstMailId] = reviewed.copy(gmailMessageId = "new", subject = "Changed")
        idle { fixture.emitDraftChange(firstMailId) }
        assertTrue(model.gmailReviews.value.isEmpty())
        assertEquals(MailDraftModel.Error.ReviewChanged, errorOf(firstMailId))
        sendCurrent(firstMailId)
        idle { model.chooseGmail(stale, stale.approval.allow) }
        assertTrue(model.gmailReviews.value.isNotEmpty())
        fixture[firstMailId] = fixture[firstMailId].copy(status = MailDraftStatus.SENT)
        idle { fixture.emitDraftChange(firstMailId) }
        assertStatusClean(firstMailId, MailDraftStatus.SENT)
        assertTrue(model.gmailReviews.value.isEmpty())
    }

    @Test
    fun failedRefreshWhileAwaitingApprovalAllowsFreshReviewAfterReadback() = mailTest {
        startGmailReview()
        val stale = model.gmailReviews.value.getValue(firstMailId)
        fixture.readFailure = ApiFailure.Network(IOException("Interrupted refresh"))
        idle { fixture.emitDraftChange(firstMailId) }
        assertTrue(model.gmailReviews.value.isEmpty())
        fixture.readFailure = null
        idle { model.checkStatus(firstMailId) }
        assertEditable(firstMailId, reviewed)
        sendCurrent(firstMailId)
        idle { model.chooseGmail(stale, stale.approval.allow) }
        assertTrue(firstMailId in model.gmailReviews.value)
    }

    @Test
    fun inFlightReadbackRetiresThePromptAndBlocksFurtherActions() = mailTest {
        startGmailReview()
        val stale = model.gmailReviews.value.getValue(firstMailId)
        fixture[firstMailId] = reviewed.copy(status = MailDraftStatus.SENDING)
        idle { fixture.emitDraftChange(firstMailId) }
        idle { model.chooseGmail(stale, stale.approval.allow) }
        assertTrue(model.gmailReviews.value.isEmpty())
        assertLocked(firstMailId, MailDraftStatus.SENDING)
        fixture[firstMailId] = reviewed.copy(status = MailDraftStatus.SENT)
        idle { fixture.emitDraftChange(firstMailId) }
        assertStatusClean(firstMailId, MailDraftStatus.SENT)
    }

    @Test
    fun lostAnswerResponseLocksEvenAfterEditableReadback() = mailTest {
        enable()
        var requests = 0
        fixture.onReviewed = { _, _, answer ->
            requests++
            if (answer != null) throw ApiFailure.Network(IOException("Lost response"))
            gmailPrompt()
        }
        activate(firstMailId)
        sendCurrent(firstMailId)
        val review = model.gmailReviews.value.getValue(firstMailId)
        idle { model.chooseGmail(review, review.approval.allow) }
        sendCurrent(firstMailId)
        assertSendLocked(firstMailId)
        assertEquals(2, requests)
        assertTrue(fixture.sends.isEmpty())
    }

    @Test
    fun mixedBatchDenialSkipsOnlyOneAndOutlookUsesDirectSend() = mailTest {
        enable()
        fixture[secondMailId] = outlookDraft()
        fixture.onReviewed = { _, _, answer ->
            if (answer == null) gmailPrompt()
            else {
                assertEquals(GmailAnswer("first", "DENY_ONCE"), answer)
                GmailSendResult.Declined
            }
        }
        sendBatchForReview()
        assertTrue(fixture.sends.isEmpty())
        val review = model.gmailReviews.value.getValue(firstMailId)
        idle { model.chooseGmail(review, review.approval.deny) }
        assertTrue(fixture.batchSends.isEmpty())
        assertEquals(listOf(secondMailId), fixture.sends)
        assertTrue(entryOf(firstMailId).canSend)
        assertEquals(1, batchResult().sent)
        assertEquals(1, batchResult().skipped)
    }

    @Test
    fun closingStopsTheBatchAndOnlyRestoresSelection() =
        mailTest(immediate = true) {
            enable()
            fixture[secondMailId] = reviewed.copy(gmailMessageId = "revision-2")
            val requests = mutableListOf<String>()
            fixture.onReviewed = { id, _, _ ->
                requests += id
                gmailPrompt()
            }
            sendBatchForReview()
            val stale = model.gmailReviews.value.getValue(firstMailId)
            idle { model.closeBatchReview(mailBatchId) }
            idle {
                model.activateBatch(mailBatchId, reviewing = true)
                model.chooseGmail(stale, stale.approval.allow)
            }
            assertTrue(model.gmailReviews.value.isEmpty())
            assertEquals(listOf(firstMailId), requests)
            val expectedKeys = fixture.drafts.keys
            assertEquals(expectedKeys, model.batchReviews.value.getValue(mailBatchId).selectedIds)
            assertTrue(fixture.batchSends.isEmpty())
        }

    @Test
    fun latePromptAfterReopeningKeepsOnlyRemainingDraftsSelected() = mailTest {
        enable()
        fixture[secondMailId] = reviewed.copy(gmailMessageId = "revision-2")
        val late = CompletableDeferred<GmailSendResult>()
        fixture.onReviewed = { id, _, _ ->
            if (id == firstMailId) {
                val sent = reviewed.copy(status = MailDraftStatus.SENT)
                fixture[id] = sent
                GmailSendResult.Updated(sent)
            } else late.await()
        }
        sendBatchForReview()
        assertEquals(MailDraftStatus.SENT, statusOf(firstMailId))
        idle {
            model.closeBatchReview(mailBatchId)
            model.activateBatch(mailBatchId, reviewing = true)
            late.complete(gmailPrompt())
        }
        assertTrue(model.gmailReviews.value.isEmpty())
        val expectedSet = setOf(secondMailId)
        assertEquals(expectedSet, model.batchReviews.value.getValue(mailBatchId).selectedIds)
        assertEditable(secondMailId)
    }

    @Test
    fun batchSeparatesFailedChallengeRefreshFromLostAnswerResponse() = mailTest {
        enable()
        fixture[secondMailId] = reviewed.copy(gmailMessageId = "revision-2")
        fixture.onReviewed = { id, _, answer ->
            if (answer != null) throw ApiFailure.Network(IOException("Lost response"))
            gmailPrompt(id)
        }
        sendBatchForReview()
        assertTrue(firstMailId in model.gmailReviews.value)
        fixture.onGet = { id ->
            if (id == firstMailId) throw ApiFailure.Network(IOException("Interrupted refresh"))
            fixture[id]
        }
        idle { fixture.emitDraftChange(firstMailId) }
        fixture.onGet = null
        val second = model.gmailReviews.value.getValue(secondMailId)
        idle { model.chooseGmail(second, second.approval.allow) }
        assertEquals(1, batchResult().failed)
        assertEquals(1, batchResult().awaitingConfirmation)
        assertTrue(entryOf(firstMailId).canSend)
        assertSendLocked(secondMailId)
    }
}

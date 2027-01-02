package ai.okou.android.chat

import ai.okou.android.SuspendGate
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.expectFailure
import ai.okou.android.api.httpError
import ai.okou.android.completeOnExit
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.flow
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

class GmailReadRefreshTest {
    @Test
    fun reviewAccessDuringRefreshOnlyRequestsTheCurrentGmailRevision() {
        for (changed in listOf(false, true)) {
            mailTest {
                val pending =
                    mailDraft()
                        .copy(
                            gmailMessageId = "revision-1",
                            gmailReview = GmailReviewState.APPROVAL,
                            detailAvailable = false,
                        )
                val latest = if (changed) pending.copy(gmailMessageId = "revision-2") else pending
                fixture[firstMailId] = pending
                val requests = mutableListOf<String>()
                fixture.onReviewed = { _, revision, _ ->
                    requests += revision
                    gmailPrompt(revision)
                }
                activateReviewing(firstMailId)
                fixture[firstMailId] = latest
                withHeldRead({ fixture.emitDraftChange(firstMailId) }) {
                    step { model.requestRead(firstMailId, pending) }
                    assertTrue(model.gmailReviews.value.isEmpty())
                }

                assertEquals(latest, entryOf(firstMailId).draft)
                if (changed) {
                    assertTrue(requests.isEmpty())
                    idle { model.requestRead(firstMailId, latest) }
                }
                assertEquals(listOf(latest.gmailMessageId), requests)
                assertEquals(latest, model.gmailReviews.value.getValue(firstMailId).draft)
                assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
            }
        }
    }

    @Test
    fun aLateHeaderCannotUndoAOneTimeReadOfTheSameMessage() {
        for (status in listOf(MailDraftStatus.DRAFT, MailDraftStatus.SENT)) {
            verifyApprovedDetail(status, back = false)
            verifyApprovedDetail(status, back = true)
        }
    }

    private fun verifyApprovedDetail(status: MailDraftStatus, back: Boolean) = mailTest {
        val ready =
            mailDraft()
                .copy(
                    status = status,
                    gmailMessageId = "revision-1",
                    gmailReview = GmailReviewState.READY,
                )
        // Allow once does not authorize another passive read.
        val pending =
            ready.copy(
                gmailReview = GmailReviewState.APPROVAL,
                detailAvailable = false,
                to = emptyList(),
                body = "",
            )
        fixture[firstMailId] = pending
        fixture.onSwitches = { setOf("_googleOAuthRemediation") }
        fixture.onReviewed = { _, _, choice ->
            if (choice == null) gmailPrompt() else GmailSendResult.Updated(ready)
        }
        val header = SuspendGate()
        fixture.reviewStreamHandler = {
            flow {
                header.hold()
                emit(MailReviewItem(firstMailId, pending.toReviewDraft()))
            }
        }
        completeOnExit(header.release) {
            step { model.activateBatch(mailBatchId, reviewing = true) }
            header.started.await()
            model.selectBatchDraft(mailBatchId, firstMailId)
            activateReviewing(firstMailId)
            idle { model.requestRead(firstMailId, pending) }
            val prompt = model.gmailReviews.value.getValue(firstMailId)
            idle { model.chooseGmail(prompt, prompt.approval.allow) }
            assertEquals(ready, entryOf(firstMailId).draft)
            if (back) {
                model.selectBatchDraft(mailBatchId, null)
                deactivate(firstMailId)
            }
            idle { header.release.complete(Unit) }
        }
        if (!back) assertEquals(ready, entryOf(firstMailId).draft)
        fun row() = model.batchMemberReviews.value.getValue(mailBatchId).getValue(firstMailId)
        assertEquals(ready.toReviewDraft(), row().summary)
        assertEquals(status == MailDraftStatus.DRAFT, row().canSend)
        assertEquals(listOf(firstMailId), fixture.reads)

        fixture.reviewStreamHandler = null
        idle { fixture.emitDraftChange(firstMailId) }
        assertEquals(pending.toReviewDraft(), row().summary)
        assertFalse(row().canSend)
    }

    @Test
    fun unchangedRefreshPreservesTheChoiceAndTheOneTimeGrant() {
        for (immediate in listOf(false, true)) {
            verifyRefresh(immediate, answerFirst = false)
            verifyRefresh(immediate, answerFirst = true)
        }
    }

    @Test
    fun changedRevisionRetiresTheChoiceBeforeSubmittingIt() {
        verifyRefresh(immediate = false, answerFirst = false, changed = true)
    }

    private fun verifyRefresh(immediate: Boolean, answerFirst: Boolean, changed: Boolean = false) =
        mailTest(immediate) {
            val ready =
                mailDraft("Sent")
                    .copy(
                        status = MailDraftStatus.SENT,
                        gmailMessageId = "revision-1",
                        gmailReview = GmailReviewState.READY,
                    )
            val pending =
                ready.copy(gmailReview = GmailReviewState.APPROVAL, detailAvailable = false)
            val fresh = if (changed) pending.copy(gmailMessageId = "revision-2") else pending
            fixture[firstMailId] = pending
            fixture.onSwitches = { setOf("_googleOAuthRemediation") }
            val answer = SuspendGate()
            fixture.onReviewed = { _, _, choice ->
                if (choice == null) gmailPrompt()
                else {
                    answer.hold()
                    GmailSendResult.Updated(ready)
                }
            }
            activateReviewing(firstMailId)
            idle { model.requestRead(firstMailId, pending) }
            val prompt = model.gmailReviews.value.getValue(firstMailId)
            completeOnExit(answer.release) {
                if (answerFirst) {
                    step { model.chooseGmail(prompt, prompt.approval.allow) }
                    answer.started.await()
                }
                fixture[firstMailId] = fresh
                withHeldRead({ fixture.emitDraftChange(firstMailId) }) {
                    if (!answerFirst) step { model.chooseGmail(prompt, prompt.approval.allow) }
                    step { answer.release.complete(Unit) }
                }
            }
            assertEquals(if (changed) fresh else ready, entryOf(firstMailId).draft)
            assertEquals(if (changed) 1 else 2, fixture.reviewActions.size)
            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
            assertTrue(model.gmailReviews.value.isEmpty())
        }
}

class GmailSwitchAccessTest {
    @Test
    fun losingGmailReviewStopsBatchTrashAtTheOpenPromptAndKeepsBothDraftsSelected() {
        for (denied in listOf(false, true)) {
            mailTest {
                val ready =
                    mailDraft()
                        .copy(gmailMessageId = "revision-1", gmailReview = GmailReviewState.READY)
                fixture[firstMailId] = ready
                fixture[secondMailId] = ready.copy(gmailMessageId = "revision-2")
                fixture.onSwitches = { setOf("_googleOAuthRemediation") }
                fixture.featureSwitches.read()
                fixture.onReviewed = { id, _, _ -> gmailPrompt(id) }
                activateWithBatch(firstMailId, secondMailId, reviewingBatch = true)
                idle {
                    selectAndConfirmBatch(MailDraftModel.Write.Delete, firstMailId, secondMailId)
                }
                val held = model.gmailReviews.value.getValue(firstMailId)

                fixture.onSwitches = { throw httpError(503) }
                expectFailure<ApiFailure.Http> { fixture.featureSwitches.read() }
                assertSame(held, model.gmailReviews.value[firstMailId])

                if (denied) {
                    fixture.onSwitches = { throw httpError(403) }
                    expectFailure<ApiFailure.Http> { fixture.featureSwitches.read() }
                } else {
                    fixture.onSwitches = { emptySet() }
                    fixture.featureSwitches.read()
                }
                idle { model.chooseGmail(held, held.approval.allow) }
                assertTrue(model.gmailReviews.value.isEmpty())
                assertEquals(listOf(GmailAction.Trash), fixture.reviewActions)
                assertEquals(2, batchResult().notStarted)
                assertEquals(
                    setOf(firstMailId, secondMailId),
                    model.batchReviews.value.getValue(mailBatchId).selectedIds,
                )
                assertEditable(firstMailId, ready)
                assertEditable(secondMailId, fixture[secondMailId])
            }
        }
    }

    @Test
    fun restoringSwitchAccessDuringTrashPreflightRequiresFreshConfirmation() = mailTest {
        fixture[firstMailId] =
            mailDraft().copy(gmailMessageId = "revision-1", gmailReview = GmailReviewState.READY)
        fixture.onReviewed = { _, _, _ -> GmailSendResult.Declined }
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        withHeldRead({ selectAndConfirmBatch(MailDraftModel.Write.Delete, firstMailId) }) {
            fixture.onSwitches = { throw httpError(403) }
            expectFailure<ApiFailure.Http> { fixture.featureSwitches.read() }
            fixture.onSwitches = { setOf("_googleOAuthRemediation") }
            fixture.featureSwitches.read()
        }
        assertTrue(fixture.reviewActions.isEmpty())
        assertEquals(1, batchResult().notStarted)
        idle { selectAndConfirmBatch(MailDraftModel.Write.Delete, firstMailId) }
        assertEquals(listOf(GmailAction.Trash), fixture.reviewActions)
    }

    @Test
    fun restoringAccessDuringPreflightDoesNotRestoreAConfirmedSend() {
        for (batch in listOf(false, true)) {
            mailTest {
                val draft = mailDraft().copy(gmailMessageId = "revision-1")
                fixture[firstMailId] = draft
                val enabled = setOf("_googleOAuthRemediation")
                fixture.onSwitches = { enabled }
                fixture.onReviewed = { _, _, _ -> gmailPrompt() }
                fixture.featureSwitches.read()
                activateWithBatch(firstMailId, reviewingBatch = true)
                withHeldRead({
                    if (batch) selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId)
                    else model.send(firstMailId, draft)
                }) {
                    fixture.onSwitches = { throw httpError(403) }
                    expectFailure<ApiFailure.Http> { fixture.featureSwitches.read() }
                    fixture.onSwitches = { enabled }
                    fixture.featureSwitches.read()
                }
                assertTrue(fixture.reviewActions.isEmpty())
                assertTrue(fixture.sends.isEmpty())
                assertEditable(firstMailId, draft)
                if (batch) assertEquals(1, batchResult().notStarted)
            }
        }
    }

    @Test
    fun deniedRefreshRetiresThePromptButKeepsTheDraftForAFreshReview() = mailTest {
        val draft = mailDraft().copy(gmailMessageId = "revision-1")
        fixture[firstMailId] = draft
        fixture.onSwitches = { setOf("_googleOAuthRemediation") }
        fixture.onReviewed = { _, _, answer ->
            check(answer == null)
            gmailPrompt()
        }
        activate(firstMailId)
        sendCurrent(firstMailId)
        val held = model.gmailReviews.value.getValue(firstMailId)

        fixture.onSwitches = { throw httpError(503) }
        expectFailure<ApiFailure.Http> { fixture.featureSwitches.read() }
        assertEquals(held, model.gmailReviews.value[firstMailId])

        fixture.onSwitches = { throw httpError(403) }
        expectFailure<ApiFailure.Http> { fixture.featureSwitches.read() }
        idle { model.chooseGmail(held, held.approval.allow) }
        assertTrue(model.gmailReviews.value.isEmpty())
        assertEquals(draft, entryOf(firstMailId).draft)
        assertTrue(entryOf(firstMailId).canSend)

        sendCurrent(firstMailId)
        assertEquals(draft, entryOf(firstMailId).draft)
        assertEquals(MailDraftModel.Error.WriteRejected, errorOf(firstMailId))
        assertTrue(fixture.sends.isEmpty())
        assertEquals(listOf(GmailAction.Send), fixture.reviewActions)

        fixture.onSwitches = { setOf("_googleOAuthRemediation") }
        sendCurrent(firstMailId)
        val fresh = model.gmailReviews.value.getValue(firstMailId)
        idle { model.chooseGmail(held, held.approval.allow) }
        assertSame(fresh, model.gmailReviews.value[firstMailId])
        assertEquals(listOf(GmailAction.Send, GmailAction.Send), fixture.reviewActions)
    }
}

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
            selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId, secondMailId)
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
    fun batchUpdatesRetireOnlyConflictingReadApprovals() {
        val draft = MailDraftStatus.DRAFT
        val queued = MailDraftStatus.QUEUED
        // An older header conflicts, even though both versions are drafts.
        verifyReadDuringBatchUpdate(draft, draft, oldHeader = true)
        verifyReadDuringBatchUpdate(draft, queued)
        verifyReadDuringBatchUpdate(queued, draft)
        verifyReadDuringBatchUpdate(queued, queued)
        verifyReadDuringBatchUpdate(MailDraftStatus.SENT, MailDraftStatus.SENT)
    }

    private fun verifyReadDuringBatchUpdate(
        before: MailDraftStatus,
        after: MailDraftStatus,
        oldHeader: Boolean = false,
    ) = mailTest {
        enable()
        val header = SuspendGate()
        val answer = SuspendGate()
        val ready = reviewed.copy(status = before, gmailReview = GmailReviewState.READY)
        val pending = ready.copy(gmailReview = GmailReviewState.APPROVAL, detailAvailable = false)
        fixture[firstMailId] = pending
        fixture.reviewStreamHandler = {
            flow {
                header.hold()
                val old = ready.copy(gmailMessageId = "older", subject = "Older")
                emit(MailReviewItem(firstMailId, old.toReviewDraft()))
            }
        }
        fixture.onReviewed = { _, _, choice ->
            if (choice == null) gmailPrompt()
            else {
                withContext(NonCancellable) { answer.hold() }
                GmailSendResult.Updated(ready)
            }
        }
        completeOnExit(header.release, answer.release) {
            step { model.activateBatch(mailBatchId, reviewing = true) }
            header.started.await()
            model.selectBatchDraft(mailBatchId, firstMailId)
            activateReviewing(firstMailId)
            step { model.requestRead(firstMailId, pending) }
            val prompt = model.gmailReviews.value.getValue(firstMailId)
            val unchanged = !oldHeader && before == after
            if (unchanged) {
                assertEquals(listOf(firstMailId), fixture.reads)
                idle { fixture.changes.emit(ChatChanges(resync = true)) }
                assertSame(prompt, model.gmailReviews.value[firstMailId])
            }
            val readsBeforeAnswer = fixture.reads.toList()
            step { model.chooseGmail(prompt, prompt.approval.allow) }
            answer.started.await()

            if (unchanged) {
                // An unrelated member changes while Google is answering this read.
                step { fixture.emitDraftChange(secondMailId) }
                idle { answer.release.complete(Unit) }
                assertEquals(ready, entryOf(firstMailId).draft)
                assertEquals(readsBeforeAnswer, fixture.reads)
            } else {
                fixture[firstMailId] =
                    if (after == MailDraftStatus.DRAFT) mailDraft().asReconnect()
                    else ready.copy(status = after)
                withHeldRead({
                    if (oldHeader) header.release.complete(Unit)
                    else fixture.emitDraftChange(secondMailId)
                }) {
                    step { answer.release.complete(Unit) }
                    assertEquals(after, batchDrafts().first().status)
                    model.selectBatchDraft(mailBatchId, null)
                    deactivate(firstMailId)
                }
                model.toggleBatchSelection(mailBatchId, firstMailId, true)
                assertTrue(model.batchReviews.value.getValue(mailBatchId).selectedIds.isEmpty())
                if (oldHeader) {
                    val rows = model.batchMemberReviews.value.getValue(mailBatchId)
                    assertTrue(rows.getValue(firstMailId).summary?.needsReconnect == true)
                }
            }
            assertEquals(listOf(GmailAction.Read, GmailAction.Read), fixture.reviewActions)
        }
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
            // A delayed footer tap must not open a confirmation behind the closed panel.
            model.openBatchConfirmation(
                mailBatchId,
                MailDraftModel.Write.Send,
                fixture.drafts.map { (id, draft) -> id to draft.toReviewDraft() },
            )
            idle {
                model.activateBatch(mailBatchId, reviewing = true)
                model.chooseGmail(stale, stale.approval.allow)
            }
            assertTrue(model.gmailReviews.value.isEmpty())
            assertEquals(listOf(firstMailId), requests)
            assertSendPreview(firstMailId, secondMailId)
            assertTrue(fixture.batchSends.isEmpty())
        }

    private fun MailTestScope.assertSendPreview(vararg expected: String) {
        val review = model.batchReviews.value.getValue(mailBatchId)
        assertNull(review.dialog)
        val rows = model.batchMemberReviews.value.getValue(mailBatchId)
        val displayed = batchDrafts().selectedBatchDrafts(review.selectedIds) { rows[it] }
        model.openBatchConfirmation(mailBatchId, MailDraftModel.Write.Send, displayed)
        val dialog = model.batchReviews.value.getValue(mailBatchId).dialog
        assertEquals(expected.toList(), dialog?.ids)
        assertEquals(expected.toSet(), review.selectedIds)
    }

    private suspend fun MailTestScope.awaitFirstApproval(vararg ids: String) {
        enable()
        for (id in ids) fixture[id] = reviewed.copy(gmailMessageId = id)
        fixture.onReviewed = { id, _, answer ->
            if (answer == null) gmailPrompt(id) else GmailSendResult.Declined
        }
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        idle { selectAndConfirmBatch(MailDraftModel.Write.Send, *ids) }
        assertTrue(firstMailId in model.gmailReviews.value)
    }

    private suspend fun MailTestScope.reopenAfterRecovery() {
        model.deactivateBatch(mailBatchId)
        fixture.unavailableBatchMembers = emptySet()
        idle { model.activateBatch(mailBatchId, reviewing = true) }
    }

    @Test
    fun reopeningAfterAccessReturnsRequiresSelectingTheRecoveredDraftAgain() = mailTest {
        awaitFirstApproval(firstMailId, secondMailId)
        fixture.unavailableBatchMembers = setOf(secondMailId)
        idle { fixture.emitDraftChange(secondMailId) }
        assertEquals(setOf(firstMailId), model.batchReviews.value.getValue(mailBatchId).selectedIds)
        idle { model.closeBatchReview(mailBatchId) }
        reopenAfterRecovery()
        assertTrue(
            model.batchMemberReviews.value.getValue(mailBatchId).getValue(secondMailId).canSend,
        )
        assertSendPreview(firstMailId)
    }

    @Test
    fun advancingApprovalDoesNotReinstateAClearedSelectionOnReopen() =
        mailTest(immediate = true) {
            awaitFirstApproval(firstMailId, secondMailId, thirdMailId)
            fixture.unavailableBatchMembers = setOf(thirdMailId)
            idle { fixture.emitDraftChange(thirdMailId) }
            val first = model.gmailReviews.value.getValue(firstMailId)
            idle { model.chooseGmail(first, first.approval.deny) }
            assertTrue(secondMailId in model.gmailReviews.value)
            idle { model.closeBatchReview(mailBatchId) }
            reopenAfterRecovery()
            assertSendPreview(secondMailId)
        }

    @Test
    fun cardRefreshWhileClosedRemovesUnavailableDraftsFromTheNextConfirmation() = mailTest {
        awaitFirstApproval(firstMailId, secondMailId)
        idle { model.closeBatchReview(mailBatchId) }
        fixture.unavailableBatchMembers = setOf(secondMailId)
        idle { fixture.emitDraftChange(secondMailId) }
        assertFalse(batchDrafts().last().isAvailable)
        reopenAfterRecovery()
        assertSendPreview(firstMailId)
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

    @Test
    fun lateReadApprovalCannotCrashOrClearANewWritePrompt() {
        data class Case(
            val batch: Boolean,
            val send: Boolean,
            val immediate: Boolean = false,
            val closed: Boolean = true,
            val lateFailure: ApiFailure? = null,
        )
        val cases =
            listOf(
                Case(batch = false, send = true),
                Case(batch = false, send = false),
                Case(batch = true, send = true),
                Case(batch = true, send = false),
                Case(batch = true, send = true, immediate = true),
                Case(batch = false, send = false, immediate = true),
                Case(batch = true, send = false, closed = false),
                Case(batch = false, send = true, closed = false, lateFailure = httpError(429)),
            )
        for (case in cases) {
            mailTest(immediate = case.immediate) {
                val ready = reviewed.copy(gmailReview = GmailReviewState.READY)
                val pending =
                    ready.copy(gmailReview = GmailReviewState.APPROVAL, detailAvailable = false)
                fixture.onSwitches = { setOf("_googleOAuthRemediation") }
                fixture[firstMailId] = pending
                val answerGate = SuspendGate()
                fixture.onReviewed = { id, _, answer ->
                    if (answer == null) gmailPrompt(id)
                    else {
                        fixture[id] = ready
                        withContext(NonCancellable) { answerGate.hold() }
                        case.lateFailure?.let { throw it }
                        GmailSendResult.Updated(ready)
                    }
                }
                activateReviewing(firstMailId)
                idle { model.requestRead(firstMailId, pending) }
                val readPrompt = model.gmailReviews.value.getValue(firstMailId)
                completeOnExit(answerGate.release) {
                    step { model.chooseGmail(readPrompt, readPrompt.approval.allow) }
                    answerGate.started.await()
                    if (case.closed) {
                        idle {
                            model.closeDraftReview(firstMailId)
                            deactivate(firstMailId)
                        }
                    }
                    when {
                        case.batch -> idle { model.activateBatch(mailBatchId, reviewing = true) }
                        case.closed -> activateReviewing(firstMailId)
                        else -> refreshIdle(firstMailId)
                    }
                    if (!case.batch) assertNull(model.gmailReviews.value[firstMailId])
                    step {
                        if (case.batch) {
                            val write =
                                if (case.send) MailDraftModel.Write.Send
                                else MailDraftModel.Write.Delete
                            selectAndConfirmBatch(write, firstMailId)
                        } else if (case.send) {
                            model.send(firstMailId, ready)
                        } else {
                            model.delete(firstMailId, ready)
                        }
                    }
                    val writePrompt = model.gmailReviews.value[firstMailId]
                    assertNotNull(writePrompt)
                    assertNotSame(readPrompt, writePrompt)
                    idle { answerGate.release.complete(Unit) }
                    assertSame(writePrompt, model.gmailReviews.value[firstMailId])
                    if (!case.batch) assertNull(entryOf(firstMailId).error)
                    val expectedAction = if (case.send) GmailAction.Send else GmailAction.Trash
                    assertEquals(
                        listOf(GmailAction.Read, GmailAction.Read, expectedAction),
                        fixture.reviewActions,
                    )
                    idle {
                        if (case.batch) model.closeBatchReview(mailBatchId)
                        else model.closeDraftReview(firstMailId)
                    }
                }
            }
        }
    }

    @Test
    fun reopeningADraftAllowsAFreshReadWhileTheClosedReadUnwinds() = mailTest {
        val pending = activatePendingRead()
        val firstGate = SuspendGate()
        var calls = 0
        fixture.onReviewed = { id, _, _ ->
            calls++
            if (calls == 1) {
                withContext(NonCancellable) { firstGate.hold() }
                throw httpError(403)
            } else {
                gmailPrompt("fresh-$id")
            }
        }
        completeOnExit(firstGate.release) {
            step { model.requestRead(firstMailId, pending) }
            firstGate.started.await()
            idle {
                model.closeDraftReview(firstMailId)
                deactivate(firstMailId)
            }
            activateReviewing(firstMailId)
            idle { model.requestRead(firstMailId, pending) }
            val prompt = model.gmailReviews.value[firstMailId]
            assertNotNull(prompt)
            idle { firstGate.release.complete(Unit) }
            assertSame(prompt, model.gmailReviews.value[firstMailId])
            assertFalse(entryOf(firstMailId).unavailable)
            assertEquals(pending, entryOf(firstMailId).draft)
        }
    }
}

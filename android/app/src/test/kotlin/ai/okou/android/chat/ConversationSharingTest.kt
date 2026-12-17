package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ConversationShareCreated
import ai.okou.android.api.generated.ConversationShareVisibility
import ai.okou.android.api.generated.ConversationShareVisibilityAudience
import ai.okou.android.api.generated.ConversationShareVisibilityOrganization
import ai.okou.android.api.generated.CreateConversationShareRequest
import ai.okou.android.api.generated.CreateConversationShareRequestAudience
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequest
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequestAudience
import java.net.SocketTimeoutException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationSharingTest {
    @Test
    fun aSteerReplySharesOnlyItsOwnPromptAndUsesTheSameReceiptRecovery() = runTest {
        val first = message(1, HistoryRole.User)
        val firstReply = message(2, HistoryRole.Assistant)
        val steer = message(3, HistoryRole.User)
        val answer = message(4, HistoryRole.Assistant)
        val history = transcript(first, firstReply, steer, answer)
        val service = ShareService().apply { loseResponse = true }
        val visit =
            ConversationShareVisit(
                "chat",
                service,
                this,
                { history },
                { true },
                {},
                {},
                replyId = answer.id,
            )
        visit.prepare()
        val preview = visit.settled()
        assertEquals(ConversationSharePanel.Review, preview.panel)
        assertEquals(listOf(steer.id, answer.id), preview.rows.map { it.message.id })
        visit.create()
        assertEquals(ConversationSharePanel.Link, visit.settled().panel)
        val request = service.attempts.single()
        assertEquals(listOf(steer.id, answer.id), request.eventIds)
        assertEquals(listOf(request.id), service.reads)
    }

    @Test
    fun unavailableSingleReplyShareDisablesAudienceSelectionAndKeepsItsProblem() = runTest {
        val question = message(1, HistoryRole.User)
        val answer = message(2, HistoryRole.Assistant)
        var history = transcript(question, answer)
        val service = ShareService()
        val visit =
            ConversationShareVisit(
                "chat",
                service,
                this,
                { history },
                { true },
                {},
                {},
                replyId = answer.id,
            )
        visit.prepare()
        assertTrue(visit.settled().canSelectAudience)

        history = transcript(question)
        visit.create()
        val unavailable = visit.settled()
        assertEquals(ConversationSharePanel.Review, unavailable.panel)
        assertEquals(ConversationShareProblem.ChangedSelection, unavailable.problem)
        assertFalse(unavailable.canCreate)
        assertFalse(unavailable.canSelectAudience)

        visit.selectAudience(ConversationShareVisibilityAudience.PUBLIC)
        assertEquals(ConversationShareVisibilityAudience.PRIVATE, visit.state.value.audience)
        assertEquals(ConversationShareProblem.ChangedSelection, visit.state.value.problem)
    }

    @Test
    fun missingHistoryBeforeCreateLocksSingleReplyShareWithUnavailable() = runTest {
        val question = message(1, HistoryRole.User)
        val answer = message(2, HistoryRole.Assistant)
        var history: HistoryTranscript? = transcript(question, answer)
        val service = ShareService()
        val visit =
            ConversationShareVisit(
                "chat",
                service,
                this,
                { history },
                { true },
                {},
                {},
                replyId = answer.id,
            )
        visit.prepare()
        assertTrue(visit.settled().canSelectAudience)

        history = null
        visit.create()
        val unavailable = visit.settled()
        assertEquals(ConversationSharePanel.Review, unavailable.panel)
        assertEquals(ConversationShareProblem.Unavailable, unavailable.problem)
        assertTrue(unavailable.selected.isEmpty())
        assertTrue(unavailable.rows.isEmpty())
        assertFalse(unavailable.canCreate)
        assertFalse(unavailable.canSelectAudience)

        visit.selectAudience(ConversationShareVisibilityAudience.PUBLIC)
        assertEquals(ConversationShareVisibilityAudience.PRIVATE, visit.state.value.audience)
        assertEquals(ConversationShareProblem.Unavailable, visit.state.value.problem)
    }

    @Test
    fun onlyVisibleSettledEventsEnterTheSelectionAndNewRowsDoNotJoinIt() = runTest {
        val question = message(1, HistoryRole.User)
        val work = message(2, HistoryRole.Assistant)
        val reply = message(3, HistoryRole.Assistant)
        val unclaimed = message(4, HistoryRole.User).copy(runId = null)
        val rejected = message(5, HistoryRole.User).copy(rejected = true)
        val queued = message(6, HistoryRole.User).copy(queued = true)
        val stream = message(7, HistoryRole.Assistant).copy(streaming = true, runId = "other")
        val legacy =
            message(8, HistoryRole.Assistant).copy(status = "run.completed", runId = "other")
        val activeOutput = message(9, HistoryRole.Assistant).copy(runId = "active")
        var history =
            transcript(
                    question,
                    work,
                    reply,
                    unclaimed,
                    rejected,
                    queued,
                    stream,
                    legacy,
                    activeOutput,
                )
                .copy(pendingInputIds = setOf(unclaimed.id), liveRunIds = listOf("active"))
        val service = ShareService()
        val visit = ConversationShareVisit("chat", service, this, { history }, { true }, {}, {})
        visit.prepare()
        assertEquals(listOf(question.id, reply.id), visit.settled().rows.map { it.message.id })
        visit.toggleAll()
        visit.review()
        // A revocation and an arrival while the preview is open cannot change what gets published.
        history = transcript(reply, message(10, HistoryRole.User).copy(runId = "next"))
        visit.create()
        val refreshed = visit.settled()
        assertEquals(ConversationShareProblem.ChangedSelection, refreshed.problem)
        assertEquals(setOf(reply.id), refreshed.selected)
        assertNull(refreshed.panel)
        assertEquals(emptyList<CreateConversationShareRequest>(), service.attempts)
        visit.review()
        visit.create()
        assertEquals(ConversationSharePanel.Link, visit.settled().panel)
        assertEquals(listOf(reply.id), service.attempts.single().eventIds)
    }

    @Test
    fun aLostCreateReceiptIsReadBackAndAccessUsesTheSameLink() = runTest {
        val service = ShareService().apply { loseResponse = true }
        val history = transcript(message(1, HistoryRole.User))
        val visit = ConversationShareVisit("chat", service, this, { history }, { true }, {}, {})
        visit.prepare()
        visit.settled()
        visit.toggleAll()
        visit.review()
        visit.create()
        val created = checkNotNull(visit.settled().link)
        val attempt = service.attempts.single()
        assertEquals(CreateConversationShareRequestAudience.PRIVATE, attempt.audience)
        assertEquals(attempt.id, created.id)
        assertEquals(listOf(created.id), service.reads)

        visit.manageAccess()
        visit.selectAudience(ConversationShareVisibilityAudience.ORGANIZATION)
        visit.saveAccess()
        val changed = checkNotNull(visit.settled().link)
        assertEquals(ConversationShareVisibilityAudience.ORGANIZATION, changed.audience)
        assertEquals(created.id, changed.id)
        assertEquals(
            UpdateConversationShareVisibilityRequest(
                UpdateConversationShareVisibilityRequestAudience.ORGANIZATION,
                "revision",
            ),
            service.updates.single(),
        )
    }

    @Test
    fun anUnconfirmedCreateLocksTheOriginalRequestAndOversizePreservesSelection() = runTest {
        val service = ShareService().apply { failBeforeCreate = true }
        val prompt = message(1, HistoryRole.User)
        val visit =
            ConversationShareVisit(
                "chat",
                service,
                this,
                { transcript(prompt) },
                { true },
                {},
                {},
            )
        visit.prepare()
        visit.settled()
        visit.toggle(prompt.id)
        visit.review()
        visit.create()
        val unconfirmed = visit.settled()
        assertEquals(ConversationShareProblem.Unconfirmed, unconfirmed.problem)
        assertFalse(unconfirmed.canSelectAudience)
        assertTrue(unconfirmed.canCreate)
        visit.selectAudience(ConversationShareVisibilityAudience.PUBLIC)
        visit.backFromPanel()
        assertEquals(ConversationShareVisibilityAudience.PRIVATE, visit.state.value.audience)
        assertEquals(ConversationSharePanel.Review, visit.state.value.panel)
        service.failBeforeCreate = false
        service.rejectSize = true
        visit.create()
        val oversized = visit.settled()
        assertEquals(ConversationShareProblem.TooLarge, oversized.problem)
        assertEquals(setOf(prompt.id), oversized.selected)
        assertEquals(ConversationSharePanel.Review, oversized.panel)
        assertEquals(2, service.attempts.size)
        assertEquals(service.attempts[0], service.attempts[1])

        visit.selectAudience(ConversationShareVisibilityAudience.ORGANIZATION)
        visit.create()
        assertEquals(ConversationShareProblem.TooLarge, visit.settled().problem)
        assertEquals(2, service.attempts.size)
        visit.backFromPanel()
        visit.toggle(prompt.id)
        assertNull(visit.state.value.panel)
        assertEquals(emptySet<String>(), visit.state.value.selected)
    }

    @Test
    fun unknownAccessSaveKeepsTheEditAndTheNextSaveChecksCurrentAccess() = runTest {
        val service = ShareService().apply { loseAccessResponse = true }
        val history = transcript(message(1, HistoryRole.User))
        val visit = ConversationShareVisit("chat", service, this, { history }, { true }, {}, {})
        visit.prepare()
        visit.settled()
        visit.toggleAll()
        visit.review()
        visit.create()
        val id = checkNotNull(visit.settled().link).id

        visit.manageAccess()
        visit.selectAudience(ConversationShareVisibilityAudience.PUBLIC)
        visit.saveAccess()
        val failed = visit.settled()
        assertEquals(ConversationShareProblem.AccessFailed, failed.problem)
        assertEquals(ConversationShareVisibilityAudience.PRIVATE, failed.link?.audience)
        assertFalse(checkNotNull(failed.link).accessConfirmed)
        assertEquals(ConversationShareVisibilityAudience.PUBLIC, failed.audience)
        assertEquals(listOf(id), service.reads)

        visit.selectAudience(ConversationShareVisibilityAudience.PRIVATE)
        assertTrue(visit.state.value.canSaveAccess)
        visit.selectAudience(ConversationShareVisibilityAudience.PUBLIC)
        visit.backFromPanel()
        assertFalse(checkNotNull(visit.state.value.link).accessConfirmed)
        visit.manageAccess()
        assertEquals(ConversationShareVisibilityAudience.PUBLIC, visit.state.value.audience)
        visit.saveAccess()
        val confirmed = checkNotNull(visit.settled().link)
        assertEquals(id, confirmed.id)
        assertEquals(ConversationShareVisibilityAudience.PUBLIC, confirmed.audience)
        assertTrue(confirmed.accessConfirmed)
        assertEquals(1, service.updates.size)
    }

    @Test
    fun anExternalAccessChangeRequiresAnotherSaveToApplyTheDraft() = runTest {
        val service = ShareService()
        val history = transcript(message(1, HistoryRole.User))
        val visit = ConversationShareVisit("chat", service, this, { history }, { true }, {}, {})
        visit.prepare()
        visit.settled()
        visit.toggleAll()
        visit.review()
        visit.create()
        val created = checkNotNull(visit.settled().link)
        assertEquals(ConversationShareVisibilityAudience.PRIVATE, created.audience)

        visit.manageAccess()
        visit.selectAudience(ConversationShareVisibilityAudience.PUBLIC)
        service.changeAccessElsewhere(
            ConversationShareVisibilityAudience.ORGANIZATION,
            "revision-2",
        )
        visit.saveAccess()
        val changed = visit.settled()
        assertTrue(service.updates.isEmpty())
        val organizationLink = checkNotNull(changed.link)
        assertEquals(created.id, organizationLink.id)
        assertEquals(ConversationShareVisibilityAudience.ORGANIZATION, organizationLink.audience)
        assertTrue(organizationLink.accessConfirmed)
        assertEquals(ConversationShareVisibilityAudience.PUBLIC, changed.audience)
        assertEquals(ConversationShareProblem.AccessChanged, changed.problem)
        assertEquals(ConversationSharePanel.Access, changed.panel)
        assertTrue(changed.canSaveAccess)

        visit.saveAccess()
        val saved = visit.settled()
        assertEquals(
            UpdateConversationShareVisibilityRequest(
                UpdateConversationShareVisibilityRequestAudience.PUBLIC,
                "revision-2",
            ),
            service.updates.single(),
        )
        val publicLink = checkNotNull(saved.link)
        assertEquals(created.id, publicLink.id)
        assertEquals(ConversationShareVisibilityAudience.PUBLIC, publicLink.audience)
        assertTrue(publicLink.accessConfirmed)
        assertEquals(ConversationSharePanel.Link, saved.panel)
        assertNull(saved.problem)
    }

    @Test
    fun rejectedAccessSaveKeepsTheOriginalAudienceAndTheDraft() = runTest {
        val service = ShareService().apply { accessError = 400 }
        val history = transcript(message(1, HistoryRole.User))
        val visit = ConversationShareVisit("chat", service, this, { history }, { true }, {}, {})
        visit.prepare()
        visit.settled()
        visit.toggleAll()
        visit.review()
        visit.create()
        val initial = checkNotNull(visit.settled().link)

        visit.manageAccess()
        visit.selectAudience(ConversationShareVisibilityAudience.ORGANIZATION)
        visit.saveAccess()
        val settled = visit.settled()
        assertEquals(initial, settled.link)
        assertEquals(ConversationShareProblem.AccessFailed, settled.problem)
        assertEquals(ConversationShareVisibilityAudience.ORGANIZATION, settled.audience)
        assertEquals(1, service.updates.size)

        service.accessError = 409
        visit.saveAccess()
        val conflict = visit.settled()
        assertEquals(initial.copy(accessConfirmed = false), conflict.link)
        assertEquals(ConversationShareProblem.AccessFailed, conflict.problem)
        assertEquals(ConversationShareVisibilityAudience.ORGANIZATION, conflict.audience)
    }

    @Test
    fun exhaustedRateLimitedAccessSaveRetriesAndKeepsOriginalAudienceConfirmed() = runTest {
        val service = ShareService().apply { accessError = 429 }
        val history = transcript(message(1, HistoryRole.User))
        val visit = ConversationShareVisit("chat", service, this, { history }, { true }, {}, {})
        visit.prepare()
        visit.settled()
        visit.toggleAll()
        visit.review()
        visit.create()
        val initial = checkNotNull(visit.settled().link)

        visit.manageAccess()
        visit.selectAudience(ConversationShareVisibilityAudience.ORGANIZATION)
        visit.saveAccess()
        val settled = visit.settled()
        assertEquals(3, service.updates.size)
        assertEquals(initial, settled.link)
        assertTrue(checkNotNull(settled.link).accessConfirmed)
        assertEquals(ConversationShareProblem.AccessFailed, settled.problem)
        assertEquals(ConversationShareVisibilityAudience.ORGANIZATION, settled.audience)
    }

    private suspend fun ConversationShareVisit.settled() = state.first { it.progress == null }

    private fun transcript(vararg messages: HistoryMessage) =
        HistoryTranscript(messages.toList(), HistoryExecution.Completed, workSteps = 0)

    private fun message(sequence: Long, role: HistoryRole) =
        HistoryMessage(
            sequence.toString(),
            "run",
            role,
            listOf(HistoryBlock(HistoryBlockKind.Text, "Message $sequence")),
            sourceSeqId = sequence,
        )

    private class ShareService : ConversationShareService {
        val attempts = mutableListOf<CreateConversationShareRequest>()
        val reads = mutableListOf<String>()
        val updates = mutableListOf<UpdateConversationShareVisibilityRequest>()
        var loseResponse = false
        var failBeforeCreate = false
        var rejectSize = false
        var loseAccessResponse = false
        var accessError: Int? = null
        private var created: ConversationShareVisibility? = null

        override suspend fun createConversationShare(
            threadId: String,
            request: CreateConversationShareRequest,
        ): ConversationShareCreated {
            attempts += request
            if (failBeforeCreate) throw ApiFailure.Network(SocketTimeoutException())
            if (rejectSize) throw ApiFailure.Http(413, "SHARED_THREAD_TOO_LARGE", null, null)
            val id = checkNotNull(request.id)
            created =
                ConversationShareVisibility(
                    id,
                    ConversationShareVisibilityAudience.valueOf(request.audience.name),
                    "revision",
                    ConversationShareVisibilityOrganization("org", "Workspace"),
                )
            if (loseResponse) throw ApiFailure.Network(SocketTimeoutException())
            return ConversationShareCreated(id)
        }

        fun changeAccessElsewhere(audience: ConversationShareVisibilityAudience, revision: String) {
            created = checkNotNull(created).copy(audience = audience, revision = revision)
        }

        override suspend fun conversationShareVisibility(id: String): ConversationShareVisibility {
            reads += id
            return created?.takeIf { it.id == id } ?: throw ApiFailure.Http(404, null, null, null)
        }

        override suspend fun updateConversationShareVisibility(
            id: String,
            request: UpdateConversationShareVisibilityRequest,
        ): ConversationShareVisibility {
            updates += request
            accessError?.let { throw ApiFailure.Http(it, null, null, null) }
            val current = checkNotNull(created)
            assertEquals(current.id, id)
            val updated =
                current
                    .copy(
                        audience =
                            ConversationShareVisibilityAudience.valueOf(request.audience.name),
                    )
                    .also { created = it }
            if (loseAccessResponse) throw ApiFailure.Network(SocketTimeoutException())
            return updated
        }
    }
}

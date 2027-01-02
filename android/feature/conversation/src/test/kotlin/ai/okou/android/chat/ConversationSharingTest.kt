package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.ConversationShareVisibilityAudience as ShareAudience
import ai.okou.android.chat.ConversationShareProblem as Problem
import ai.okou.android.chat.ConversationShareVisit as ShareVisit
import java.net.SocketTimeoutException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationSharingTest {
    @Test
    fun shareStatusDistinguishesReconciliationFromRejectedWritesAndLocalActions() {
        val link = ConversationShareLink("share", ShareAudience.PRIVATE)
        val ready = ConversationShareState(progress = null, link = link)
        assertTrue(ready.statusIsError(actionFailed = true))
        assertFalse(ready.statusIsError())
        for (problem in
            listOf(
                Problem.ChangedSelection,
                Problem.AccessChanged,
                Problem.Unavailable,
                Problem.Unconfirmed,
                Problem.AccessCheckFailed,
                Problem.AccessUnconfirmed,
            )) {
            assertFalse(ready.copy(problem = problem).statusIsError(actionFailed = true))
        }
        assertTrue(ready.copy(problem = Problem.TooLarge).statusIsError())
        assertTrue(ready.copy(problem = Problem.CreateFailed).statusIsError())
        assertTrue(ready.copy(problem = Problem.AccessRejected).statusIsError())
    }

    @Test
    fun sharingRequiresAccessAndEligibleHistoryForTheSelectedThread() {
        val prompt = message(1, HistoryRole.User)
        val ready = ConversationUiState(testConfirmedChat(), transcript(prompt), HistoryPhase.Ready)
        val history = MutableStateFlow(ready)
        var authorized = true
        val owner =
            ConversationSharingModel(ShareService(), history, { authorized }, { throw it }, {})
        assertTrue(owner.canShare(CHAT_PERSONAL))
        assertFalse(owner.open(CHAT_IN_PROJECT))
        history.value = ready.copy(phase = HistoryPhase.Missing)
        assertFalse(owner.open(CHAT_PERSONAL))
        history.value = ready.copy(transcript = null)
        assertFalse(owner.open(CHAT_PERSONAL))
        history.value = ready.copy(transcript = transcript(prompt.copy(sourceSeqId = null)))
        assertFalse(owner.open(CHAT_PERSONAL))
        history.value = ready
        authorized = false
        assertFalse(owner.canShare(CHAT_PERSONAL))
        assertFalse(owner.open(CHAT_PERSONAL))
        assertNull(owner.visit.value)
    }

    @Test
    fun createRequiresTheReviewedMessageIdsAndAudience() = runTest {
        val prompt = message(1, HistoryRole.User)
        val reply = message(2, HistoryRole.Assistant)
        val service = ShareService()
        val visit = createVisit(service) { transcript(prompt, reply) }
        visit.prepare()
        val _ = visit.settled()
        visit.toggle(prompt.id)
        val promptOnly = visit.state.value
        visit.toggle(prompt.id)
        visit.toggle(reply.id)
        val replyOnly = visit.state.value

        visit.create(promptOnly)
        assertEquals(replyOnly, visit.settled())
        visit.selectAudience(ShareAudience.PRIVATE)
        val privateReply = visit.state.value
        visit.create(replyOnly)
        assertEquals(privateReply, visit.settled())
        assertAllTrue(service.attempts.isEmpty(), service.reads.isEmpty())

        visit.create(privateReply)
        assertEquals(ConversationSharePanel.Link, visit.settled().panel)
        val request = service.attempts.single()
        assertEquals(listOf(reply.id), request.eventIds)
        assertEquals(CreateConversationShareRequestAudience.PRIVATE, request.audience)
    }

    @Test
    fun anUnconfirmedCreateLocksTheOriginalRequestAndOversizePreservesSelection() = runTest {
        val service = ShareService().apply { failBeforeCreate = true }
        val prompt = message(1, HistoryRole.User)
        val visit = createVisit(service) { transcript(prompt) }
        visit.prepare()
        val _ = visit.settled()
        visit.toggle(prompt.id)
        val publicChoice = visit.state.value
        visit.selectAudience(ShareAudience.PRIVATE)
        visit.create(visit.state.value)
        val unconfirmed = visit.settled()
        assertEquals(Problem.Unconfirmed, unconfirmed.problem)
        assertEquals(ShareAudience.PRIVATE, unconfirmed.audience)
        assertNull(unconfirmed.panel)
        assertFalse(unconfirmed.canSelectAudience)
        assertTrue(unconfirmed.canCreate)
        visit.selectAudience(ShareAudience.PUBLIC)
        visit.toggle(prompt.id)
        visit.backFromPanel()
        visit.create(publicChoice)
        assertEquals(unconfirmed, visit.settled())
        val original = service.attempts.single()
        assertEquals(listOf(original.id), service.reads)
        assertEquals(CreateConversationShareRequestAudience.PRIVATE, original.audience)
        assertEquals(listOf(prompt.id), original.eventIds)
        service.failBeforeCreate = false
        service.rejectSize = true
        visit.create(unconfirmed)
        val oversized = visit.settled()
        assertEquals(Problem.TooLarge, oversized.problem)
        assertEquals(setOf(prompt.id), oversized.selected)
        assertNull(oversized.panel)
        assertEquals(2, service.attempts.size)
        assertEquals(service.attempts[0], service.attempts[1])
        visit.selectAudience(ShareAudience.ORGANIZATION)
        visit.create(visit.state.value)
        assertEquals(Problem.TooLarge, visit.settled().problem)
        assertEquals(2, service.attempts.size)
        visit.toggle(prompt.id)
        assertNull(visit.state.value.problem)
        assertEquals(emptySet<String>(), visit.state.value.selected)
    }

    @Test
    fun saveRequiresTheReviewedLinkAndIntendedAudienceBeforeReadingAccess() = runTest {
        val service = ShareService()
        val (previous, _) = createPrivateLink(service)
        previous.manageAccess()
        previous.selectAudience(ShareAudience.ORGANIZATION)
        val otherLink = previous.state.value
        previous.close()

        val (visit, created) = createPrivateLink(service)
        visit.manageAccess()
        visit.selectAudience(ShareAudience.PUBLIC)
        val makePublic = visit.state.value
        visit.selectAudience(ShareAudience.ORGANIZATION)
        val workspaceOnly = visit.state.value
        visit.saveAccess(otherLink)
        assertEquals(workspaceOnly, visit.settled())
        visit.saveAccess(makePublic)
        assertEquals(workspaceOnly, visit.settled())
        assertAllTrue(service.reads.isEmpty(), service.updates.isEmpty())

        visit.saveAccess(workspaceOnly)
        assertEquals(ConversationSharePanel.Link, visit.settled().panel)
        assertEquals(listOf(created.id), service.reads)
        val audience = UpdateConversationShareVisibilityRequestAudience.ORGANIZATION
        assertEquals(audience, service.updates.single().audience)
    }

    @Test
    fun unknownAccessSaveKeepsTheEditAndTheNextSaveChecksCurrentAccess() = runTest {
        val service = ShareService().apply { loseAccessResponse = true }
        val (visit, created) = createPrivateLink(service)
        val id = created.id
        visit.manageAccess()
        visit.selectAudience(ShareAudience.PUBLIC)
        val reviewed = visit.state.value
        visit.saveAccess(reviewed)
        val failed = visit.settled()
        assertEquals(Problem.AccessUnconfirmed, failed.problem)
        assertEquals(ShareAudience.PRIVATE, failed.link?.audience)
        assertFalse(checkNotNull(failed.link).accessConfirmed)
        assertEquals(ShareAudience.PUBLIC, failed.audience)
        visit.saveAccess(reviewed)
        assertEquals(failed, visit.settled())
        assertEquals(listOf(id), service.reads)
        visit.selectAudience(ShareAudience.PRIVATE)
        assertTrue(visit.state.value.canSaveAccess)
        visit.selectAudience(ShareAudience.PUBLIC)
        visit.backFromPanel()
        assertFalse(checkNotNull(visit.state.value.link).accessConfirmed)
        visit.manageAccess()
        assertEquals(ShareAudience.PUBLIC, visit.state.value.audience)
        service.readError = 500
        visit.saveAccess(visit.state.value)
        val unchecked = visit.settled()
        assertEquals(Problem.AccessCheckFailed, unchecked.problem)
        assertEquals(failed.link, unchecked.link)
        assertEquals(ShareAudience.PUBLIC, unchecked.audience)
        assertTrue(unchecked.canSaveAccess)
        service.readError = null
        visit.saveAccess(unchecked)
        val confirmed = checkNotNull(visit.settled().link)
        assertEquals(id, confirmed.id)
        assertEquals(ShareAudience.PUBLIC, confirmed.audience)
        assertTrue(confirmed.accessConfirmed)
        assertEquals(1, service.updates.size)
    }

    @Test
    fun anExternalAccessChangeRequiresAnotherSaveToApplyTheDraft() = runTest {
        val service = ShareService()
        val (visit, created) = createPrivateLink(service)
        assertEquals(ShareAudience.PRIVATE, created.audience)
        visit.manageAccess()
        visit.selectAudience(ShareAudience.PUBLIC)
        val reviewed = visit.state.value
        service.changeAccessElsewhere(ShareAudience.ORGANIZATION, "revision-2")
        visit.saveAccess(reviewed)
        val changed = visit.settled()
        assertTrue(service.updates.isEmpty())
        val organizationLink = checkNotNull(changed.link)
        assertEquals(created.id, organizationLink.id)
        assertEquals(ShareAudience.ORGANIZATION, organizationLink.audience)
        assertTrue(organizationLink.accessConfirmed)
        assertEquals(ShareAudience.PUBLIC, changed.audience)
        assertEquals(Problem.AccessChanged, changed.problem)
        assertEquals(ConversationSharePanel.Access, changed.panel)
        assertTrue(changed.canSaveAccess)
        visit.saveAccess(reviewed)
        assertEquals(changed, visit.settled())
        assertEquals(listOf(created.id), service.reads)
        visit.saveAccess(changed)
        val saved = visit.settled()
        val expected =
            UpdateConversationShareVisibilityRequest(
                UpdateConversationShareVisibilityRequestAudience.PUBLIC,
                "revision-2",
            )
        assertEquals(expected, service.updates.single())
        val publicLink = checkNotNull(saved.link)
        assertEquals(created.id, publicLink.id)
        assertEquals(ShareAudience.PUBLIC, publicLink.audience)
        assertTrue(publicLink.accessConfirmed)
        assertEquals(ConversationSharePanel.Link, saved.panel)
        assertNull(saved.problem)
    }

    @Test
    fun failedAccessChecksKeepTheConfirmedLinkAndDraftWithoutWriting() = runTest {
        val service = ShareService()
        val (visit, initial) = createPrivateLink(service)
        visit.manageAccess()
        visit.selectAudience(ShareAudience.ORGANIZATION)
        for (status in listOf(429, 500)) {
            service.readError = status
            visit.saveAccess(visit.state.value)
            val failed = visit.settled()
            assertEquals(Problem.AccessCheckFailed, failed.problem)
            assertFalse(failed.statusIsError(actionFailed = true))
            assertEquals(initial, failed.link)
            assertEquals(ShareAudience.ORGANIZATION, failed.audience)
            assertTrue(failed.canSaveAccess)
            assertTrue(service.updates.isEmpty())
        }
    }

    @Test
    fun rejectedAccessSaveKeepsTheLinkButAConflictRequiresRecheckingIt() = runTest {
        val service = ShareService().apply { accessError = 400 }
        val (visit, initial) = createPrivateLink(service)
        visit.manageAccess()
        visit.selectAudience(ShareAudience.ORGANIZATION)
        visit.saveAccess(visit.state.value)
        val settled = visit.settled()
        assertEquals(initial, settled.link)
        assertEquals(Problem.AccessRejected, settled.problem)
        assertEquals(ShareAudience.ORGANIZATION, settled.audience)
        assertEquals(1, service.updates.size)
        service.accessError = 409
        visit.saveAccess(settled)
        val conflict = visit.settled()
        assertEquals(initial.copy(accessConfirmed = false), conflict.link)
        assertEquals(Problem.AccessUnconfirmed, conflict.problem)
        assertEquals(ShareAudience.ORGANIZATION, conflict.audience)
    }

    private fun TestScope.createVisit(
        service: ShareService,
        replyId: String? = null,
        history: () -> HistoryTranscript?,
    ) = ShareVisit(CHAT_PERSONAL, service, this, history, { true }, {}, {}, replyId = replyId)

    private suspend fun TestScope.createPrivateLink(
        service: ShareService,
    ): Pair<ShareVisit, ConversationShareLink> {
        val history = transcript(message(1, HistoryRole.User))
        val visit = createVisit(service) { history }
        visit.prepare()
        val _ = visit.settled()
        visit.toggleAll()
        visit.selectAudience(ShareAudience.PRIVATE)
        visit.create(visit.state.value)
        return visit to checkNotNull(visit.settled().link)
    }

    private suspend fun ShareVisit.settled() = state.first { it.progress == null }

    private fun transcript(vararg messages: HistoryMessage) =
        HistoryTranscript(messages.toList(), HistoryExecution.Completed, workSteps = 0)

    private fun message(sequence: Long, role: HistoryRole, text: String = "Message $sequence") =
        HistoryMessage(
            sequence.toString(),
            "run",
            role,
            textBlocks(text),
            sourceSeqId = sequence,
        )

    internal class ShareService : ConversationShareService {
        val attempts = mutableListOf<CreateConversationShareRequest>()
        val reads = mutableListOf<String>()
        val updates = mutableListOf<UpdateConversationShareVisibilityRequest>()
        var loseResponse = false
        var failBeforeCreate = false
        var rejectSize = false
        var loseAccessResponse = false
        var readError: Int? = null
        var accessError: Int? = null
        private var created: ConversationShareVisibility? = null

        override suspend fun createConversationShare(
            threadId: String,
            request: CreateConversationShareRequest,
        ): ConversationShareCreated {
            attempts += request
            if (failBeforeCreate) throw ApiFailure.Network(SocketTimeoutException())
            if (rejectSize) throw httpError(413, "SHARED_THREAD_TOO_LARGE")
            val id = checkNotNull(request.id)
            created =
                ConversationShareVisibility(
                    id,
                    ShareAudience.valueOf(request.audience.name),
                    "revision",
                    ConversationShareVisibilityOrganization("org", "Workspace"),
                )
            if (loseResponse) throw ApiFailure.Network(SocketTimeoutException())
            return ConversationShareCreated(id)
        }

        fun changeAccessElsewhere(audience: ShareAudience, revision: String) {
            created = checkNotNull(created).copy(audience = audience, revision = revision)
        }

        override suspend fun conversationShareVisibility(id: String): ConversationShareVisibility {
            reads += id
            readError?.let { throw httpError(it) }
            return created?.takeIf { it.id == id } ?: throw httpError(404)
        }

        override suspend fun updateConversationShareVisibility(
            id: String,
            request: UpdateConversationShareVisibilityRequest,
        ): ConversationShareVisibility {
            updates += request
            accessError?.let { throw httpError(it) }
            val current = checkNotNull(created)
            assertEquals(current.id, id)
            val updated =
                current.copy(audience = ShareAudience.valueOf(request.audience.name)).also {
                    created = it
                }
            if (loseAccessResponse) throw ApiFailure.Network(SocketTimeoutException())
            return updated
        }
    }
}

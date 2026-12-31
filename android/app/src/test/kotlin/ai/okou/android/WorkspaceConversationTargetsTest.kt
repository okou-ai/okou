package ai.okou.android

import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.ComposerEntry
import ai.okou.android.chat.ComposerJournal
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.PendingText
import ai.okou.android.chat.TextStage
import ai.okou.android.chat.textDraftPart
import ai.okou.android.chat.wireMessage
import ai.okou.android.state.WorkspaceTarget as Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class WorkspaceConversationTargetsTest {
    private val project = Target.NewChat(CHAT_PROJECT)
    private val draft = ComposerTarget(projectId = CHAT_PROJECT)
    private val chat = testConfirmedChat(CHAT_IN_PROJECT, projectId = CHAT_PROJECT)
    private val thread = Target.Chat(chat.id)

    @Test
    fun newDraftAndWideWelcomeOwnFeedbackButHaveNoTranscript() {
        val fresh = targets(project)
        assertEquals(draft, fresh.page().composerTarget)
        assertEquals(draft.key, fresh.firstSendFeedbackTarget)
        assertNull(fresh.transcriptId)
        assertNull(fresh.controlThreadId)

        val welcome = targets(Target.List, wide = true)
        assertTrue(welcome.wideWelcome)
        assertEquals(ComposerTarget(), welcome.page().composerTarget)
        assertEquals(ComposerTarget().key, welcome.firstSendFeedbackTarget)
        assertNull(welcome.visibleConversationId)
        assertNull(welcome.transcriptId)
        assertNull(targets(Target.List).draft)
        assertNull(targets(Target.List, wide = true, hasComposer = false).draft)
    }

    @Test
    fun earlyListRowEnablesHistoryButCannotTakeThePendingEditorOrItsFailure() {
        val send = pending().firstSendFor(project)
        val waiting = targets(project, firstSend = send)
        assertFalse(waiting.page().historyAvailable)
        assertEquals(chat.id, waiting.page().transcriptId)
        assertEquals(chat.id, waiting.cardThreadId)
        assertEquals(chat.id, waiting.copyFeedbackThreadId)

        val early = waiting.copy(provisionalChat = chat)
        assertTrue(early.page().historyAvailable)
        assertEquals(draft, early.page().composerTarget)
        assertEquals(draft.key, early.firstSendFeedbackTarget)
        assertNull(early.actionableThread)
        assertNull(early.visibleConversationId)
        assertNull(early.controlThreadId)
    }

    @Test
    fun acceptanceEnablesControlsAndListConfirmationKeepsTheTranscript() {
        val accepted = targets(project, firstSend = accepted().firstSendFor(project))
        assertEquals(chat.id, accepted.visibleConversationId)
        assertEquals(chat.id, accepted.controlThreadId)
        assertNull(accepted.firstSendFeedbackTarget)
        assertNull(accepted.actionableThread)
        assertFalse(accepted.page().historyAvailable)
        assertEquals(draft, accepted.page().composerTarget)

        val listed = targets(thread, row = chat)
        assertEquals(accepted.page().transcriptId, listed.page().transcriptId)
        assertEquals(chat, listed.actionableThread)
        assertEquals(ComposerTarget(chat.id, CHAT_PROJECT), listed.page().composerTarget)
        assertEquals(listed.page().composerTarget?.key, listed.activeComposerKey)
        assertTrue(listed.page().historyAvailable)
    }

    @Test
    fun handoffRequiresTheSameLiveDraftReceiptAndThread() {
        val observed =
            targets(project, firstSend = accepted().firstSendFor(project))
                .copy(provisionalChat = chat)
        assertEquals(observed.firstSend, observed.liveFirstSend(project, accepted()))
        assertNull(observed.liveFirstSend(thread, accepted()))
        assertNull(observed.liveFirstSend(Target.NewChat(null), accepted()))
        assertNull(observed.liveFirstSend(project, accepted(CHAT_PERSONAL)))
        assertNull(observed.liveFirstSend(project, pending()))
        assertNull(observed.liveFirstSend(project, ComposerState()))
    }

    @Test
    fun reopenedAcceptedChatHasAThreadEditorButPendingFirstInputRedirectsToItsDraft() {
        val restored = targets(thread, awaiting = true)
        assertEquals(ComposerTarget(threadId = chat.id), restored.page().composerTarget)
        assertNull(restored.page().confirmedTarget)
        assertFalse(restored.page().historyAvailable)
        assertEquals(chat.id, restored.controlThreadId)
        assertNull(restored.visibleConversationId)
        val redirected = targets(thread, row = chat).copy(pendingNewChat = draft)
        assertNull(redirected.page().composerTarget)
        assertEquals(chat.id, redirected.page().transcriptId)
    }

    @Test
    fun coveringThePaneKeepsCardIdentityWhileMissingHistoryRetiresIt() {
        val active = targets(thread, row = chat)
        val covered = active.copy(detailPaneVisible = false)
        assertEquals(chat.id, covered.cardThreadId)
        assertNull(covered.visibleConversationId)
        assertNull(covered.copyFeedbackThreadId)
        assertNull(targets(project).copy(detailPaneVisible = false).firstSendFeedbackTarget)

        val missing = active.copy(conversationMissing = true)
        assertEquals(chat.id, missing.transcriptId)
        assertNull(missing.cardThreadId)
        assertNull(missing.visibleConversationId)
        assertNull(missing.actionableThread)
        assertNull(missing.page().composerTarget)
        assertNull(targets(thread).controlThreadId)
    }

    @Test
    fun outgoingPagesNeverInheritTheActiveDraftOrProvisionalTranscript() {
        val active = targets(project, firstSend = accepted().firstSendFor(project))
        val outgoing = active.page(Target.Chat(CHAT_PERSONAL)) { testConfirmedChat(it) }
        assertFalse(outgoing.current)
        assertEquals(CHAT_PERSONAL, outgoing.transcriptId)
        assertEquals(ComposerTarget(threadId = CHAT_PERSONAL), outgoing.composerTarget)
        val previousDraft = active.page(Target.NewChat(null)) { null }
        assertFalse(previousDraft.current)
        assertEquals(ComposerTarget(), previousDraft.composerTarget)
        assertNull(previousDraft.transcriptId)
        assertFalse(previousDraft.historyAvailable)
    }

    private fun WorkspaceConversationTargets.page() = page(destination) { null }

    private fun targets(
        destination: Target,
        wide: Boolean = false,
        hasComposer: Boolean = true,
        row: ConfirmedChat? = null,
        awaiting: Boolean = false,
        firstSend: WorkspaceFirstSend? = null,
    ): WorkspaceConversationTargets {
        val selection = WorkspaceChatNavigation(row, awaiting, missingFromReadyList = false)
        return WorkspaceConversationTargets(
            destination = destination,
            wide = wide,
            hasComposer = hasComposer,
            selection = selection,
            pendingNewChat = null,
            firstSend = firstSend,
            provisionalChat = null,
            controlThreadId = resolveControlThreadId(destination, selection, firstSend),
            conversationMissing = false,
            detailPaneVisible = true,
        )
    }

    private fun accepted(id: String = chat.id) = composer(ComposerEntry(createdThreadId = id))

    private fun pending() =
        composer(
            ComposerEntry(
                pending =
                    PendingText(
                        eventId = CHAT_EVENT,
                        threadId = chat.id,
                        create = null,
                        send =
                            SendRequestVariant1(
                                prompt = "Hello",
                                userMessage = wireMessage(listOf(textDraftPart("Hello"))),
                                hasTextContent = true,
                            ),
                        stage = TextStage.Sending,
                    ),
            ),
        )

    private fun composer(entry: ComposerEntry) =
        ComposerState(ComposerJournal(entries = mapOf(draft.key to entry)))
}

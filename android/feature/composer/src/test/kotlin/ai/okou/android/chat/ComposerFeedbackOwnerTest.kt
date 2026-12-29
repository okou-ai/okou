package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.httpError
import ai.okou.android.chat.ComposerInlineContent as InlineContent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal abstract class ComposerFeedbackTestFixture : ChatComposerModelTestFixture() {
    protected val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Planning")
    protected val serverTarget = ServerDraftTarget(CHAT_PERSONAL)
    protected val quoteSel =
        ComposerFeedbackSelection("Original assistant", CHAT_EVENT, ComposerFeedbackRange(0, 18))

    protected fun ChatComposerModel.draft(target: ComposerTarget = existing) =
        checkNotNull(uiState.value.draft(target))

    protected fun ChatComposerModel.addFeedbackId(selection: ComposerFeedbackSelection): String {
        assertTrue(addFeedback(existing, selection))
        return draft(existing).feedbackBlocks.single().id
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposerOpeningFeedbackTest : ComposerFeedbackTestFixture() {
    @Test
    fun clearingOpeningTextLetsSavedQuotesRefreshAndKeepsNewQuotes() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, _, create ->
            val other = ComposerTarget(CHAT_IN_PROJECT)
            val initial = openIdle(create)
            initial.addFeedbackId(quoteSel)
            assertTrue(initial.addFeedback(other, quoteSel))
            val tail = initial.draft(other).textGaps.last().id
            settleAfter { initial.edit(other, InlineContent("Saved tail"), tail) }
            val newer = plainDraftDocument("Newer remote draft")
            service.drafts[serverTarget] = newer

            val model = create(true, identity)
            model.open(existing)
            gate.holdingNextRead(start = { runCurrent() }) {
                model.edit(existing, "Temporary")
                model.edit(other, "Temporary")
                assertTrue(model.addFeedback(other, ComposerFeedbackSelection("New quote")))
                model.edit(existing, "")
                model.edit(other, "")
                assertNull(model.uiState.value.journal)
                assertEquals("", model.entry(existing).text)
                assertEquals("", model.entry(other).text)
            }
            advanceUntilIdle()

            assertEquals("Newer remote draft", model.entry(existing).text)
            assertEquals(newer, service.drafts[serverTarget])
            val draft = model.draft(other)
            assertEquals(listOf(quoteSel.quote, "New quote"), draft.feedbackBlocks.map { it.quote })
            assertEquals(listOf("", "Saved tail", ""), draft.textGaps.map { it.text })
            assertEquals(draft.draftDocument(), service.drafts[ServerDraftTarget(other.threadId)])
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposerFeedbackOwnerTest : ComposerFeedbackTestFixture() {
    private val forkOrigin = ReplyForkOrigin(CHAT_PERSONAL, null, HISTORY_RUN, CHAT_EVENT)

    private fun sel(quote: String, source: ComposerFeedbackSource? = null) =
        ComposerFeedbackSelection(quote, source = source)

    private fun draftDoc(parts: String) =
        parseJsonObject(
            """{"draftUserMessage":{"version":1,"parts":[$parts]},"draftAttachments":null}""",
        )

    @Test
    fun rejectedSelectionForkRetainsPrefilledQuoteAndAllowsRetry() = check { service, _, create ->
        val model = create(false, identity)
        runCurrent()
        assertTrue(model.startFork(forkOrigin, sel("Original assistant")))
        val fork = checkNotNull(model.replyFork)
        model.edit(fork, InlineContent("Branch note"), model.draft(fork).feedbackBlocks.single().id)

        service.firstWrite = { throw httpError(422) }
        runStep { model.send(fork) }

        assertTrue(model.entry(fork).forkRejected)
        val retained = model.draft(fork).feedbackBlocks.single()
        assertEquals("Original assistant", retained.quote)
        assertEquals("Branch note", retained.noteText)

        service.firstWrite = { AcceptedInput(it.clientThreadId) }
        settleAfter { model.send(fork) }
        assertEquals("Original assistant\nBranch note", service.firstInputs.last().prompt)
    }

    @Test
    fun unsupportedRemoteFeedbackNoteBlocksAddFeedbackWithoutOverwritingServer() =
        check { service, _, create ->
            val jsonText =
                """{"type":"feedback","quote":"Web quote","note":[{"type":"artifact","artifactId":"art-1","titleSnapshot":"Design Doc"}]}"""
            val unsupported = draftDoc(jsonText)
            service.drafts[serverTarget] = unsupported

            val model = openIdle(create)
            assertEquals(ComposerSync.Unsupported, model.sync())
            assertFalse(model.uiState.value.canAddFeedback(existing))
            assertFalse(model.addFeedback(existing, sel("Another quote")))
            advanceUntilIdle()
            assertEquals(unsupported, service.drafts[serverTarget])
        }

    @Test
    fun removingLastQuoteReturnsToPlainDraftAndRequestsPlainFocus() = check { service, _, create ->
        val model = openIdle(create)
        model.edit(existing, "Before")
        val blockId = model.addFeedbackId(sel("Temporary quote"))
        settleAfter { model.removeFeedback(existing, blockId, focusedBlockId = blockId) }

        assertFalse(model.uiState.value.hasFeedback(existing))
        assertEquals("Before", model.entry().text)
        assertEquals(existing.key, model.blockFocusRequest?.targetKey)
        assertNull(model.blockFocusRequest?.blockId)
        assertEquals("Before", service.drafts[serverTarget]?.plainText())
    }

    @Test
    fun rejectedFirstInputWithQuoteMergesWithNewerEdits() = check { service, _, create ->
        val newChat = ComposerTarget()
        val release = service.holdFirstInput { throw httpError(404, "NOT_FOUND") }
        val model = openIdle(create, newChat)
        assertTrue(model.addFeedback(newChat, sel("Quoted first input")))
        runStep { model.send(newChat) }
        model.edit(newChat, "Typed while sending")
        settleAfter { release.complete(Unit) }

        val restored = model.draft(newChat)
        assertEquals("Quoted first input", restored.feedbackBlocks.single().quote)
        assertEquals("Typed while sending", restored.textGaps.last().text)
    }

    @Test
    fun addFeedbackBeforeJournalRestoresQueuesAndReplaysCleanly() = check { service, _, create ->
        val model = create(false, identity)
        assertTrue(model.addFeedback(existing, sel("Cold start quote")))
        val requestedId = checkNotNull(model.blockFocusRequest?.blockId)
        advanceUntilIdle()

        val restored = model.draft()
        assertEquals(requestedId, restored.feedbackBlocks.single().id)
        assertEquals("Cold start quote", restored.feedbackBlocks.single().quote)
        val synced = checkNotNull(service.drafts[serverTarget]?.editableContent())
        assertEquals("Cold start quote", synced.feedbackBlocks.single().quote)
    }

    @Test
    fun plainEditOnQuotedDraftIsIgnoredAndCloseForkClearsPendingFocus() = check { _, _, create ->
        val model = openIdle(create)
        assertTrue(model.addFeedback(existing, sel("Protected quote")))
        val quoted = model.draft()
        model.edit(existing, "Stale plain edit")
        assertEquals(quoted, model.draft())

        assertTrue(model.startFork(forkOrigin, sel("Fork quote")))
        val fork = checkNotNull(model.replyFork)
        assertEquals(fork.key, model.blockFocusRequest?.targetKey)
        model.closeFork(fork)
        assertNull(model.blockFocusRequest)
    }
}

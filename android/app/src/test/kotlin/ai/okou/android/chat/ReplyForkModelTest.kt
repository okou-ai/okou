package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant1
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant2
import android.net.Uri
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ReplyForkModelTest : ChatComposerModelTestFixture() {
    private val thread =
        ConfirmedChat(
            id = CHAT_PERSONAL,
            title = "Planning",
            sortAt = CHAT_DATE,
            createdAt = CHAT_DATE,
            updatedAt = CHAT_DATE,
            pinnedAt = null,
            archived = false,
            renamedAt = null,
        )
    private val reply =
        HistoryMessage(
            CHAT_EVENT,
            HISTORY_RUN,
            HistoryRole.Assistant,
            listOf(HistoryBlock(HistoryBlockKind.Text, "Original output")),
            sourceSeqId = 3,
        )

    @Test
    fun voiceBelongsOnlyToTheOpenForkAndSendsWithItsSource() = check { service, _, create ->
        val uploaded = mutableListOf<String>()
        service.enableAttachments { uploaded += it.key }
        val model = create(false, identity)
        runCurrent()
        val wave = encodeVoiceWav(ShortArray(3200), 3200)
        assertTrue(model.startFork(thread, reply))
        val closed = checkNotNull(model.replyFork)
        model.closeFork(closed)
        assertNull(model.addVoice(DraftInput(closed.key), wave))
        assertTrue(model.startFork(thread, reply))
        val target = checkNotNull(model.replyFork)
        val clip = checkNotNull(model.addVoice(DraftInput(target.key), wave))
        val ready = model.uiState.first { it.canSend(target) }
        assertTrue(ready.attachments(target).single().voice)
        assertTrue(ready.attachments(existing).isEmpty())
        model.send(target)
        assertNull(model.addVoice(DraftInput(target.key), wave))
        advanceUntilIdle()
        assertEquals(listOf(clip), uploaded)
        val request = service.firstInputs.single()
        assertEquals(HISTORY_RUN, request.sourceRunId)
        assertEquals(CHAT_EVENT, request.sourceEventId)
        assertEquals(
            wireMessage(listOf(voicePart(listOf(voiceReference(clip))))),
            request.userMessage,
        )
    }

    @Test
    fun rejectedForkRetainsOnlyItsDraftAndModelAndSendsTheExactCutoff() =
        check { service, store, create ->
            val model = create(false, identity)
            val ordinary = ComposerTarget()
            model.open(existing)
            model.open(ordinary)
            runCurrent()
            model.edit(existing, "Source draft")
            model.edit(ordinary, "Ordinary draft")
            val savedModel = DraftModelSelection("ordinary")
            model.editDraftModel(ordinary, savedModel)
            advanceUntilIdle()
            val original = service.drafts.toMap()
            assertTrue(model.startFork(thread.copy(projectId = CHAT_PROJECT), reply))
            val target = checkNotNull(model.replyFork)
            model.open(target)
            model.edit(target, "Different direction")
            model.editDraftModel(target, DraftModelSelection(null))
            service.firstWrite = { throw ApiFailure.Http(422, null, null, null) }
            model.send(target)
            runCurrent()
            val failed = model.uiState.value.entry(target)
            assertEquals("Different direction", failed.text)
            assertTrue(failed.forkRejected)
            assertEquals(DraftModelSelection(null), model.uiState.value.draftModel(target))
            assertFalse(store.load(identity).journal.drafts.containsKey(target.key))
            service.firstWrite = { AcceptedInput(it.clientThreadId) }
            model.send(target)
            advanceUntilIdle()
            val request = service.firstInputs.last()
            assertEquals(HISTORY_RUN, request.sourceRunId)
            assertEquals(CHAT_EVENT, request.sourceEventId)
            assertEquals(
                CHAT_PROJECT,
                (request.destination as SendRequestVariant4DestinationVariant2).projectId,
            )
            assertEquals(CanonicalOptional.Present(null), request.model)
            assertEquals("Different direction", request.prompt)
            assertEquals(1, request.userMessage.parts.size)
            assertEquals(request.clientThreadId, model.uiState.value.entry(target).createdThreadId)
            model.closeFork(target)
            assertEquals("Source draft", model.uiState.value.entry(existing).text)
            assertEquals("Ordinary draft", model.uiState.value.entry(ordinary).text)
            assertEquals(savedModel, store.load(identity).journal.newChatModel)
            assertEquals(original, service.drafts)
        }

    @Test
    fun rejectedForkKeepsExplicitAutoOnRetryAfterOwnerReplacement() = check { service, _, create ->
        val first = create(false, identity)
        runCurrent()
        assertTrue(first.startFork(thread, reply))
        val target = checkNotNull(first.replyFork)
        first.edit(target, "Try this instead")
        first.editDraftModel(target, DraftModelSelection(null))
        service.firstWrite = { throw ApiFailure.Network(IOException("lost response")) }
        first.send(target)
        runCurrent()
        val original = service.firstInputs.single()
        assertEquals(CanonicalOptional.Present(null), original.model)

        val rejection = service.gate()
        service.firstWrite = {
            rejection.await()
            throw ApiFailure.Http(422, null, null, null)
        }
        val second = create(true, identity)
        runCurrent()
        assertTrue(second.startFork(thread, reply))
        val resumed = checkNotNull(second.replyFork)
        assertFalse(second.uiState.value.canSend(resumed))
        rejection.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(original, original), service.firstInputs)
        assertTrue(second.uiState.value.entry(resumed).forkRejected)

        service.firstWrite = { AcceptedInput(it.clientThreadId) }
        second.send(resumed)
        advanceUntilIdle()
        val retry = service.firstInputs.drop(2).single()
        assertEquals(original.prompt, retry.prompt)
        assertEquals(original.sourceEventId, retry.sourceEventId)
        assertEquals(original.model, retry.model)
    }

    @Test
    fun lostResponseReplaysTheSameOutsideRequestAndDoubleTapIsIgnored() =
        check { service, _, create ->
            val model = create(false, identity)
            runCurrent()
            assertTrue(model.startFork(thread, reply))
            val target = checkNotNull(model.replyFork)
            model.edit(target, "Try this instead")
            service.firstWrite = {
                if (service.firstInputs.size == 1) throw ApiFailure.Network(IOException("lost"))
                AcceptedInput(it.clientThreadId)
            }
            model.send(target)
            model.send(target)
            advanceUntilIdle()
            val first = service.firstInputs.first()
            assertTrue(first.destination is SendRequestVariant4DestinationVariant1)
            assertEquals(listOf(first, first), service.firstInputs)
            assertEquals(first.clientThreadId, model.uiState.value.entry(target).createdThreadId)
        }

    @Test
    fun pendingForkSurvivesDismissalWithoutLockingAnOrdinaryFirstInput() =
        check { service, _, create ->
            val model = create(false, identity)
            val ordinary = ComposerTarget()
            model.open(ordinary)
            runCurrent()
            val release = CompletableDeferred<Unit>().also { service.gates += it }
            service.firstWrite = {
                if (it.sourceEventId != null) release.await()
                AcceptedInput(it.clientThreadId)
            }
            assertTrue(model.startFork(thread, reply))
            val target = checkNotNull(model.replyFork)
            model.edit(target, "Branch")
            model.send(target)
            runCurrent()
            model.closeFork(target)
            model.edit(ordinary, "Independent chat")
            assertTrue(model.uiState.value.canSend(ordinary))
            model.send(ordinary)
            runCurrent()
            assertTrue(model.startFork(thread, reply))
            val resumed = checkNotNull(model.replyFork)
            assertEquals(target.key, resumed.key)
            assertFalse(model.uiState.value.canSend(resumed))
            release.complete(Unit)
            advanceUntilIdle()
            val requests = service.firstInputs
            assertEquals(listOf(CHAT_EVENT, null), requests.map { it.sourceEventId })
            assertEquals(
                requests[0].clientThreadId,
                model.uiState.value.entry(resumed).createdThreadId,
            )
            assertEquals(
                requests[1].clientThreadId,
                model.uiState.value.entry(ordinary).createdThreadId,
            )
        }

    @Test
    fun openingTheListedForkBeforeItsReceiptAllowsDraftingButNotAnotherSend() =
        check { service, _, create ->
            val model = create(false, identity)
            runCurrent()
            val receipt = service.gate()
            service.firstWrite = {
                receipt.await()
                AcceptedInput(it.clientThreadId)
            }
            assertTrue(model.startFork(thread, reply))
            val target = checkNotNull(model.replyFork)
            model.edit(target, "Branch")
            model.send(target)
            runCurrent()
            model.closeFork(target)

            val listed = ComposerTarget(threadId = service.firstInputs.single().clientThreadId)
            model.open(listed)
            runCurrent()
            model.edit(listed, "Follow-up")
            assertFalse(model.uiState.value.canSend(listed))
            model.send(listed)
            runCurrent()
            assertTrue(service.requests.isEmpty())

            receipt.complete(Unit)
            advanceUntilIdle()
            assertEquals("Follow-up", model.uiState.value.entry(listed).text)
            assertTrue(model.uiState.value.canSend(listed))
            model.send(listed)
            advanceUntilIdle()
            assertEquals("Follow-up", service.requests.single().prompt)
            assertEquals(listed.threadId, service.requests.single().threadId)
        }

    @Test
    fun dismissalDropsLatePickerResultsAndReopeningCanSendANewAttachment() =
        check { service, store, create ->
            service.enableAttachments()
            val model = create(false, identity)
            runCurrent()
            val uri = Uri.parse("content://test-attachment/notes.txt")
            shadowOf(store.contentResolver).registerInputStream(uri, "notes".byteInputStream())
            assertTrue(model.startFork(thread, reply))
            val first = checkNotNull(model.replyFork)
            model.edit(first, "Cancelled")
            model.addAttachments(DraftInput(first.key), listOf(uri))
            model.closeFork(first)
            advanceUntilIdle()
            assertTrue(service.firstInputs.isEmpty())
            assertFalse(checkNotNull(model.uiState.value.journal).drafts.containsKey(first.key))
            assertTrue(model.startFork(thread, reply))
            val next = checkNotNull(model.replyFork)
            assertEquals("", model.uiState.value.entry(next).text)
            assertTrue(model.uiState.value.attachments(next).isEmpty())
            model.addAttachments(DraftInput(next.key), listOf(uri))
            model.uiState.first { it.attachments(next).singleOrNull()?.reference != null }
            model.send(next)
            runCurrent()
            assertEquals(1, service.firstInputs.single().userMessage.parts.size)
            assertEquals(CHAT_EVENT, service.firstInputs.single().sourceEventId)
        }
}

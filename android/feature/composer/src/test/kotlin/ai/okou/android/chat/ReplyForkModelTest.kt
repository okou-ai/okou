package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ComposerInlineContent as InlineContent
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ReplyForkModelTest : ChatComposerModelTestFixture() {
    private val target = ComposerTarget()

    private fun ChatComposerModel.openFork(projectId: String? = null): ComposerTarget {
        assertTrue(startFork(ReplyForkOrigin(CHAT_PERSONAL, projectId, HISTORY_RUN, CHAT_EVENT)))
        return checkNotNull(replyFork)
    }

    @Test
    fun aForkKeepsItsChoiceOnRejectionButNeverInTheWorkspaceJournal() =
        checkOpened { service, store, model ->
            val target = model.openFork()
            val choice = VisualizationSelection(VisualizationOutput.Spreadsheet)
            model.editVisualization(target) { choice }
            settleAfter { model.edit(existing, "Source draft") }
            assertTrue(store.journal().visualizations.isEmpty())
            service.firstWrite = { throw httpError(422) }
            settleAfter { editAndSend(model, target, "Compare") }
            assertEquals(choice, model.uiState.value.visualization(target))
            val expected = wireMessage(listOf(choice.part(), textDraftPart("Compare")))
            assertEquals(expected, service.firstInputs.single().userMessage)
            model.closeFork(target)
            assertNull(model.uiState.value.visualization(target))
            assertTrue(store.journal().visualizations.isEmpty())
        }

    @Test
    fun rejectedForkRetainsOnlyItsDraftAndModelAndSendsTheExactCutoff() =
        check { service, store, create ->
            val model = create(false, identity)
            val ordinary = ComposerTarget()
            model.open(existing)
            runStep { model.open(ordinary) }
            model.edit(existing, "Source draft")
            model.edit(ordinary, "Ordinary draft")
            val savedModel = DraftModelSelection("ordinary")
            settleAfter { model.editDraftModel(ordinary, savedModel) }
            val original = service.drafts.toMap()
            val target = model.openFork(projectId = CHAT_PROJECT)
            model.open(target)
            model.edit(target, "Different direction")
            model.editDraftModel(target, DraftModelSelection(null))
            service.firstWrite = { throw httpError(422) }
            runStep { model.send(target) }
            val failed = model.entry(target)
            assertEquals("Different direction", failed.text)
            assertTrue(failed.forkRejected)
            assertEquals(DraftModelSelection(null), model.uiState.value.draftModel(target))
            assertFalse(store.load(identity).journal.drafts.containsKey(target.key))
            service.firstWrite = { AcceptedInput(it.clientThreadId) }
            settleAfter { model.send(target) }
            val request = service.firstInputs.last()
            assertEquals(HISTORY_RUN, request.sourceRunId)
            assertEquals(CHAT_EVENT, request.sourceEventId)
            val actual = (request.destination as SendRequestVariant4DestinationVariant2).projectId
            assertEquals(CHAT_PROJECT, actual)
            assertEquals(CanonicalOptional.Present(null), request.model)
            assertEquals("Different direction", request.prompt)
            assertEquals(1, request.userMessage.parts.size)
            assertEquals(request.clientThreadId, model.entry(target).createdThreadId)
            model.closeFork(target)
            assertEquals("Source draft", model.entry(existing).text)
            assertEquals("Ordinary draft", model.entry(ordinary).text)
            assertEquals(savedModel, store.load(identity).journal.newChatModel)
            assertEquals(original, service.drafts)
        }

    @Test
    fun lostResponseReplaysTheSameOutsideRequestAndDoubleTapIsIgnored() =
        check { service, _, create ->
            val model = create(false, identity)
            runCurrent()
            val target = model.openFork()
            model.edit(target, "Try this instead")
            service.firstWrite = {
                if (service.firstInputs.size == 1) throw ApiFailure.Network(IOException("lost"))
                AcceptedInput(it.clientThreadId)
            }
            model.send(target)
            settleAfter { model.send(target) }
            val first = service.firstInputs.first()
            assertTrue(first.destination is SendRequestVariant4DestinationVariant1)
            assertEquals(listOf(first, first), service.firstInputs)
            assertEquals(first.clientThreadId, model.entry(target).createdThreadId)
        }

    private val mentionChat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Personal chat")
    private val chatSpan = ComposerInlineMention(0, mentionChat.displayToken().length, mentionChat)

    @Test
    fun externalShareAppendsTextWithoutChangingTheBoundReference() = check { service, _, create ->
        val remote = ServerDraftTarget()
        val model = openModel(create, target)
        model.edit(target, InlineContent(mentionChat.displayToken(), listOf(chatSpan)))
        settleAfter { model.receiveShare("Shared text", emptyList()) }
        val state = model.uiState.value
        assertEquals("${mentionChat.displayToken()}\n\nShared text", state.entry(target).text)
        assertEquals(listOf(chatSpan), service.drafts[remote]?.editableContent()?.mentions)
    }

    @Test
    fun existingChatSendsStructuredReferenceAndExistingText() = check { service, _, create ->
        val model = openModel(create)
        val text = "Read ${mentionChat.displayToken()} before starting"
        val spans = listOf(chatSpan.shiftedBy(5))
        model.edit(existing, InlineContent(text, spans))
        settleAfter { model.send(existing) }

        val send = service.requests.single()
        assertEquals("Read [Personal chat](/chats/$CHAT_PERSONAL) before starting", send.prompt)
        assertEquals(wireMessage(composerMessageParts(text, spans)), send.userMessage)
        assertTrue(model.uiState.value.mentions(existing).isEmpty())
    }

    @Test
    fun workflowPrefillShiftsPersistedMentionsAndKeepsTheirType() = check { service, _, create ->
        val remote = ServerDraftTarget()
        service.drafts[remote] =
            plainDraftDocument(mentionChat.displayToken(), mentions = listOf(chatSpan))
        val model = create(false, identity)
        val command = "/summarize "
        assertEquals(ComposerPrefillResult.Ready, model.prefillNew(command))
        advanceUntilIdle()
        assertEquals(command + mentionChat.displayToken(), model.uiState.value.entry(target).text)
        val expectedList = listOf(chatSpan.shiftedBy(command.length))
        assertEquals(expectedList, service.drafts[remote]?.editableContent()?.mentions)
    }
}

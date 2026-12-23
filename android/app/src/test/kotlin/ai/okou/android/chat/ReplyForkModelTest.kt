package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant1
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant2
import ai.okou.android.api.httpError
import ai.okou.android.runStep
import ai.okou.android.testConfirmedChat
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ReplyForkModelTest : ChatComposerModelTestFixture() {
    private val thread = testConfirmedChat(id = CHAT_PERSONAL, title = "Planning")
    private val reply =
        testReply("Original output", id = CHAT_EVENT, runId = HISTORY_RUN, sourceSeqId = 3)

    private fun ChatComposerModel.openFork(source: ConfirmedChat = thread): ComposerTarget {
        assertTrue(startFork(source, reply))
        return checkNotNull(replyFork)
    }

    @Test
    fun aForkKeepsItsChoiceOnRejectionButNeverInTheWorkspaceJournal() =
        checkOpened { service, store, model ->
            val target = model.openFork()
            val choice = VisualizationSelection(VisualizationOutput.Spreadsheet)
            model.editVisualization(target) { choice }
            model.edit(existing, "Source draft")
            advanceUntilIdle()
            assertTrue(store.journal().visualizations.isEmpty())
            service.firstWrite = { throw httpError(422) }
            editAndSend(model, target, "Compare")
            advanceUntilIdle()
            assertEquals(choice, model.uiState.value.visualization(target))
            assertEquals(
                wireMessage(listOf(choice.part(), textDraftPart("Compare"))),
                service.firstInputs.single().userMessage,
            )
            model.closeFork(target)
            assertNull(model.uiState.value.visualization(target))
            assertTrue(store.journal().visualizations.isEmpty())
        }

    @Test
    fun reconnectSkipsForksSuggestionsAndPausedEditors() = checkOpened { service, _, model ->
        val reads = mutableListOf<ServerDraftTarget>()
        service.draftRead = {
            reads += it
            plainDraftDocument("Remote reply")
        }
        fun reconnect() = runStep { model.draftChanged(ChatChanges(resync = true)) }

        val fork = model.openFork()
        model.open(fork)
        model.edit(fork, "Local fork")
        reconnect()
        assertTrue(reads.isEmpty())
        assertEquals("Local fork", model.entry(fork).text)
        model.pause(fork)
        model.closeFork(fork)
        reconnect()
        assertEquals(listOf(ServerDraftTarget(CHAT_PERSONAL)), reads)
        assertEquals("Remote reply", model.entry().text)

        reads.clear()
        model.pause(existing)
        reconnect()
        val suggestion = ComposerTarget(threadId = CHAT_PERSONAL, suggestionId = "card")
        model.open(suggestion)
        model.edit(suggestion, "Local note")
        reconnect()
        assertTrue(reads.isEmpty())
        assertEquals("Local note", model.entry(suggestion).text)
    }

    @Test
    fun voiceBelongsOnlyToTheOpenForkAndSendsWithItsSource() = check { service, _, create ->
        val uploaded = mutableListOf<String>()
        service.enableAttachments { uploaded += it.key }
        val model = create(false, identity)
        runCurrent()
        val wave = encodeVoiceWav(ShortArray(3200), 3200)
        val closed = model.openFork()
        model.closeFork(closed)
        assertNull(model.addVoice(DraftInput(closed.key), wave))
        val target = model.openFork()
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
            runStep { model.open(ordinary) }
            model.edit(existing, "Source draft")
            model.edit(ordinary, "Ordinary draft")
            val savedModel = DraftModelSelection("ordinary")
            model.editDraftModel(ordinary, savedModel)
            advanceUntilIdle()
            val original = service.drafts.toMap()
            val target = model.openFork(thread.copy(projectId = CHAT_PROJECT))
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
            assertEquals(request.clientThreadId, model.entry(target).createdThreadId)
            model.closeFork(target)
            assertEquals("Source draft", model.entry(existing).text)
            assertEquals("Ordinary draft", model.entry(ordinary).text)
            assertEquals(savedModel, store.load(identity).journal.newChatModel)
            assertEquals(original, service.drafts)
        }

    @Test
    fun rejectedForkKeepsExplicitAutoOnRetryAfterOwnerReplacement() = check { service, _, create ->
        val first = create(false, identity)
        runCurrent()
        val target = first.openFork()
        first.edit(target, "Try this instead")
        first.editDraftModel(target, DraftModelSelection(null))
        service.firstWrite = { throw ApiFailure.Network(IOException("lost response")) }
        runStep { first.send(target) }
        val original = service.firstInputs.single()
        assertEquals(CanonicalOptional.Present(null), original.model)

        val rejection = service.gate()
        service.firstWrite = {
            rejection.await()
            throw httpError(422)
        }
        val second = create(true, identity)
        runCurrent()
        val resumed = second.openFork()
        assertFalse(second.canSend(resumed))
        rejection.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(original, original), service.firstInputs)
        assertTrue(second.entry(resumed).forkRejected)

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
            val target = model.openFork()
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
            assertEquals(first.clientThreadId, model.entry(target).createdThreadId)
        }

    @Test
    fun pendingForkSurvivesDismissalWithoutLockingAnOrdinaryFirstInput() =
        check { service, _, create ->
            val model = create(false, identity)
            val ordinary = ComposerTarget()
            runStep { model.open(ordinary) }
            val release = service.gate()
            service.firstWrite = {
                if (it.sourceEventId != null) release.await()
                AcceptedInput(it.clientThreadId)
            }
            val target = model.openFork()
            model.edit(target, "Branch")
            runStep { model.send(target) }
            model.closeFork(target)
            model.edit(ordinary, "Independent chat")
            assertTrue(model.canSend(ordinary))
            runStep { model.send(ordinary) }
            val resumed = model.openFork()
            assertEquals(target.key, resumed.key)
            assertFalse(model.canSend(resumed))
            release.complete(Unit)
            advanceUntilIdle()
            val requests = service.firstInputs
            assertEquals(listOf(CHAT_EVENT, null), requests.map { it.sourceEventId })
            assertEquals(requests[0].clientThreadId, model.entry(resumed).createdThreadId)
            assertEquals(requests[1].clientThreadId, model.entry(ordinary).createdThreadId)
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
            val target = model.openFork()
            model.edit(target, "Branch")
            runStep { model.send(target) }
            model.closeFork(target)

            val listed = ComposerTarget(threadId = service.firstInputs.single().clientThreadId)
            runStep { model.open(listed) }
            model.edit(listed, "Follow-up")
            assertFalse(model.canSend(listed))
            runStep { model.send(listed) }
            assertTrue(service.requests.isEmpty())

            receipt.complete(Unit)
            advanceUntilIdle()
            assertEquals("Follow-up", model.entry(listed).text)
            assertTrue(model.canSend(listed))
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
            val uri = store.registerAttachment("notes.txt")
            val first = model.openFork()
            model.edit(first, "Cancelled")
            model.addAttachments(first.key, first.key, listOf(uri))
            model.closeFork(first)
            advanceUntilIdle()
            assertTrue(service.firstInputs.isEmpty())
            assertFalse(checkNotNull(model.uiState.value.journal).drafts.containsKey(first.key))
            val next = model.openFork()
            assertEquals("", model.entry(next).text)
            assertTrue(model.uiState.value.attachments(next).isEmpty())
            model.addAttachments(next.key, next.key, listOf(uri))
            model.uiState.first { it.attachments(next).singleOrNull()?.reference != null }
            runStep { model.send(next) }
            assertEquals(1, service.firstInputs.single().userMessage.parts.size)
            assertEquals(CHAT_EVENT, service.firstInputs.single().sourceEventId)
        }

    private val mentionChat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Personal chat")
    private val mentionProject = ComposerMentionTarget.Project(CHAT_PROJECT, "Research")
    private val chatSpan = ComposerInlineMention(0, mentionChat.displayToken().length, mentionChat)
    private val projectSpan =
        ComposerInlineMention(0, mentionProject.displayToken().length, mentionProject)

    @Test
    fun externalShareAppendsTextWithoutChangingTheBoundReference() = check { service, _, create ->
        val target = ComposerTarget()
        val remote = ServerDraftTarget()
        val model = openModel(create, target)
        model.edit(target, ComposerInlineContent(mentionChat.displayToken(), listOf(chatSpan)))
        model.receiveShare("Shared text", emptyList())
        advanceUntilIdle()
        val state = model.uiState.value
        assertEquals("${mentionChat.displayToken()}\n\nShared text", state.entry(target).text)
        assertEquals(listOf(chatSpan), service.drafts[remote]?.editableContent()?.mentions)
    }

    @Test
    fun remoteDraftAndJournalKeepReferenceIdentityEvenWhenTextIsUnchanged() =
        check { service, store, create ->
            val serverTarget = ServerDraftTarget(CHAT_PERSONAL)
            service.drafts[serverTarget] =
                plainDraftDocument(mentionChat.displayToken(), mentions = listOf(chatSpan))
            val model = openIdle(create)
            assertEquals(listOf(chatSpan), model.uiState.value.mentions(existing))
            assertEquals(
                listOf(chatSpan),
                store.load(identity).journal.drafts[existing.key]?.mentions,
            )

            val sameTitle = ComposerMentionTarget.Project(CHAT_PROJECT, mentionChat.title)
            val rebound = chatSpan.copy(target = sameTitle)
            model.edit(existing, ComposerInlineContent(mentionChat.displayToken(), listOf(rebound)))
            advanceUntilIdle()
            assertTrue(service.saves.isEmpty())
            assertEquals(listOf(rebound), service.drafts[serverTarget]?.editableContent()?.mentions)

            model.edit(existing, mentionChat.displayToken())
            advanceUntilIdle()
            assertEquals(listOf(serverTarget to mentionChat.displayToken()), service.saves)
            assertTrue(service.drafts.getValue(serverTarget).editableContent()!!.mentions.isEmpty())
        }

    @Test
    fun firstInputSendsProjectReferenceWithoutPlainText() = check { service, _, create ->
        val target = ComposerTarget()
        val model = openModel(create, target)
        model.edit(
            target,
            ComposerInlineContent(mentionProject.displayToken(), listOf(projectSpan)),
        )
        assertTrue(model.uiState.value.canSend(target))
        model.send(target)
        advanceUntilIdle()

        val send = service.firstInputs.single()
        assertTrue(send.hasTextContent == true)
        assertEquals("[Research](/projects/$CHAT_PROJECT)", send.prompt)
        assertEquals(
            wireMessage(composerMessageParts(mentionProject.displayToken(), listOf(projectSpan))),
            send.userMessage,
        )
        assertTrue(model.uiState.value.mentions(target).isEmpty())
    }

    @Test
    fun existingChatSendsStructuredReferenceAndExistingText() = check { service, _, create ->
        val model = openModel(create)
        val text = "Read ${mentionChat.displayToken()} before starting"
        val spans = listOf(chatSpan.shiftedBy(5))
        model.edit(existing, ComposerInlineContent(text, spans))
        model.send(existing)
        advanceUntilIdle()

        val send = service.requests.single()
        assertEquals("Read [Personal chat](/chats/$CHAT_PERSONAL) before starting", send.prompt)
        assertEquals(wireMessage(composerMessageParts(text, spans)), send.userMessage)
        assertTrue(model.uiState.value.mentions(existing).isEmpty())
    }

    @Test
    fun rejectedFirstInputRestoresReferencesAlongsideNewerEdits() =
        check { service, store, create ->
            val target = ComposerTarget()
            val release = service.gate()
            service.firstWrite = {
                release.await()
                throw httpError(404, "NOT_FOUND")
            }
            val model = openModel(create, target)
            model.edit(
                target,
                ComposerInlineContent(mentionProject.displayToken(), listOf(projectSpan)),
            )
            runStep { model.send(target) }
            model.edit(target, ComposerInlineContent(mentionChat.displayToken(), listOf(chatSpan)))
            release.complete(Unit)
            advanceUntilIdle()

            val expected = listOf(projectSpan, chatSpan.shiftedBy(projectSpan.end + 2))
            val state = model.uiState.value
            assertEquals(
                "${mentionProject.displayToken()}\n\n${mentionChat.displayToken()}",
                state.entry(target).text,
            )
            assertEquals(expected, state.mentions(target))
            assertEquals(expected, store.load(identity).journal.drafts[target.key]?.mentions)
            assertFalse(state.entry(target).destinationUnavailable)
            assertTrue(state.canSend(target))
        }

    @Test
    fun acceptedFirstInputMovesTheNextDraftAndItsSpansToTheExistingChat() =
        check { service, _, create ->
            val target = ComposerTarget()
            val release = service.gate()
            service.firstWrite = {
                release.await()
                AcceptedInput(it.clientThreadId)
            }
            val model = openModel(create, target)
            model.edit(target, "First message")
            runStep { model.send(target) }
            model.edit(target, ComposerInlineContent(mentionChat.displayToken(), listOf(chatSpan)))
            release.complete(Unit)
            advanceUntilIdle()

            val created = ComposerTarget(threadId = service.firstInputs.single().clientThreadId)
            assertEquals(listOf(chatSpan), model.uiState.value.mentions(created))
            assertTrue(
                model.uiState.value.journal?.drafts?.get("new:")?.mentions.orEmpty().isEmpty(),
            )
        }

    @Test
    fun workflowPrefillShiftsPersistedMentionsAndKeepsTheirType() = check { service, _, create ->
        val target = ComposerTarget()
        val remote = ServerDraftTarget()
        service.drafts[remote] =
            plainDraftDocument(mentionChat.displayToken(), mentions = listOf(chatSpan))
        val model = create(false, identity)
        val command = "/summarize "
        assertEquals(ComposerPrefillResult.Ready, model.prefillNew(command))
        advanceUntilIdle()
        assertEquals(command + mentionChat.displayToken(), model.uiState.value.entry(target).text)
        assertEquals(
            listOf(chatSpan.shiftedBy(command.length)),
            service.drafts[remote]?.editableContent()?.mentions,
        )
    }

    @Test
    fun suggestionHandoffPreservesReferencesAndItsOpaqueContext() = check { service, _, create ->
        val model = create(false, identity)
        val target = ServerDraftTarget(CHAT_PERSONAL)
        service.drafts[target] =
            plainDraftDocument(mentionChat.displayToken(), mentions = listOf(chatSpan))
        val context = buildJsonObject {
            put("type", "additional_info")
            put("text", "Hidden suggestion context")
        }
        val suggestion =
            plainDraftDocument(
                "Try this",
                structuredParts = listOf(context, textDraftPart("Try this")),
            )
        model.prependSuggestion("card", "preset", CHAT_PERSONAL, suggestion, syncDraft = true)
        advanceUntilIdle()

        val state = model.uiState.value
        assertEquals("Try this\n\n${mentionChat.displayToken()}", state.entry(existing).text)
        assertEquals(listOf(chatSpan.shiftedBy(10)), state.mentions(existing))
        val parts = service.drafts.getValue(target).messageParts()!!
        assertEquals(context, parts.first())
        assertEquals(CHAT_PERSONAL, parts.last().stringField("threadId"))
    }
}

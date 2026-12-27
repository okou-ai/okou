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
    fun typingDuringLoadReplacesPlainTextAndPreservesSavedQuoteEditors() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, _, create ->
            val plain = ComposerTarget(CHAT_IN_PROJECT)
            val file = attachmentRef()
            service.drafts[serverTarget] = plainDraftDocument("Earlier", listOf(file))
            val initial = openIdle(create)
            initial.edit(plain, "Earlier")
            val noteId = initial.addFeedbackId(quoteSel)
            initial.edit(existing, InlineContent("Saved note"), noteId)
            settleAfter {
                initial.edit(existing, InlineContent("Tail"), initial.draft().textGaps.last().id)
            }
            val saved = initial.draft()

            val model = create(true, identity)
            val mention = ComposerInlineMention(0, chat.displayToken().length, chat)
            val typed = InlineContent(chat.displayToken(), listOf(mention))
            gate.holdingNextRead(start = { runCurrent() }) {
                model.edit(plain, "Typed immediately")
                model.edit(existing, typed)
                assertNull(model.uiState.value.journal)
                assertEquals("Typed immediately", model.entry(plain).text)
                assertEquals(typed, model.uiState.value.inlineContent(existing))
            }
            advanceUntilIdle()

            assertEquals("Typed immediately", model.entry(plain).text)
            val restored = model.draft()
            assertEquals(saved.feedbackBlocks, restored.feedbackBlocks)
            assertEquals(listOf(file), restored.attachments.map { it.reference })
            val prefix = "Tail\n\n"
            assertEquals(
                listOf("Earlier", "Saved note", prefix + typed.text),
                restored.editorBlocks().map { it.content.text },
            )
            assertEquals(
                listOf(mention.shiftedBy(prefix.length)),
                restored.textGaps.last().mentions,
            )
            assertEquals(restored.draftDocument(), service.drafts[serverTarget])

            val reopened = create(true, identity)
            advanceUntilIdle()
            assertEquals("Typed immediately", reopened.entry(plain).text)
            assertEquals(restored.editorBlocks(), reopened.draft().editorBlocks())
            assertEquals(restored.attachments, reopened.attachments())
        }
    }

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

    @Test
    fun typingBeforeAndAfterQueuedQuotesRestoresOnlyTheLatestInput() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, _, create ->
            val model = create(false, identity)
            val textFirst = ComposerTarget(CHAT_IN_PROJECT)
            val continued = ComposerTarget("continued")
            val targets = listOf(existing, textFirst, continued)
            val typed = "Typed immediately"
            gate.holdingNextRead(start = { runCurrent() }) {
                model.edit(textFirst, typed)
                model.edit(continued, "Typed")
                targets.forEach { assertTrue(model.addFeedback(it, quoteSel)) }
                model.edit(existing, typed)
                model.edit(continued, typed)
                assertNull(model.uiState.value.journal)
                targets.forEach { assertEquals(typed, model.entry(it).text) }
            }
            val requestedId = checkNotNull(model.blockFocusRequest?.blockId)
            advanceUntilIdle()

            assertEquals(requestedId, model.draft(continued).feedbackBlocks.single().id)
            val blocks = targets.associateWith { target ->
                val draft = model.draft(target)
                val editors = draft.editorBlocks()
                assertEquals(quoteSel.quote, draft.feedbackBlocks.single().quote)
                assertEquals(listOf(typed, "", ""), editors.map { it.content.text })
                val remote = ServerDraftTarget(target.threadId)
                assertEquals(draft.draftDocument(), service.drafts[remote])
                editors
            }
            val reopened = create(true, identity)
            advanceUntilIdle()
            for ((target, expected) in blocks) {
                assertEquals(expected, reopened.draft(target).editorBlocks())
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposerFeedbackOwnerTest : ComposerFeedbackTestFixture() {
    private val forkOrigin = ReplyForkOrigin(CHAT_PERSONAL, null, HISTORY_RUN, CHAT_EVENT)

    private fun sel(quote: String, source: ComposerFeedbackSource? = null) =
        ComposerFeedbackSelection(quote, source = source)

    private fun expectedFeedbackMessage(noteText: String = "") =
        wireMessage(
            listOf(
                ComposerFeedbackBlock(
                        "unused",
                        quoteSel.quote,
                        noteText,
                        eventId = quoteSel.eventId,
                        range = quoteSel.range,
                    )
                    .toDraftPart(trimForSend = true),
            ),
        )

    private fun draftDoc(parts: String) =
        parseJsonObject(
            """{"draftUserMessage":{"version":1,"parts":[$parts]},"draftAttachments":null}""",
        )

    @Test
    fun addEditAndSyncMultiQuoteDraftWithoutChurningLocalBlockIds() = check { service, _, create ->
        val model = openIdle(create)
        val firstId = model.addFeedbackId(quoteSel)
        assertEquals(firstId, model.blockFocusRequest?.blockId)

        val noteText = "Check ${chat.displayToken()}"
        val mention = ComposerInlineMention(6, 6 + chat.displayToken().length, chat)
        model.edit(existing, InlineContent(noteText, listOf(mention)), firstId)

        val mailSource = ComposerFeedbackSource.Mail("mail-1", ComposerFeedbackMailStatus.DRAFT)
        assertTrue(model.addFeedback(existing, sel("Email excerpt", mailSource)))
        advanceUntilIdle()

        val localIdsBefore = model.draft().feedbackBlocks.map { it.id }
        val synced = checkNotNull(service.drafts[serverTarget]?.editableContent())
        assertEquals(2, synced.feedbackBlocks.size)
        assertEquals(noteText, synced.feedbackBlocks[0].noteText)
        assertEquals(listOf(mention), synced.feedbackBlocks[0].noteMentions)
        assertEquals(mailSource, synced.feedbackBlocks[1].source)

        // Refreshing the identical server draft preserves local UI block IDs.
        settleAfter { model.open(existing) }
        assertEquals(localIdsBefore, model.draft().feedbackBlocks.map { it.id })
    }

    @Test
    fun quoteOnlyDraftSendsCanonicalFeedbackPartWithHasTextContentTrueAndClearsDraft() =
        check { service, _, create ->
            val model = openIdle(create)
            assertTrue(model.addFeedback(existing, quoteSel))
            assertTrue(model.canSend())
            settleAfter { model.send(existing) }

            val sent = service.requests.single()
            assertEquals(true, sent.hasTextContent)
            assertEquals("Original assistant", sent.prompt)
            assertEquals(expectedFeedbackMessage(), sent.userMessage)
            assertFalse(model.uiState.value.hasFeedback(existing))
            assertFalse(model.canSend())
        }

    @Test
    fun quotedDraftPersistsAcrossFormat5JournalReopen() = check { _, store, create ->
        val first = openIdle(create)
        val mail =
            ComposerFeedbackSource.Mail("mail-42", ComposerFeedbackMailStatus.SENT, "sent-42")
        val blockId = first.addFeedbackId(sel("Email line", mail))
        first.edit(existing, InlineContent("Intro"), first.draft().textGaps.first().id)
        settleAfter { first.edit(existing, InlineContent("Please revise"), blockId) }

        val persisted = checkNotNull(store.journal().drafts[existing.key])
        assertEquals(mail, persisted.feedbackBlocks.single().source)

        val restored = openIdle(create, replace = true).draft()
        assertEquals("Intro", restored.textGaps.first().text)
        assertEquals("Email line", restored.feedbackBlocks.single().quote)
        assertEquals("Please revise", restored.feedbackBlocks.single().noteText)
        assertEquals(mail, restored.feedbackBlocks.single().source)
    }

    @Test
    fun selectionForkPrefillsQuoteFocusesNoteSendsCutoffAndIsolatesDrafts() =
        check { service, _, create ->
            val model = create(false, identity)
            val ordinary = ComposerTarget()
            model.open(existing)
            settleAfter { model.open(ordinary) }
            model.edit(existing, "Source draft")
            settleAfter { model.edit(ordinary, "New chat draft") }
            val savedDrafts = service.drafts.toMap()

            assertTrue(model.startFork(forkOrigin.copy(projectId = CHAT_PROJECT), quoteSel))
            val fork = checkNotNull(model.replyFork)
            val blockId = model.draft(fork).feedbackBlocks.single().id
            assertEquals(fork.key, model.blockFocusRequest?.targetKey)
            assertEquals(blockId, model.blockFocusRequest?.blockId)

            model.edit(fork, InlineContent("Explore alternative"), blockId)
            assertTrue(model.canSend(fork))
            settleAfter { model.send(fork) }

            val request = service.firstInputs.single()
            assertEquals(HISTORY_RUN, request.sourceRunId)
            assertEquals(CHAT_EVENT, request.sourceEventId)
            val actual = (request.destination as SendRequestVariant4DestinationVariant2).projectId
            assertEquals(CHAT_PROJECT, actual)
            assertEquals("Original assistant\nExplore alternative", request.prompt)
            assertEquals(expectedFeedbackMessage("Explore alternative"), request.userMessage)
            model.closeFork(fork)
            assertEquals("Source draft", model.entry(existing).text)
            assertEquals("New chat draft", model.entry(ordinary).text)
            assertEquals(savedDrafts, service.drafts)
        }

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
    fun editingLocallyLeavesAnUnsupportedAttachmentAndItsReferencesOnTheServer() =
        check { service, _, create ->
            val original =
                parseJsonObject(
                    """{"draftUserMessage":{"version":1,"parts":[
                            {"type":"artifact","artifactId":"$CHAT_EVENT","titleSnapshot":"Report"},
                            {"type":"file","fileId":"f","filenameSnapshot":"Notes","contentType":"text/plain"}
                        ]},"draftAttachments":[
                            {"id":"f","url":"/notes","filename":"Notes","contentType":"text/plain","size":8,"future":true}
                        ]}""",
                )

            service.drafts[serverTarget] = original
            val model = openIdle(create)
            assertEquals(ComposerSync.Unsupported, model.sync())
            settleAfter { model.edit(existing, "Local draft") }
            assertEquals("Local draft", model.entry().text)
            assertEquals(original, service.drafts[serverTarget])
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
    fun receiveShareAndPrefillNewPreserveExistingNewChatQuotes() = check { _, _, create ->
        val newChat = ComposerTarget()
        val model = openIdle(create, newChat)
        assertTrue(model.addFeedback(newChat, sel("Quoted snippet")))
        settleAfter { model.receiveShare("Shared details", emptyList()) }
        assertEquals(ComposerPrefillResult.Ready, model.prefillNew("/summarize "))
        advanceUntilIdle()

        val draft = model.draft(newChat)
        assertEquals("Quoted snippet", draft.feedbackBlocks.single().quote)
        assertEquals("/summarize ", draft.textGaps.first().text)
        assertEquals("Shared details", draft.textGaps.last().text)
    }

    @Test
    fun workflowPrefillAddsOneEditableCommandBeforeASameNameSkill() = check { service, _, create ->
        val remote = ServerDraftTarget()
        val skill =
            """{"type":"workspace_skill","workspaceId":"$CHAT_PROJECT","name":"review","path":"review/SKILL.md","scope":"workspace"}"""
        val quote = """{"type":"feedback","quote":"Check","note":[]}"""
        service.drafts[remote] = draftDoc("$skill,$quote")
        val model = create(false, identity)
        repeat(2) {
            assertEquals(ComposerPrefillResult.Ready, model.prefillNew("/review "))
            advanceUntilIdle()
            val expected = draftDoc("""{"type":"text","text":"/review "},$skill,$quote""")
            assertEquals(expected, service.drafts[remote])
        }
    }

    @Test
    fun rejectedTemplateOnlyFirstInputPreservesSelectionAndNewerEdits() =
        check { service, store, create ->
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            val remote = ServerDraftTarget()
            val template =
                """{"type":"template","titleSnapshot":"Brief","template":{"type":"custom","selection":{"userTemplateId":"$CHAT_PERSONAL"}}}"""
            val original = draftDoc(template)
            service.drafts[remote] = original
            val model = openIdle(create, project)
            assertTrue(model.canSend(project))
            val release = service.holdFirstInput { throw httpError(409, "CONFLICT") }
            runStep { model.send(project) }
            val sent = service.firstInputs.single()
            assertEquals("Select Brief custom template", sent.prompt)
            assertEquals(original["draftUserMessage"], Json.encodeToJsonElement(sent.userMessage))
            model.edit(project, "Next")
            settleAfter { release.complete(Unit) }
            assertEquals("Brief\n\nNext", model.entry(project).text)
            val expected = draftDoc("""$template,{"type":"text","text":"\n\nNext"}""")
            assertEquals(expected, store.journal().drafts.getValue(remote.key).draftDocument())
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
    fun optimisticPendingPreviewProjectsFeedbackBlock() = check { service, _, create ->
        val release = service.gate()
        service.write = { req ->
            release.await()
            AcceptedInput(checkNotNull(req.threadId))
        }
        val model = openIdle(create)
        val mail = ComposerFeedbackSource.Mail("m-7", ComposerFeedbackMailStatus.DRAFT)
        val blockId = model.addFeedbackId(sel("Draft mail line", mail))
        model.edit(existing, InlineContent("Change tone"), blockId)
        runStep { model.send(existing) }

        val pending = checkNotNull(model.entry().pending)
        val parts =
            checkNotNull(pending.preview(sending = true).structuredUserMessage)
                .jsonObject
                .getValue("parts")
                .jsonArray
        val block = parts.single { it.jsonObject.stringField("type") == "feedback" }.jsonObject
        assertEquals("Draft mail line", block.stringField("quote"))
        assertNotNull(block["source"])
        settleAfter { release.complete(Unit) }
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

    @Test
    fun suggestionKeepsBothCopiesOfAFileBesideAResourceUntilOneIsRemoved() =
        check { service, _, create ->
            val file = attachmentRef()
            val other = attachmentRef(id = CHAT_PROJECT, filename = "notes.md")
            val files = listOf(file, other, file)
            val item = ComposerMentionTarget.Artifact(CHAT_EVENT, "Plan")
            val binding = ComposerInlineMention(0, item.title.length, item)
            service.drafts[serverTarget] =
                plainDraftDocument(item.title, files, mentions = listOf(binding))
            val model = openIdle(create)
            val copies = model.attachments()
            val context = """{"type":"additional_info","text":"Suggested action"}"""
            val lead = textDraftPart("Try")
            model.prependSuggestion("card", "preset", CHAT_PERSONAL, draftDoc("$context,$lead"))
            advanceUntilIdle()

            settleAfter { model.open(existing) }
            assertEquals(copies, model.attachments())
            assertEquals(files, service.drafts.getValue(serverTarget).attachmentReferences())
            settleAfter { model.removeAttachment(copies.first().key) }
            assertEquals(copies.drop(1), model.attachments())
            val expected =
                listOf(
                    parseJsonObject(context),
                    lead,
                    textDraftPart("\n\n"),
                    item.messagePart(),
                    other.draftPart(),
                    file.draftPart(),
                )
            assertEquals(expected, service.drafts.getValue(serverTarget).messageParts())
            settleAfter { model.send(existing) }
            assertEquals(wireMessage(expected), service.requests.single().userMessage)
        }

    @Test
    fun refreshDuringSendClearsOnlyTheSubmittedSuggestionAfterAcceptance() =
        check { service, _, create ->
            val model = openIdle(create)
            val context = """{"type":"additional_info","text":"Suggested action"}"""
            fun suggestion(id: String) =
                draftDoc(
                    """$context,{"type":"artifact","artifactId":"$id","titleSnapshot":"Plan"}""",
                )
            val empty = plainDraftDocument("")
            for (replaced in listOf(false, true)) {
                val response = service.holdWrite { AcceptedInput(CHAT_PERSONAL) }
                model.prependSuggestion(
                    "card-$replaced",
                    "preset",
                    CHAT_PERSONAL,
                    suggestion(CHAT_EVENT),
                )
                advanceUntilIdle()
                runStep { model.send(existing) }
                assertNotNull(model.entry().pending)
                val remote = suggestion(if (replaced) CHAT_PROJECT else CHAT_EVENT)
                service.drafts[serverTarget] = remote
                runStep { model.open(existing) }
                assertEquals(remote, service.drafts[serverTarget])
                settleAfter { response.complete(Unit) }

                assertEquals(if (replaced) remote else empty, service.drafts[serverTarget])
                assertFalse(model.draft().hasContent)
            }
        }

    @Test
    fun suggestionHandoffOmitsRetiredTemplatesFromQuoteNotesOnSaveAndSend() =
        check { service, _, create ->
            val context = """{"type":"additional_info","text":"Suggested action"}"""
            val lead = """{"type":"text","text":"Compare"}"""
            val video =
                """{"type":"template","titleSnapshot":"Old","template":{"type":"video","selection":{"stylePresetId":"avatar"}}}"""
            val artifact =
                """{"type":"artifact","artifactId":"$CHAT_EVENT","titleSnapshot":"Notes"}"""
            val document =
                """{"type":"template","titleSnapshot":"Brief","template":{"type":"document","selection":{"documentTemplateId":"brief"}}}"""
            fun quote(note: String) =
                """{"type":"feedback","quote":"Review","note":[$note],"eventId":"$CHAT_EVENT","range":{"start":0,"end":6}}"""

            val intro =
                """{"type":"template","titleSnapshot":"Intro","template":{"type":"intro-video","selection":{}}}"""
            val original = quote("$artifact,$video,$document")
            service.drafts[serverTarget] = draftDoc("$intro,$original")
            val model = create(false, identity)
            val draft = draftDoc("$context,$lead")
            model.prependSuggestion("card", "preset", CHAT_PERSONAL, draft, syncDraft = true)
            advanceUntilIdle()

            val retained = quote("$artifact,$document")
            val expected = draftDoc("$context,$lead,$retained")
            assertEquals(expected, service.drafts[serverTarget])
            settleAfter { model.send(existing) }
            assertEquals(
                expected["draftUserMessage"],
                Json.encodeToJsonElement(service.requests.single().userMessage),
            )
        }

    @Test
    fun prependSuggestionOntoQuotedDraftWithTrailingGapDoesNotInsertLeadingBlankLines() =
        check { _, _, create ->
            val model = openIdle(create)
            assertTrue(model.addFeedback(existing, sel("Quoted point")))
            model.edit(existing, InlineContent("After quote"), model.draft().textGaps.last().id)
            advanceUntilIdle()

            model.prependSuggestion(
                "card-1",
                "custom",
                CHAT_PERSONAL,
                draftDoc("""{"type":"text","text":"Suggested lead"}"""),
                syncDraft = false,
            )
            advanceUntilIdle()

            val merged = model.draft()
            assertEquals("Quoted point", merged.feedbackBlocks.single().quote)
            assertEquals("Suggested lead", merged.textGaps[0].text)
            assertEquals("After quote", merged.textGaps[1].text)
        }

    @Test
    fun sameOriginFeedbackFollowUpMovesToConfirmedThreadWhileCrossOriginStaysInNewChat() =
        check { service, _, create ->
            val home = ComposerTarget()
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            val firstReceipt = service.holdFirstInput()
            val model = openIdle(create, home)
            editAndSend(model, home, "First")
            val firstThread = ComposerTarget(service.firstInputs.single().clientThreadId)
            assertTrue(model.addFeedback(home, sel("Same origin quote")))
            settleAfter { firstReceipt.complete(Unit) }
            val actual = model.draft(firstThread).feedbackBlocks.single().quote
            assertEquals("Same origin quote", actual)
            assertFalse(model.uiState.value.hasFeedback(project))

            val secondReceipt = service.holdFirstInput()
            model.beginNew(null)
            editAndSend(model, home, "Second")
            val secondThread = ComposerTarget(service.firstInputs.last().clientThreadId)
            runStep { model.open(project) }
            assertTrue(model.addFeedback(project, sel("Project quote")))
            settleAfter { secondReceipt.complete(Unit) }
            assertEquals("Project quote", model.draft(project).feedbackBlocks.single().quote)
            assertFalse(model.uiState.value.hasFeedback(secondThread))
        }
}

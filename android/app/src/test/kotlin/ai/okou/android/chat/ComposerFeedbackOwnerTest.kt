package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant2
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ComposerFeedbackOwnerTest : ChatComposerModelTestFixture() {
    private val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Planning")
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
            listOf(HistoryBlock(HistoryBlockKind.Text, "Original assistant answer")),
            sourceSeqId = 3,
        )

    @Test
    fun addEditAndSyncMultiQuoteDraftWithoutChurningLocalBlockIds() = check { service, _, create ->
        val model = create(false, identity)
        model.open(existing)
        advanceUntilIdle()

        val firstSelection =
            ComposerFeedbackSelection(
                quote = "Original assistant",
                eventId = CHAT_EVENT,
                range = ComposerFeedbackRange(0, 18),
            )
        assertTrue(model.addFeedback(existing, firstSelection))
        val firstId =
            checkNotNull(model.uiState.value.draft(existing)?.feedbackBlocks?.single()?.id)
        assertEquals(firstId, model.blockFocusRequest?.blockId)

        val noteText = "Check ${chat.displayToken()}"
        val mention = ComposerInlineMention(6, 6 + chat.displayToken().length, chat)
        model.editBlock(existing, firstId, noteText, listOf(mention))

        val mailSource = ComposerFeedbackSource.Mail("mail-1", ComposerFeedbackMailStatus.DRAFT)
        assertTrue(
            model.addFeedback(
                existing,
                ComposerFeedbackSelection("Email excerpt", source = mailSource),
            ),
        )
        advanceUntilIdle()

        val localIdsBefore = model.uiState.value.draft(existing)!!.feedbackBlocks.map { it.id }
        val synced =
            checkNotNull(service.drafts[ServerDraftTarget(CHAT_PERSONAL)]?.editableContent())
        assertEquals(2, synced.feedbackBlocks.size)
        assertEquals(noteText, synced.feedbackBlocks[0].noteText)
        assertEquals(listOf(mention), synced.feedbackBlocks[0].noteMentions)
        assertEquals(mailSource, synced.feedbackBlocks[1].source)

        // Refreshing the identical server draft preserves local UI block IDs.
        model.open(existing)
        advanceUntilIdle()
        val localIdsAfter = model.uiState.value.draft(existing)!!.feedbackBlocks.map { it.id }
        assertEquals(localIdsBefore, localIdsAfter)
    }

    @Test
    fun quoteOnlyDraftSendsCanonicalFeedbackPartWithHasTextContentTrueAndClearsDraft() =
        check { service, _, create ->
            val model = create(false, identity)
            model.open(existing)
            advanceUntilIdle()

            assertTrue(
                model.addFeedback(
                    existing,
                    ComposerFeedbackSelection(
                        quote = "Original assistant",
                        eventId = CHAT_EVENT,
                        range = ComposerFeedbackRange(0, 18),
                    ),
                ),
            )
            assertTrue(model.uiState.value.canSend(existing))
            model.send(existing)
            advanceUntilIdle()

            val sent = service.requests.single()
            assertEquals(true, sent.hasTextContent)
            assertEquals("Original assistant", sent.prompt)
            assertEquals(
                wireMessage(
                    listOf(
                        ComposerFeedbackBlock(
                                id = "unused",
                                quote = "Original assistant",
                                eventId = CHAT_EVENT,
                                range = ComposerFeedbackRange(0, 18),
                            )
                            .toDraftPart(trimForSend = true),
                    ),
                ),
                sent.userMessage,
            )
            assertFalse(model.uiState.value.hasFeedback(existing))
            assertFalse(model.uiState.value.canSend(existing))
        }

    @Test
    fun quotedDraftPersistsAcrossFormat5JournalReopen() = check { _, store, create ->
        val first = create(false, identity)
        first.open(existing)
        advanceUntilIdle()

        val mailSource =
            ComposerFeedbackSource.Mail("mail-42", ComposerFeedbackMailStatus.SENT, "sent-42")
        assertTrue(
            first.addFeedback(
                existing,
                ComposerFeedbackSelection("Email line", source = mailSource),
            ),
        )
        val blockId =
            checkNotNull(first.uiState.value.draft(existing)?.feedbackBlocks?.single()?.id)
        val leadGapId = first.uiState.value.draft(existing)!!.textGaps.first().id
        first.editBlock(existing, leadGapId, "Intro")
        first.editBlock(existing, blockId, "Please revise")
        advanceUntilIdle()

        val persisted = checkNotNull(store.load(identity).journal.drafts[existing.key])
        assertEquals(1, persisted.feedbackBlocks.size)
        assertEquals(mailSource, persisted.feedbackBlocks.single().source)

        val second = create(true, identity)
        second.open(existing)
        advanceUntilIdle()
        val restored = checkNotNull(second.uiState.value.draft(existing))
        assertEquals("Intro", restored.textGaps.first().text)
        assertEquals("Email line", restored.feedbackBlocks.single().quote)
        assertEquals("Please revise", restored.feedbackBlocks.single().noteText)
        assertEquals(mailSource, restored.feedbackBlocks.single().source)
    }

    @Test
    fun selectionForkPrefillsQuoteFocusesNoteSendsCutoffAndIsolatesDrafts() =
        check { service, _, create ->
            val model = create(false, identity)
            val ordinary = ComposerTarget()
            model.open(existing)
            model.open(ordinary)
            advanceUntilIdle()
            model.edit(existing, "Source draft")
            model.edit(ordinary, "New chat draft")
            advanceUntilIdle()
            val savedDrafts = service.drafts.toMap()

            val selection =
                ComposerFeedbackSelection(
                    quote = "Original assistant",
                    eventId = CHAT_EVENT,
                    range = ComposerFeedbackRange(0, 18),
                )
            assertTrue(model.startFork(thread.copy(projectId = CHAT_PROJECT), reply, selection))
            val forkTarget = checkNotNull(model.replyFork)
            val forkBlockId =
                checkNotNull(model.uiState.value.draft(forkTarget)?.feedbackBlocks?.single()?.id)
            assertEquals(forkTarget.key, model.blockFocusRequest?.targetKey)
            assertEquals(forkBlockId, model.blockFocusRequest?.blockId)

            model.editBlock(forkTarget, forkBlockId, "Explore alternative")
            assertTrue(model.uiState.value.canSend(forkTarget))
            model.send(forkTarget)
            advanceUntilIdle()

            val request = service.firstInputs.single()
            assertEquals(HISTORY_RUN, request.sourceRunId)
            assertEquals(CHAT_EVENT, request.sourceEventId)
            assertEquals(
                CHAT_PROJECT,
                (request.destination as SendRequestVariant4DestinationVariant2).projectId,
            )
            assertEquals("Original assistant\nExplore alternative", request.prompt)
            assertEquals(
                wireMessage(
                    listOf(
                        ComposerFeedbackBlock(
                                id = "unused",
                                quote = "Original assistant",
                                noteText = "Explore alternative",
                                eventId = CHAT_EVENT,
                                range = ComposerFeedbackRange(0, 18),
                            )
                            .toDraftPart(trimForSend = true),
                    ),
                ),
                request.userMessage,
            )
            model.closeFork(forkTarget)
            assertEquals("Source draft", model.uiState.value.entry(existing).text)
            assertEquals("New chat draft", model.uiState.value.entry(ordinary).text)
            assertEquals(savedDrafts, service.drafts)
        }

    @Test
    fun rejectedSelectionForkRetainsPrefilledQuoteAndAllowsRetry() = check { service, _, create ->
        val model = create(false, identity)
        runCurrent()
        val selection = ComposerFeedbackSelection("Original assistant")
        assertTrue(model.startFork(thread, reply, selection))
        val forkTarget = checkNotNull(model.replyFork)
        val blockId =
            checkNotNull(model.uiState.value.draft(forkTarget)?.feedbackBlocks?.single()?.id)
        model.editBlock(forkTarget, blockId, "Branch note")

        service.firstWrite = { throw ApiFailure.Http(422, null, null, null) }
        model.send(forkTarget)
        runCurrent()

        assertTrue(model.uiState.value.entry(forkTarget).forkRejected)
        val retained = checkNotNull(model.uiState.value.draft(forkTarget))
        assertEquals("Original assistant", retained.feedbackBlocks.single().quote)
        assertEquals("Branch note", retained.feedbackBlocks.single().noteText)

        service.firstWrite = { AcceptedInput(it.clientThreadId) }
        model.send(forkTarget)
        advanceUntilIdle()
        assertEquals("Original assistant\nBranch note", service.firstInputs.last().prompt)
    }

    @Test
    fun unsupportedRemoteFeedbackNoteBlocksAddFeedbackWithoutOverwritingServer() =
        check { service, _, create ->
            val remoteTarget = ServerDraftTarget(CHAT_PERSONAL)
            val unsupportedDoc = buildJsonObject {
                put(
                    "draftUserMessage",
                    buildJsonObject {
                        put("version", JsonPrimitive(1))
                        put(
                            "parts",
                            JsonArray(
                                listOf(
                                    buildJsonObject {
                                        put("type", "feedback")
                                        put("quote", "Web quote")
                                        put(
                                            "note",
                                            JsonArray(
                                                listOf(
                                                    buildJsonObject {
                                                        put("type", "artifact")
                                                        put("artifactId", "art-1")
                                                        put("titleSnapshot", "Design Doc")
                                                    },
                                                ),
                                            ),
                                        )
                                    },
                                ),
                            ),
                        )
                    },
                )
                put("draftAttachments", JsonNull)
            }
            service.drafts[remoteTarget] = unsupportedDoc

            val model = create(false, identity)
            model.open(existing)
            advanceUntilIdle()

            assertEquals(
                ComposerSync.Unsupported,
                model.uiState.value.synchronization[existing.key],
            )
            assertFalse(model.uiState.value.canAddFeedback(existing))
            assertFalse(model.addFeedback(existing, ComposerFeedbackSelection("Another quote")))
            advanceUntilIdle()
            assertEquals(unsupportedDoc, service.drafts[remoteTarget])
        }

    @Test
    fun removingLastQuoteReturnsToPlainDraftAndRequestsPlainFocus() = check { service, _, create ->
        val model = create(false, identity)
        model.open(existing)
        advanceUntilIdle()
        model.edit(existing, "Before")
        assertTrue(model.addFeedback(existing, ComposerFeedbackSelection("Temporary quote")))
        val blockId =
            checkNotNull(model.uiState.value.draft(existing)?.feedbackBlocks?.single()?.id)
        model.removeFeedback(existing, blockId, focusedBlockId = blockId)
        advanceUntilIdle()

        assertFalse(model.uiState.value.hasFeedback(existing))
        assertEquals("Before", model.uiState.value.entry(existing).text)
        assertEquals(existing.key, model.blockFocusRequest?.targetKey)
        assertNull(model.blockFocusRequest?.blockId)
        assertEquals("Before", service.drafts[ServerDraftTarget(CHAT_PERSONAL)]?.plainText())
    }

    @Test
    fun receiveShareAndPrefillNewPreserveExistingNewChatQuotes() = check { _, _, create ->
        val model = create(false, identity)
        val newChat = ComposerTarget()
        model.open(newChat)
        advanceUntilIdle()

        assertTrue(model.addFeedback(newChat, ComposerFeedbackSelection("Quoted snippet")))
        model.receiveShare("Shared details", emptyList())
        advanceUntilIdle()
        assertEquals(ComposerPrefillResult.Ready, model.prefillNew("/summarize "))
        advanceUntilIdle()

        val draft = checkNotNull(model.uiState.value.draft(newChat))
        assertEquals(1, draft.feedbackBlocks.size)
        assertEquals("Quoted snippet", draft.feedbackBlocks.single().quote)
        assertEquals("/summarize ", draft.textGaps.first().text)
        assertEquals("Shared details", draft.textGaps.last().text)
    }

    @Test
    fun rejectedFirstInputWithQuoteMergesWithNewerEdits() = check { service, _, create ->
        val model = create(false, identity)
        val newChat = ComposerTarget()
        val release = service.gate()
        service.firstWrite = {
            release.await()
            throw ApiFailure.Http(404, "NOT_FOUND", null, null)
        }
        model.open(newChat)
        advanceUntilIdle()
        assertTrue(model.addFeedback(newChat, ComposerFeedbackSelection("Quoted first input")))
        model.send(newChat)
        runCurrent()
        model.edit(newChat, "Typed while sending")
        release.complete(Unit)
        advanceUntilIdle()

        val restored = checkNotNull(model.uiState.value.draft(newChat))
        assertEquals(1, restored.feedbackBlocks.size)
        assertEquals("Quoted first input", restored.feedbackBlocks.single().quote)
        assertEquals("Typed while sending", restored.textGaps.last().text)
    }

    @Test
    fun optimisticPendingPreviewProjectsFeedbackBlock() = check { service, _, create ->
        val model = create(false, identity)
        val release = service.gate()
        service.write = { request ->
            release.await()
            AcceptedInput(checkNotNull(request.threadId))
        }
        model.open(existing)
        advanceUntilIdle()
        val mailSource = ComposerFeedbackSource.Mail("m-7", ComposerFeedbackMailStatus.DRAFT)
        assertTrue(
            model.addFeedback(
                existing,
                ComposerFeedbackSelection("Draft mail line", source = mailSource),
            ),
        )
        val blockId =
            checkNotNull(model.uiState.value.draft(existing)?.feedbackBlocks?.single()?.id)
        model.editBlock(existing, blockId, "Change tone")
        model.send(existing)
        runCurrent()

        val pending = checkNotNull(model.uiState.value.entry(existing).pending)
        val feedbackBlock =
            checkNotNull(pending.preview(sending = true).blocks).single {
                it.kind == HistoryBlockKind.Feedback
            }
        val payload = checkNotNull(feedbackBlock.feedback)
        assertEquals("Draft mail line", payload.quote)
        assertNotNull(payload.source)
        release.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun addFeedbackBeforeJournalRestoresQueuesAndReplaysCleanly() = check { service, _, create ->
        val model = create(false, identity)
        assertTrue(model.addFeedback(existing, ComposerFeedbackSelection("Cold start quote")))
        val requestedId = checkNotNull(model.blockFocusRequest?.blockId)
        advanceUntilIdle()

        val restored = checkNotNull(model.uiState.value.draft(existing))
        assertEquals(1, restored.feedbackBlocks.size)
        assertEquals(requestedId, restored.feedbackBlocks.single().id)
        assertEquals("Cold start quote", restored.feedbackBlocks.single().quote)
        val synced =
            checkNotNull(service.drafts[ServerDraftTarget(CHAT_PERSONAL)]?.editableContent())
        assertEquals("Cold start quote", synced.feedbackBlocks.single().quote)
    }

    @Test
    fun plainEditOnQuotedDraftIsIgnoredAndCloseForkClearsPendingFocus() = check { _, _, create ->
        val model = create(false, identity)
        model.open(existing)
        advanceUntilIdle()

        assertTrue(model.addFeedback(existing, ComposerFeedbackSelection("Protected quote")))
        model.edit(existing, "Stale plain edit")
        val draft = checkNotNull(model.uiState.value.draft(existing))
        assertEquals("", draft.text)
        assertTrue(draft.mentions.isEmpty())
        assertEquals("Protected quote", draft.feedbackBlocks.single().quote)

        assertTrue(model.startFork(thread, reply, ComposerFeedbackSelection("Fork quote")))
        val forkTarget = checkNotNull(model.replyFork)
        assertEquals(forkTarget.key, model.blockFocusRequest?.targetKey)
        model.closeFork(forkTarget)
        assertNull(model.blockFocusRequest)
    }

    @Test
    fun prependSuggestionOntoQuotedDraftWithTrailingGapDoesNotInsertLeadingBlankLines() =
        check { _, _, create ->
            val model = create(false, identity)
            model.open(existing)
            advanceUntilIdle()

            assertTrue(model.addFeedback(existing, ComposerFeedbackSelection("Quoted point")))
            val trailingGapId =
                checkNotNull(model.uiState.value.draft(existing)?.textGaps?.last()?.id)
            model.editBlock(existing, trailingGapId, "After quote")
            advanceUntilIdle()

            val suggestion = buildJsonObject {
                put(
                    "draftUserMessage",
                    buildJsonObject {
                        put("version", JsonPrimitive(1))
                        put(
                            "parts",
                            JsonArray(
                                listOf(
                                    buildJsonObject {
                                        put("type", "text")
                                        put("text", "Suggested lead")
                                    },
                                ),
                            ),
                        )
                    },
                )
                put("draftAttachments", JsonNull)
            }
            model.prependSuggestion(
                cardId = "card-1",
                option = "custom",
                threadId = CHAT_PERSONAL,
                draft = suggestion,
                syncDraft = false,
            )
            advanceUntilIdle()

            val merged = checkNotNull(model.uiState.value.draft(existing))
            assertEquals(1, merged.feedbackBlocks.size)
            assertEquals("Quoted point", merged.feedbackBlocks.single().quote)
            assertEquals("Suggested lead", merged.textGaps[0].text)
            assertEquals("After quote", merged.textGaps[1].text)
        }

    @Test
    fun sameOriginFeedbackFollowUpMovesToConfirmedThreadWhileCrossOriginStaysInNewChat() =
        check { service, _, create ->
            val firstReceipt = service.holdFirstInput()
            val home = ComposerTarget()
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            val model = create(false, identity)
            model.open(home)
            advanceUntilIdle()
            model.edit(home, "First")
            model.send(home)
            runCurrent()
            val firstThread = ComposerTarget(service.firstInputs.single().clientThreadId)
            assertTrue(model.addFeedback(home, ComposerFeedbackSelection("Same origin quote")))
            firstReceipt.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                "Same origin quote",
                model.uiState.value.draft(firstThread)?.feedbackBlocks?.single()?.quote,
            )
            assertFalse(model.uiState.value.hasFeedback(project))

            val secondReceipt = service.holdFirstInput()
            model.beginNew(null)
            model.edit(home, "Second")
            model.send(home)
            runCurrent()
            val secondThread = ComposerTarget(service.firstInputs.last().clientThreadId)
            model.open(project)
            runCurrent()
            assertTrue(model.addFeedback(project, ComposerFeedbackSelection("Project quote")))
            secondReceipt.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                "Project quote",
                model.uiState.value.draft(project)?.feedbackBlocks?.single()?.quote,
            )
            assertFalse(model.uiState.value.hasFeedback(secondThread))
        }
}

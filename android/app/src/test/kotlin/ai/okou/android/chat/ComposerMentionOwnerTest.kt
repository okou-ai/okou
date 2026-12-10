package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ComposerMentionOwnerTest : ChatComposerModelTestFixture() {
    private val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Personal chat")
    private val project = ComposerMentionTarget.Project(CHAT_PROJECT, "Research")
    private val chatSpan = ComposerInlineMention(0, chat.displayToken().length, chat)
    private val projectSpan = ComposerInlineMention(0, project.displayToken().length, project)

    @Test
    fun externalShareAppendsTextWithoutChangingTheBoundReference() = check { service, _, create ->
        val target = ComposerTarget()
        val remote = ServerDraftTarget()
        val model = create(false, identity)
        model.open(target)
        runCurrent()
        model.edit(target, chat.displayToken(), listOf(chatSpan))
        model.receiveShare("Shared text", emptyList())
        advanceUntilIdle()
        val state = model.uiState.value
        assertEquals("${chat.displayToken()}\n\nShared text", state.entry(target).text)
        assertEquals(listOf(chatSpan), service.drafts[remote]?.editableContent()?.mentions)
    }

    @Test
    fun remoteDraftAndJournalKeepReferenceIdentityEvenWhenTextIsUnchanged() =
        check { service, store, create ->
            val serverTarget = ServerDraftTarget(CHAT_PERSONAL)
            service.drafts[serverTarget] =
                plainDraftDocument(chat.displayToken(), mentions = listOf(chatSpan))
            val model = create(false, identity)
            model.open(existing)
            advanceUntilIdle()
            assertEquals(listOf(chatSpan), model.uiState.value.mentions(existing))
            assertEquals(
                listOf(chatSpan),
                store.load(identity).journal.drafts[existing.key]?.mentions,
            )

            val sameTitle = ComposerMentionTarget.Project(CHAT_PROJECT, chat.title)
            val rebound = chatSpan.copy(target = sameTitle)
            model.edit(existing, chat.displayToken(), listOf(rebound))
            advanceUntilIdle()
            assertTrue(service.saves.isEmpty())
            assertEquals(listOf(rebound), service.drafts[serverTarget]?.editableContent()?.mentions)

            model.edit(existing, chat.displayToken(), emptyList())
            advanceUntilIdle()
            assertEquals(listOf(serverTarget to chat.displayToken()), service.saves)
            assertTrue(service.drafts.getValue(serverTarget).editableContent()!!.mentions.isEmpty())
        }

    @Test
    fun firstInputSendsProjectReferenceWithoutPlainText() = check { service, _, create ->
        val target = ComposerTarget()
        val model = create(false, identity)
        model.open(target)
        runCurrent()
        model.edit(target, project.displayToken(), listOf(projectSpan))
        assertTrue(model.uiState.value.canSend(target))
        model.send(target)
        advanceUntilIdle()

        val send = service.firstInputs.single()
        assertTrue(send.hasTextContent == true)
        assertEquals("[Research](/projects/$CHAT_PROJECT)", send.prompt)
        assertEquals(
            wireMessage(composerMessageParts(project.displayToken(), listOf(projectSpan))),
            send.userMessage,
        )
        assertTrue(model.uiState.value.mentions(target).isEmpty())
    }

    @Test
    fun existingChatSendsStructuredReferenceAndExistingText() = check { service, _, create ->
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        val text = "Read ${chat.displayToken()} before starting"
        val spans = listOf(chatSpan.shiftedBy(5))
        model.edit(existing, text, spans)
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
            val model = create(false, identity)
            val release = service.gate()
            service.firstWrite = {
                release.await()
                throw ApiFailure.Http(404, "NOT_FOUND", null, null)
            }
            model.open(target)
            runCurrent()
            model.edit(target, project.displayToken(), listOf(projectSpan))
            model.send(target)
            runCurrent()
            model.edit(target, chat.displayToken(), listOf(chatSpan))
            release.complete(Unit)
            advanceUntilIdle()

            val expected = listOf(projectSpan, chatSpan.shiftedBy(projectSpan.end + 2))
            val state = model.uiState.value
            assertEquals(
                "${project.displayToken()}\n\n${chat.displayToken()}",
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
            val model = create(false, identity)
            val release = service.gate()
            service.firstWrite = {
                release.await()
                AcceptedInput(it.clientThreadId)
            }
            model.open(target)
            runCurrent()
            model.edit(target, "First message")
            model.send(target)
            runCurrent()
            model.edit(target, chat.displayToken(), listOf(chatSpan))
            release.complete(Unit)
            advanceUntilIdle()

            val existing = ComposerTarget(threadId = service.firstInputs.single().clientThreadId)
            assertEquals(listOf(chatSpan), model.uiState.value.mentions(existing))
            assertTrue(
                model.uiState.value.journal?.drafts?.get("new:")?.mentions.orEmpty().isEmpty(),
            )
        }

    @Test
    fun workflowPrefillShiftsPersistedMentionsAndKeepsTheirType() = check { service, _, create ->
        val target = ComposerTarget()
        val remote = ServerDraftTarget()
        service.drafts[remote] =
            plainDraftDocument(chat.displayToken(), mentions = listOf(chatSpan))
        val model = create(false, identity)
        val command = "/summarize "
        assertEquals(ComposerPrefillResult.Ready, model.prefillNew(command))
        advanceUntilIdle()
        assertEquals(command + chat.displayToken(), model.uiState.value.entry(target).text)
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
            plainDraftDocument(chat.displayToken(), mentions = listOf(chatSpan))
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
        assertEquals("Try this\n\n${chat.displayToken()}", state.entry(existing).text)
        assertEquals(listOf(chatSpan.shiftedBy(10)), state.mentions(existing))
        val parts = service.drafts.getValue(target).messageParts()!!
        assertEquals(context, parts.first())
        assertEquals(CHAT_PERSONAL, parts.last().stringField("threadId"))
    }
}

package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftInput
import ai.okou.android.core.ui.R as UiR
import android.net.Uri
import android.os.Looper
import android.text.format.Formatter
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForYouDirectionSendRootTest : ForYouRootFixture() {
    private val input
        get() = compose.onNodeWithTag("message_input")

    private val send
        get() = compose.onNodeWithContentDescription(label(UiR.string.composer_send))

    private val optionsButton
        get() = compose.onNodeWithTag("chat-options-button")

    private val notesAttachment
        get() = compose.onNodeWithContentDescription("notes.txt")

    @Test
    fun unavailableDestinationCheckLeavesTheDirectionUnsentAndEditable() {
        startDirectionDraft()
        val restore = overrideChatResponse { req ->
            if (req.path == "/api/chat-threads/$CHAT_PERSONAL/metadata") {
                jsonResponse("{}").setResponseCode(503)
            } else null
        }

        sendAndFail()
        awaitDestination("Personal chat")
        assertTrue(sentRequests().isEmpty())
        assertTrue(feed.composer.created.isEmpty())

        restore()
        input.performTextReplacement("Use the existing chat for this direction")
        send.performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals("Use the existing chat for this direction", accepted.note())
    }

    @Test
    fun failedChatCreationReleasesTheUnsentDirection() {
        startRejectedNewDirection()
        assertTrue(sentRequests().isEmpty())

        feed.composer.rejectCreate = false
        send.performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val created = feed.composer.created.single().getValue("clientThreadId")
        assertEquals(created, feed.composer.inputs.values.single().getValue("threadId"))
    }

    @Test
    fun directionFailureMovesIntoOptionsAndBackWithOneSnackbar() {
        startRejectedNewDirection()
        val failure = hasText(label(R.string.composer_first_send_rejected))
        val sheet = hasAnyAncestor(hasTestTag("connector-sheet"))
        optionsButton.performClick()
        compose.onNode(failure and sheet).assertIsDisplayed()
        compose.onAllNodes(failure).assertCountEquals(1)

        compose
            .onNodeWithContentDescription("Drag handle")
            .performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitUntilDoesNotExist(hasTestTag("connector-sheet"), 8_000)
        compose.onNode(failure and !sheet).assertIsDisplayed()
        compose.onAllNodes(failure).assertCountEquals(1)
        input.assertTextContains(SUGGESTION_NOTE)
    }

    @Test
    fun rejectedDirectionKeepsItsUploadedAttachmentAndCanBeEditedAndSentAgain() {
        val fixture = feed
        fixture.firstDirectionThread = null
        fixture.composer.rejectSend = true
        val revisedTitle = "Prioritize the revised interview notes"
        fixture.composer.beforeSendReturn = {
            fixture.firstSuggestionTitle = revisedTitle
            fixture.firstDirectionThread = CHAT_PERSONAL
        }
        startDirectionDraft(label(UiR.string.composer_new), withAttachment = true)
        sendAndFail()
        awaitText(revisedTitle)
        notesAttachment.assertIsDisplayed()
        assertTrue(fixture.composer.inputs.isEmpty())

        fixture.composer.rejectSend = false
        val edited = "Prioritize the onboarding problems and include the notes"
        input.performTextReplacement(edited)
        send.performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertNoSnackbar()
        val (first, second) = sentRequests().map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(fixture.composer.created.single()["clientThreadId"], first["threadId"])
        assertNotEquals(first["clientEventId"], second["clientEventId"])
        val accepted = fixture.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals(edited, accepted.note())
        val file = accepted.parts().single { it.str("type") == "file" }
        assertEquals(CHAT_EVENT, file.str("fileId"))
    }

    @Test
    fun lostResponseKeepsTheDraftLockedUntilTheSameMessageIsConfirmed() {
        val fixture = feed.composer
        ComposerWorkflowApiFixture(fixture)
        fixture.disconnectSend = true
        fixture.inputDisposition = "unavailable"
        val readLatches = List(2) { CountDownLatch(1) }
        val releaseLatches = List(2) { CountDownLatch(1) }
        val reads = AtomicInteger()
        fixture.beforeInputStatusReturn = {
            val idx = reads.getAndIncrement()
            if (idx < 2) {
                readLatches[idx].countDown()
                releaseLatches[idx].await()
            }
        }
        try {
            startDirectionDraft(withAttachment = true)
            compose.onNodeWithContentDescription(label(R.string.for_you_hide_editor)).performClick()
            openDirection("Personal chat")
            input.assertTextContains(SUGGESTION_NOTE)
            val options = optionsButton.assertIsEnabled()
            val optionsBounds = options.getUnclippedBoundsInRoot()
            val inputBounds = input.getUnclippedBoundsInRoot()
            val originalTap =
                checkNotNull(send.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            send.performClick()
            awaitIdlingUntil { readLatches[0].count == 0L }
            assertChecking()
            assertEquals(optionsBounds, options.getUnclippedBoundsInRoot())
            assertEquals(inputBounds, input.getUnclippedBoundsInRoot())
            compose.runOnIdle {
                val _ = originalTap()
            }
            assertEquals(1, sentRequests().size)

            fixture.rejectSend = true
            releaseLatches[0].countDown()
            awaitIdlingUntil { readLatches[1].count == 0L }
            assertChecking()
            fixture.rejectSend = false
            fixture.disconnectSend = false
            fixture.inputDisposition = "queued"
        } finally {
            releaseLatches.forEach(CountDownLatch::countDown)
        }

        awaitText(NEXT_SUGGESTION_TITLE)
        input.assertDoesNotExist()
        assertNoSnackbar()
        val attempts = sentRequests()
        assertEquals(3, attempts.size)
        assertEquals(1, attempts.distinct().size)
        val (event, accepted) = fixture.inputs.entries.single()
        val statusPaths =
            fixture.requests.mapNotNull {
                it.path?.takeIf { p -> p.endsWith("/status") && "/inputs/" in p }
            }
        assertEquals(
            List(2) { "/api/chat-threads/$CHAT_PERSONAL/inputs/$event/status" },
            statusPaths,
        )
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals(SUGGESTION_NOTE, accepted.note())
        assertTrue(accepted.parts().first().str("text").contains(FIRST_SUGGESTION))
        assertTrue(feed.consumes.isEmpty())
    }

    @Test
    fun anExactRejectionDuringConfirmationRestoresTheOriginalDraft() {
        feed.composer.disconnectSend = true
        feed.composer.inputDisposition = "rejected"
        startDirectionDraft()
        send.performClick()
        awaitIdlingText(label(R.string.composer_first_send_rejected))
        assertFailureKeepsNote()
        assertEquals(1, sentRequests().size)
    }

    @Test
    fun confirmedInputStaysHandledWhenTheFeedStillOffersTheCard() {
        val fixture = feed.composer
        fixture.disconnectSend = true
        val refreshedNext = "Plan the updated research"
        fixture.beforeInputStatusReturn = {
            fixture.rejectSend = true
            feed.nextSuggestionTitle = refreshedNext
        }
        startDirectionDraft()
        send.performClick()
        awaitIdlingText(refreshedNext)
        awaitText(refreshedNext)
        compose.onNodeWithContentDescription(label(R.string.for_you_previous)).assertIsNotEnabled()
        input.assertDoesNotExist()
        assertNoSnackbar()
        assertEquals(1, fixture.inputs.size)
        assertEquals(2, sentRequests().size)
    }

    @Test
    fun uploadedDirectionFileOpensWithoutItsLocalCopyAndReturnsToTheDraft() {
        startDirectionDraft(withAttachment = true)
        val selection = TextRange(4, 12)
        input.performTextInputSelection(selection)
        val remote = feed.composer.chats.server.url("/direction-notes")
        val _ = overrideChatResponse { req ->
            when (req.requestUrl?.encodedPath) {
                "/api/web/file-url" -> {
                    assertEquals(CHAT_EVENT, req.requestUrl?.queryParameter("file_id"))
                    assertEquals("Bearer fixture-token", req.getHeader("Authorization"))
                    jsonResponse(
                        """{"url":"$remote","downloadUrl":"$remote","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                    )
                }
                "/direction-notes" -> jsonResponse("Interview notes")
                else -> null
            }
        }
        val target = ComposerTarget(suggestionId = FIRST_SUGGESTION)
        withComposer { composer ->
            val local =
                composer.attachmentFile(composer.uiState.value.attachments(target).single().key)
            assertTrue(local.delete())
            assertFalse(local.exists())
        }

        notesAttachment.performClick()
        awaitText("Interview notes")
        returnAndAssertDraft(selection)
    }

    @Test
    fun stagedDirectionFileOpensInRouteAndReturnsWithoutStealingEditorFocus() {
        startDirectionDraft(withAttachment = true, checkFocus = true)
        val caret = TextRange(12, 12)
        input.performTextInputSelection(caret)

        notesAttachment.performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_preview_title"), 10_000)
        awaitText("Interview notes")
        assertTrue(
            "Expected For You draft preview in detail route rather than Dialog",
            compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty(),
        )
        withComposer { composer ->
            val visit = checkNotNull(composer.draftPreviewVisit)
            assertFalse(visit.inModal)
            assertFalse(visit.restoreKeyboard)
        }

        returnAndAssertDraft(caret, expectUnfocused = true)
        withComposer { composer ->
            assertNull(composer.draftPreviewVisit)
            assertNull(composer.draftPreviewReturn)
        }
    }

    private fun startDirectionDraft(
        destination: String = "Personal chat",
        withAttachment: Boolean = false,
        checkFocus: Boolean = false,
    ) {
        openFeed()
        openDirection(destination)
        if (checkFocus) input.assertIsFocused()
        input.performTextInput(SUGGESTION_NOTE)
        if (withAttachment) addUploadedAttachment()
    }

    private fun startRejectedNewDirection() {
        feed.firstDirectionThread = null
        feed.composer.rejectCreate = true
        startDirectionDraft(label(UiR.string.composer_new))
        sendAndFail()
    }

    private fun sendAndFail() {
        send.performClick()
        assertFailureKeepsNote()
    }

    private fun returnAndAssertDraft(selection: TextRange, expectUnfocused: Boolean = false) {
        compose.onNodeWithContentDescription(label(UiR.string.okou_back)).performClick()
        awaitDestination("Personal chat")
        compose.waitForIdle()
        if (expectUnfocused) input.assertIsNotFocused()
        input
            .assertTextContains(SUGGESTION_NOTE)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, selection))
        notesAttachment.assertIsDisplayed()
        assertTrue(sentRequests().isEmpty())
    }

    private fun overrideChatResponse(handler: (RecordedRequest) -> MockResponse?): () -> Unit {
        val chat = feed.composer.chats
        val previous = chat.commandResponse
        chat.commandResponse = { req -> handler(req) ?: previous(req) }
        return { chat.commandResponse = previous }
    }

    private fun withComposer(block: (ChatComposerModel) -> Unit) = compose.runOnIdle {
        val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
        block(checkNotNull(session.uiState.value.ready?.composer))
    }

    private fun openDirection(destination: String) {
        compose.onNodeWithText(label(R.string.for_you_write)).performScrollTo().performClick()
        awaitDestination(destination)
    }

    private fun assertFailureKeepsNote() {
        val message = label(R.string.composer_first_send_rejected)
        awaitText(message)
        compose.onAllNodes(hasText(message)).assertCountEquals(1)
        compose.onNodeWithText(label(UiR.string.okou_retry)).assertDoesNotExist()
        val notice = compose.onNodeWithText(message).getUnclippedBoundsInRoot()
        val editor = compose.onNodeWithTag("chat_input_card").getUnclippedBoundsInRoot()
        assertTrue(notice.bottom <= editor.top)
        input.assertIsEnabled().assertTextContains(SUGGESTION_NOTE)
        send.assertIsEnabled()
        optionsButton.assertIsEnabled()
    }

    private fun assertChecking() {
        assertNoSnackbar()
        compose.onNodeWithText(label(UiR.string.okou_retry)).assertDoesNotExist()
        awaitDestination("Personal chat")
        input.assertIsNotEnabled().assertTextContains(SUGGESTION_NOTE)
        send.assertIsNotEnabled()
        optionsButton.assertIsDisplayed().assertIsNotEnabled()
        notesAttachment.assertIsDisplayed()
        compose
            .onNodeWithContentDescription(label(R.string.chat_attachment_remove, "notes.txt"))
            .assertIsNotEnabled()
    }

    private fun awaitIdlingUntil(condition: () -> Boolean) =
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            condition()
        }

    private fun awaitIdlingText(text: String) = awaitIdlingUntil {
        compose.onNodeWithText(text).fetchSemanticsNodeOrNull() != null
    }

    private fun sentRequests() =
        feed.composer.requests
            .filter { it.path == "/api/chat/events" }
            .map { it.body.clone().readUtf8() }

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    private fun JsonObject.parts() =
        getValue("userMessage").jsonObject.getValue("parts").jsonArray.map { it.jsonObject }

    private fun JsonObject.note() =
        parts()
            .single { it.str("type") == "feedback" }
            .getValue("note")
            .jsonArray
            .single()
            .jsonObject
            .str("text")

    private fun addUploadedAttachment() {
        val upload = feed.composer.chats.server.url("/put/notes")
        val content = "Interview notes".toByteArray()
        val meta =
            """"id":"$CHAT_EVENT","filename":"notes.txt","contentType":"text/plain","size":${content.size},"url":"/artifacts/66666666666646668666666666666666.txt""""
        val _ = overrideChatResponse { req ->
            when (req.path) {
                "/api/uploads/prepare" ->
                    jsonResponse("""{$meta,"uploadUrl":"$upload","uploadHeaders":{}}""")
                "/put/notes" -> jsonResponse("")
                "/api/uploads/complete" -> jsonResponse("{$meta}")
                else -> null
            }
        }
        val uri = Uri.parse("content://test-document/notes.txt")
        shadowOf(application.contentResolver).registerInputStream(uri, content.inputStream())
        val target = ComposerTarget(suggestionId = FIRST_SUGGESTION)
        withComposer { it.addAttachments(DraftInput(target.key), listOf(uri)) }
        val size = Formatter.formatShortFileSize(compose.activity, content.size.toLong())
        val ready =
            label(
                UiR.string.artifact_metadata,
                label(R.string.chat_attachment_type_text),
                size,
            )
        compose.waitUntil(10_000) {
            notesAttachment
                .fetchSemanticsNodeOrNull()
                ?.config
                ?.getOrNull(SemanticsProperties.StateDescription) == ready
        }
        notesAttachment.assertIsDisplayed()
    }
}

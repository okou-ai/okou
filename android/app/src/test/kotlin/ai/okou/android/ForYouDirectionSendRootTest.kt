package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftInput
import ai.okou.android.core.ui.R as UiR
import android.net.Uri
import android.os.Looper
import android.text.format.Formatter
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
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
        get() = compose.onNodeWithContentDescription(label(R.string.composer_send))

    @Test
    fun unavailableDestinationCheckLeavesTheDirectionUnsentAndEditable() {
        val chat = feed.composer.chats
        val response = chat.commandResponse
        openFeed()
        openDirection("Personal chat")
        input.performTextInput(SUGGESTION_NOTE)
        chat.commandResponse = { request ->
            if (request.path == "/api/chat-threads/$CHAT_PERSONAL/metadata")
                jsonResponse("{}").setResponseCode(503)
            else response(request)
        }

        send.performClick()
        assertFailureKeepsNote()
        awaitDestination("Personal chat")
        assertTrue(sentRequests().isEmpty())
        assertTrue(feed.composer.created.isEmpty())

        chat.commandResponse = response
        input.performTextReplacement("Use the existing chat for this direction")
        send.performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.getValue("threadId").jsonPrimitive.content)
        assertEquals("Use the existing chat for this direction", accepted.note())
    }

    @Test
    fun failedChatCreationReleasesTheUnsentDirection() {
        feed.firstDirectionThread = null
        feed.composer.rejectCreate = true
        openFeed()
        openDirection(label(UiR.string.composer_new))
        input.performTextInput(SUGGESTION_NOTE)
        send.performClick()
        assertFailureKeepsNote()
        assertTrue(sentRequests().isEmpty())

        feed.composer.rejectCreate = false
        send.performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val created = feed.composer.created.single().getValue("clientThreadId")
        assertEquals(created, feed.composer.inputs.values.single().getValue("threadId"))
    }

    @Test
    fun directionFailureMovesIntoOptionsAndBackWithOneSnackbar() {
        feed.firstDirectionThread = null
        feed.composer.rejectCreate = true
        openFeed()
        openDirection(label(UiR.string.composer_new))
        input.performTextInput(SUGGESTION_NOTE)
        send.performClick()
        assertFailureKeepsNote()

        val failure = hasText(label(R.string.composer_first_send_rejected))
        val sheet = hasAnyAncestor(hasTestTag("connector-sheet"))
        compose.onNodeWithTag("chat-options-button").performClick()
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
        openFeed()
        openDirection(label(UiR.string.composer_new))
        input.performTextInput(SUGGESTION_NOTE)
        addUploadedAttachment()
        send.performClick()
        assertFailureKeepsNote()
        awaitText(revisedTitle)
        compose.onNodeWithContentDescription("notes.txt").assertIsDisplayed()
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
        assertEquals(CHAT_PERSONAL, accepted.getValue("threadId").jsonPrimitive.content)
        assertEquals(edited, accepted.note())
        val file = accepted.parts().single { it.getValue("type").jsonPrimitive.content == "file" }
        assertEquals(CHAT_EVENT, file.getValue("fileId").jsonPrimitive.content)
    }

    @Test
    fun lostResponseKeepsTheDraftLockedUntilTheSameMessageIsConfirmed() {
        val fixture = feed.composer
        ComposerWorkflowApiFixture(fixture)
        fixture.disconnectSend = true
        fixture.inputDisposition = "unavailable"
        val firstRead = CountDownLatch(1)
        val secondRead = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val reads = AtomicInteger()
        fixture.beforeInputStatusReturn = {
            when (reads.incrementAndGet()) {
                1 -> {
                    firstRead.countDown()
                    releaseFirst.await()
                }
                2 -> {
                    secondRead.countDown()
                    releaseSecond.await()
                }
            }
        }
        try {
            openFeed()
            openDirection("Personal chat")
            input.performTextInput(SUGGESTION_NOTE)
            addUploadedAttachment()
            compose.onNodeWithContentDescription(label(R.string.for_you_hide_editor)).performClick()
            openDirection("Personal chat")
            input.assertTextContains(SUGGESTION_NOTE)
            val options = compose.onNodeWithTag("chat-options-button").assertIsEnabled()
            val optionsBounds = options.getUnclippedBoundsInRoot()
            val inputBounds = input.getUnclippedBoundsInRoot()
            val originalTap =
                checkNotNull(send.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            send.performClick()
            awaitRequest(firstRead)
            assertChecking()
            assertEquals(optionsBounds, options.getUnclippedBoundsInRoot())
            assertEquals(inputBounds, input.getUnclippedBoundsInRoot())
            // Repeat a callback retained from before the original Send became disabled.
            compose.runOnIdle { originalTap() }
            assertEquals(1, sentRequests().size)

            // A missing readback and a rejection of the replay cannot settle the original.
            fixture.rejectSend = true
            releaseFirst.countDown()
            awaitRequest(secondRead)
            assertChecking()
            fixture.rejectSend = false
            fixture.disconnectSend = false
            fixture.inputDisposition = "queued"
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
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
                it.path?.takeIf { path -> path.endsWith("/status") && "/inputs/" in path }
            }
        assertEquals(
            List(2) { "/api/chat-threads/$CHAT_PERSONAL/inputs/$event/status" },
            statusPaths,
        )
        assertEquals(CHAT_PERSONAL, accepted.getValue("threadId").jsonPrimitive.content)
        assertTrue(
            accepted
                .parts()
                .first()
                .getValue("text")
                .jsonPrimitive
                .content
                .contains(FIRST_SUGGESTION),
        )
        assertEquals(SUGGESTION_NOTE, accepted.note())
        assertTrue(feed.consumes.isEmpty())
    }

    @Test
    fun anExactRejectionDuringConfirmationRestoresTheOriginalDraft() {
        feed.composer.disconnectSend = true
        feed.composer.inputDisposition = "rejected"
        openFeed()
        openDirection("Personal chat")
        input.performTextInput(SUGGESTION_NOTE)
        send.performClick()
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            compose
                .onNodeWithText(label(R.string.composer_first_send_rejected))
                .fetchSemanticsNodeOrNull() != null
        }
        assertFailureKeepsNote()
        assertEquals(1, sentRequests().size)
    }

    @Test
    fun confirmedInputStaysHandledWhenTheFeedStillOffersTheCard() {
        val fixture = feed.composer
        fixture.disconnectSend = true
        val refreshedNext = "Plan the updated research"
        fixture.beforeInputStatusReturn = {
            // Status can confirm the input even when the replay cannot repair the feed receipt.
            fixture.rejectSend = true
            feed.nextSuggestionTitle = refreshedNext
        }
        openFeed()
        openDirection("Personal chat")
        input.performTextInput(SUGGESTION_NOTE)
        send.performClick()
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            compose.onNodeWithText(refreshedNext).fetchSemanticsNodeOrNull() != null
        }
        awaitText(refreshedNext)
        compose.onNodeWithContentDescription(label(R.string.for_you_previous)).assertIsNotEnabled()
        input.assertDoesNotExist()
        assertNoSnackbar()
        assertEquals(1, fixture.inputs.size)
        assertEquals(2, sentRequests().size)
    }

    @Test
    fun uploadedDirectionFileOpensWithoutItsLocalCopyAndReturnsToTheDraft() {
        openFeed()
        openDirection("Personal chat")
        input.performTextInput(SUGGESTION_NOTE)
        addUploadedAttachment()
        val selection = TextRange(4, 12)
        input.performTextInputSelection(selection)
        val chat = feed.composer.chats
        val previous = chat.commandResponse
        val remote = chat.server.url("/direction-notes")
        chat.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/web/file-url" -> {
                    assertEquals(CHAT_EVENT, request.requestUrl?.queryParameter("file_id"))
                    assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
                    jsonResponse(
                        """{"url":"$remote","downloadUrl":"$remote","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                    )
                }
                "/direction-notes" -> jsonResponse("Interview notes")
                else -> previous(request)
            }
        }
        val target = ComposerTarget(suggestionId = FIRST_SUGGESTION)
        compose.runOnIdle {
            val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
            val composer = checkNotNull(session.uiState.value.ready?.composer)
            val attachment = composer.uiState.value.attachments(target).single()
            val local = composer.attachmentFile(attachment.key)
            assertTrue(local.delete())
            assertFalse(local.exists())
        }

        compose.onNodeWithContentDescription("notes.txt").performClick()
        awaitText("Interview notes")
        compose.onNodeWithContentDescription(label(UiR.string.back)).performClick()
        awaitDestination("Personal chat")
        input
            .assertTextContains(SUGGESTION_NOTE)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, selection))
        compose.onNodeWithContentDescription("notes.txt").assertIsDisplayed()
        assertTrue(sentRequests().isEmpty())
    }

    @Test
    fun stagedDirectionFileOpensInRouteAndReturnsWithoutStealingEditorFocus() {
        openFeed()
        openDirection("Personal chat")
        input.assertIsFocused()
        input.performTextInput(SUGGESTION_NOTE)
        addUploadedAttachment()
        val caret = TextRange(12, 12)
        input.performTextInputSelection(caret)

        compose.onNodeWithContentDescription("notes.txt").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_preview_title"), 10_000)
        awaitText("Interview notes")
        assertTrue(
            "Expected For You draft preview in detail route rather than Dialog",
            compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty(),
        )
        compose.runOnIdle {
            val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
            val composer = checkNotNull(session.uiState.value.ready?.composer)
            val visit = checkNotNull(composer.draftPreviewVisit)
            assertFalse(visit.inModal)
            assertFalse(visit.restoreKeyboard)
        }

        compose.onNodeWithContentDescription(label(UiR.string.back)).performClick()
        awaitDestination("Personal chat")
        compose.waitForIdle()
        compose.runOnIdle {
            val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
            val composer = checkNotNull(session.uiState.value.ready?.composer)
            assertNull(composer.draftPreviewVisit)
            assertNull(composer.draftPreviewReturn)
        }
        input
            .assertIsNotFocused()
            .assertTextContains(SUGGESTION_NOTE)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, caret))
        compose.onNodeWithContentDescription("notes.txt").assertIsDisplayed()
        assertTrue(sentRequests().isEmpty())
    }

    private fun openDirection(destination: String) {
        compose.onNodeWithText(label(R.string.for_you_write)).performScrollTo().performClick()
        awaitDestination(destination)
    }

    private fun assertFailureKeepsNote() {
        val message = label(R.string.composer_first_send_rejected)
        awaitText(message)
        compose.onAllNodes(hasText(message)).assertCountEquals(1)
        compose.onNodeWithText(label(R.string.retry)).assertDoesNotExist()
        val notice = compose.onNodeWithText(message).getUnclippedBoundsInRoot()
        val editor = compose.onNodeWithTag("chat_input_card").getUnclippedBoundsInRoot()
        assertTrue(notice.bottom <= editor.top)
        input.assertIsEnabled().assertTextContains(SUGGESTION_NOTE)
        send.assertIsEnabled()
        compose.onNodeWithTag("chat-options-button").assertIsEnabled()
    }

    private fun assertChecking() {
        assertNoSnackbar()
        compose.onNodeWithText(label(R.string.retry)).assertDoesNotExist()
        awaitDestination("Personal chat")
        input.assertIsNotEnabled().assertTextContains(SUGGESTION_NOTE)
        send.assertIsNotEnabled()
        compose.onNodeWithTag("chat-options-button").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithContentDescription("notes.txt").assertIsDisplayed()
        compose
            .onNodeWithContentDescription(label(R.string.chat_attachment_remove, "notes.txt"))
            .assertIsNotEnabled()
    }

    private fun awaitRequest(requested: CountDownLatch) {
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            requested.count == 0L
        }
    }

    private fun sentRequests() =
        feed.composer.requests
            .filter { it.path == "/api/chat/events" }
            .map { it.body.clone().readUtf8() }

    private fun JsonObject.parts() =
        getValue("userMessage").jsonObject.getValue("parts").jsonArray.map { it.jsonObject }

    private fun JsonObject.note() =
        parts()
            .single { it.getValue("type").jsonPrimitive.content == "feedback" }
            .getValue("note")
            .jsonArray
            .single()
            .jsonObject
            .getValue("text")
            .jsonPrimitive
            .content

    private fun addUploadedAttachment() {
        val chat = feed.composer.chats
        val response = chat.commandResponse
        val upload = chat.server.url("/put/notes")
        val artifact = "/artifacts/66666666666646668666666666666666.txt"
        val content = "Interview notes".toByteArray()
        val metadata =
            """"id":"$CHAT_EVENT","filename":"notes.txt","contentType":"text/plain","size":${content.size},"url":"$artifact""""
        chat.commandResponse = { request ->
            when (request.path) {
                "/api/uploads/prepare" ->
                    jsonResponse("""{$metadata,"uploadUrl":"$upload","uploadHeaders":{}}""")
                "/put/notes" -> jsonResponse("")
                "/api/uploads/complete" -> jsonResponse("{$metadata}")
                else -> response(request)
            }
        }
        val selection = Uri.parse("content://test-document/notes.txt")
        shadowOf(application.contentResolver).registerInputStream(selection, content.inputStream())
        val target = ComposerTarget(suggestionId = FIRST_SUGGESTION)
        compose.runOnIdle {
            val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
            checkNotNull(session.uiState.value.ready?.composer)
                .addAttachments(DraftInput(target.key), listOf(selection))
        }
        val attachment = compose.onNodeWithContentDescription("notes.txt")
        val size = Formatter.formatShortFileSize(compose.activity, content.size.toLong())
        val ready =
            label(
                R.string.chat_attachment_type_size,
                label(R.string.chat_attachment_type_text),
                size,
            )
        compose.waitUntil(10_000) {
            attachment.fetchSemanticsNodeOrNull()?.config?.getOrElse(
                SemanticsProperties.StateDescription,
            ) {
                ""
            } == ready
        }
        attachment.assertIsDisplayed()
    }
}

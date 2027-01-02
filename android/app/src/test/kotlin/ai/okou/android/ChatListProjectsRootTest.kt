package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.settings.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.*
import org.robolectric.annotation.*

internal class ChatListProjectsRootTest : ChatListRootTestFixture() {
    @Test
    fun aPopulatedProjectStartsItsOwnChatFromTheRowMenu() {
        startList()
        startProjectChat()
    }

    @Test
    @Config(qualifiers = "en-rUS-w450dp-h850dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun ambiguousProjectRenameReportsFailureForANewerDraftAndAppliesTheLateEventSilently() {
        val fixture = chatApp.fixture
        val pending = LatchGate()
        val writes = CopyOnWriteArrayList<String>()
        val reads = AtomicInteger()
        fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT", "PATCH") { request ->
            val body = request.jsonBody()
            check(body.str("name") == "Field notes")
            writes += body.str("eventId")
            pending.release.await()
            httpStatusResponse(503)
        }
        val projectEvents = fixture.projectEventTail()
        val readProjectEvents = fixture.projectEvents
        fixture.projectEvents = { request ->
            reads.incrementAndGet()
            readProjectEvents(request)
        }
        startList()
        val editor = desc("Project name")
        val save = text("Save")
        var beforeSaveReads = 0
        pending.holdWhile {
            text("Research").longPress()
            text("Rename").performClick()
            editor.performTextReplacement("a".repeat(121))
            val nameTooLong = str(ChatListR.string.chat_project_name_too_long, 120)
            val lengthError = unmergedText(nameTooLong)
            lengthError.assertDoesNotExist()
            val fieldBounds = editor.bounds()
            val saveBounds = save.bounds()
            save.performClick()
            lengthError.assertIsDisplayed()
            editor.assert(errorState(nameTooLong))
            assertEquals(fieldBounds, editor.bounds())
            assertEquals(saveBounds, save.bounds())
            assertTrue(writes.isEmpty())
            editor.performTextReplacement("  Field notes  ")
            lengthError.assertDoesNotExist()
            assertEquals(saveBounds, save.bounds())
            val beforeSave = System.currentTimeMillis()
            beforeSaveReads = reads.get()
            save.performClick()
            waitFor { writes.size == 1 }
            val operationId = UUID.fromString(writes.first())
            val issuedAt = operationId.mostSignificantBits ushr 16
            assertEquals(7, operationId.version())
            assertEquals(2, operationId.variant())
            assertTrue(issuedAt in beforeSave..System.currentTimeMillis())
            editor.assertTextContains("  Field notes  ")
            assertEquals(saveBounds, text(UiR.string.settings_saving).assertIsNotEnabled().bounds())
            text("Cancel").assertIsNotEnabled()
            assertEquals("Research", currentList()?.projects?.single()?.name)
            editor.replaceAndSelect("New project draft", TextRange(2, 6))
        }
        waitText(SAVE_FAILED)
        editor
            .assertTextContains("New project draft")
            .assertIsFocused()
            .assert(errorState(SAVE_FAILED))
        assertEquals(TextRange(2, 6), editor.selectionRange())
        save.assertIsEnabled()
        assertEquals(beforeSaveReads, reads.get())
        assertEquals("Research", currentList()?.projects?.single()?.name)
        projectEvents +=
            1L to projectEventJson(writes.single(), 1, CHAT_PROJECT, "renamed", "Field notes")
        refreshWorkspaceChats()
        waitList { it.projects.singleOrNull()?.name == "Field notes" }
        editor.assertTextContains("New project draft")
        save.assertIsEnabled()
        assertMissing(text(SAVE_FAILED), text("Project name saved"))
        editor.replaceTextAndExpect("  Field notes  ") { save.assertIsNotEnabled() }
        assertEquals(1, writes.size)
        text("Cancel").clickAndExpect { editor.assertDoesNotExist() }
        assertDisplayed("Field notes")
    }

    @Test
    fun missingProjectsOfferRetryOnReturnWhenTheFirstReadFailsInAConversation() = withGate { read ->
        val app = chatApp
        val projects = app.fixture.projects
        app.fixture.projects = {
            read.hold()
            httpStatusResponse(400)
        }
        app.responseGate.signalAndAwait { waitStarted(read) }
        awaitMatch(hasChatRow()).clickAndExpect { tag("chat_list").assertDoesNotExist() }
        read.release.signalAndAwait { waitList { it.projectsPhase == ChatReadPhase.Failed } }
        val failure = str(ChatListR.string.chat_metadata_unavailable)
        text(failure).assertDoesNotExist()

        clickBackAndExpect { awaitMatch(listFeedback(failure)).assertIsDisplayed() }
        app.fixture.projects = projects
        node(listFeedback("Retry")).performClick()
        waitList { it.projectsPhase == ChatReadPhase.Ready }
        text("Research").assertIsDisplayed()
        text(failure).assertDoesNotExist()
    }

    @Test
    fun unknownProjectDeletionDoesNotReplayFeedbackAfterLeavingTheList() {
        val delete = chatApp.fixture.holdProjectDeleteGate(503, retryAfter = "0")
        startList()
        delete.holdWhile {
            confirmProjectDelete()
            waitStarted(delete)
            assertMissing("Delete project?")
            chatRow().clickAndExpect { tag("chat_list").assertDoesNotExist() }

            delete.release.signalAndAwait { waitList { !it.projectList.isDeleting(CHAT_PROJECT) } }
            text(PROJECT_DELETE_FAILED).assertDoesNotExist()
            clickBackAndExpect { assertDisplayed("Research") }
            text(PROJECT_DELETE_FAILED).assertDoesNotExist()
        }
    }

    private fun startProjectChat() {
        scrollListTo(hasText("Research"))
        text("Research").performSemanticsAction(SemanticsActions.OnLongClick)
        text("New chat").performClick()
        node(hasText("Research") and !hasTestTag("composer_destination")).assertExists()
        assertDisplayed(desc("Send to Research"), tag("message_input"))
    }
}

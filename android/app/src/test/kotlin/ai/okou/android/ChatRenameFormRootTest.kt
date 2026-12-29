package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.settings.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.*
import org.robolectric.annotation.*

internal class ChatRenameFormRootTest : ChatListRootTestFixture() {
    private fun startRename(): SemanticsNodeInteraction {
        startList()
        chooseRowManagement("Rename")
        return renameEditor()
    }

    private fun renameEditor() = desc("Chat title")

    private fun interceptPersonalRename(handler: (RecordedRequest) -> MockResponse?) =
        chatApp.fixture.interceptThread("rename", handler = handler)

    private fun installPersonalRename(
        events: MutableList<Pair<Long, String>> = chatApp.fixture.rowEventTail(),
        seqFor: (Int) -> Long = { 24L + events.size },
        beforeAttempt: (attempt: Int, title: String, eventId: String) -> MockResponse? =
            { _, _, _ ->
                null
            },
    ): AtomicInteger {
        val writes = AtomicInteger()
        interceptPersonalRename { request ->
            val attempt = writes.incrementAndGet()
            val body = request.jsonBody()
            val title = body.str("title")
            val eventId = body.str("eventId")
            beforeAttempt(attempt, title, eventId)
                ?: run {
                    events += renamedChatEvent(seqFor(attempt), title, eventId)
                    httpStatusResponse(204)
                }
        }
        return writes
    }

    private fun MutableList<Pair<Long, String>>.publishTitle(
        sequence: Long,
        title: String,
        eventId: String? = null,
    ) {
        this +=
            if (eventId != null) renamedChatEvent(sequence, title, id = eventId)
            else renamedChatEvent(sequence, title)
        refreshWorkspaceChats()
        awaitConfirmedTitle(title)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationManagementGroupsQuickActionsAboveEdits() {
        startChatFromRow()
        waitText("Hello history")
        openChatAction("Manage chat")
        val mute = text("Mute chat").displayedBounds()
        val archive = text("Archive chat").displayedBounds()
        assertEquals(mute.top, archive.top)
        assertTrue(mute.right <= archive.left)
        assertTrue(archive.bottom <= text("Rename").bounds().top)
    }

    @Test
    @KeyboardInput
    fun cancellingProjectRenameRestoresTheKeyboardOriginAfterRecreation() {
        startList()
        val project = text("Research")
        val editor = desc("Project name")
        project.focusAndPress(Key.Menu)
        clickThrough("Rename", "Cancel")
        project.assertIsFocused()
        project.press(Key.Menu)
        text("Rename").clickAndExpect { editor.assertIsFocused() }
        recreate()
        editor.assertIsFocused()
        text("Cancel").clickAndExpect { editor.assertDoesNotExist() }
        project.assertIsFocused()
    }

    @Test
    fun lateCanonicalChatTitleKeepsNewEditsOpen() {
        val events = chatApp.fixture.rowEventTail()
        interceptPersonalRename { httpStatusResponse(400) }
        val editor = startRename()
        editor.performTextReplacement("First title")
        text("Save").clickAndExpect { waitText(SAVE_FAILED) }
        editor.replaceAndSelect("New draft", TextRange(0, 3))
        events.publishTitle(24, "First title", HISTORY_LAST_EVENT)
        editor.assertTextContains("New draft").assertIsFocused()
        assertEquals(TextRange(0, 3), editor.selectionRange())
        text("Save").assertIsEnabled()
    }

    @Test
    fun renamingFromTheConversationShowsTheConfirmedTitleWithoutASnackbar() {
        installPersonalRename()
        startChatFromRow()
        chooseConversationManagement("Rename")
        val editor = renameEditor()
        editor.performTextReplacement("Renamed conversation")
        text("Save").performClick()

        waitExists(hasText("Renamed conversation") and !hasSetTextAction())
        assertMissing(editor, text("Chat title saved"))
        assertDisplayed("Renamed conversation")
    }

    @Test
    @Config(qualifiers = "en-rUS-w760dp-h892dp")
    fun ambiguousChatRenameReportsFailureForANewerDraftAndRestoresSave() {
        val fixture = chatApp.fixture
        val events = fixture.rowEventTail()
        val firstEvent = AtomicReference<String>()
        val gate = LatchGate()
        val reads = AtomicInteger()
        val readEvents = fixture.events
        fixture.events = { request ->
            reads.incrementAndGet()
            readEvents(request)
        }
        val requests =
            installPersonalRename(events, seqFor = { 26L }) { attempt, name, id ->
                if (attempt == 1) {
                    check(name == "Design notes")
                    firstEvent.set(id)
                    gate.release.await()
                    httpStatusResponse(503)
                } else {
                    check(name == "New draft")
                    check(id != firstEvent.get())
                    null
                }
            }
        val editor = startRename()
        editor.assertWidthIsEqualTo(608.dp)
        val bounds = editor.bounds()
        assertTrue(bounds.bottom - bounds.top >= 56.dp)
        val selection = TextRange(3, 9)
        editor.replaceAndSelect("   Design notes  ", selection)
        val save = text("Save")
        val saveBounds = save.bounds()
        val beforeSave = reads.get()
        gate.holdWhile {
            save.performClick()
            waitFor { firstEvent.get() != null }
            text("Saving…").assertIsNotEnabled()
            editor.replaceAndSelect("New draft", selection)
        }
        waitText(SAVE_FAILED)
        editor.assertTextContains("New draft").assert(errorState(SAVE_FAILED))
        assertEquals(selection, editor.selectionRange())
        assertEquals(saveBounds, save.assertIsEnabled().bounds())
        assertEquals(beforeSave, reads.get())
        assertEquals("Personal chat", thread()?.title)
        recreate()
        waitText(SAVE_FAILED)
        editor.assertTextContains("New draft").assertIsFocused()
        events += renamedChatEvent(24, "Design notes", id = checkNotNull(firstEvent.get()))
        events.publishTitle(25, "Remote title", HISTORY_LAST_EVENT)
        editor.assertTextContains("New draft")
        assertMissing(text(SAVE_FAILED), text("Chat title saved"))
        save.assertIsEnabled().clickAndExpect { waitExists(hasChatRow() and hasText("New draft")) }
        assertMissing(editor, text("Chat title saved"))
        assertDisplayed("New draft")
        assertEquals(2, requests.get())
    }
}

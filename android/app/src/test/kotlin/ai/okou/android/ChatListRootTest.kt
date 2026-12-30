package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.settings.*
import android.os.Looper
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

private fun idleForSeconds(seconds: Long) =
    shadowOf(Looper.getMainLooper()).idleFor(seconds, TimeUnit.SECONDS)

internal class ChatListRootTest : ChatListRootTestFixture() {
    @Test
    @KeyboardInput
    fun inPlaceRowMenuActionReturnsFocusToItsKeyboardTrigger() {
        startList()
        scrollListTo(hasChatRow())
        val row = chatRow()
        row.focusAndPress(Key.Menu)
        text("Pin chat").clickAndExpect { row.assertIsFocused() }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun unavailableProjectsDoNotRevokeTheWorkspaceOrHideAuthorizedOutsideChats() {
        val app = chatApp
        app.fixture.projects = { errorResponse("NOT_FOUND", "Project not found", 404) }
        app.responseGate.countDown()
        waitAnyText("Project information is temporarily unavailable.")
        awaitListAndNames()
        node(listFeedback("Project information is temporarily unavailable.")).assertIsDisplayed()
        scrollListTo(hasText("Personal chat"))
        text("Personal chat").assertExists()
        compose.openChatListSettings()
        text("Credit balance").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun expiredSignedStorageKeepsTheWorkspaceOpenAndRetriesWithAFreshDescriptor() {
        val app = chatApp
        val descriptors = AtomicInteger()
        val archives = AtomicInteger()
        val archiveGate = LatchGate()
        app.fixture.snapshot = {
            val url = app.fixture.server.url("/archive?attempt=${descriptors.incrementAndGet()}")
            """{"url":"$url","expiresInSeconds":60,"latestEventId":null,"latestSeqId":null}"""
                .toJsonResponse()
        }
        app.fixture.archive = {
            if (archives.incrementAndGet() == 1) httpStatusResponse(403)
            else {
                archiveGate.release.await()
                """{"chatThreads":[]}""".toJsonResponse()
            }
        }
        archiveGate.holdWhile {
            openWorkspaceSearch()
            app.responseGate.countDown()
            waitList { it.listReadFailure == ChatListReadFailure.Retrying }
            advanceAndExpect(280) { text(ChatListR.string.chat_loading).assertIsDisplayed() }
            text(UiR.string.chat_list_first_load_failed).assertDoesNotExist()
            tag("chat_search").assertExists()
            idleForSeconds(3)
            waitFor { archives.get() >= 2 }
        }
        waitAnyText("Project chat")
        assertTrue(descriptors.get() >= 2)
        clickBack()
        compose.openChatListSettings()
        text("Credit balance").assertIsDisplayed()
    }
}

package ai.okou.android

import ai.okou.android.api.generated.ChatArchive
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
import kotlinx.serialization.json.Json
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
    fun pinAndMoveInALargeInboxReturnFocusToTheReorderedRow() {
        val fixture = chatApp.fixture
        val existing =
            testConfirmedChat(CHAT_IN_PROJECT, "Pinned", pinnedAt = CHAT_DATE, pinOrder = "a0")
        val others = List(1_000) { testConfirmedChat(ChatReplayFixture.uuid(it), "Chat $it") }
        val archive = ChatArchive(listOf(existing, testConfirmedChat()) + others)
        fixture.snapshot = {
            val url = fixture.server.url("/archive")
            """{"url":"$url","expiresInSeconds":60,"latestEventId":"$CHAT_EVENT","latestSeqId":17}"""
                .toJsonResponse()
        }
        fixture.archive = { Json.encodeToString(archive).toJsonResponse() }
        val events = fixture.rowEventTail()
        fixture.interceptThread("pin") { request ->
            val rank = request.queryParam("pinOrder")
            events +=
                18L to request.rowEvent(18, CHAT_PERSONAL, "pinned", ",\"pinOrder\":\"$rank\"")
            httpStatusResponse(204)
        }
        fixture.interceptThread("pin-order") { request ->
            val body = request.jsonCommandBody()
            events += 19L to pinEvent(body.str("eventId"), 19, pinOrder = body.str("pinOrder"))
            httpStatusResponse(204)
        }
        startList()
        scrollListTo(hasChatRow())
        val row = chatRow()
        val other = chatRow(existing.id)
        row.focusAndPress(Key.Menu)
        text("Pin chat").clickAndExpect {
            waitList {
                it.confirmedThreads.firstOrNull()?.id == CHAT_PERSONAL &&
                    it.pendingRowActions.isEmpty()
            }
        }
        assertTrue(row.assertIsFocused().displayedBounds().top < other.displayedBounds().top)
        row.press(Key.Menu)
        text("Move down").clickAndExpect {
            waitList {
                it.confirmedThreads.firstOrNull()?.id == existing.id &&
                    it.pendingRowActions.isEmpty()
            }
        }
        assertTrue(row.assertIsFocused().displayedBounds().top > other.displayedBounds().top)
    }

    @Test
    fun cachedInboxStaysReadableWithoutRetryNoticesWhenAllThreeRefreshesFail() {
        val fixture = startList().fixture
        waitList {
            it.listPhase == ChatReadPhase.Ready &&
                it.indicatorsPhase == ChatReadPhase.Ready &&
                it.projectsPhase == ChatReadPhase.Ready
        }
        fixture.events = { httpStatusResponse(400) }
        fixture.indicators = { httpStatusResponse(400) }
        fixture.projectEvents = { httpStatusResponse(400) }
        refreshWorkspaceChats()
        waitList {
            it.listPhase == ChatReadPhase.Failed &&
                it.indicatorsPhase == ChatReadPhase.Failed &&
                it.projectsPhase == ChatReadPhase.Failed
        }
        text("Personal chat").assertIsDisplayed()
        text("Research").assert(stateDesc("Unread 1"))
        node(listFeedback("Retry")).assertDoesNotExist()
    }

    @Test
    fun retryingMissingProjectsPreservesChatAndUnreadServerWaits() {
        val fixture = startList().fixture
        val projectEvents = fixture.projectEvents
        val listReads = AtomicInteger()
        val indicatorReads = AtomicInteger()
        fixture.events = {
            listReads.incrementAndGet()
            httpStatusResponse(429, retryAfter = "60")
        }
        fixture.indicators = {
            indicatorReads.incrementAndGet()
            httpStatusResponse(429, retryAfter = "60")
        }
        fixture.projectEvents = { httpStatusResponse(404) }
        refreshWorkspaceChats()
        waitList {
            it.listReadFailure == ChatListReadFailure.Retrying &&
                it.projectsPhase == ChatReadPhase.Failed &&
                indicatorReads.get() > 0
        }
        val failure = listFeedback(str(ChatListR.string.chat_metadata_unavailable))
        awaitMatch(failure).assertIsDisplayed()

        fixture.projectEvents = projectEvents
        node(listFeedback("Retry")).performClick()
        waitList { it.projectsPhase == ChatReadPhase.Ready }
        text("Research").assertIsDisplayed()
        node(failure).assertDoesNotExist()
        assertEquals(1, listReads.get())
        assertEquals(1, indicatorReads.get())
    }

    @Test
    fun inlineRetryLoadsChatsThenMissingProjectsWithoutInterruptingUnreadBackoff() {
        val app = chatApp
        val fixture = app.fixture
        val listReads = AtomicInteger()
        val projectReads = AtomicInteger()
        val unreadReads = AtomicInteger()
        val projects = fixture.projects
        // Startup can queue a catch-up. Keep both reads unavailable until the user retries.
        fixture.events = {
            listReads.incrementAndGet()
            httpStatusResponse(400)
        }
        fixture.projects = {
            projectReads.incrementAndGet()
            httpStatusResponse(400)
        }
        fixture.indicators = {
            unreadReads.incrementAndGet()
            httpStatusResponse(429, retryAfter = "60")
        }
        app.responseGate.countDown()
        waitList {
            it.listPhase == ChatReadPhase.Failed &&
                it.projectsPhase == ChatReadPhase.Failed &&
                unreadReads.get() > 0
        }

        val retry = awaitLabel(str(UiR.string.recovery_retry))
        val chatsBefore = listReads.get()
        val projectsBefore = projectReads.get()
        val unreadBefore = unreadReads.get()
        fixture.events = {
            listReads.incrementAndGet()
            """{"events":[],"hasMore":false}""".toJsonResponse()
        }
        retry.performClick()
        waitList { it.listPhase == ChatReadPhase.Ready }
        assertEquals(chatsBefore + 1, listReads.get())
        assertEquals(projectsBefore, projectReads.get())
        assertEquals(unreadBefore, unreadReads.get())

        fixture.projects = {
            projectReads.incrementAndGet()
            projects()
        }
        retry.performClick()
        waitList { it.projectsPhase == ChatReadPhase.Ready }
        text("Research").assertIsDisplayed()
        retry.assertDoesNotExist()
        assertEquals(chatsBefore + 1, listReads.get())
        assertEquals(projectsBefore + 1, projectReads.get())
        assertEquals(unreadBefore, unreadReads.get())
    }

    @Test
    fun missingProjectsCanStillBeRetriedAfterUnreadShowsItsOwnLoadError() {
        val fixture = chatApp.fixture
        val projects = fixture.projects
        fixture.projects = { httpStatusResponse(400) }
        fixture.indicators = { httpStatusResponse(400) }
        startList()
        val failure = listFeedback(str(ChatListR.string.chat_metadata_unavailable))
        awaitMatch(failure).assertIsDisplayed()

        openFilter("Unread")
        awaitLabel(str(ChatListR.string.chat_first_load_failed)).assertIsDisplayed()
        node(failure).assertDoesNotExist()

        openFilter("Chats")
        awaitMatch(failure).assertIsDisplayed()
        fixture.projects = projects
        node(listFeedback("Retry")).performClick()
        waitList { it.projectsPhase == ChatReadPhase.Ready }
        text("Research").assertIsDisplayed()
        node(failure).assertDoesNotExist()
    }

    @Test
    fun unreadFilterRetriesOnlyMissingIndicators() {
        val app = chatApp
        val fixture = app.fixture
        val listReads = AtomicInteger()
        val projectReads = AtomicInteger()
        val events = fixture.events
        val projectEvents = fixture.projectEvents
        fixture.events = {
            listReads.incrementAndGet()
            events(it)
        }
        fixture.projectEvents = {
            projectReads.incrementAndGet()
            projectEvents(it)
        }
        fixture.indicators = { httpStatusResponse(400) }
        startList()
        openFilter("Unread")
        waitList {
            it.filter == ChatListFilter.Unread && it.indicatorsPhase == ChatReadPhase.Failed
        }
        val chatsBefore = listReads.get()
        val projectsBefore = projectReads.get()
        fixture.indicators = { """{"threads":{},"unreadAt":{}}""".toJsonResponse() }
        awaitLabel(str(UiR.string.recovery_retry)).performClick()
        waitList { it.indicatorsPhase == ChatReadPhase.Ready }
        text("No unread chats").assertIsDisplayed()
        assertEquals(chatsBefore, listReads.get())
        assertEquals(projectsBefore, projectReads.get())
    }

    @Test
    fun markAllReadConfirmationCanBeRetriedBeforeTheFirstChatListLoads() {
        val app = chatApp
        val writes = AtomicInteger()
        val listReads = AtomicInteger()
        app.fixture.events = {
            listReads.incrementAndGet()
            httpStatusResponse(400)
        }
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/chat-thread-unreads/mark-read") {
                writes.incrementAndGet()
                app.fixture.indicators = { httpStatusResponse(400) }
                httpStatusResponse(204)
            } else null
        }
        app.responseGate.countDown()
        waitList { it.listPhase == ChatReadPhase.Failed && it.canMarkAllRead() }
        openFilter("Mark all as read")

        val failure = listFeedback(str(ChatListR.string.chat_refresh_failed))
        awaitMatch(failure).assertIsDisplayed()
        text(ChatListR.string.chat_first_load_failed).assertIsDisplayed()
        val readsBeforeRetry = listReads.get()
        app.fixture.indicators = { """{"threads":{},"unreadAt":{}}""".toJsonResponse() }
        node(listFeedback("Retry")).performClick()
        waitList {
            it.indicatorsPhase == ChatReadPhase.Ready && it.listPhase == ChatReadPhase.Failed
        }
        node(failure).assertDoesNotExist()
        assertEquals(readsBeforeRetry, listReads.get())
        assertEquals(1, writes.get())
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

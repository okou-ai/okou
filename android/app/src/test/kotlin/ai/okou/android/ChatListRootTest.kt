package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.settings.*
import android.os.Looper
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.FontWeight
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

private fun SemanticsNodeInteraction.textStyle() = textLayoutResult().layoutInput.style

private fun numberedChatEvents(
    range: IntRange,
    titlePrefix: String,
    extraFor: (Int) -> String = { "" },
): String =
    range.joinToString(",") { index ->
        val suffix = index.toString().padStart(12, '0')
        chatEventWire(
            "61000000-0000-4000-8000-$suffix",
            index.toLong(),
            "62000000-0000-4000-8000-$suffix",
            title = "$titlePrefix $index",
            extra = extraFor(index),
        )
    }

internal class ChatListRootTest : ChatListRootTestFixture() {
    @Test
    @KeyboardInput
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationManagementKeepsMuteFocusedWhenSyncRemovesTheReadAction() {
        assertMuteFocusAfterSync(startsStacked = false)
    }

    @Test
    @KeyboardInput
    @Config(fontScale = 1.8f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationManagementRestoresMuteFocusWhenSyncReflowsLargeLabels() {
        assertFontScale(1.8f)
        assertMuteFocusAfterSync(startsStacked = true)
    }

    private fun assertMuteFocusAfterSync(startsStacked: Boolean) {
        val events = chatApp.fixture.rowEventTail()
        startChatFromRow()
        waitText("Hello history")
        desc("Chat actions").focusAndPress(Key.Enter)
        text("Manage chat").focusAndPress(Key.Enter)
        assertDisplayed("Mark as unread")
        val mute = text("Mute chat").requestFocusAndAssert()
        val archive = text("Archive chat")
        if (startsStacked) assertTrue(mute.bounds().bottom <= archive.bounds().top)
        else assertEquals(mute.bounds().top, archive.bounds().top)
        events += 24L to ChatReplayFixture.event(24, "sort_touched", extra = ",\"muted\":true")
        refreshWorkspaceChats()
        assertEquals(awaitLabel("Unmute chat").assertIsFocused().bounds().top, archive.bounds().top)
        assertMissing("Mark as unread")
    }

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
    @KeyboardInput
    // Row geometry needs real font metrics.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun projectKeepsItsTitleBoundsAndKeyboardFocusWhenItsStatusRefreshes() {
        val app = chatApp
        val name = "Research notes and interview summaries for the next product planning review"
        app.fixture.projects = { projectsSnapshotJson(projectJson(name = name)) }
        val running = AtomicBoolean(false)
        app.fixture.indicators = {
            if (running.get())
                """{"threads":{"$CHAT_IN_PROJECT":"active"},"unreadAt":{}}""".toJsonResponse()
            else unreadIndicatorsResponse(null)
        }
        startList()
        val project = text(name).requestFocusAndAssert()
        val title = unmergedText(name)
        val before = title.bounds()
        val header = project.bounds()
        // A 48 dp sidebar row, as on iOS.
        assertEquals(48f, (header.bottom - header.top).value, 1f)
        running.set(true)
        invalidateRealtime(ChatChanges(indicators = true))
        waitExists(hasText(name) and stateDesc("Active 1"))
        project.assertIsFocused()
        assertEquals(before, title.bounds())
        assertEquals(header, project.bounds())
    }

    @Test
    @KeyboardInput
    // Row geometry needs real font metrics.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun projectToggleReflowsFollowingRowsWhileKeepingItsKeyboardFocus() {
        startList()
        val expansion = readySession().projectExpansion
        waitFor { expansion.state.value.expandedIds != null }
        val heading = hasText("Research")
        val project = node(heading).requestFocusAndAssert()
        val followingChat = chatRow()
        val header = project.bounds()
        val collapsedTop = followingChat.bounds().top
        // As on iOS, a hairline 8 dp above and below closes the projects before the inbox chats.
        val divider = ProjectsDividerHeight
        assertEquals(divider.value, (collapsedTop - header.bottom).value, 0.5f)
        withManualClock {
            fun toggle(key: Key, newAction: SemanticsPropertyKey<*>) {
                project.press(key)
                val updated = heading and keyDefined(newAction)
                waitFor {
                    advanceFrame()
                    hasAny(updated)
                }
                advance(64)
                project.assertIsFocused()
                assertEquals(header, project.bounds())
            }
            toggle(Key.Enter, SemanticsActions.Collapse)
            val openingTop = followingChat.bounds().top
            // The disclosure is a spring: past its visible motion it still has to come to rest.
            advance(1_000)
            val expandedTop = followingChat.bounds().top
            val diagnostic = "Opening row is in motion: $collapsedTop, $openingTop, $expandedTop"
            assertTrue(diagnostic, openingTop > collapsedTop && openingTop < expandedTop)
            // A project's chats sit under its name, past the folder's 22 dp status column and
            // its 10 dp gap.
            val child = chatRow(CHAT_IN_PROJECT).bounds()
            assertEquals(header.bottom, child.top)
            assertEquals(divider.value, (expandedTop - child.bottom).value, 0.5f)
            assertEquals(32f, (child.left - header.left).value, 1f)
            assertEquals(48f, (child.bottom - child.top).value, 1f)
            toggle(Key.Spacebar, SemanticsActions.Expand)
            val closingTop = followingChat.bounds().top
            val message = "Closing row is in motion: $collapsedTop, $closingTop, $expandedTop"
            assertTrue(message, closingTop > collapsedTop && closingTop < expandedTop)
            advanceAndExpect(1_000) { assertEquals(collapsedTop, followingChat.bounds().top) }
            chatRow(CHAT_IN_PROJECT).assertDoesNotExist()
            compose.runOnIdle { motion.scaleFactor = 0f }
            toggle(Key.Enter, SemanticsActions.Collapse)
            assertEquals(expandedTop, followingChat.bounds().top)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w280dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun workspaceSearchPillOpensUnifiedHubCategoriesOnNarrowScreen() {
        startList()
        val search = desc("Search")
        fun searchEdge(): List<Color> {
            val pixels = search.pixels()
            return (0..5).map { pixels[pixels.width / 2, it] }
        }
        val idleEdge = searchEdge()
        search.assertDisplayedAndEnabled().assertHasClickAction().performTouchInput { click() }
        assertSearchCategoriesDisplayed()
        val connectorLabel = "Connectors"
        val connectorLayout = unmergedText(connectorLabel).textLayoutResult()
        assertEquals(1, connectorLayout.lineCount)
        assertEquals(connectorLabel.length, connectorLayout.getLineEnd(0, visibleEnd = true))
        assertTrue(connectorLayout.size.width >= connectorLayout.multiParagraph.maxIntrinsicWidth)
        desc("Back").performTouchInput { click() }
        search.assertIsDisplayed().assertIsNotFocused()
        assertEquals(idleEdge, searchEdge())
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun heldHistoryWarmingFailureKeepsFirstDisplayAndSelectedConversationUsable() =
        withGate { warming ->
            val app = chatApp
            app.fixture.historyCatchUp = {
                warming.hold()
                httpStatusResponse(503)
            }
            startList()
            waitStarted(warming)
            desc("Chats").assertExists()
            assertEquals(0, app.fixture.readRequests.get())
            val worker = readySession().entries.warming
            scrollListTo(hasText("Personal chat"))
            openPersonalChat()
            awaitHistoryPhase(HistoryPhase.Ready)
            tag("conversation").performScrollToNode(hasText("Native history", substring = true))
            partialText("Native history").assertExists()
            compose.openChatListSettings()
            text("Appearance").assertExists()
            warming.release.countDown()
            waitIdle { worker.state.value.phase == ChatReadPhase.Failed }
            text("Appearance").assertExists()
            clickBack()
            tag("conversation").performScrollToNode(hasText("Native history", substring = true))
            partialText("Native history").assertExists()
        }

    @Test
    fun compactBackShowsTheOptimisticFilterAndFailureRestoresTheRow() {
        val app = chatApp
        val markRead = LatchGate()
        app.fixture.historyMarkRead = {
            markRead.release.await()
            httpStatusResponse(503)
        }
        startList()
        markRead.holdWhile {
            openFilter("Unread")
            setResearchExpanded(true)
            val row = chatRow(CHAT_IN_PROJECT)
            row.performClick()
            waitText("Native history", substring = true, timeoutMillis = 5_000)
            waitIdle(5_000) { app.fixture.readRequests.get() == 1 }
            tag("chat_list").assertDoesNotExist()
            clickBackAndExpect { assertDisplayedWithout(text("No unread chats"), row) }

            markRead.release.signalAndAwait { waitExists(hasChatRow(CHAT_IN_PROJECT), 5_000) }
            row.assertIsDisplayed().assert(stateDesc("Unread"))
            assertFalse(checkNotNull(currentList()).hasRowActionFailures)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun selectedConversationKeepsNavigationUsableAndOnlyVisibleConfirmedContentMarksRead() {
        val app = chatApp
        val fixture = app.fixture
        val historyGate = LatchGate()
        val refreshGate = LatchGate()
        val receiptGate = LatchGate()
        val pendingRead = AtomicBoolean(true)
        val indicatorReads = AtomicInteger()
        fixture.indicators = {
            indicatorReads.incrementAndGet()
            unreadIndicatorsResponse(CHAT_IN_PROJECT.takeIf { pendingRead.get() })
        }
        val markReadResponse = fixture.historyMarkRead
        fixture.historyMarkRead = {
            receiptGate.release.await()
            pendingRead.set(false)
            markReadResponse()
        }
        val rowsResponse = fixture.historyRows
        val restoreHistory = fixture.gateHistoryReads(historyGate, includeCatchUp = true)
        try {
            releaseLatches(historyGate.release, refreshGate.release, receiptGate.release) {
                startList()
                val unreadCount = stateDesc("Unread 1")
                val project = node(hasText("Research") and inTag("chat_list")).assert(unreadCount)
                setResearchExpanded(true)
                scrollListTo(hasText("Project chat"))
                text("Project chat").clickAndExpect { waitStarted(historyGate) }
                tag("conversation").assertExists()
                val loadingLabel = str(ConversationR.string.history_loading)
                advanceAndExpect(160) { waitDesc(loadingLabel, 5_000) }
                compose.openChatListSettings()
                text("Appearance").assertExists()
                historyGate.release.countDown()
                val ready = readySession()
                val chats = ready.chats
                val model = ready.history
                fun awaitHistorySettledReady() {
                    waitIdle { model.uiState.value.phase != HistoryPhase.Loading }
                    assertEquals(
                        model.uiState.value.toString(),
                        HistoryPhase.Ready,
                        model.uiState.value.phase,
                    )
                }
                awaitHistorySettledReady()
                assertEquals(0, app.fixture.readRequests.get())
                clickBack()
                tag("conversation").performScrollToNode(hasText("Native history", substring = true))
                partialText("Native history").assertExists()
                waitIdle { app.fixture.readRequests.get() >= 1 }
                assertEquals(1, app.fixture.readRequests.get())
                val projectChat = chatRow(CHAT_IN_PROJECT)
                projectChat.assertIsDisplayed().assert(!stateDesc("Unread"))
                setResearchExpanded(false)
                project.assert(!unreadCount)
                projectChat.assertDoesNotExist()
                setResearchExpanded(true)
                projectChat.assertExists()
                receiptGate.release.countDown()
                waitIdle {
                    chats.uiState.value.indicatorsPhase == ChatReadPhase.Ready &&
                        chats.uiState.value.indicators?.threads?.isEmpty() == true
                }
                assertTrue(indicatorReads.get() >= 2)
                // Returning from Settings starts a history read. Finish it before installing the
                // gate for a distinct explicit refresh, which otherwise coalesces with that read.
                awaitHistoryPhase(HistoryPhase.Ready)
                tag("conversation").performScrollToIndex(1)
                val message = text("Hello history")
                val input = messageInput()
                val messageBounds = message.bounds()
                val inputBounds = input.bounds()
                fixture.historyRows = { request ->
                    refreshGate.hold()
                    rowsResponse(request)
                }
                compose.runOnIdle { model.refresh() }
                waitStarted(refreshGate)
                advanceAndExpect(300) { desc(loadingLabel).assertDoesNotExist() }
                assertEquals(messageBounds, message.bounds())
                assertEquals(inputBounds, input.bounds())
                refreshGate.release.signalAndAwait { awaitHistorySettledReady() }
                assertEquals(messageBounds, message.bounds())
                assertEquals(inputBounds, input.bounds())
                assertExists(tag("conversation"), tag("chat_list"))
            }
        } finally {
            restoreHistory()
            fixture.historyMarkRead = markReadResponse
        }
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
        text("Appearance").assertExists()
    }

    @Test
    fun lateProjectHeadersPreserveTheVisibleChatAndItsOffset() = withGate { projects ->
        val app = chatApp
        val projectResponse = app.fixture.projects
        app.fixture.projects = {
            projects.hold()
            projectResponse()
        }
        val rows =
            numberedChatEvents(1..190, "Startup chat") {
                if (it <= 160) ",\"projectId\":\"$CHAT_PROJECT\"" else ""
            }
        // The anchor sits below a pin and its separator both before and after Project metadata.
        val pin = pinnedChatEvent(191, "a0", "62000000-0000-4000-8000-000000000190")
        app.fixture.setInitialEvents("$rows,$pin")
        app.responseGate.countDown()
        waitList { projects.isStarted && it.source == ChatListSource.Network }
        val list = tag("chat_list")
        val projectChat = text("Startup chat 160").assertIsDisplayed()
        val projectInset = projectChat.fetchSemanticsNode().boundsInRoot.left
        assertMissing("Research")
        // The header will replace 160 rows, taking the anchor outside Compose's key window.
        list.performScrollToIndex(165)
        list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 12f)) }
        val anchor = text("Startup chat 185").assertIsDisplayed()
        val anchorBounds = anchor.bounds()
        assertTrue(projectInset > anchor.fetchSemanticsNode().boundsInRoot.left)
        projects.release.signalAndAwait { awaitListAndNames() }
        assertEquals(anchorBounds, anchor.bounds())
        list.performScrollToIndex(0)
        assertDisplayedWithout(text("Research"), projectChat)
        setResearchExpanded(true)
        projectChat.assertIsDisplayed()
        assertEquals(projectInset, projectChat.fetchSemanticsNode().boundsInRoot.left)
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
        text("Appearance").assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1280dp-h800dp")
    fun wideConversationSyncProgressSpansThePaneAndPreservesContentBounds() {
        val app = startPersonalChat()
        waitText("Hello history")
        val history = readySession().history
        awaitHistoryPhase(HistoryPhase.Ready)
        val timeline = tag("conversation")
        val composer = tag("chat_composer")
        val reply = text("Hello history")
        val timelineBounds = timeline.bounds()
        val composerBounds = composer.bounds()
        val replyBounds = reply.bounds()
        val sync = hasText(str(UiR.string.chat_sync_failed))
        val successfulRows = app.fixture.historyRows
        app.fixture.historyRows = { httpStatusResponse(503) }
        try {
            compose.runOnIdle { history.refresh() }
            for (failures in 1..3) {
                waitIdle(5_000) { history.uiState.value.consecutiveReadFailures >= failures }
                if (failures < 3) {
                    node(sync).assertDoesNotExist()
                    idleForSeconds(3)
                }
            }
            node(sync).assertIsDisplayed()
            assertEquals(760.dp, timelineBounds.right - timelineBounds.left)
            assertEquals(timelineBounds, timeline.bounds())
            assertEquals(composerBounds, composer.bounds())
            assertEquals(replyBounds, reply.bounds())
        } finally {
            app.fixture.historyRows = successfulRows
        }
        idleForSeconds(6)
        waitGone(sync, 5_000)
        assertEquals(replyBounds, reply.bounds())
        assertEquals(composerBounds, composer.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun heldTransportKeepsNavigationAndRestoresTheListWithProjectStatus() {
        desc("Chats").assertExists()
        awaitLabel("Loading chats…", 5_000).assertExists()
        desc("Switch workspace", substring = true).performClick()
        text("Workspace B").assertExists()
        node(hasText("Workspace A") and isSelectable()).assertIsSelected().performClick()
        compose.openChatListSettings()
        text("Appearance").assertExists()
        chatApp.responseGate.countDown()
        clickBackAndExpect { awaitListAndNames() }
        val unread = stateDesc("Unread")
        val projectUnreadCount = stateDesc("Unread 1")
        fun assertProjectWeight(expected: FontWeight) =
            assertEquals(expected, unmergedText("Research").textStyle().fontWeight)
        // As on iOS, a project's name stays regular: the folded folder's badge and the row's
        // state carry its unread chats.
        val unreadBadge = unmergedTag("project_unread_badge")
        scrollListTo(hasText("Research"))
        text("Research").assert(projectUnreadCount)
        unreadBadge.assertIsDisplayed()
        assertProjectWeight(FontWeight.Normal)
        assertMissing("Project chat")
        setResearchExpanded(true)
        unreadBadge.assertDoesNotExist()
        assertProjectWeight(FontWeight.Normal)
        scrollListTo(hasText("Project chat"))
        waitAny(hasText("Project chat") and unread)
        text("Project chat").assert(unread)
        setResearchExpanded(false)
        text("Research").assert(projectUnreadCount)
        unreadBadge.assertIsDisplayed()
        assertProjectWeight(FontWeight.Normal)
        assertMissing("Project chat")
        tag("chat_list").performScrollToIndex(0)
        openFilter("Archived")
        scrollListTo(hasText("No archived chats"))
        text("No archived chats").assertExists()
        recreate()
        awaitListAndNames()
        scrollListTo(hasText("No archived chats"))
        text("No archived chats").assertExists()
    }

    @Test
    fun aTerminalRefreshNotifiesOnceAndKeepsAnEmptyFilterVisible() {
        val app = startList()
        openFilter("Archived")
        val empty = text("No archived chats")
        val emptyBounds = empty.bounds()
        val notice = str(UiR.string.chat_sync_failed)
        val normalEvents = app.fixture.events
        app.fixture.events = { httpStatusResponse(503) }
        refreshWorkspaceChats()
        waitList { it.listPhase == ChatReadPhase.Failed }
        desc("Filter").assert(stateDesc("Archived"))
        empty.assertExists()
        text(notice).assertDoesNotExist()
        app.fixture.events = { httpStatusResponse(400) }
        idleForSeconds(3)
        waitText(notice)
        assertEquals(emptyBounds, empty.bounds())
        tag("chat_list_first_read_status").assertDoesNotExist()
        app.fixture.events = normalEvents
        text(UiR.string.recovery_retry).clickAndExpect { waitGone(hasText(notice)) }
        assertEquals(emptyBounds, empty.bounds())
        app.fixture.events = { httpStatusResponse(400) }
        refreshWorkspaceChats()
        waitText(notice)
        text("Show all chats").performClick()
        assertDisplayedWithout(text("Personal chat"), text(notice))
        openFilter("Archived")
        assertDisplayedWithout(empty, text(notice))
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w400dp-h560dp")
    fun returningToInboxRestoresItsScrollPositionAndFocus() {
        val app = chatApp
        app.fixture.setInitialEvents(numberedChatEvents(1..24, "Inbox chat"))
        startList()
        val list = tag("chat_list")
        val chat = "Inbox chat 12"
        list.performScrollToNode(hasText(chat))
        val row = text(chat).assertIsDisplayed()
        val top = row.topPx()
        openFilter("Archived")
        desc("Filter").assert(stateDesc("Archived"))
        assertDisplayed("No archived chats")
        text("Show all chats").focusAndPress(Key.Enter)
        list.assertIsFocused()
        row.assertIsDisplayed()
        assertEquals(top, row.topPx())
    }

    @Test
    fun indicatorRetriesStayQuietAndTerminalFailureKeepsTheConfirmedFilter() {
        val app = startList()
        val attempts = AtomicInteger()
        app.fixture.indicators = {
            attempts.incrementAndGet()
            httpStatusResponse(503)
        }
        invalidateRealtime(ChatChanges(indicators = true))
        awaitThirdIndicatorFailure(attempts)
        val refreshFailure = text(ChatListR.string.chat_refresh_failed)
        assertDisplayedWithout(text("Personal chat"), refreshFailure)
        openFilter("Archived")
        val empty = text("No archived chats").assertIsDisplayed()
        val before = empty.bounds()
        refreshFailure.assertDoesNotExist()
        app.fixture.indicators = { httpStatusResponse(400) }
        idleForSeconds(6)
        val message = str(ChatListR.string.chat_refresh_failed)
        waitText(message)
        assertEquals(before, empty.bounds())
        val feedback = tag("chat_list_feedback").bounds()
        assertTrue(refreshFailure.bounds().top > empty.bounds().bottom)
        assertTrue(feedback.top > empty.bounds().bottom)
        text("Show all chats").clickAndExpect { waitGone(hasText(message)) }
        assertDisplayed("Personal chat")
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h270dp")
    fun aShortPaneScrollsNewChatWithTheRows() {
        chatApp.fixture.setInitialEvents(numberedChatEvents(1..14, "Short pane chat"))
        startList()
        assertDisplayed("New Message")
        scrollListTo(hasText("Short pane chat 1"))
        assertDisplayedWithout("Short pane chat 1", "New Message")
        tag("chat_list").performScrollToIndex(0)
        text("New Message").assertIsDisplayed()
    }

    private fun awaitThirdIndicatorFailure(attempts: AtomicInteger) {
        val mainLooper = shadowOf(Looper.getMainLooper())
        waitFor {
            mainLooper.idleFor(3, TimeUnit.SECONDS)
            attempts.get() >= 3
        }
    }

    @Test
    fun initialUnreadKeepsItsLoadingRowThroughTemporaryFailuresAndRecoversAutomatically() {
        val app = chatApp
        val attempts = AtomicInteger()
        val firstRead = CountDownLatch(1)
        val indicators = app.fixture.indicators
        app.fixture.indicators = {
            val attempt = attempts.incrementAndGet()
            if (attempt == 1) firstRead.await()
            if (attempt <= 3) httpStatusResponse(503) else indicators()
        }
        val filter = desc("Filter")
        releaseLatches(firstRead) {
            app.responseGate.signalAndAwait { waitFor { currentList()?.confirmedAt != null } }
            text("Personal chat").assertIsDisplayed()
            openFilter("Unread")
            val loading = str(ChatListR.string.chat_loading)
            waitExists(hasText(loading))
            val skeleton = text(loading)
            val loadingBounds = skeleton.bounds()
            val toolbarBounds = filter.bounds()
            firstRead.signalAndAwait { awaitThirdIndicatorFailure(attempts) }
            assertEquals(3, attempts.get())
            assertEquals(loadingBounds, skeleton.bounds())
            assertMissing(tag("chat_list_first_read_status"), text("No unread chats"))
            assertEquals(toolbarBounds, filter.bounds())
            idleForSeconds(6)
            awaitListAndNames()
            assertEquals(4, attempts.get())
            skeleton.assertDoesNotExist()
            setResearchExpanded(true)
            text("Project chat").assertIsDisplayed()
        }
    }

    @Test
    fun definitiveInitialUnreadFailureReplacesTheLoadingRowAndOffersRetry() {
        val app = chatApp
        val firstRead = CountDownLatch(1)
        app.fixture.indicators = {
            firstRead.await()
            httpStatusResponse(400)
        }
        val loadFailure = "Your chats could not be loaded. Try updating again."
        val filter = desc("Filter")
        releaseLatches(firstRead) {
            app.responseGate.signalAndAwait { waitFor { currentList()?.confirmedAt != null } }
            text("Personal chat").assertIsDisplayed()
            openFilter("Unread")
            val loading = str(ChatListR.string.chat_loading)
            waitExists(hasText(loading))
            text(loadFailure).assertDoesNotExist()
            val toolbarBounds = filter.bounds()
            val forYou = tag("for_you_entry").bounds()
            firstRead.signalAndAwait { awaitListAndNames() }
            // As the iOS sidebar states a failed first read: one quiet line where the rows would
            // start, with Retry on it and no illustration.
            assertDisplayedWithout(text(loadFailure), tag("content-read-failure-illustration"))
            assertMissing(
                text(loading),
                text("No unread chats"),
                text(ChatListR.string.chat_refresh_failed),
            )
            val status = tag("chat_list_first_read_status")
            assertTrue(status.bounds().top >= forYou.bottom)
            val actual = status.fetchSemanticsNode().config[SemanticsProperties.LiveRegion]
            assertEquals(LiveRegionMode.Polite, actual)
            val actualValue =
                unmergedText(loadFailure).textLayoutResult().layoutInput.style.fontSize
            assertEquals(15.sp, actualValue)
            assertEquals(toolbarBounds, filter.bounds())
            app.fixture.indicators = { emptyIndicatorsResponse() }
            text("Retry").clickAndExpect { waitText("No unread chats") }
            status.assertDoesNotExist()
        }
    }
}

/** The projects' closing hairline with 8 dp above and below it. */
private val ProjectsDividerHeight = 16.5.dp

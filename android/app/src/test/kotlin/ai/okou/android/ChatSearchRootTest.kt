package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.settings.*
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.*
import org.robolectric.annotation.*

private fun ChatListRootTestFixture.openFind(query: String? = null): SemanticsNodeInteraction {
    openChatAction("Find messages")
    return tag("conversation_find_query").apply { if (query != null) performTextInput(query) }
}

private fun searchMessageResult(
    content: String,
    ranges: List<Pair<Int, Int>>,
    role: String = "assistant",
    seqId: Int = 23,
    agentName: String? = "Okou",
    threadId: String = CHAT_PERSONAL,
): String {
    val agent = agentName?.let { """"agentName":"$it",""" }.orEmpty()
    val rangeJson = ranges.joinToString(",") { (s, e) -> """{"start":$s,"end":$e}""" }
    return """{"chatThreadId":"$threadId",$agent"matchedMessage":{"chatThreadId":"$threadId","role":"$role","content":${JsonPrimitive(content)},"createdAt":"$CHAT_DATE","seqId":$seqId,"runId":"$HISTORY_RUN"},"matchedRanges":[$rangeJson]}"""
}

private fun searchMessagesResponse(vararg items: String): MockResponse =
    """{"results":[${items.joinToString(",")}]}""".toJsonResponse()

private fun searchMessageResponse(
    content: String,
    ranges: List<Pair<Int, Int>>,
    seqId: Int = 23,
    agentName: String? = "Okou",
): MockResponse =
    searchMessagesResponse(
        searchMessageResult(content, ranges, seqId = seqId, agentName = agentName),
    )

internal class ChatSearchRootTest : ChatListRootTestFixture() {
    @Test
    fun findWaitsForTheInitialHistoryAndUsesTheEnteredQueryWhenItArrives() = withGate { history ->
        val fixture = chatApp.fixture
        // Batch catch-up can populate the transcript before the conversation opens.
        val catchUpResponse = fixture.historyCatchUp
        fixture.historyCatchUp = { request ->
            history.release.await()
            catchUpResponse(request)
        }
        fixture.interceptThreadHistory { request, next ->
            history.hold()
            next(request)
        }
        startPersonalChat()
        waitStarted(history)
        openFind("Native history")
        val loading =
            hasContentDescription(str(ConversationR.string.history_loading)) and
                inTag("conversation_find")
        advanceAndExpect(ContentReadFeedbackDelayMillis) { waitExists(loading, 5_000) }
        assertMissing("No matching messages")
        history.release.signalAndAwait { waitExists(hasFindMatchCount(1)) }
        assertDisplayed("Native history reply")
    }

    @Test
    fun titleSearchRestoresTheQueryAfterOpeningAnArchivedChatAndRecreating() {
        chatApp.fixture.setInitialEvents(
            listOf(
                chatEventWire(),
                projectChatEvent(),
                chatEventWire(
                    "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    24,
                    CHAT_IN_PROJECT,
                    kind = "archived",
                ),
            ),
        )
        startList()
        // Search starts from the bottom bar's round button and opens in place over the header.
        val entry = tag("workspace_search_entry")
        val entryBounds = entry.bounds()
        val headerBounds = desc("Filter").bounds()
        entry.performClick()
        val barBounds = tag("chat_search_bar").bounds()
        val query = tag("chat_search_query").assert(hasContentDescription("Search"))
        val allResultsTouchTop =
            with(compose.density) {
                tag("search_type_All").fetchSemanticsNode().touchBoundsInRoot.top.toDp()
            }
        assertTrue(barBounds.bottom < entryBounds.top)
        assertTrue(barBounds.top <= headerBounds.bottom && barBounds.bottom >= headerBounds.top)
        assertEquals(barBounds, query.bounds())
        assertEquals(8.dp, allResultsTouchTop - barBounds.bottom)
        text("Recent chats").assertExists()
        query.performTextInput("project")
        query.performTextInputSelection(TextRange(3))
        assertMissing("Personal chat")
        text("Research · Archived").assertExists()
        withManualClock {
            text("Project chat").performClick()
            advance(48)
            desc("Back").assertExists()
            recreate()
        }
        tag("conversation").assertExists()
        pressSystemBack()
        query.assert(hasText("project"))
        assertEquals(TextRange(3), query.selectionRange())
        text("Project chat").assertExists()
        clickBackAndExpect { tag("chat_list").assertExists() }
        entry.assertIsNotFocused()
        assertMissing("Project chat")
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w400dp-h460dp")
    fun keyboardBackRestoresTheMovedRecentChat() {
        val app = chatApp
        val threads = List(8) { UUID.randomUUID().toString() }
        val events = threads.mapIndexed { index, id ->
            chatEventWire(UUID.randomUUID().toString(), 17L + index, id, title = "Visit $index")
        }
        app.fixture.historyThreadIds = threads.toSet()
        app.fixture.setInitialEvents(events)
        startList()
        val ready = readySession()
        runBlocking { threads.forEach { app.searchRecents.record(ready.identity, it) } }
        openWorkspaceSearch()
        waitText("Recent chats", timeoutMillis = 5_000)
        tag("chat_search_results").performScrollToNode(hasText("Visit 0"))
        text("Visit 0").clickAndExpect { tag("conversation").assertIsDisplayed() }
        waitIdle(5_000) { ready.search.recentlyOpened.value.firstOrNull() == threads.first() }
        pressSystemBack()

        waitExists(hasText("Visit 0") and isFocused(), 5_000)
        text("Visit 0").assertDisplayedAndFocused()
        clickBackAndExpect { tag("workspace_search_entry").assertIsFocused() }
    }

    @Test
    fun pastedTitleRetainsItsUnicodeAndMatchesTheWholeQuery() {
        val app = chatApp
        val prefix = "a".repeat(255)
        val title = "$prefix🧪 release"
        val other = "$prefix🔔 release"
        val events = listOf(chatEventWire(title = title), projectChatEvent(title = other))
        app.fixture.setInitialEvents(events)
        app.responseGate.signalAndAwait { waitAnyText(title) }
        openWorkspaceSearch(query = title)
        tag("chat_search_query").assert(hasText(title))
        tag("chat_search_results").performScrollToNode(hasText(title))
        text(other).assertDoesNotExist()
        node(searchResult(title)).clickAndExpect { tag("conversation").assertExists() }
        clickBack()
        tag("chat_search_query").assert(hasText(title))
    }

    @Test
    fun titleSearchKeepsTheResultAndOverlaysARefreshFailureUntilRecovery() {
        val app = startList()
        openWorkspaceSearch(type = "Chats")
        val input = tag("chat_search_query")
        input.performClick()
        input.performTextInput("personal")
        val result = text("Personal chat")
        val resultBounds = result.bounds()
        val events = app.fixture.events
        app.fixture.events = { httpStatusResponse(400) }
        invalidateRealtime(ChatChanges(list = true))
        val notice = hasText(str(R.string.chat_search_saved_chats))
        waitExists(notice, 5_000)
        result.assertIsDisplayed()
        assertTrue(node(notice).bounds().top >= resultBounds.bottom)
        assertEquals(resultBounds, result.bounds())
        text(UiR.string.okou_retry).assertDoesNotExist()
        input.assertIsFocused().assert(hasText("personal"))
        app.fixture.events = events
        invalidateRealtime(ChatChanges(list = true))
        waitGone(notice, 5_000)
        assertEquals(resultBounds, result.bounds())
    }

    @Test
    fun workspaceMessageSearchRestoresItsTypeKeepsUserTextLiteralAndOpensTheExactEvent() {
        val fixture = chatApp.fixture
        val body =
            "See the [documentation](https://example.org/history).\n\n**Native history** reply"
        val userPrompt = "Please find **history** notes."
        val linkMatch = body.indexOf("history")
        val replyMatch = body.lastIndexOf("history")
        val userMatch = userPrompt.indexOf("history")
        fixture.historyReply = body
        fixture.searchMessages = { request ->
            assertEquals("history", request.queryParam("keyword"))
            assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
            searchMessagesResponse(
                searchMessageResult(
                    body,
                    listOf(
                        linkMatch to linkMatch + "history".length,
                        replyMatch to replyMatch + "history".length,
                    ),
                ),
                searchMessageResult(
                    userPrompt,
                    listOf(userMatch to userMatch + "history".length),
                    role = "user",
                    seqId = 22,
                    agentName = null,
                    threadId = CHAT_IN_PROJECT,
                ),
            )
        }
        startList()
        openWorkspaceSearch()
        text("Messages").performClick()
        val field = tag("chat_search_query")
        field.performTextInput("history")
        val match = searchResult("Native history reply")
        waitExists(match, 5_000)
        node(searchResult(userPrompt)).assertIsDisplayed()
        node(match).clickAndExpect { awaitTagNode("message_output", 5_000).assertIsDisplayed() }
        awaitTagNode("conversation_find_hit", 5_000)
            .assertIsNotFocused()
            .assertTextEquals("Native history reply")
        openChatAction("Find messages")
        tag("conversation_find").assertIsDisplayed()
        pressSystemBack()
        assertDisplayedWithout(tag("conversation"), tag("conversation_find_hit"))
        pressSystemBack()
        field.assert(hasText("history"))
        val messagesTab = node(hasText("Messages") and isSelectable())
        messagesTab.assertIsSelected()
        node(match).assertIsDisplayed()
        desc("Clear search").clickAndExpect { field.assertIsFocused() }
        messagesTab.assertIsSelected()
        assertDisplayed("Find a message by any word in it.")
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun keyboardSearchRevealsOnlyTheMatchedFoldedTurnInDetail() {
        val fixture = FoldedWorkspaceSearchFixture(chatApp.fixture)
        startChatFromRow()
        val summary = hasTestTag("conversation_reply_summary")
        val matchedSummary = summary and inTag("message_${fixture.matchedFinalId}")
        val otherSummary = summary and inTag("message_${fixture.otherFinalId}")
        fun disclosure(@StringRes id: Int) =
            SemanticsMatcher("reply disclosure matches") { node ->
                node.config.getOrNull(SemanticsProperties.StateDescription)?.endsWith(str(id)) ==
                    true
            }
        val collapsed = disclosure(UiR.string.okou_collapsed)
        val expanded = disclosure(UiR.string.okou_expanded)
        waitExists(otherSummary, 5_000, useUnmergedTree = true)
        unmergedNode(matchedSummary).assert(collapsed)
        unmergedNode(otherSummary).assert(collapsed)
        openWorkspaceSearch("Messages", fixture.keyword)
        val result = searchResult(fixture.hit, substring = true)
        waitExists(result, 5_000)
        // One row stands for the chat: its first hit, and how many there are.
        node(searchResult(fixture.otherHit)).assertDoesNotExist()
        val row = node(result).assertTextContains("2 matches", substring = true)
        val snippet =
            row.fetchSemanticsNode().config[SemanticsProperties.Text].single {
                it.text == fixture.hit
            }
        val expectedMatches =
            Regex.fromLiteral(fixture.keyword).findAll(fixture.hit).map { it.range }
        assertEquals(expectedMatches.toList(), snippet.spanStyles.map { it.start until it.end })
        row.performClick()
        val focused = hasTestTag("conversation_find_hit") and isFocused()
        awaitMatch(focused, 5_000).assertIsDisplayed().assertTextEquals(fixture.hit)
        text(fixture.leadingParagraph).assertIsDisplayed()
        unmergedNode(matchedSummary).assert(expanded)
        unmergedNode(otherSummary).assert(collapsed)
        assertMissing(text(fixture.otherEarlierReply), tag("chat_search"))
        assertTrue(node(focused).bounds().left > tag("chat_list").bounds().right)
        chatRow().assertIsSelected()
    }

    @Test
    fun workspaceMessageSearchRevealsTheMatchedCellOutsideTheHorizontalViewport() {
        val fixture = chatApp.fixture
        val query = "approval"
        val cellText = "Launch approval"
        // Column floors exceed the page width so the rightmost cell starts outside the viewport.
        val wideToken = "release_verification_".repeat(5)
        val body =
            "| Phase | Build | Tests | Assets | Docs | Region | Owner |\n" +
                "| --- | --- | --- | --- | --- | --- | --- |\n" +
                "| $wideToken | $wideToken | $wideToken | Ready | Sent | EU | $cellText |"
        val start = body.indexOf(query)
        fixture.historyReply = body
        fixture.searchMessages = { request ->
            assertEquals(query, request.queryParam("keyword"))
            searchMessageResponse(body, listOf(start to start + query.length), agentName = null)
        }
        startList()
        openWorkspaceSearch("Messages", query)
        awaitMatch(searchResult(cellText, substring = true), 5_000).performClick()
        val match = hasTestTag("conversation_find_hit") and hasText(cellText)
        val bounds =
            awaitMatch(match, 5_000)
                .assertIsDisplayed()
                .assertIsNotFocused()
                .assertTextEquals(cellText)
                .bounds()
        val conversation = tag("conversation").bounds()
        val horizontal = SemanticsProperties.HorizontalScrollAxisRange
        val grid = node(keyDefined(horizontal) and hasAnyDescendant(match))
        assertTrue(grid.fetchSemanticsNode().config[horizontal].value() > 0f)
        assertTrue(bounds.right - bounds.left in 24.dp..240.dp)
        assertTrue(bounds.left >= conversation.left + 24.dp)
        // The last column ends on the page margin.
        assertTrue("Cell $bounds in $conversation", bounds.right <= conversation.right - 16.dp)
    }

    @Test
    fun workspaceMessageSearchReportsMissingChatListAndShowsTheHitAfterRefresh() {
        val app = chatApp
        val fixture = app.fixture
        val chatEvents = fixture.events
        fixture.events = { httpStatusResponse(400) }
        fixture.searchMessages = { searchMessageResponse("Native history reply", listOf(7 to 14)) }
        app.responseGate.countDown()
        openWorkspaceSearch("Messages", "history")

        waitExists(searchResult(str(UiR.string.chat_list_first_load_failed)), 5_000)
        assertMissing("No results")

        val retry = node(searchResult(str(UiR.string.okou_retry)))
        retry.assertDoesNotExist()
        withGate { read ->
            fixture.events = { request ->
                read.hold()
                chatEvents(request)
            }
            refreshWorkspaceChats()
            waitStarted(read, 5_000)
            retry.assertDoesNotExist()
        }
        awaitMatch(searchResult("Native history reply"), 5_000).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun workspaceMessageSearchCatchesUpAnAlreadyOpenHistoryBeforeRevealingTheHit() {
        val fixture = chatApp.fixture
        fixture.historyReply =
            List(40) { "Cached history paragraph ${it + 1}" }.joinToString("\n\n")
        val hitText = "New search message"
        val eventId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        fixture.searchMessages = { searchMessageResponse(hitText, listOf(4 to 10), seqId = 41) }
        startList()
        val history = readySession().history
        chatRow().clickAndExpect { awaitHistoryPhase(HistoryPhase.Ready) }
        withGate { staleRead ->
            val nextReadIsStale = AtomicBoolean(true)
            val allowCatchUp = AtomicBoolean()
            fixture.interceptThreadHistory { request, next ->
                if (request.queryParam("sinceSeqId") != "37") {
                    next(request)
                } else if (nextReadIsStale.getAndSet(false)) {
                    staleRead.hold()
                    next(request)
                } else if (!allowCatchUp.get()) {
                    httpStatusResponse(400)
                } else {
                    historyRowsResponse(replyEventWire(eventId, 41, hitText), eventId, 41)
                }
            }
            invalidatePersonalHistory()
            waitStarted(staleRead)
            openWorkspaceSearch("Messages", "search")
            awaitMatch(searchResult(hitText), 5_000).performClick()
            tag("chat_search").assertDoesNotExist()
            staleRead.release.signalAndAwait { awaitHistoryPhase(HistoryPhase.Failed) }
            tag("conversation").performScrollToKey("input")
            desc("Back to latest").assertIsDisplayed()
            allowCatchUp.set(true)
            compose.runOnIdle { history.refresh() }
            awaitTagNode("conversation_find_hit").assertIsNotFocused()
            text(hitText).assertIsDisplayed()
            chatRow().assertIsSelected()
        }
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardFindRestoresQueryAndFocusAfterAFoldedReply() {
        val app = chatApp
        val fixture = app.fixture
        val folded = "Folded staging instructions. Keep the folded staging checklist."
        fixture.setEmptyCatchUp()
        fixture.setChatHistory(
            promptEventWire("input", 17, "Hello history"),
            replyEventWire(
                "earlier",
                22,
                "## Earlier draft\n\n$folded\n\nReview this after launch.",
            ),
            historyEventWire("output", 23),
            completedEventWire(),
        )
        startPersonalChat()
        waitAnyText("Native history", substring = true)
        text(folded).assertDoesNotExist()
        val query = openFind().assertIsFocused()
        val fieldBounds = query.bounds()
        assertTrue(fieldBounds.bottom - fieldBounds.top >= 48.dp)
        assertTrue(fieldBounds.left > tag("chat_list").bounds().right)
        val draftQuery = "  FOLDED   STAGING  "
        query.performTextInput(draftQuery)
        waitAny(hasFindMatchCount(1))
        partialText(folded).performClick()
        val hit = tag("conversation_find_hit")
        waitAny(hasTestTag("conversation_find_hit") and isFocused())
        hit.assertDisplayedAndFocused().assertTextContains(folded)
        text("Earlier draft").assertExists()
        fun hitBackground(): Color = hit.pixels().let { it[it.width / 2, 1] }
        val palette = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val hitBounds = hit.bounds()
        advanceAndExpect(1_000) { assertEquals(palette.secondaryContainer, hitBackground()) }
        advance(1_048)
        val diagnostic = "The Find highlight should clear after two seconds"
        assertEquals(diagnostic, palette.background, hitBackground())
        hit.assertDisplayedAndFocused()
        assertEquals(hitBounds, hit.bounds())
        clickBackAndExpect { query.assertTextContains(draftQuery) }
        awaitAnyMatch(hasText(folded, substring = true)).assertIsFocused()
        desc("Clear search").clickAndExpect { query.assertIsFocused() }
        waitAnyText("Hello history")
        assertDisplayed("Hello history")
        clickBackAndExpect { assertMissingThenDisplayed(hit, tag("conversation")) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun findIncludesAManualPromptBeforeAndAfterItsRunClaimsIt() {
        val fixture = chatApp.fixture
        val prompt = "Add the launch checklist"
        val queuedId = HISTORY_LAST_EVENT
        val deliveredId = "88888888-8888-4888-8888-888888888889"
        val queued = promptEventWire(queuedId, 37, prompt, run = null)
        val delivered = promptEventWire(deliveredId, 38, prompt, revoke = queuedId)
        fixture.setEmptyCatchUp()
        fixture.setChatHistory(queued)
        startPersonalChat()
        val queue = tag("open_conversation_queue")
        assertDisplayedWithout(awaitLabel(prompt), queue)
        val oneMatch = hasFindMatchCount(1)
        openFind("launch checklist")
        waitExists(oneMatch)
        text(prompt).assertIsDisplayed()
        node(hasContentDescription("Back") and inTag("conversation_find")).performClick()
        fixture.setChatHistory(queued, delivered)
        invalidatePersonalHistory()
        waitTag("message_$deliveredId")
        queue.assertDoesNotExist()
        openFind("launch checklist")
        waitExists(oneMatch)
        text(prompt).assertIsDisplayed()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun openingFindFromTheHitRestoresTheResultsAndClosingItReturnsToTheKeyboardTrigger() {
        startPersonalChat()
        waitText("Native history reply")
        val actions = desc("Chat actions").requestFocusAndAssert()
        val query = openFind().assertIsFocused()
        query.performTextInput("Native history")
        waitExists(hasFindMatchCount(1))
        val result = text("Native history reply")
        result.clickAndExpect { waitTag("conversation_find_hit") }
        openChatAction("Find messages")
        query.assertTextContains("Native history")
        waitExists(hasFindMatchCount(1))
        result.assertIsFocused()
        clickBackAndExpect { actions.assertIsFocused() }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun findAndWorkspaceSearchKeepTheirOwnBackAndFocus() {
        val app = startPersonalChat()
        waitText("Native history reply")
        val workspaceSearch = tag("chat_search")
        val workspaceEntry = desc("Search")
        val workspaceQuery = tag("chat_search_query")
        workspaceEntry.performClick()
        val query = openFind().assertIsFocused()
        node(hasContentDescription("Back") and inTag("conversation_find")).performClick()
        assertMissingThenDisplayed(query, workspaceSearch)
        workspaceQuery.performTouchInput { click() }.assertIsFocused()
        openFind("Native history")
        waitExists(hasFindMatchCount(1))
        pressSystemBack()
        workspaceSearch.assertDoesNotExist()
        query.assertIsDisplayed().assertTextContains("Native history")
        text("Native history reply").clickAndExpect { waitTag("conversation_find_hit") }
        workspaceEntry.performClick()
        val workspaceSearchAncestor = inTag("chat_search")
        val hitBack = node(hasContentDescription("Back") and !workspaceSearchAncestor)
        workspaceQuery.assertIsFocused()
        // Deliver the tap without advancing a frame for the returned Find results.
        withManualClock {
            hitBack.performClick()
            workspaceQuery.assert(!isFocused())
            workspaceQuery
                .performTouchInput {
                    down(center)
                    up()
                }
                .assertIsFocused()
        }
        waitExists(hasFindMatchCount(1))
        workspaceSearch.assertIsDisplayed()
        query.assertIsDisplayed().assertTextContains("Native history")
        workspaceQuery.assertIsFocused().performTextInput("project")
        app.fixture.interceptThreadHistory { _, _ -> httpStatusResponse(403) }
        invalidatePersonalHistory()
        waitText(str(UiR.string.history_missing))
        query.assertDoesNotExist()
        workspaceQuery.assertIsFocused().assertTextContains("project")
        node(hasContentDescription("Back") and workspaceSearchAncestor).performClick()
        assertMissingThenDisplayed(workspaceSearch, text(UiR.string.history_missing))
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun openingTheCurrentChatFromWorkspaceSearchReturnsToTheConversation() {
        startPersonalChat()
        waitText("Native history reply")
        openChatAction("Find messages")
        val find = tag("conversation_find").assertIsDisplayed()
        openWorkspaceSearch(query = "personal")
        node(searchResult("Personal chat")).performClick()
        assertMissing(tag("chat_search"), find)
        assertDisplayed("Native history reply")
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun findKeepsItsSnapshotDuringSyncAndClosesWhenTheConversationBecomesUnavailable() {
        val fixture = startList().fixture
        scrollListTo(hasText("Personal chat"))
        openPersonalChat()
        val history = readySession().history
        awaitHistoryPhase(HistoryPhase.Ready)
        val query = openFind("Native history")
        waitExists(hasFindMatchCount(1))
        val lastRead = compose.runOnIdle { history.uiState.value.confirmation }
        withGate { refresh ->
            fixture.interceptThreadHistory { request, next ->
                refresh.hold()
                next(request)
            }
            invalidatePersonalHistory()
            waitStarted(refresh)
            query.assertIsFocused()
            assertDisplayed("Native history reply")
        }
        waitIdle {
            val current = history.uiState.value
            current.phase == HistoryPhase.Ready && current.confirmation != lastRead
        }
        node(hasFindMatchCount(1)).assertIsDisplayed()
        fixture.interceptThreadHistory { _, _ -> httpStatusResponse(403) }
        invalidatePersonalHistory()
        val missing = str(UiR.string.history_missing)
        waitText(missing)
        assertMissing(tag("conversation_find"), text("Native history reply"), tag("message_input"))
        text(missing).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun findKeepsTheMatchedTextVisibleWhenTheExcerptWraps() {
        val fixture = chatApp.fixture
        // Longer than one line of the bold excerpt but within two (18 Ms a line at w400dp).
        val term = "M".repeat(30)
        val reply = "W".repeat(26) + " " + term
        fixture.setEmptyCatchUp()
        fixture.setChatHistory(replyEventWire(text = reply, run = null))
        startList()
        scrollListTo(hasText("Personal chat"))
        openPersonalChat()
        waitText(reply)
        openFind(term)
        waitExists(hasFindMatchCount(1))
        val layout =
            unmergedNode(hasText(term, substring = true) and !hasSetTextAction()).textLayoutResult()
        val match = layout.layoutInput.text.spanStyles.single()
        assertEquals("The wrapped excerpt starts at the match", 0, match.start)
        val message = "The bold match must fit in the two-line result excerpt"
        assertTrue(message, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) >= match.end)
    }
}

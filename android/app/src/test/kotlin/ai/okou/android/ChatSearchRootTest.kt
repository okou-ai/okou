package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.settings.*
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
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

internal class ChatSearchRootTest : ChatListRootTestFixture() {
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
}

package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.settings.*
import android.content.Intent
import android.view.ViewConfiguration
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.math.abs
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

private const val LINK_UNAVAILABLE = "This conversation link is unavailable."

internal class ChatConversationLinkRootTest : ChatListRootTestFixture() {
    @Test
    @KeyboardInput
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun userChatReferenceReturnsToTheDraftAndLinkAfterBack() {
        val app = chatApp
        app.fixture.setChatHistory(
            promptPayloadWire(
                CHAT_EVENT,
                1,
                promptPartsPayload(
                    """{"type":"text","text":"See "},{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Planning"}""",
                ),
            ),
        )
        startPersonalChat()
        val link = awaitInlineLink("Chat Planning")
        val editor = messageInput()
        editor.performTextInput("Keep my draft")
        val paragraph = text("See Chat Planning")
        val before = paragraph.bounds()
        link.focusAndPress(Key.Enter)
        waitExists(hasText("Project chat") and !inTag("chat_list"))
        clickBackAndExpect { waitAnyText("Keep my draft") }
        editor.assertTextContains("Keep my draft")
        assertEquals(before, paragraph.bounds())
        link.assertIsFocused()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unavailableLinkTemporarilyReplacesConversationUndo() {
        val fixture = chatApp.fixture
        fixture.historyReply =
            "[Unavailable conversation](/chats/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa)"
        fixture.installArchiveCommands()
        startChatFromRow()
        awaitInlineLink("Unavailable conversation")
        chooseConversationManagement("Archive chat")
        val undo = conversationFeedback("Undo")
        waitExists(undo and isEnabled())
        partialText("Unavailable conversation").performFirstLinkClick()
        assertDisplayedWithout(awaitMatch(conversationFeedback(LINK_UNAVAILABLE)), node(undo))
        withTouchMode(false) {
            val timeline = tag("conversation")
            timeline.focus()
            timeline.assertIsFocused()
            advance(FEEDBACK_TIMEOUT_MILLIS)
            node(undo and isEnabled()).assertIsDisplayed()
            timeline.assertIsFocused()
        }
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w960dp-h800dp-notnight")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun messageLinkOpensTheNativeReadingTargetAndReturnsToTheSourceDraft() {
        val app = chatApp
        val title =
            "Project update with the complete launch checklist, outstanding decisions, " +
                "and next steps for the whole team"
        app.fixture.historyReply =
            "Read [$title](/chats/$CHAT_IN_PROJECT#event-output).\n\n" +
                "[Unavailable conversation](/chats/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa)"
        // Keep background warming from supplying the target before the held read.
        app.fixture.setEmptyCatchUp()
        withGate { destinationRead ->
            app.fixture.interceptThreadHistory(CHAT_IN_PROJECT) { request, next ->
                destinationRead.hold()
                next(request)
            }
            startPersonalChat()
            val source = partialText("Read ")
            val link = awaitInlineLink(title)
            val layout = source.textLayoutResult()
            val annotated = layout.layoutInput.text
            val range = annotated.getLinkAnnotations(0, annotated.length).single()
            assertTrue(
                layout.getLineForOffset(range.start) < layout.getLineForOffset(range.end - 1),
            )
            val linkStyle = checkNotNull(range.item.styles?.style)
            val onSurface = resolvePalette(OkouColorPalette.DEFAULT, dark = false).onSurface
            assertEquals(onSurface, linkStyle.color)
            assertNull(linkStyle.textDecoration)
            val editor = messageInput()
            editor.performTextInput("Source draft")
            val sourceBounds = source.bounds()
            link.focusAndPress(Key.Enter)
            val destination = hasText("Project chat") and !inTag("chat_list")
            waitExists(destination)
            waitStarted(destinationRead)
            tag("conversation_find_hit").assertDoesNotExist()
            recreate()
            waitExists(destination)
            destinationRead.release.signalAndAwait { waitTag("conversation_find_hit") }
            tag("chat_list").assertIsDisplayed()
            editor.assert(hasText("Source draft").not())
            clickBackAndExpect { waitAnyText("Source draft") }
            source.assertIsDisplayed()
            assertEquals(sourceBounds, source.bounds())
            link.assertIsFocused()
            awaitInlineLink("Unavailable conversation")
            partialText("Unavailable conversation").performFirstLinkClick()
            text(LINK_UNAVAILABLE).assertIsDisplayed()
            editor.assertTextContains("Source draft")
        }
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun triggerSourceOpensTheExactRunAndReturnsToItsOriginalRow() {
        val app = chatApp
        val originRun = "a2251dc3-3333-4333-8333-333333333333"
        val missingRun = "a2251dc3-4444-4444-8444-444444444444"
        val first = "a2251dc3-5555-4555-8555-555555555555"
        val second = "a2251dc3-6666-4666-8666-666666666666"
        fun triggered(runId: String, seq: Long, sourceRun: String) =
            listOf(
                historyEventWire(
                    runId,
                    seq,
                    type = "input.automation",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"A run in the watched chat thread completed."},{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","runId":"$sourceRun","titleSnapshot":"Launch planning"}]}}""",
                    run = runId,
                ),
                completedEventWire(
                    UUID.nameUUIDFromBytes("$runId-completed".toByteArray()).toString(),
                    seq + 1,
                    run = runId,
                ),
            )
        val rows = triggered(first, 1, originRun) + triggered(second, 3, missingRun)
        app.fixture.setHistoryEvents(CHAT_PERSONAL, rows)
        app.fixture.setChatHistory(
            promptEventWire(originRun, 1, "Target run input", CHAT_IN_PROJECT, run = originRun),
            completedEventWire(
                "a2251dc3-7777-4777-8777-777777777777",
                2,
                CHAT_IN_PROJECT,
                run = originRun,
            ),
            promptEventWire(HISTORY_LAST_EVENT, 3, "Another run input", CHAT_IN_PROJECT),
            thread = CHAT_IN_PROJECT,
        )
        startPersonalChat()
        val sourceTag = "trigger_source_$first"
        val source = awaitTagNode(sourceTag)
        val sourceBounds = source.bounds()
        source.requestFocusAndAssert().clickAndExpect { waitTag("conversation_find_hit") }
        assertDisplayed("Target run input")
        clickBackAndExpect { waitExists(hasTestTag(sourceTag) and isFocused()) }
        assertEquals(sourceBounds, source.bounds())
        val missingTag = "trigger_source_$second"
        tag("conversation").performScrollToKey(second)
        tag(missingTag).clickAndExpect { waitText(LINK_UNAVAILABLE) }
        node(hasTestTag(missingTag) and hasClickAction()).assertDoesNotExist()
        tag(missingTag).assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun forkSourceOpensTheExactOutputAndKeepsUnavailableLabels() {
        val app = chatApp
        val output = "e2251dc3-3333-4333-8333-333333333333"
        val first = "e2251dc3-4444-4444-8444-444444444444"
        val missing = "e2251dc3-5555-4555-8555-555555555555"
        fun fork(id: String, seq: Long, thread: String) =
            promptPayloadWire(
                id,
                seq,
                promptPartsPayload(
                    """{"type":"text","text":"Different direction"},{"type":"chat_fork","threadId":"$thread","runId":"$HISTORY_RUN","eventId":"$output","titleSnapshot":"Planning"}""",
                ),
                run = id,
            )
        app.fixture.setChatHistory(fork(first, 1, CHAT_IN_PROJECT), fork(missing, 2, missing))
        app.fixture.setChatHistory(
            promptEventWire(HISTORY_RUN, 1, "Start of run", CHAT_IN_PROJECT),
            replyEventWire(output, 2, "Selected answer", thread = CHAT_IN_PROJECT),
            completedEventWire(seq = 3, thread = CHAT_IN_PROJECT),
            thread = CHAT_IN_PROJECT,
        )
        startPersonalChat()
        val source = hasTestTag("trigger_source_$first") and hasClickAction()
        waitExists(source)
        val unavailable = hasTestTag("trigger_source_$missing")
        assertDisplayedWithout(node(unavailable), node(unavailable and hasClickAction()))
        node(source).clickAndExpect { waitTag("conversation_find_hit") }
        assertDisplayed("Selected answer")
        clickBackAndExpect { waitExists(source) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun linkedConversationReturnsToSourceWhenTheDestinationIsDeletedElsewhere() {
        val fixture = chatApp.fixture
        fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        val remoteEvents = fixture.rowEventTail()
        startPersonalChat()
        awaitInlineLink("Project update")
        val editor = messageInput()
        editor.performTextInput("Source draft")
        partialText("Project update").performFirstLinkClick()
        val detailTitle = !inTag("chat_list")
        waitExists(hasText("Project chat") and detailTitle)
        remoteEvents +=
            24L to chatEventWire(UUID.randomUUID().toString(), 24, CHAT_IN_PROJECT, "deleted")
        refreshWorkspaceChats()
        waitFor { thread(CHAT_IN_PROJECT) == null }
        waitText(LINK_UNAVAILABLE)
        node(hasText("Personal chat") and detailTitle).assertIsDisplayed()
        editor.assertTextContains("Source draft")
    }

    @Test
    fun messageLinkUsesCachedHistoryWhenTheRequestFails() {
        val fixture = chatApp.fixture
        fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT#event-output)"
        fixture.setEmptyCatchUp()
        val historyUnavailable = AtomicBoolean(false)
        fixture.interceptThreadHistory(CHAT_IN_PROJECT) { request, next ->
            if (historyUnavailable.get())
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            else next(request)
        }
        startPersonalChat()
        awaitInlineLink("Project update")
        val link = partialText("Project update")
        val hit = hasTestTag("conversation_find_hit")
        link.performFirstLinkClick()
        waitExists(hit)
        clickBackAndExpect { assertDisplayed("Personal chat") }
        awaitInlineLink("Project update")
        historyUnavailable.set(true)
        link.performFirstLinkClick()
        waitExists(hit)
        assertDisplayedWithout(text("Project chat"), text(LINK_UNAVAILABLE))
    }

    @Test
    fun returningThroughAnInlineLinkPreservesTheWorkspaceSearch() {
        chatApp.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        startList()
        openWorkspaceSearch(query = "personal")
        val query = tag("chat_search_query")
        waitText("Personal chat")
        openPersonalChat()
        val link = hasText("Project update", substring = true)
        awaitInlineLink("Project update")
        node(link).performFirstLinkClick()
        waitText("Project chat")
        pressSystemBack()
        waitExists(link)
        assertDisplayed("Personal chat")
        pressSystemBack()
        query.assertIsDisplayed().assertTextContains("personal")
        assertDisplayed("Personal chat")
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun systemBackRespectsTheOrderOfWideSearchAndConversationLinks() {
        chatApp.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        startPersonalChat()
        awaitInlineLink("Project update")
        openWorkspaceSearch(query = "personal")
        val query = tag("chat_search_query")
        val detail = !hasAnyAncestor(hasTestTag("chat_list") or hasTestTag("chat_search"))
        val source = node(hasText("Personal chat") and detail).assertIsDisplayed()
        val destination = node(hasText("Project chat") and detail)
        val link = partialText("Project update")
        link.performFirstLinkClick()
        destination.assertIsDisplayed()
        query.assertTextContains("personal")
        pressSystemBack()
        source.assertIsDisplayed()
        query.assertIsDisplayed().assertTextContains("personal")
        pressSystemBack()
        assertMissingThenDisplayed(query, source)
        awaitInlineLink("Project update")
        link.performFirstLinkClick()
        destination.assertIsDisplayed()
        openWorkspaceSearch(query = "project")
        pressSystemBack()
        assertMissingThenDisplayed(query, destination)
        pressSystemBack()
        source.assertIsDisplayed()
    }

    @Test
    fun webpageLinksOpenFromParagraphsAndQuotedTablesWithoutLeavingTheConversation() {
        chatApp.fixture.historyReply =
            """
            Read [Release notes](https://example.org/releases?version=2).

            > | Check | Result |
            > | --- | --- |
            > | Build | [Build details](https://example.org/build/42) |
            """
                .trimIndent()
        startPersonalChat()
        awaitInlineLink("Release notes")
        val linkNode = partialText("Release notes")
        val layout = linkNode.textLayoutResult().layoutInput
        assertEquals(OkouTypography.bodyLarge.fontSize, layout.style.fontSize)
        assertEquals(OkouTypography.bodyLarge.lineHeight, layout.style.lineHeight)
        val linkStyle =
            checkNotNull(
                layout.text.getLinkAnnotations(0, layout.text.length).single().item.styles?.style,
            )
        // As on iOS, a content link keeps the text's weight in the link blue, without an underline.
        assertNull(linkStyle.fontWeight)
        assertEquals(okouColors(dark = false).tokens.link, linkStyle.color)
        assertNull(linkStyle.textDecoration)
        fun assertOpensUrl(node: SemanticsNodeInteraction, url: String) {
            node.performFirstLinkClick()
            val intent = shadowOf(compose.activity).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(url, intent.dataString)
            node.assertIsDisplayed()
        }
        assertOpensUrl(linkNode, "https://example.org/releases?version=2")
        awaitInlineLink("Build details")
        assertOpensUrl(partialText("Build details"), "https://example.org/build/42")
    }

    @Test
    fun reversingSearchEntryCancelsAnInProgressRowLongPress() {
        startList()
        awaitRowActionSettled(CHAT_PERSONAL)
        val row = chatRow().assertIsDisplayed()
        val rename = text("Manage chat")
        withManualClock {
            row.performTouchInput { down(center) }
            // Activate the controls without releasing the finger on the row.
            tag("workspace_search_entry").performSemanticsAction(SemanticsActions.OnClick)
            nextFrameAndSettle()
            advanceAndExpect(80) { assertDisplayedWithout(tag("chat_search_query"), row) }
            desc("Back").performSemanticsAction(SemanticsActions.OnClick)
            nextFrameAndSettle()
            advance(ViewConfiguration.getLongPressTimeout().toLong())
            assertDisplayedWithout(row, rename)
            row.performTouchInput { up() }
        }
        rename.assertDoesNotExist()
        row.longPress()
        rename.assertIsDisplayed()
    }

    @Test
    fun closingHidesSearchImmediatelyWhileContractingAndReopenStartsFresh() =
        verifySearchExit("All") { clickBack() }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun openingAWideChatResultRetainsTheOutgoingQueryAndCategory() =
        verifySearchExit("Chats") { node(searchResult("Project chat")).performClick() }

    private fun verifySearchExit(type: String, closeSearch: () -> Unit) {
        startList()
        val entry = tag("workspace_search_entry")
        val field = tag("workspace_search_field")
        val closed = field.bounds()
        val query = tag("chat_search_query")
        val category = tag("search_type_$type")
        clickThrough(entry, category)
        query.performTextInput("project")
        category.assertIsSelected()
        withManualClock {
            closeSearch()
            advanceAndExpect(48) { assertMissing(query, category, tag("chat_search")) }
            unmergedTag("chat_search_query").assertTextContains("project")
            tag("search_type_$type", useUnmergedTree = true).assertIsSelected()
            val diagnostic = "Expected the header's search field to still be contracting at 48ms"
            assertTrue(diagnostic, field.bounds().right > closed.right)
            entry.performClick()
            advance(48)
            query.assertIsFocused().performTextInput("new visit")
            advanceAndExpect(400) { query.assertTextContains("new visit") }
            tag("search_type_All").assertIsSelected()
        }
    }

    @Test
    fun backDuringOpeningReversesTheFieldFromItsCurrentWidth() {
        startList()
        val entry = tag("workspace_search_entry")
        val field = tag("workspace_search_field")
        val closed = field.bounds()
        withManualClock {
            entry.performClick()
            advance(96)
            val midway = field.bounds()
            clickBack()
            advanceFrame()
            val reversal = field.bounds()
            assertTrue(
                "Expected a continuous reversal from $midway, saw $reversal",
                reversal.right > closed.right &&
                    reversal.right in (midway.right - 24.dp)..(midway.right + 24.dp),
            )
            advanceAndExpect(64) { assertTrue(field.bounds().right < reversal.right) }
            advanceAndExpect(400) { assertEquals(closed, field.bounds()) }
            assertDisplayedWithout(tag("chat_list"), tag("chat_search_query"))
        }
    }

    @Test
    fun returningFromASearchResultStartsWithTheExpandedToolbar() {
        startList()
        tag("workspace_search_entry").performClick()
        val field = tag("chat_search_bar")
        val expanded = field.bounds()
        node(searchResult("Personal chat")).performClick()
        val conversationLeft = tag("conversation").displayedBounds().left
        withManualClock {
            clickBack()
            advance(112)
            val returning = field.bounds()
            val message =
                "Expected expanded toolbar underlay to parallax from left of $expanded within " +
                    "25%, saw $returning"
            assertTrue(message, (expanded.left - returning.left).value in 1f..100.5f)
            assertEquals(expanded.top, returning.top)
            assertTrue(
                abs(
                    (expanded.right - expanded.left).value -
                        (returning.right - returning.left).value,
                ) < 1f,
            )
            advance(48)
            val laterReturning = field.bounds()
            assertTrue(
                "Expected returning underlay to move right toward $expanded from $returning, " +
                    "saw $laterReturning",
                laterReturning.left > returning.left && laterReturning.left < expanded.left,
            )
            val exitingConversation = unmergedTag("conversation").bounds()
            val reason =
                "Expected exiting conversation to slide right of $conversationLeft, " +
                    "saw $exitingConversation"
            assertTrue(reason, exitingConversation.left > conversationLeft)
            advanceAndExpect(480) { assertEquals(expanded, field.bounds()) }
            unmergedTag("chat_list").assertDoesNotExist()
        }
    }

    @Test
    fun aTerminalIndicatorFailureNotifiesWhenTheFirstListArrives() = withGate { finishList ->
        val fixture = chatApp.fixture
        val listEvents = fixture.events
        fixture.events = { request ->
            awaitLatch(finishList.release)
            listEvents(request)
        }
        fixture.indicators = { httpStatusResponse(400) }
        val snackbar = listFeedback(str(ChatListR.string.chat_refresh_failed))
        chatApp.responseGate.countDown()
        waitList { it.indicatorsPhase == ChatReadPhase.Failed }
        assertNull(currentList()?.confirmedAt)
        text(ChatListR.string.chat_refresh_failed).assertDoesNotExist()

        finishList.release.signalAndAwait { awaitListAndNames() }
        assertDisplayed("Personal chat")
        awaitMatch(snackbar, 5_000).assertIsDisplayed()
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w320dp-h800dp",
        application = AssistantRecoveryFirstReadApplication::class,
    )
    fun recoveryDetailsUseDelayedAccessibleFeedbackWithMotionDisabled() {
        val app = compose.activity.application as AssistantRecoveryFirstReadApplication
        startList()
        val recovery = compose.runOnIdle {
            motion.scaleFactor = 0f
            val workspace = sessionReady()
            // Let the app load history before measuring the card's presentation.
            val chat = workspace.chats.uiState.value.threads.single { it.id == CHAT_PERSONAL }
            workspace.history.open(chat)
            workspace.recovery
        }
        val skeleton = tag("assistant_recovery_skeleton")
        val loadingLabel = "Loading recovery options…"
        val action = hasText("Continue") and hasClickAction()
        try {
            waitIdle("Recovery details are pending") {
                recovery.uiState.value.phase == ChatReadPhase.Loading
            }
            withManualClock {
                openPersonalChat()
                waitFor {
                    advanceFrame()
                    hasAny(hasText("Time limit reached"))
                }
                advanceAndExpect(208) { assertMissing(text(loadingLabel), skeleton, node(action)) }
                advance(80)
                skeleton.assertContentDescriptionEquals(loadingLabel).assertIsDisplayed()
                text(loadingLabel).assertDoesNotExist()
            }
        } finally {
            app.models.complete(
                UserModelCatalog(DefaultModelPreference(null, null, emptyMap()), emptyList()),
            )
        }
        assertDisplayedWithout(awaitMatch(action), skeleton)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideSearchOpensInTheListPaneAndClosesOnSystemBack() {
        startList()
        val entry = tag("workspace_search_entry")
        val field = tag("chat_search_bar")
        val closed = entry.bounds()
        // Search opens in place over the inbox header, from the bottom bar's circle.
        withManualClock {
            entry.performClick()
            advance(346)
            val open = field.bounds()
            pressSystemBack()
            advanceAndExpect(346) { assertEquals(closed, entry.bounds()) }
            compose.runOnIdle { motion.scaleFactor = 0f }
            entry.performClick()
            advanceAndExpect(48) { assertEquals(open, field.bounds()) }
            tag("chat_search_query").assertIsFocused()
            tag("chat_list").assertDoesNotExist()
            pressSystemBack()
            advanceAndExpect(48) { assertEquals(closed, entry.bounds()) }
            assertDisplayedWithout(tag("chat_list"), field)
        }
    }
}

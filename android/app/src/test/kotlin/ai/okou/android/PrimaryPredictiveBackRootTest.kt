package ai.okou.android

import ai.okou.android.chat.ChatRowAction
import ai.okou.android.feature.settings.R as SettingsR
import android.view.KeyEvent
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PrimaryPredictiveBackRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @Config(sdk = [32])
    fun chatActionsMenuTakesBackBeforeTheConversationMoves() {
        shadowOf(app)
            .grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        startOnList()
        compose.onNodeWithText("Personal chat").performClick()
        val conversation = compose.onNodeWithTag("conversation")
        compose.onNodeWithContentDescription("Chat actions").performClick()
        val popup = compose.onNodeWithTag("workspace_popup").assertIsDisplayed()
        val bounds = conversation.getUnclippedBoundsInRoot()

        compose.runOnIdle {
            val window = testPopupWindows().single()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                assertTrue(window.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_BACK)))
            }
        }
        assertEquals(bounds, conversation.getUnclippedBoundsInRoot())
        popup.assertDoesNotExist()
        conversation.assertIsDisplayed()
    }

    @Test
    fun phoneConversationPreviewsTheListAndCommitsToIt() {
        val back = startBack()
        compose.onNodeWithText("Personal chat").performClick()
        val conversation = compose.onNodeWithTag("conversation")
        val original = conversation.getUnclippedBoundsInRoot()
        back.drag()
        assertTrue(conversation.getUnclippedBoundsInRoot().left > original.left + 5.dp)
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
        back.cancel()
        assertEquals(original, conversation.getUnclippedBoundsInRoot())

        back.dragCommit()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
        conversation.assertDoesNotExist()
    }

    @Test
    fun newChatReturnsToTheList() {
        val back = startBack()
        compose.onNodeWithText("New chat").performClick()
        compose.onNodeWithText("New chat").assertIsDisplayed()
        back.dragCommit()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
    }

    @Test
    fun phoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = compose.onNodeWithText("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        compose.onNodeWithTag("workspace_search_entry").performClick()
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextReplacement("personal")
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.getUnclippedBoundsInRoot()
        back.drag()
        val dragging = query.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        assertEquals(
            "Home chat title during the drag",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.getUnclippedBoundsInRoot())
        back.dragCommit()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun recreatedSearchRevealsHomeAndKeepsItsQueryDuringBack() {
        startOnList()
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("chat_search_query").performTextReplacement("personal")
        compose.activityRule.scenario.recreate()
        val query = compose.onNodeWithTag("chat_search_query")
        waitUntilMainIdle(10_000) {
            compose.onAllNodesWithTag("chat_search_query").fetchSemanticsNodes().isNotEmpty()
        }
        query.assertTextContains("personal")
        val expanded = query.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.drag()
        assertTrue(query.getUnclippedBoundsInRoot().width < expanded.width)
        query.assertTextContains("personal")
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
        back.commit()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
    }

    @Test
    fun recreatedSettingsDetailPopsToLicensesThenSettingsAndWorkspace() {
        startOnList()
        compose.openChatListSettings()
        compose.onNodeWithText("Open source licenses").performScrollTo().performClick()
        val searchLabel = compose.activity.getString(SettingsR.string.settings_licenses_search)
        val search = compose.onNodeWithContentDescription(searchLabel)
        waitUntilMainIdle(10_000) {
            compose.onAllNodesWithContentDescription(searchLabel).fetchSemanticsNodes().isNotEmpty()
        }
        search.performTextReplacement("com.google.accompanist:accompanist-drawablepainter")
        compose.onNodeWithText("Accompanist Drawable Painter library").performClick()
        compose.onNodeWithText("License text").assertIsDisplayed()

        compose.activityRule.scenario.recreate()
        awaitText("License text")
        val back = PredictiveBackGesture(compose)
        back.dragCommit()
        search.assertTextContains("com.google.accompanist:accompanist-drawablepainter")
        back.dragCommit()
        compose.onNodeWithText("Open source licenses").performScrollTo().assertIsDisplayed()
        back.dragCommit()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
    }

    @Test
    fun findMatchReturnsToResultsAndSlidingBackCancellationKeepsTheQuery() {
        val back = openFindMatch()
        val find = compose.onNodeWithTag("conversation_find")
        val query = compose.onNodeWithTag("conversation_find_query")
        val conversation = compose.onNodeWithTag("conversation")
        val matchBounds = conversation.getUnclippedBoundsInRoot()
        back.drag()
        val draggedMatch = conversation.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Find match conversation to slide right from $matchBounds, saw $draggedMatch",
            draggedMatch.left > matchBounds.left + 5.dp,
        )
        assertEquals(matchBounds.width.value, draggedMatch.width.value, 0.5f)
        val revealedFind =
            compose
                .onNodeWithTag("conversation_find", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Find results underlay to parallax left of $matchBounds, saw $revealedFind",
            revealedFind.left < matchBounds.left,
        )
        back.cancel()
        assertEquals(matchBounds, conversation.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("conversation_find", useUnmergedTree = true).assertDoesNotExist()
        back.dragCommit()
        query.assertTextContains("checklist")

        val before = find.getUnclippedBoundsInRoot()
        back.drag()
        val dragged = find.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Find results to slide right from $before, saw $dragged",
            dragged.left > before.left + 5.dp,
        )
        assertEquals(before.width.value, dragged.width.value, 0.5f)
        val revealedUnderlay =
            compose.onNodeWithTag("conversation", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(
            "Expected conversation underlay to parallax left of $before, saw $revealedUnderlay",
            revealedUnderlay.left < before.left,
        )
        conversation.assertDoesNotExist()
        back.cancel()
        query.assertTextContains("checklist")
        assertEquals(before, find.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("conversation", useUnmergedTree = true).assertDoesNotExist()
        back.dragCommit()
        conversation.assertIsDisplayed()
        find.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h1000dp")
    fun openingSettingsCancelsPendingReplyMediaWhileTheConversationStaysMounted() {
        val fixture = InlineImageFixture(app.fixture)
        fixture.install(earlier = false)
        val back = startBack()
        compose.onNodeWithText("Personal chat").performClick()
        val image = hasContentDescription(fixture.readyAlt) and hasClickAction()
        compose.waitUntilExactlyOneExists(image, 8_000)
        val settings =
            compose
                .onNodeWithContentDescription("Settings")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action
        compose.onNode(image).performSemanticsAction(SemanticsActions.OnClick) { click ->
            assertTrue(click())
            assertTrue(checkNotNull(settings)())
        }
        awaitText("Settings")
        compose.runOnIdle { assertNull(ready.chatArtifacts.previewVisit) }

        back.dragCommit()
        compose.waitUntilExactlyOneExists(image, 8_000)
        compose.onNodeWithTag("artifact_image_transform").assertDoesNotExist()
        compose.onNode(image).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 8_000)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun openingSettingsDuringBackFromAFindMatchRetiresTheOldGesture() {
        val back = openFindMatch()
        val hit = compose.onNodeWithTag("conversation_find_hit").assertIsDisplayed()

        back.drag()
        compose.openChatListSettings()
        val settings = compose.onNodeWithText("Settings").assertIsDisplayed()
        back.commit()
        settings.assertIsDisplayed()

        back.dragCommit()
        hit.assertIsDisplayed()
        back.dragCommit()
        compose.onNodeWithTag("conversation_find_query").assertTextContains("checklist")
    }

    @Test
    fun openingResourcesDuringBackFromAFindMatchKeepsTheMatchOnReturn() {
        val back = openChatActionDuringBackFromMatch("Chat resources")
        val resources = compose.onNodeWithTag("chat_artifact_resources").assertIsDisplayed()
        back.commit()
        resources.assertIsDisplayed()

        val initial = resources.getUnclippedBoundsInRoot()
        back.drag()
        val dragged = resources.getUnclippedBoundsInRoot()
        assertTrue(dragged.left > initial.left)
        assertEquals(initial.width.value, dragged.width.value, 0.5f)
        back.commit()
        assertBackFromMatchReturnsToResults(back)
    }

    @Test
    fun openingShareDuringBackFromAFindMatchRetiresTheOldGesture() {
        val back = openChatActionDuringBackFromMatch("Share conversation")
        val selection = compose.onNodeWithText("Selected: 0").assertIsDisplayed()
        back.commit()
        selection.assertIsDisplayed()

        back.dragCommit()
        selection.assertDoesNotExist()
        assertBackFromMatchReturnsToResults(back)
    }

    @Test
    fun resourcesDocumentToLinkedChatPreviewsReadOnlyResourcesAndCommits() {
        val sourceReads = CopyOnWriteArrayList<String>()
        val fixture =
            installArtifactToPeerFixture(
                recordPath = { path ->
                    if (path == "/artifact-bytes/summary" || path.startsWith("/api/artifacts")) {
                        sourceReads.add(path)
                    }
                },
            )
        app.fixture.beforeHistoryResponse = { request ->
            val path = checkNotNull(request.requestUrl).encodedPath
            if (path.startsWith("/api/chat-threads/$CHAT_PERSONAL")) sourceReads.add(path)
        }
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitText("Peer chat", partial = true)

        compose.onNodeWithText("Peer chat", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")
        val conversation = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val before = sourceReads.toList()
        assertTrue(before.isNotEmpty())

        val back = PredictiveBackGesture(compose)
        val underlay = back.previewReadOnlyUnderlay(conversation, "Peer chat")
        back.cancel()
        underlay.assertDoesNotExist()
        assertEquals(before, sourceReads.toList())
        compose.onNodeWithText("Peer transcript").assertIsDisplayed()

        back.assertSlides(conversation)
        underlay.assertExists()
        back.commit()
        awaitText("Peer chat", partial = true)
        conversation.assertDoesNotExist()
    }

    @Test
    fun inlineArtifactToLinkedChatPreviewsReadOnlyInlineArtifactAndCommits() {
        val fixture = installArtifactToPeerFixture(inlineHistory = true)
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText(fixture.summary.title)
        compose.onNode(hasText(fixture.summary.title) and hasClickAction()).performClick()
        awaitText("Peer chat", partial = true)

        compose.onNodeWithText("Peer chat", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")
        val conversation = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        val underlay = back.previewReadOnlyUnderlay(conversation, "Peer chat")
        back.cancel()
        underlay.assertDoesNotExist()
        compose.onNodeWithText("Peer transcript").assertIsDisplayed()

        back.assertSlides(conversation)
        underlay.assertExists()
        back.commit()
        awaitText("Peer chat", partial = true)
        compose.onNodeWithTag("artifact_preview_surface").assertIsDisplayed()
    }

    @Test
    fun cyclicLinkedChatsDeduplicateBackStackAndPreviewPreviousThread() {
        openLinkedPeerChat(
            linkLabel = "Peer chat",
            peerContent = "[Back to personal](/chats/$CHAT_PERSONAL)",
            expectedPeerText = "Back to personal",
            expectedPartial = true,
        )
        compose.onNodeWithText("Back to personal", substring = true).performFirstLinkClick()
        awaitText("Peer chat", partial = true)

        val conversation = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.previewReadOnlyUnderlay(conversation, "Back to personal")
        back.commit()
        awaitText("Back to personal", partial = true)

        back.previewReadOnlyUnderlay(conversation, "Peer chat")
        back.commit()
        awaitText("Peer chat", partial = true)
    }

    @Test
    fun revokedSourceThreadFailsClosedWithoutPreviewingHiddenUnderlay() {
        val readbackStarted = CountDownLatch(1)
        val releaseReadback = CountDownLatch(1)
        val events =
            app.fixture.rowEventTail {
                readbackStarted.countDown()
                check(releaseReadback.await(10, TimeUnit.SECONDS))
            }
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (
                request.method == "DELETE" &&
                    request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL"
            ) {
                events.add(24L to request.rowEvent(24, CHAT_PERSONAL, "deleted"))
                MockResponse().setResponseCode(204)
            } else respond(request)
        }
        openLinkedPeerChat()
        val conversation = compose.onNodeWithTag("conversation")
        releaseLatches(releaseReadback) {
            compose.runOnIdle {
                assertTrue(ready.chats.performRowAction(CHAT_PERSONAL, ChatRowAction.Delete))
            }
            // The row is hidden optimistically. Commit Back during the confirmation read.
            waitUntilMainIdle("Delete readback started", 10_000) { readbackStarted.count == 0L }

            val bounds = conversation.assertIsDisplayed().getUnclippedBoundsInRoot()
            val source =
                compose.onNodeWithText("Project update", substring = true, useUnmergedTree = true)
            val back = PredictiveBackGesture(compose)
            back.start()
            assertEquals(bounds, conversation.getUnclippedBoundsInRoot())
            source.assertDoesNotExist()
            back.commit()
            source.assertDoesNotExist()
        }

        // The missing-source fallback can return to the list once the readback completes.
        val list = compose.onNodeWithTag("chat_list")
        waitUntilMainIdle("Chat list displayed after Back", 10_000) { list.isDisplayed() }
        list.assertIsDisplayed()
        conversation.assertDoesNotExist()
        compose.onNodeWithTag("chat_$CHAT_PERSONAL").assertDoesNotExist()
    }

    @Test
    fun sameChatAnchorInsideLinkedChainConsumesAnchorBeforeExposingOlderThread() {
        openLinkedPeerChat(
            peerContent = "[Jump inside peer](/chats/$CHAT_IN_PROJECT#run-$HISTORY_RUN)",
            expectedPeerText = "Jump inside peer",
            expectedPartial = true,
        )
        compose.onNodeWithText("Jump inside peer", substring = true).performFirstLinkClick()

        val conversation = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val bounds = conversation.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        val olderThread =
            compose.onNodeWithText("Project update", substring = true, useUnmergedTree = true)
        back.start()
        assertEquals(bounds, conversation.getUnclippedBoundsInRoot())
        olderThread.assertDoesNotExist()
        back.commit()
        awaitText("Jump inside peer", partial = true)

        back.assertSlides(conversation)
        olderThread.assertExists()
        back.commit()
        awaitText("Project update", partial = true)
    }

    @Test
    fun recreatedLinkedChatStillPreviewsSourceConversationAndCommits() {
        openLinkedPeerChat()

        recreate()
        awaitText("Peer transcript")
        val conversation = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.previewReadOnlyUnderlay(conversation, "Project update")
        back.commit()
        awaitText("Project update", partial = true)
    }

    private fun openChatActionDuringBackFromMatch(action: String): PredictiveBackGesture {
        val back = openFindMatch()
        compose.onNodeWithTag("conversation_find_hit").assertIsDisplayed()
        back.drag()
        // Predictive drag shifts the trailing actions button off-viewport on a 400dp screen;
        // invoke its semantics action directly to test retiring an in-progress drag mid-gesture.
        compose
            .onNodeWithContentDescription("Chat actions")
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText(action).performClick()
        return back
    }

    private fun assertBackFromMatchReturnsToResults(back: PredictiveBackGesture) {
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        back.dragCommit()
        compose.onNodeWithTag("conversation_find_query").assertTextContains("checklist")
    }

    private fun openFindMatch(): PredictiveBackGesture {
        app.fixture.historyReply = "Launch checklist"
        val back = startBack()
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Launch checklist")
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        compose.onNodeWithTag("conversation_find_query").performTextReplacement("checklist")
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
        compose
            .onNode(hasText("Launch checklist", substring = true) and hasClickAction())
            .performClick()
        return back
    }

    private fun startOnList() {
        app.responseGate.countDown()
        awaitText("Personal chat")
    }

    private fun startBack(): PredictiveBackGesture {
        startOnList()
        return PredictiveBackGesture(compose)
    }

    private fun PredictiveBackGesture.drag() = start(progress = 0.62f)

    private fun PredictiveBackGesture.dragCommit() {
        drag()
        commit()
    }

    private fun setPeerHistory(content: String) {
        app.fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            listOf(
                historyEventWire(thread = CHAT_IN_PROJECT, payload = """{"content":"$content"}"""),
            ),
        )
    }

    private fun openLinkedPeerChat(
        linkLabel: String = "Project update",
        peerContent: String = "Peer transcript",
        expectedPeerText: String = peerContent,
        expectedPartial: Boolean = false,
    ) {
        app.fixture.historyReply = "[$linkLabel](/chats/$CHAT_IN_PROJECT)"
        setPeerHistory(peerContent)
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText(linkLabel, partial = true)
        compose.onNodeWithText(linkLabel, substring = true).performFirstLinkClick()
        awaitText(expectedPeerText, partial = expectedPartial)
    }

    private fun installArtifactToPeerFixture(
        inlineHistory: Boolean = false,
        recordPath: (String) -> Unit = {},
    ): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture).also { it.install() }
        installSourceAndPeerThreads(fixture.sourceTitle)
        if (inlineHistory) fixture.installInlineHistory()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            if (path != null) recordPath(path)
            if (path == "/artifact-bytes/summary") {
                MockResponse().setBody("[Peer chat](/chats/$CHAT_IN_PROJECT)")
            } else respond(request)
        }
        setPeerHistory("Peer transcript")
        return fixture
    }

    private fun PredictiveBackGesture.previewReadOnlyUnderlay(
        conversation: SemanticsNodeInteraction,
        text: String,
    ): SemanticsNodeInteraction {
        val underlay = compose.onNodeWithText(text, substring = true, useUnmergedTree = true)
        assertSlides(conversation)
        underlay.assertExists()
        compose.onNodeWithText(text, substring = true).assertDoesNotExist()
        return underlay
    }

    private fun installSourceAndPeerThreads(sourceTitle: String) {
        val fallback = app.fixture.events
        app.fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                jsonResponse(
                    """{"events":[${chatEventWire(title = sourceTitle)},${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23, thread = CHAT_IN_PROJECT, extra = ",\"projectId\":\"$CHAT_PROJECT\"", title = "Project chat")}],"hasMore":false}""",
                )
            } else fallback(request)
        }
    }
}

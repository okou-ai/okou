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
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PrimaryPredictiveBackRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @Config(sdk = [32])
    fun chatActionsMenuTakesBackBeforeTheConversationMoves() {
        prepareTestApplicationPermissions(app)
        startOnList()
        text("Personal chat").performClick()
        val conversation = tag("conversation")
        desc("Chat actions").performClick()
        val popup = tag("workspace_popup").assertIsDisplayed()
        val bounds = conversation.bounds()

        compose.runOnIdle {
            val window = testPopupWindows().single()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                assertTrue(window.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_BACK)))
            }
        }
        assertEquals(bounds, conversation.bounds())
        popup.assertDoesNotExist()
        conversation.assertIsDisplayed()
    }

    @Test
    fun phoneConversationPreviewsTheListAndCommitsToIt() {
        val back = startBack()
        text("Personal chat").performClick()
        val conversation = tag("conversation")
        val original = conversation.bounds()
        back.drag()
        assertTrue(conversation.bounds().left > original.left + 5.dp)
        tag("chat_list").assertDoesNotExist()
        back.cancel()
        assertEquals(original, conversation.bounds())

        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        conversation.assertDoesNotExist()
    }

    @Test
    fun newChatReturnsToTheList() {
        val back = startBack()
        text("New chat").performClick()
        text("New chat").assertIsDisplayed()
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
    }

    @Test
    fun phoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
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
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitText("Personal chat")
        text("Personal chat").performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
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
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun recreatedSearchRevealsHomeAndKeepsItsQueryDuringBack() {
        startOnList()
        tag("workspace_search_entry").performClick()
        tag("chat_search_query").performTextReplacement("personal")
        recreate()
        val query = tag("chat_search_query")
        waitUntilMainIdle(10_000) { hasAny(hasTestTag("chat_search_query")) }
        query.assertTextContains("personal")
        val expanded = query.bounds()
        val back = PredictiveBackGesture(compose)
        back.drag()
        assertTrue(query.bounds().width < expanded.width)
        query.assertTextContains("personal")
        tag("chat_list").assertDoesNotExist()
        back.commit()
        tag("chat_list").assertIsDisplayed()
    }

    @Test
    fun recreatedSettingsDetailPopsToLicensesThenSettingsAndWorkspace() {
        startOnList()
        compose.openChatListSettings()
        text("Open source licenses").performScrollTo().performClick()
        val searchLabel = str(SettingsR.string.settings_licenses_search)
        val search = desc(searchLabel)
        waitUntilMainIdle(10_000) { hasAny(hasContentDescription(searchLabel)) }
        search.performTextReplacement("com.google.accompanist:accompanist-drawablepainter")
        text("Accompanist Drawable Painter library").performClick()
        text("License text").assertIsDisplayed()

        recreate()
        awaitText("License text")
        val back = PredictiveBackGesture(compose)
        back.dragCommit()
        search.assertTextContains("com.google.accompanist:accompanist-drawablepainter")
        back.dragCommit()
        text("Open source licenses").performScrollTo().assertIsDisplayed()
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
    }

    @Test
    fun findMatchReturnsToResultsAndSlidingBackCancellationKeepsTheQuery() {
        val back = openFindMatch()
        val find = tag("conversation_find")
        val query = tag("conversation_find_query")
        val conversation = tag("conversation")
        val matchBounds = conversation.bounds()
        back.drag()
        val draggedMatch = conversation.bounds()
        assertTrue(
            "Expected Find match conversation to slide right from $matchBounds, saw $draggedMatch",
            draggedMatch.left > matchBounds.left + 5.dp,
        )
        assertEquals(matchBounds.width.value, draggedMatch.width.value, 0.5f)
        val revealedFind = tag("conversation_find", useUnmergedTree = true).bounds()
        assertTrue(
            "Expected Find results underlay to parallax left of $matchBounds, saw $revealedFind",
            revealedFind.left < matchBounds.left,
        )
        back.cancel()
        assertEquals(matchBounds, conversation.bounds())
        tag("conversation_find", useUnmergedTree = true).assertDoesNotExist()
        back.dragCommit()
        query.assertTextContains("checklist")

        val before = find.bounds()
        back.drag()
        val dragged = find.bounds()
        assertTrue(
            "Expected Find results to slide right from $before, saw $dragged",
            dragged.left > before.left + 5.dp,
        )
        assertEquals(before.width.value, dragged.width.value, 0.5f)
        val revealedUnderlay = tag("conversation", useUnmergedTree = true).bounds()
        assertTrue(
            "Expected conversation underlay to parallax left of $before, saw $revealedUnderlay",
            revealedUnderlay.left < before.left,
        )
        conversation.assertDoesNotExist()
        back.cancel()
        query.assertTextContains("checklist")
        assertEquals(before, find.bounds())
        tag("conversation", useUnmergedTree = true).assertDoesNotExist()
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
        text("Personal chat").performClick()
        val image = hasContentDescription(fixture.readyAlt) and hasClickAction()
        waitExists(image, 8_000)
        val settings = desc("Settings").fetchSemanticsNode().config[SemanticsActions.OnClick].action
        node(image).performSemanticsAction(SemanticsActions.OnClick) { click ->
            assertTrue(click())
            assertTrue(checkNotNull(settings)())
        }
        awaitText("Settings")
        compose.runOnIdle { assertNull(ready.chatArtifacts.previewVisit) }

        back.dragCommit()
        waitExists(image, 8_000)
        tag("artifact_image_transform").assertDoesNotExist()
        node(image).performClick()
        waitTag("artifact_image_transform", 8_000)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun openingSettingsDuringBackFromAFindMatchRetiresTheOldGesture() {
        val back = openFindMatch()
        val hit = tag("conversation_find_hit").assertIsDisplayed()

        back.drag()
        compose.openChatListSettings()
        val settings = text("Settings").assertIsDisplayed()
        back.commit()
        settings.assertIsDisplayed()

        back.dragCommit()
        hit.assertIsDisplayed()
        back.dragCommit()
        tag("conversation_find_query").assertTextContains("checklist")
    }

    @Test
    fun openingResourcesDuringBackFromAFindMatchKeepsTheMatchOnReturn() {
        val back = openChatActionDuringBackFromMatch("Chat resources")
        val resources = tag("chat_artifact_resources").assertIsDisplayed()
        back.commit()
        resources.assertIsDisplayed()

        val initial = resources.bounds()
        back.drag()
        val dragged = resources.bounds()
        assertTrue(dragged.left > initial.left)
        assertEquals(initial.width.value, dragged.width.value, 0.5f)
        back.commit()
        assertBackFromMatchReturnsToResults(back)
    }

    @Test
    fun openingShareDuringBackFromAFindMatchRetiresTheOldGesture() {
        val back = openChatActionDuringBackFromMatch("Share conversation")
        val selection = text("Selected: 0").assertIsDisplayed()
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
        text(fixture.summary.title).performClick()
        awaitText("Peer chat", partial = true)

        text("Peer chat", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")
        val conversation = tag("conversation").assertIsDisplayed()
        val before = sourceReads.toList()
        assertTrue(before.isNotEmpty())

        val back = PredictiveBackGesture(compose)
        val underlay = back.previewReadOnlyUnderlay(conversation, "Peer chat")
        back.cancel()
        underlay.assertDoesNotExist()
        assertEquals(before, sourceReads.toList())
        text("Peer transcript").assertIsDisplayed()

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
        text(fixture.sourceTitle).performClick()
        awaitText(fixture.summary.title)
        node(hasText(fixture.summary.title) and hasClickAction()).performClick()
        awaitText("Peer chat", partial = true)

        text("Peer chat", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")
        val conversation = tag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        val underlay = back.previewReadOnlyUnderlay(conversation, "Peer chat")
        back.cancel()
        underlay.assertDoesNotExist()
        text("Peer transcript").assertIsDisplayed()

        back.assertSlides(conversation)
        underlay.assertExists()
        back.commit()
        awaitText("Peer chat", partial = true)
        tag("artifact_preview_surface").assertIsDisplayed()
    }

    @Test
    fun cyclicLinkedChatsDeduplicateBackStackAndPreviewPreviousThread() {
        openLinkedPeerChat(
            linkLabel = "Peer chat",
            peerContent = "[Back to personal](/chats/$CHAT_PERSONAL)",
            expectedPeerText = "Back to personal",
            expectedPartial = true,
        )
        text("Back to personal", substring = true).performFirstLinkClick()
        awaitText("Peer chat", partial = true)

        val conversation = tag("conversation").assertIsDisplayed()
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
        val conversation = tag("conversation")
        releaseLatches(releaseReadback) {
            compose.runOnIdle {
                assertTrue(ready.chats.performRowAction(CHAT_PERSONAL, ChatRowAction.Delete))
            }
            // The row is hidden optimistically. Commit Back during the confirmation read.
            waitUntilMainIdle("Delete readback started", 10_000) { readbackStarted.count == 0L }

            val bounds = conversation.assertIsDisplayed().bounds()
            val source = text("Project update", substring = true, useUnmergedTree = true)
            val back = PredictiveBackGesture(compose)
            back.start()
            assertEquals(bounds, conversation.bounds())
            source.assertDoesNotExist()
            back.commit()
            source.assertDoesNotExist()
        }

        // The missing-source fallback can return to the list once the readback completes.
        val list = tag("chat_list")
        waitUntilMainIdle("Chat list displayed after Back", 10_000) { list.isDisplayed() }
        list.assertIsDisplayed()
        assertMissing(conversation, tag("chat_$CHAT_PERSONAL"))
    }

    @Test
    fun sameChatAnchorInsideLinkedChainConsumesAnchorBeforeExposingOlderThread() {
        openLinkedPeerChat(
            peerContent = "[Jump inside peer](/chats/$CHAT_IN_PROJECT#run-$HISTORY_RUN)",
            expectedPeerText = "Jump inside peer",
            expectedPartial = true,
        )
        text("Jump inside peer", substring = true).performFirstLinkClick()

        val conversation = tag("conversation").assertIsDisplayed()
        val bounds = conversation.bounds()
        val back = PredictiveBackGesture(compose)
        val olderThread = text("Project update", substring = true, useUnmergedTree = true)
        back.start()
        assertEquals(bounds, conversation.bounds())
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
        val conversation = tag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.previewReadOnlyUnderlay(conversation, "Project update")
        back.commit()
        awaitText("Project update", partial = true)
    }

    private fun openChatActionDuringBackFromMatch(action: String): PredictiveBackGesture {
        val back = openFindMatch()
        tag("conversation_find_hit").assertIsDisplayed()
        back.drag()
        // Predictive drag shifts the trailing actions button off-viewport on a 400dp screen;
        // invoke its semantics action directly to test retiring an in-progress drag mid-gesture.
        desc("Chat actions").performSemanticsAction(SemanticsActions.OnClick)
        text(action).performClick()
        return back
    }

    private fun assertBackFromMatchReturnsToResults(back: PredictiveBackGesture) {
        tag("conversation").assertIsDisplayed()
        back.dragCommit()
        tag("conversation_find_query").assertTextContains("checklist")
    }

    private fun openFindMatch(): PredictiveBackGesture {
        app.fixture.historyReply = "Launch checklist"
        val back = startBack()
        text("Personal chat").performClick()
        awaitText("Launch checklist")
        desc("Chat actions").performClick()
        text("Find messages").performClick()
        tag("conversation_find_query").performTextReplacement("checklist")
        waitExists(hasFindMatchCount(1))
        node(hasText("Launch checklist", substring = true) and hasClickAction()).performClick()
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
        text("Personal chat").performClick()
        awaitText(linkLabel, partial = true)
        text(linkLabel, substring = true).performFirstLinkClick()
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
        label: String,
    ): SemanticsNodeInteraction {
        val underlay = text(label, substring = true, useUnmergedTree = true)
        assertSlides(conversation)
        underlay.assertExists()
        text(label, substring = true).assertDoesNotExist()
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

package ai.okou.android

import ai.okou.android.state.WorkspaceTarget
import android.graphics.Insets
import android.view.WindowInsets
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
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
@Config(sdk = [35], qualifiers = "en-rUS-w1000dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SecondaryPageMotionTest : ArtifactCatalogRootTestFixture() {
    private val motion =
        object : MotionDurationScale {
            override var scaleFactor by mutableFloatStateOf(1f)
        }
    override val composeConfig = ComposeUiTestConfig(motion)

    @Test
    fun findSlidesInsideDetailPaneWhileNavigatingAndChangingImeInsets() {
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(historyEventWire(payload = """{"content":"Launch checklist"}""")),
        )
        openPersonalChat("Launch checklist")
        val conversation = tag("conversation")
        val find = tag("conversation_find")
        val chatList = tag("chat_list")
        val listBounds = chatList.getUnclippedBoundsInRoot()
        val paneStart = conversation.getUnclippedBoundsInRoot().left

        desc("Chat actions").performClick()
        val findAction = text("Find messages").assertIsDisplayed()
        checkSlideOverInMotion(
            target = find,
            exitingTag = "conversation",
            settledStart = paneStart,
            push = true,
            imeHeight = 210.dp,
            list = chatList,
            listBounds = listBounds,
        ) {
            findAction.performClick()
        }
        val query = tag("conversation_find_query")
        query.performTextReplacement("checklist")
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
        checkSlideOverInMotion(
            target = conversation,
            exitingTag = "conversation_find",
            settledStart = paneStart,
            push = true,
            imeHeight = 0.dp,
            list = chatList,
            listBounds = listBounds,
        ) {
            compose
                .onNode(hasText("Launch checklist", substring = true) and hasClickAction())
                .performClick()
        }
        checkSlideOverInMotion(
            target = find,
            exitingTag = "conversation",
            settledStart = paneStart,
            push = false,
            list = chatList,
            listBounds = listBounds,
            onMidMotion = {
                val backBounds =
                    compose
                        .onAllNodesWithContentDescription("Back", useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .map { it.boundsInRoot.left }
                assertEquals(
                    "Expected departing match conversation and entering Find to both keep Back " +
                        "buttons during exit, saw $backBounds",
                    2,
                    backBounds.size,
                )
            },
        ) {
            desc("Back").performClick()
        }
        query.assertTextContains("checklist")
        checkSlideOverInMotion(
            target = conversation,
            exitingTag = "conversation_find",
            settledStart = paneStart,
            push = false,
            list = chatList,
            listBounds = listBounds,
        ) {
            desc("Back").performClick()
        }
        assertEquals(listBounds, chatList.getUnclippedBoundsInRoot())
    }

    @Test
    fun contextualChatLinkMovesInsideDetailPaneAndReversesMidFlight() {
        app.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        openPersonalChat("Project update", partial = true)
        val chatList = tag("chat_list")
        val listBounds = chatList.getUnclippedBoundsInRoot()
        val conversation = tag("conversation")
        val paneStart = conversation.getUnclippedBoundsInRoot().left
        val detailTitle = !hasAnyAncestor(hasTestTag("chat_list"))

        compose.runWithManualClock {
            text("Project update", substring = true).performFirstLinkClick()
            compose.mainClock.advanceTimeBy(140)
            val enteringLeft = conversation.getUnclippedBoundsInRoot().left
            assertTrue(
                "Expected linked chat to slide from right of $paneStart, saw $enteringLeft",
                enteringLeft > paneStart,
            )
            assertEquals(listBounds, chatList.getUnclippedBoundsInRoot())

            desc("Back").performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeBy(250)
        }
        compose.onNode(hasText("Personal chat") and detailTitle).assertIsDisplayed()
        awaitText("Project update", partial = true)
        assertEquals(listBounds, chatList.getUnclippedBoundsInRoot())
    }

    @Test
    fun cyclicConversationLinkPushesPopsAndClearsOntoSameChatWithoutCrash() {
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    thread = CHAT_PERSONAL,
                    payload = """{"content":"[Open project chat](/chats/$CHAT_IN_PROJECT)"}""",
                ),
            ),
        )
        app.fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            listOf(
                historyEventWire(
                    thread = CHAT_IN_PROJECT,
                    payload = """{"content":"[Return to personal](/chats/$CHAT_PERSONAL)"}""",
                ),
            ),
        )
        openPersonalChat("Open project chat", partial = true)
        val chatList = tag("chat_list")
        val listBounds = chatList.getUnclippedBoundsInRoot()
        val conversation = tag("conversation")
        val paneStart = conversation.getUnclippedBoundsInRoot().left

        fun checkConversationSlide(push: Boolean, navigate: () -> Unit) {
            compose.runWithManualClock {
                navigate()
                compose.mainClock.advanceTimeBy(48)
                val activeLeft = conversation.getUnclippedBoundsInRoot().left
                val allLefts =
                    compose
                        .onAllNodesWithTag("conversation", useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .map { with(compose.density) { it.positionInRoot.x.toDp() } }
                assertEquals(
                    "Expected entering and exiting conversation nodes, saw $allLefts",
                    2,
                    allLefts.size,
                )
                val exitingLeft = allLefts.first { it != activeLeft }
                if (push) {
                    assertTrue(
                        "Expected pushed chat to enter right of $paneStart, saw $activeLeft",
                        activeLeft > paneStart,
                    )
                    assertTrue(
                        "Expected departing chat underlay to parallax left of $paneStart, saw $exitingLeft",
                        exitingLeft < paneStart,
                    )
                } else {
                    assertTrue(
                        "Expected returning chat underlay to parallax from left of $paneStart, saw $activeLeft",
                        activeLeft < paneStart,
                    )
                    assertTrue(
                        "Expected exiting chat to slide right of $paneStart, saw $exitingLeft",
                        exitingLeft > paneStart,
                    )
                }
                assertEquals(listBounds, chatList.getUnclippedBoundsInRoot())
                compose.mainClock.advanceTimeBy(300)
            }
            conversation.assertIsDisplayed()
            assertEquals(paneStart.value, conversation.getUnclippedBoundsInRoot().left.value, 1f)
        }

        checkConversationSlide(push = true) {
            text("Open project chat", substring = true).performFirstLinkClick()
        }
        awaitText("Return to personal", partial = true)

        checkConversationSlide(push = true) {
            text("Return to personal", substring = true).performFirstLinkClick()
        }
        awaitText("Open project chat", partial = true)

        // Popping from cyclic Chat A -> Chat B must run a strict prefix Pop back to Chat B.
        checkConversationSlide(push = false) { desc("Back").performClick() }
        awaitText("Return to personal", partial = true)

        // Enter cyclic Chat A again, then click Chat A directly in the sidebar so the link stack
        // clears onto the same thread without colliding in SaveableStateHolder.
        text("Return to personal", substring = true).performFirstLinkClick()
        awaitText("Open project chat", partial = true)
        compose
            .onNode(hasText("Personal chat") and hasAnyAncestor(hasTestTag("chat_list")))
            .performClick()
        awaitText("Open project chat", partial = true)
        desc("Back").assertDoesNotExist()
        assertEquals(listBounds, chatList.getUnclippedBoundsInRoot())
    }

    @Test
    fun rapidFindMatchToResourcesNavigationDoesNotCollideInSaveableStateHolder() {
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(historyEventWire(payload = """{"content":"Launch checklist"}""")),
        )
        openPersonalChat("Launch checklist")

        desc("Chat actions").performClick()
        val findAction = text("Find messages").assertIsDisplayed()
        compose.runWithManualClock {
            findAction.performClick()
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose
                    .onAllNodesWithTag("conversation_find_query")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            tag("conversation_find_query").performTextReplacement("checklist")
            val match = hasText("Launch checklist", substring = true) and hasClickAction()
            // Find runs on IO. Let frames render its result without finishing the chat's exit.
            motion.scaleFactor = Float.MAX_VALUE
            try {
                compose.waitUntil("clickable Find result", 5_000) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.onAllNodes(match).fetchSemanticsNodes().size == 1
                }
            } finally {
                motion.scaleFactor = 1f
            }
            // Confirm base conversation is still mounted mid-exit before interrupting into the
            // match and then immediately into Chat resources without letting transitions settle.
            assertEquals(
                1,
                compose
                    .onAllNodesWithTag("conversation", useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .size,
            )
            compose.onNode(match).performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose
                    .onAllNodesWithContentDescription("Chat actions")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            desc("Chat actions").performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodes(hasText("Chat resources")).fetchSemanticsNodes().isNotEmpty()
            }
            text("Chat resources").performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeBy(300)
        }
        tag("chat_artifact_resources").assertIsDisplayed()
    }

    @Test
    fun wideArtifactSourceChatKeepsBackControlWhileExiting() {
        openHubSummary()
        awaitSource()
        tag("artifact_source_conversation").performClick()
        val backToPreview = desc("Back to artifact preview").assertIsDisplayed()

        duringExit(trigger = { backToPreview.performClick() }) {
            desc("Back to artifact preview", useUnmergedTree = true).assertExists()
        }
        awaitSource()
        tag("conversation").assertDoesNotExist()
    }

    @Test
    fun shareOnEnteringWideChatDoesNotMirrorIntoExitingChat() {
        app.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        app.fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            listOf(
                historyEventWire(
                    thread = CHAT_IN_PROJECT,
                    payload = """{"content":"Peer transcript"}""",
                ),
            ),
        )
        openPersonalChat("Project update", partial = true)
        text("Project update", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")

        duringExit(trigger = { desc("Back").performClick() }) {
            compose.runOnIdle { assertTrue(ready.chats.shareConversation(CHAT_PERSONAL)) }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertEquals(
                1,
                compose
                    .onAllNodesWithTag("conversation_share_preview", useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .size,
            )
        }
        tag("conversation_share_preview").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun phoneHubArtifactKeepsPreviewAndScopeTitleWhileExiting() {
        val fixture = openHubSummary(filter = "Files")
        val body = fixture.summaryBody.lineSequence().first().substringAfter(". ")
        awaitText(body, partial = true)
        tag("artifact_preview_scope_title").assertTextEquals("Files")

        duringExit(trigger = { desc("Back to artifacts").performClick() }) {
            text(body, substring = true, useUnmergedTree = true).assertExists()
            tag("artifact_preview_scope_title", useUnmergedTree = true).assertTextEquals("Files")
        }
        text(fixture.summary.title).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun phoneHubArtifactReopenedMidExitStillSavesStateAcrossSourceReturn() {
        val longBody = (1..40).joinToString("\n\n") { "Section $it: launch readiness note" }
        val fixture = openHubSummary {
            val respond = app.fixture.commandResponse
            app.fixture.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/markdown; charset=utf-8")
                        .setBody(longBody)
                } else respond(request)
            }
        }
        awaitText("Section 1: launch readiness note", partial = true)

        // Reopen the same artifact before the phone Pop exit finishes so SaveableStateProvider
        // stays mounted; clearArtifactSelection must not have detached its registry prematurely.
        duringExit(trigger = { desc("Back to artifacts").performClick() }) {
            text(fixture.summary.title).performSemanticsAction(SemanticsActions.OnClick)
        }
        awaitText("Section 1: launch readiness note", partial = true)
        val scroll =
            compose.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                    hasAnyDescendant(hasTestTag("artifact_preview_surface")),
            )
        fun scrollOffset(): Float =
            scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        scroll.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 56f)) }
        val scrolledOffset = scrollOffset()
        assertTrue("Expected artifact preview to scroll, saw $scrolledOffset", scrolledOffset > 0f)

        tag("artifact_source_conversation").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        desc("Back to artifact preview").performClick()
        awaitText("Section 1: launch readiness note", partial = true)
        assertEquals(scrolledOffset, scrollOffset(), 1f)
    }

    private fun tag(tag: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithTag(tag, useUnmergedTree = useUnmergedTree)

    private fun desc(label: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithContentDescription(label, useUnmergedTree = useUnmergedTree)

    private fun text(label: String, substring: Boolean = false, useUnmergedTree: Boolean = false) =
        compose.onNodeWithText(label, substring = substring, useUnmergedTree = useUnmergedTree)

    private fun openPersonalChat(expectedText: String, partial: Boolean = false) {
        app.responseGate.countDown()
        awaitText("Personal chat")
        text("Personal chat").performClick()
        awaitText(expectedText, partial = partial)
    }

    private fun openHubSummary(
        filter: String? = null,
        configure: () -> Unit = {},
    ): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        configure()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        if (filter != null) {
            selectArtifactFilter(filter)
            awaitText(fixture.summary.title)
        }
        text(fixture.summary.title).performClick()
        return fixture
    }

    private fun duringExit(trigger: () -> Unit, atMidExit: () -> Unit) =
        compose.runWithManualClock {
            trigger()
            compose.mainClock.advanceTimeBy(80)
            atMidExit()
            compose.mainClock.advanceTimeBy(250)
        }

    private fun checkSlideOverInMotion(
        target: SemanticsNodeInteraction,
        exitingTag: String,
        settledStart: Dp,
        push: Boolean,
        imeHeight: Dp? = null,
        list: SemanticsNodeInteraction,
        listBounds: DpRect,
        onMidMotion: () -> Unit = {},
        navigate: () -> Unit,
    ) {
        compose.runWithManualClock {
            navigate()
            compose.mainClock.advanceTimeBy(48)
            if (imeHeight != null) {
                val height = with(compose.density) { imeHeight.roundToPx() }
                compose.runOnIdle {
                    val ime = WindowInsets.Type.ime()
                    compose.activity.window.decorView.dispatchApplyWindowInsets(
                        WindowInsets.Builder()
                            .setInsets(ime, Insets.of(0, 0, 0, height))
                            .setVisible(ime, height > 0)
                            .build(),
                    )
                }
                compose.mainClock.advanceTimeByFrame()
            }
            val targetLeft = target.getUnclippedBoundsInRoot().left
            val exitingLeft =
                tag(exitingTag, useUnmergedTree = true).getUnclippedBoundsInRoot().left
            if (push) {
                assertTrue(
                    "Expected pushed page to enter right of $settledStart, saw $targetLeft",
                    targetLeft > settledStart,
                )
                assertTrue(
                    "Expected departing underlay to parallax left of $settledStart, " +
                        "saw $exitingLeft",
                    exitingLeft < settledStart,
                )
            } else {
                assertTrue(
                    "Expected returning underlay to parallax from left of $settledStart, " +
                        "saw $targetLeft",
                    targetLeft < settledStart,
                )
                assertTrue(
                    "Expected exiting page to slide right of $settledStart, saw $exitingLeft",
                    exitingLeft > settledStart,
                )
            }
            val currentList = list.getUnclippedBoundsInRoot()
            assertEquals(listBounds.left, currentList.left)
            assertEquals(listBounds.right, currentList.right)
            assertEquals(listBounds.top, currentList.top)
            onMidMotion()
            compose.mainClock.advanceTimeBy(300)
        }
        target.assertIsDisplayed()
        assertEquals(settledStart.value, target.getUnclippedBoundsInRoot().left.value, 1f)
    }
}

internal class SecondaryPageDirectionTest {
    private val original = WorkspaceTarget.Chat("original")
    private val peer = WorkspaceTarget.Chat("peer")

    @Test
    fun contextualLinksPushAndPopAfterTheReturnHistoryReachesItsLimit() {
        val origin = main(original, linkDepth = 16)
        assertPushPop(origin, main(peer, linkDepth = 17), stackDriven = false)
        assertInPlace(origin, main(peer, linkGeneration = 1))
        assertNull(
            workspaceDetailTransition(
                origin,
                main(peer, linkGeneration = 1),
                WorkspacePageDirection.Pop,
            ),
        )
    }

    @Test
    fun peerSelectionAnchorAndComposerHandoffUpdateInPlace() {
        val origin = main(original)
        assertInPlace(origin, main(peer), main(original, linkDepth = 1))
        assertNull(
            workspaceDetailTransition(
                origin,
                main(original, linkDepth = 1),
                WorkspacePageDirection.Push,
            ),
        )
        val draft = main(WorkspaceTarget.NewChat(null), composerKey = "draft")
        val confirmed = main(original, composerKey = "draft")
        assertEquals(draft.key, confirmed.key)
        assertInPlace(draft, confirmed)
    }

    @Test
    fun anImagePreviewUsesViewerMotionOnlyAgainstItsOpeningConversation() {
        val chat = main(original)
        val image = chat.inlineArtifact("image", stateKey = "preview", opensImage = true)
        assertPushPop(chat, image, WorkspacePageMotion.ImageViewer)
        assertInPlace(image, main(peer))
    }

    private fun assertPushPop(
        from: WorkspaceDetailRoute,
        to: WorkspaceDetailRoute,
        motion: WorkspacePageMotion = WorkspacePageMotion.Standard,
        stackDriven: Boolean = true,
    ) {
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push, motion),
            workspaceDetailTransition(
                from,
                to,
                if (stackDriven) WorkspacePageDirection.Push else null,
            ),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop, motion),
            workspaceDetailTransition(
                to,
                from,
                if (stackDriven) WorkspacePageDirection.Pop else null,
            ),
        )
    }

    private fun assertInPlace(
        from: WorkspaceDetailRoute,
        vararg destinations: WorkspaceDetailRoute,
    ) {
        destinations.forEach { destination ->
            assertNull(
                "Expected in-place transition from $from to $destination",
                workspaceDetailTransition(from, destination, null),
            )
        }
    }

    private fun WorkspaceDetailRoute.inlineArtifact(
        link: String,
        stateKey: String = "chat-artifact-link:$link",
        opensImage: Boolean = false,
    ) =
        copy(
            page =
                WorkspaceDetailPage.InlineArtifact(
                    stateKey = stateKey,
                    link = link,
                    opensImage = opensImage,
                ),
        )

    private fun main(
        target: WorkspaceTarget,
        linkDepth: Int = 0,
        linkGeneration: Int = 0,
        composerKey: String? = target.toString(),
    ) =
        WorkspaceDetailRoute(
            WorkspaceDetailPage.Main(target, composerKey),
            linkDepth,
            linkGeneration,
        )
}

package ai.okou.android

import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.state.WorkspaceTarget
import android.graphics.Insets
import android.view.WindowInsets
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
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
import androidx.compose.ui.test.isPopup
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
    @Test
    fun findSlidesInsideDetailPaneWhileNavigatingAndChangingImeInsets() {
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(payload = """{"content":"Launch checklist"}"""),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Launch checklist")
        val conversation = compose.onNodeWithTag("conversation")
        val find = compose.onNodeWithTag("conversation_find")
        val chatList = compose.onNodeWithTag("chat_list")
        val listBounds = chatList.getUnclippedBoundsInRoot()
        val paneStart = conversation.getUnclippedBoundsInRoot().left

        compose.onNodeWithContentDescription("Chat actions").performClick()
        val findAction = compose.onNodeWithText("Find messages").assertIsDisplayed()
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
        val query = compose.onNodeWithTag("conversation_find_query")
        query.performTextReplacement("checklist")
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
        checkSlideOverInMotion(
            target = conversation,
            exitingTag = "conversation_find",
            settledStart = paneStart,
            push = false,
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
            push = true,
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
            compose.onNodeWithContentDescription("Back").performClick()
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
            compose.onNodeWithContentDescription("Back").performClick()
        }
        assertEquals(listBounds, chatList.getUnclippedBoundsInRoot())
    }

    @Test
    fun contextualChatLinkMovesInsideDetailPaneAndReversesMidFlight() {
        app.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Project update", partial = true)
        val chatList = compose.onNodeWithTag("chat_list")
        val listBounds = chatList.getUnclippedBoundsInRoot()
        val conversation = compose.onNodeWithTag("conversation")
        val paneStart = conversation.getUnclippedBoundsInRoot().left
        val detailTitle = !hasAnyAncestor(hasTestTag("chat_list"))

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("Project update", substring = true).performFirstLinkClick()
            compose.mainClock.advanceTimeBy(140)
            val enteringLeft = conversation.getUnclippedBoundsInRoot().left
            assertTrue(
                "Expected linked chat to slide from right of $paneStart, saw $enteringLeft",
                enteringLeft > paneStart,
            )
            assertEquals(listBounds, chatList.getUnclippedBoundsInRoot())

            compose
                .onNodeWithContentDescription("Back")
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeBy(250)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNode(hasText("Personal chat") and detailTitle).assertIsDisplayed()
        awaitText("Project update", partial = true)
        assertEquals(listBounds, chatList.getUnclippedBoundsInRoot())
    }

    @Test
    fun wideArtifactSourceChatKeepsBackControlWhileExiting() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitSource()
        compose.onNodeWithTag("artifact_source_conversation").performClick()
        val backToPreview = compose.onNodeWithContentDescription("Back to artifact preview")
        backToPreview.assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        try {
            backToPreview.performClick()
            compose.mainClock.advanceTimeBy(80)
            compose
                .onNodeWithContentDescription("Back to artifact preview", useUnmergedTree = true)
                .assertExists()
            compose.mainClock.advanceTimeBy(250)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        awaitSource()
        compose.onNodeWithTag("conversation").assertDoesNotExist()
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
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Project update", partial = true)
        compose.onNodeWithText("Project update", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription("Back").performClick()
            compose.mainClock.advanceTimeBy(80)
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
            compose.mainClock.advanceTimeBy(250)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag("conversation_share_preview").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun phoneHubArtifactKeepsPreviewAndScopeTitleWhileExiting() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithTag("artifact_type_filter").performClick()
        compose.onNode(hasText("Files") and hasAnyAncestor(isPopup())).performClick()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        val body = fixture.summaryBody.lineSequence().first().substringAfter(". ")
        awaitText(body, partial = true)
        compose.onNodeWithTag("artifact_preview_scope_title").assertTextEquals("Files")

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription("Back to artifacts").performClick()
            compose.mainClock.advanceTimeBy(80)
            compose.onNodeWithText(body, substring = true, useUnmergedTree = true).assertExists()
            compose
                .onNodeWithTag("artifact_preview_scope_title", useUnmergedTree = true)
                .assertTextEquals("Files")
            compose.mainClock.advanceTimeBy(250)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithText(fixture.summary.title).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun phoneHubArtifactReopenedMidExitStillSavesStateAcrossSourceReturn() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val respond = app.fixture.commandResponse
        val longBody = (1..40).joinToString("\n\n") { "Section $it: launch readiness note" }
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/markdown; charset=utf-8")
                    .setBody(longBody)
            } else respond(request)
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitText("Section 1: launch readiness note", partial = true)

        // Reopen the same artifact before the phone Pop exit finishes so SaveableStateProvider
        // stays mounted; clearArtifactSelection must not have detached its registry prematurely.
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription("Back to artifacts").performClick()
            compose.mainClock.advanceTimeBy(80)
            compose
                .onNodeWithText(fixture.summary.title)
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeBy(250)
        } finally {
            compose.mainClock.autoAdvance = true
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

        compose.onNodeWithTag("artifact_source_conversation").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        awaitText("Section 1: launch readiness note", partial = true)
        assertEquals(scrolledOffset, scrollOffset(), 1f)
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
        compose.mainClock.autoAdvance = false
        try {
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
                compose
                    .onNodeWithTag(exitingTag, useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
                    .left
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
        } finally {
            compose.mainClock.autoAdvance = true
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
        val destination = main(peer, linkDepth = 17)
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspaceDetailTransition(origin, destination),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspaceDetailTransition(destination, origin),
        )
        assertNull(workspaceDetailTransition(origin, main(peer, linkGeneration = 1)))
    }

    @Test
    fun peerSelectionAnchorAndComposerHandoffUpdateInPlace() {
        val origin = main(original)
        assertNull(workspaceDetailTransition(origin, main(peer)))
        assertNull(workspaceDetailTransition(origin, main(original, linkDepth = 1)))
        val draft = main(WorkspaceTarget.NewChat(null), composerKey = "draft")
        val confirmed = main(original, composerKey = "draft")
        assertEquals(draft.key, confirmed.key)
        assertNull(workspaceDetailTransition(draft, confirmed))
    }

    @Test
    fun anImagePreviewUsesViewerMotionOnlyAgainstItsOpeningConversation() {
        val chat = main(original)
        val image =
            chat.copy(
                page =
                    WorkspaceDetailPage.InlineArtifact(
                        "preview",
                        chat.key,
                        link = "image",
                        opensImage = true,
                    ),
            )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push, WorkspacePageMotion.ImageViewer),
            workspaceDetailTransition(chat, image),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop, WorkspacePageMotion.ImageViewer),
            workspaceDetailTransition(image, chat),
        )
        assertNull(workspaceDetailTransition(image, main(peer)))
    }

    @Test
    fun conversationUsesStandardMotionForFindAndResources() {
        val conversation = main(original)
        val find =
            conversation.copy(
                page =
                    WorkspaceDetailPage.Find(
                        ConversationFindVisit(
                            null,
                            emptyList(),
                            false,
                            false,
                            threadId = original.id,
                        ),
                    ),
            )
        val resources = conversation.copy(page = WorkspaceDetailPage.Resources(original.id))
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspaceDetailTransition(conversation, find),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspaceDetailTransition(find, conversation),
        )
        assertNull(workspaceDetailTransition(find, main(peer)))
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspaceDetailTransition(conversation, resources),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspaceDetailTransition(resources, conversation),
        )
    }

    @Test
    fun inlineArtifactTransitionsWithItsOwnerOnlyAndUpdatesDirectlyOnPeerSwitches() {
        val chat = main(original, composerKey = "composer:original")
        val inline =
            chat.copy(
                page =
                    WorkspaceDetailPage.InlineArtifact(
                        "chat-artifact-link:artifact-1",
                        ownerKey = "composer:original",
                        link = "artifact-1",
                    ),
            )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspaceDetailTransition(chat, inline),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspaceDetailTransition(inline, chat),
        )
        assertNull(
            workspaceDetailTransition(
                inline,
                main(WorkspaceTarget.ForYou, composerKey = null),
            ),
        )
        assertNull(
            workspaceDetailTransition(
                inline,
                main(WorkspaceTarget.NewChat(null), composerKey = "composer:new:"),
            ),
        )
        assertNull(
            workspaceDetailTransition(
                inline,
                main(peer, composerKey = "composer:peer"),
            ),
        )

        val draft = main(WorkspaceTarget.NewChat(null), composerKey = "composer:draft")
        val draftInline =
            draft.copy(
                page =
                    WorkspaceDetailPage.InlineArtifact(
                        "chat-artifact-link:attachment-1",
                        ownerKey = "composer:draft",
                        link = "attachment-1",
                    ),
            )
        val promoted = main(original, composerKey = "composer:draft")
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspaceDetailTransition(draft, draftInline),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspaceDetailTransition(draftInline, promoted),
        )

        val forYou = main(WorkspaceTarget.ForYou, composerKey = null)
        val forYouInline =
            forYou.copy(
                page =
                    WorkspaceDetailPage.InlineArtifact(
                        "chat-artifact-link:attachment-2",
                        ownerKey = forYou.page,
                        link = "attachment-2",
                    ),
            )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspaceDetailTransition(forYou, forYouInline),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspaceDetailTransition(forYouInline, forYou),
        )
        assertNull(
            workspaceDetailTransition(
                forYouInline,
                main(WorkspaceTarget.NewChat(null), composerKey = "composer:new:"),
            ),
        )
    }

    @Test
    fun fullCodeAndContextualOriginsPushAndPop() {
        val chat = main(original)
        val fullCode =
            chat.copy(
                page =
                    WorkspaceDetailPage.FullCode(
                        ConversationCodeVisit(
                            original.id,
                            ConversationCodeTarget("msg-1", 0, "0"),
                            null,
                            0,
                        ),
                    ),
            )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspaceDetailTransition(chat, fullCode),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspaceDetailTransition(fullCode, chat),
        )

        val forYou = main(WorkspaceTarget.ForYou, composerKey = null)
        val fromForYou = chat.copy(origin = WorkspaceDetailOrigin.ForYou)
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspaceDetailTransition(forYou, fromForYou),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspaceDetailTransition(fromForYou, forYou),
        )

        val hubArtifact =
            WorkspaceDetailRoute(WorkspaceDetailPage.Hub(HubDetailKind.Artifact), 0, 0)
        val fromHubArtifact = chat.copy(origin = WorkspaceDetailOrigin.HubArtifact)
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspaceDetailTransition(hubArtifact, fromHubArtifact),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspaceDetailTransition(fromHubArtifact, hubArtifact),
        )

        val recoveryDraft =
            main(WorkspaceTarget.NewChat(null), composerKey = "composer:new:")
                .copy(origin = WorkspaceDetailOrigin.Recovery(original))
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspaceDetailTransition(chat, recoveryDraft),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspaceDetailTransition(recoveryDraft, chat),
        )
    }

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

package ai.okou.android

import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.width
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import java.util.concurrent.CopyOnWriteArrayList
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
internal class SecondaryPredictiveBackRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun resourcePreviewPopsThroughItsListBeforeReturningToConversation() {
        val fixture = installResourcesFixture()
        awaitAndClick(fixture.summary.title)
        val previewBack = desc("Back to chat resources").assertIsDisplayed()
        val body = fixture.summaryBody.lineSequence().first().substringAfter(". ")
        awaitText(body, partial = true)
        val back = PredictiveBackGesture(compose)
        back.assertSlides(previewBack)
        assertUnderlay("chat_resources_list")
        compose.mainClock.autoAdvance = false
        try {
            back.commit()
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("chat_resources_list").fetchSemanticsNodes().isNotEmpty()
            }
            text(body, substring = true, useUnmergedTree = true).assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        text(body, substring = true, useUnmergedTree = true).assertDoesNotExist()
        val resources = tag("chat_artifact_resources").assertIsDisplayed()
        awaitText(fixture.summary.title)
        back.assertSlides(resources)
        assertUnderlay("conversation")
        back.commit()
        tag("conversation").assertIsDisplayed()
    }

    @Test
    fun inlineArtifactReturnsToItsConversation() {
        val fixture = openInlineSummary()
        val preview = tag("artifact_preview_surface")
        val back = PredictiveBackGesture(compose)
        val bounds = preview.bounds()
        back.assertSlides(preview)
        assertUnderlay("conversation")
        back.cancel()
        assertEquals(bounds, preview.bounds())
        tag("conversation", useUnmergedTree = true).assertDoesNotExist()
        back.assertSlides(preview)
        back.commit()
        tag("conversation").assertIsDisplayed()
        text(fixture.summary.title).assertIsDisplayed()
    }

    @Test
    fun phoneFullCodeReturnsToTheConversation() {
        val code = openFullCode()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(code)
        assertUnderlay("conversation")
        back.commit()
        awaitText("View full code")
        code.assertDoesNotExist()
    }

    @Test
    fun imeInsetsPauseTheFullCodePreviewButAllowDeliveredBack() {
        val code = openFullCode()
        compose.runOnIdle {
            val ime = WindowInsets.Type.ime()
            compose.activity.window.decorView.dispatchApplyWindowInsets(
                WindowInsets.Builder()
                    .setVisible(ime, true)
                    .setInsets(ime, Insets.of(0, 0, 0, 240))
                    .build(),
            )
        }
        val bounds = code.bounds()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, code.bounds())
        back.commit()
        tag("conversation").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideFullCodeMovesOnlyTheDetailPane() {
        val code = openFullCode()
        val list = tag("chat_list")
        val startBounds = list.bounds()
        val detailBounds = code.bounds()
        val detailClippedLeft = code.fetchSemanticsNode().boundsInRoot.left
        val back = PredictiveBackGesture(compose)
        back.assertSlides(code, NavigationEvent.EDGE_RIGHT)
        assertTrue(code.fetchSemanticsNode().boundsInRoot.left >= detailClippedLeft)
        assertEquals(startBounds, list.bounds())
        back.cancel()
        assertEquals(detailBounds, code.bounds())
        back.assertSlides(code)
        back.commit()
        awaitText("View full code")
        assertEquals(startBounds, list.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun expandedFullCodeKeepsItsExitAfterPredictiveBackCommits() {
        val code = openFullCode()
        val list = tag("chat_list")
        val listBounds = list.bounds()
        desc("Expand code viewer").performClick()
        list.assertDoesNotExist()
        val expanded = code.bounds()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(code)
        back.cancel()
        assertEquals(expanded, code.bounds())
        back.assertSlides(code, progress = 0.5f)
        assertUnderlay("conversation")
        val listRow =
            compose.onNode(hasText("Personal chat") and hasAnyAncestor(hasTestTag("chat_list")))
        compose.mainClock.autoAdvance = false
        try {
            back.commit()
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("chat_list").fetchSemanticsNodes().isNotEmpty()
            }
            code.assertDoesNotExist()
            // The list is already live and parallaxing back to rest beneath the finishing exit.
            val finishingBounds = list.bounds()
            assertParallax(
                listBounds,
                finishingBounds,
                "Expected returning list underlay to parallax from left of $listBounds within 25%, saw $finishingBounds",
                (listBounds.left - finishingBounds.left).value in
                    1f..(expanded.width.value * 0.255f),
            )
            val exitingCode = tag("conversation_full_code", useUnmergedTree = true).bounds()
            assertTrue(
                "Expected exiting code viewer to keep sliding right past $expanded, saw $exitingCode",
                exitingCode.left > expanded.left,
            )
            val finishing = listRow.captureToImage().toPixelMap()
            compose.mainClock.advanceTimeBy(250)
            assertEquals(listBounds, list.bounds())
            val settled = listRow.captureToImage().toPixelMap()
            assertTrue(
                "Expected the returning list to be visible beneath the exit layer",
                (0 until settled.height step 4).any { y ->
                    (0 until settled.width step 4).any { x -> finishing[x, y] != settled[x, y] }
                },
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
        awaitText("View full code")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun settingsBackRevealsTheWideCodeReader() {
        openFullCode()
        assertSettingsBackRevealsWidePane("conversation_full_code")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun settingsBackRevealsWideChatResources() {
        val fixture = installResourcesFixture()
        awaitText(fixture.summary.title)
        assertSettingsBackRevealsWidePane("chat_artifact_resources")
        awaitText(fixture.summary.title)
    }

    @Test
    fun backDragPausesTheResourceVideoAndCancellationDoesNotRestartIt() {
        val players = openResourceVideo()
        compose.waitUntil(10_000) { compose.runOnIdle { players.current?.isPlaying == true } }
        val player = checkNotNull(players.current)
        val back = PredictiveBackGesture(compose)
        back.assertSlides(tag("artifact_preview_surface"))
        compose.runOnIdle { assertTrue(!player.playWhenReady && !player.released) }
        back.cancel()
        compose.runOnIdle { assertTrue(!player.playWhenReady && players.current === player) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun settingsBackRevealsWideResourceVideoWithoutPreparingItBeforeCommit() {
        val players = openResourceVideo()
        compose.runOnIdle {
            checkNotNull(players.current).apply {
                pause()
                seekTo(3_750L)
            }
        }
        compose.openChatListSettings()
        val settings = text("Settings").assertIsDisplayed()
        val prepared = compose.runOnIdle {
            assertNull(players.current)
            players.created.size
        }
        val back = PredictiveBackGesture(compose)
        back.assertSlides(settings)
        desc("Back to chat resources", useUnmergedTree = true).assertExists()
        compose.runOnIdle { assertEquals(prepared, players.created.size) }
        back.commit()
        compose.waitUntil(10_000) { compose.runOnIdle { players.current != null } }
        assertEquals(3_750L, compose.runOnIdle { players.current?.currentPosition })
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun settingsBackDefersThePresentationLoadUntilCommit() {
        val fixture = installResourcesFixture()
        awaitAndClick(fixture.slides.title)
        compose.waitUntil(10_000) { loadedWebsiteUrl() != null }
        val initialUrl = loadedWebsiteUrl()
        compose.openChatListSettings()
        val settings = text("Settings").assertIsDisplayed()
        assertNull(websiteView())
        val back = PredictiveBackGesture(compose)
        back.assertSlides(settings)
        val presentation =
            compose.onNode(
                hasTestTag("artifact_preview_surface") and
                    hasAnyAncestor(hasContentDescription(fixture.slides.title)),
                useUnmergedTree = true,
            )
        presentation.assertExists()
        assertNull(websiteView())
        back.cancel()
        settings.assertIsDisplayed()
        assertNull(websiteView())
        back.assertSlides(settings)
        presentation.assertExists()
        assertNull(websiteView())
        back.commit()
        // Returning from Settings refreshes the grant and replaces the cached WebView.
        compose.waitUntil(10_000) { loadedWebsiteUrl()?.let { it != initialUrl } == true }
        val web = checkNotNull(websiteView())
        back.start()
        compose.runOnIdle {
            assertEquals(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                web.importantForAccessibility,
            )
        }
        back.cancel()
        assertTrue(web === websiteView())
        compose.runOnIdle {
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, web.importantForAccessibility)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun settingsBackRevealsTheWideInlineArtifact() {
        openInlineSummary()
        assertSettingsBackRevealsWidePane("artifact_preview_surface")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun settingsBackRevealsWideFindWithItsQuery() {
        app.fixture.historyReply = "Launch checklist"
        openChat()
        awaitText("Launch checklist")
        val query = openFindMessages("checklist")
        assertSettingsBackRevealsWidePane("conversation_find")
        query.assertTextContains("checklist")
    }

    private fun assertSettingsBackRevealsWidePane(
        tag: String,
        label: String = "underlay pane",
        checkGoneInSettings: Boolean = true,
        whileDragging: () -> Unit = {},
    ) {
        val pane = tag(tag)
        val bounds = pane.bounds()
        compose.openChatListSettings()
        val settings = text("Settings").assertIsDisplayed()
        if (checkGoneInSettings) pane.assertDoesNotExist()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(settings)
        val revealedBounds = tag(tag, useUnmergedTree = true).bounds()
        assertParallax(
            bounds,
            revealedBounds,
            "Expected $label to parallax left of $bounds, saw $revealedBounds",
        )
        if (checkGoneInSettings) pane.assertDoesNotExist()
        whileDragging()
        back.commit()
        assertEquals(bounds, pane.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun toolbarBackFromExpandedFullCodeAnimatesTheReturningWorkspace() {
        val code = openFullCode()
        val list = tag("chat_list")
        val original = list.bounds()
        desc("Expand code viewer").performClick()
        list.assertDoesNotExist()
        val expanded = code.bounds()
        compose.mainClock.autoAdvance = false
        try {
            compose
                .onNode(
                    hasContentDescription("Back") and
                        hasAnyAncestor(hasTestTag("conversation_full_code")),
                )
                .performClick()
            compose.mainClock.advanceTimeBy(128)
            code.assertDoesNotExist()
            val returningList = list.bounds()
            assertParallax(
                original,
                returningList,
                "Expected returning list underlay to parallax from left of $original, saw $returningList",
            )
            val exitingCode = tag("conversation_full_code", useUnmergedTree = true).bounds()
            assertTrue(
                "Expected exiting code viewer to slide right of $expanded, saw $exitingCode",
                exitingCode.left > expanded.left,
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
        awaitText("View full code")
        assertEquals(original, list.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideSearchOwnsPredictiveBackWithFindResultsAndWithAnOpenMatch() {
        app.fixture.historyReply = "Launch checklist"
        openChat()
        awaitText("Launch checklist")
        val entry = tag("workspace_search_entry")
        val search = tag("chat_search_query")
        val find = tag("conversation_find")
        val back = PredictiveBackGesture(compose)
        entry.performClick()
        search.performTextReplacement("personal")
        val findQuery = openFindMessages("checklist")
        waitUntilMainIdle(10_000) {
            compose.onAllNodes(hasFindMatchCount(1)).fetchSemanticsNodes().isNotEmpty()
        }
        val findBounds = find.bounds()
        val searchBounds = search.bounds()
        back.assertContracts(search)
        assertEquals(findBounds, find.bounds())
        back.cancel()
        assertEquals(searchBounds, search.bounds())
        search.assertTextContains("personal")
        back.assertContracts(search)
        back.commit()
        search.assertDoesNotExist()
        findQuery.assertTextContains("checklist")
        compose
            .onNode(hasText("Launch checklist", substring = true) and hasClickAction())
            .performClick()
        val hit = tag("conversation_find_hit").assertIsDisplayed()
        entry.performClick()
        val hitBounds = hit.bounds()
        back.assertContracts(search)
        assertEquals(hitBounds, hit.bounds())
        back.commit()
        search.assertDoesNotExist()
        hit.assertIsDisplayed()
        back.start()
        back.commit()
        findQuery.assertTextContains("checklist")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun linkedChatPreviewsSourceConversationWithoutMovingTheWideList() {
        val sourceRequests = CopyOnWriteArrayList<String>()
        app.fixture.beforeHistoryResponse = { request ->
            val path = checkNotNull(request.requestUrl).encodedPath
            if (path.startsWith("/api/chat-threads/$CHAT_PERSONAL")) sourceRequests.add(path)
        }
        val catchUp = app.fixture.historyCatchUp
        app.fixture.historyCatchUp = { request ->
            if (CHAT_PERSONAL in request.body.clone().readUtf8()) sourceRequests.add("catch-up")
            catchUp(request)
        }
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
        openChat()
        awaitText("Project update", partial = true)
        val list = tag("chat_list")
        val startBounds = list.bounds()
        text("Project update", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")
        val conversation = tag("conversation")
        val back = PredictiveBackGesture(compose)
        val before = sourceRequests.toList()
        assertTrue(before.isNotEmpty())
        back.assertSlides(conversation)
        val source = text("Project update", substring = true, useUnmergedTree = true).assertExists()
        text("Project update", substring = true).assertDoesNotExist()
        text("Peer transcript").assertIsDisplayed()
        assertEquals(startBounds, list.bounds())
        back.cancel()
        source.assertDoesNotExist()
        assertEquals(before, sourceRequests.toList())
        assertEquals(startBounds, list.bounds())
        back.assertSlides(conversation)
        source.assertExists()
        assertEquals(startBounds, list.bounds())
        back.commit()
        awaitText("Project update", partial = true)
        assertEquals(startBounds, list.bounds())
    }

    @Test
    fun resourcesBackKeepsConversationInlineImagesCacheOnlyUntilCommit() {
        val image = InlineImageFixture(app.fixture)
        val imageSource = "/artifacts/${image.readyReference}"
        image.install(latest = "![${image.readyAlt}]($imageSource)", earlier = false)
        openChat()
        val images = ready.chatArtifacts.inlineImages
        waitUntilMainIdle(8_000) { images.thumbnail(CHAT_PERSONAL, imageSource) != null }
        val beforeImages = image.references.toList()
        desc("Chat actions").performClick()
        text("Chat resources").performClick()
        val resources = tag("chat_artifact_resources").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        val cachedImage =
            compose.onNode(
                hasContentDescription(image.readyAlt) and hasClickAction(),
                useUnmergedTree = true,
            )
        back.assertSlides(resources)
        cachedImage.assertExists()
        compose.runOnIdle { images.invalidate(setOf(CHAT_PERSONAL)) }
        cachedImage.assertDoesNotExist()
        back.cancel()
        resources.assertIsDisplayed()
        assertEquals(beforeImages, image.references.toList())
        back.assertSlides(resources)
        cachedImage.assertDoesNotExist()
        assertEquals(beforeImages, image.references.toList())
        back.commit()
        tag("conversation").assertIsDisplayed()
        waitUntilMainIdle(8_000) { images.thumbnail(CHAT_PERSONAL, imageSource) != null }
        assertTrue(image.references.size > beforeImages.size)
    }

    @Test
    fun sameChatAnchorConsumesBackBeforeThePhonePageMoves() {
        app.fixture.historyReply = "[Jump to reply](/chats/$CHAT_PERSONAL#run-$HISTORY_RUN)"
        openChat()
        awaitText("Jump to reply", partial = true)
        val link = text("Jump to reply", substring = true)
        link.performFirstLinkClick()
        val chat = tag("conversation").assertIsDisplayed()
        val bounds = chat.bounds()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, chat.bounds())
        link.performFirstLinkClick()
        back.commit()
        // Releasing the interrupted gesture must leave both jumps on the stack.
        repeat(2) {
            back.start()
            assertEquals(bounds, chat.bounds())
            back.commit()
            chat.assertIsDisplayed()
        }
        back.assertSlides(chat)
        back.commit()
        tag("chat_list").assertIsDisplayed()
    }

    @Test
    fun artifactSourceChatReturnsToItsHubPreview() {
        val (_, body) = openHubSummarySource(awaitBody = true)
        val chat = tag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(chat)
        text(body, substring = true, useUnmergedTree = true).assertExists()
        text(body, substring = true).assertDoesNotExist()
        back.commit()
        awaitSource()
        chat.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideArtifactSourceBackFromSettingsKeepsTheChatListInTheUnderlay() {
        openHubSummarySource()
        tag("chat_list").assertIsDisplayed()
        assertSettingsBackRevealsWidePane(
            "chat_list",
            "chat list underlay",
            checkGoneInSettings = false,
        ) {
            tag("chat_search", useUnmergedTree = true).assertDoesNotExist()
        }
    }

    private fun tag(tag: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithTag(tag, useUnmergedTree = useUnmergedTree)

    private fun text(label: String, substring: Boolean = false, useUnmergedTree: Boolean = false) =
        compose.onNodeWithText(label, substring = substring, useUnmergedTree = useUnmergedTree)

    private fun desc(label: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithContentDescription(label, useUnmergedTree = useUnmergedTree)

    private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

    private fun awaitAndClick(label: String) {
        awaitText(label)
        text(label).performClick()
    }

    private fun assertUnderlay(tag: String) {
        tag(tag, useUnmergedTree = true).assertExists()
        tag(tag).assertDoesNotExist()
    }

    private fun assertParallax(
        ref: DpRect,
        actual: DpRect,
        msg: String,
        ok: Boolean = actual.left < ref.left,
    ) {
        assertTrue(msg, ok)
        assertEquals(ref.width.value, actual.width.value, 0.5f)
        assertEquals(ref.top, actual.top)
        assertEquals(ref.bottom, actual.bottom)
    }

    private fun installResourcesFixture(includeVideo: Boolean = false) =
        ArtifactApiFixture(app.fixture, includeVideo = includeVideo).apply {
            install()
            app.responseGate.countDown()
            openChatResources(sourceTitle)
        }

    private fun openResourceVideo(): FakeMediaPlayerRegistry {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        awaitAndClick(installResourcesFixture(includeVideo = true).video.title)
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)
        desc("Play").performClick()
        return players
    }

    private fun openInlineSummary() =
        ArtifactApiFixture(app.fixture).apply {
            install()
            installInlineHistory()
            openChat(sourceTitle)
            awaitText(summary.title)
            compose.onNode(hasText(summary.title) and hasClickAction()).performClick()
            awaitText(summaryBody.lineSequence().first().removePrefix("1. "), partial = true)
        }

    private fun openHubSummarySource(awaitBody: Boolean = false): Pair<ArtifactApiFixture, String> {
        val fixture = ArtifactApiFixture(app.fixture).apply { install() }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitAndClick(fixture.summary.title)
        awaitSource()
        val body = fixture.summaryBody.lineSequence().first().substringAfter(". ")
        if (awaitBody) awaitText(body, partial = true)
        tag("artifact_source_conversation").performClick()
        return fixture to body
    }

    private fun openFindMessages(query: String): SemanticsNodeInteraction {
        desc("Chat actions").performClick()
        text("Find messages").performClick()
        return tag("conversation_find_query").apply { performTextReplacement(query) }
    }

    private fun openChat(title: String = "Personal chat") {
        app.responseGate.countDown()
        awaitAndClick(title)
    }

    private fun openFullCode(): SemanticsNodeInteraction {
        app.fixture.historyReply =
            "```kt\n${(1..16).joinToString("\n") { "val item$it = $it" }}\n```"
        openChat()
        awaitAndClick("View full code")
        return tag("conversation_full_code").assertIsDisplayed()
    }
}

internal class PredictiveBackGesture(private val compose: AndroidComposeTestRule<*, MainActivity>) {
    private val input = DirectNavigationEventInput()

    init {
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(input) }
    }

    fun start(edge: Int = NavigationEvent.EDGE_LEFT, progress: Float = 0.8f) {
        compose.runOnIdle {
            input.backStarted(NavigationEvent(swipeEdge = edge))
            input.backProgressed(NavigationEvent(swipeEdge = edge, progress = progress))
        }
    }

    fun assertSlides(
        page: SemanticsNodeInteraction,
        edge: Int = NavigationEvent.EDGE_LEFT,
        progress: Float = 0.8f,
    ) {
        val initial = page.getUnclippedBoundsInRoot()
        start(edge, progress)
        val dragged = page.getUnclippedBoundsInRoot()
        val moved =
            when (edge) {
                NavigationEvent.EDGE_RIGHT -> dragged.left < initial.left
                else -> dragged.left > initial.left
            }
        assertTrue(
            "Expected the current page to slide horizontally from $initial, saw $dragged",
            moved,
        )
        assertEquals(initial.width.value, dragged.width.value, 0.5f)
    }

    fun assertContracts(page: SemanticsNodeInteraction, edge: Int = NavigationEvent.EDGE_LEFT) {
        val initial = page.fetchSemanticsNode().boundsInRoot
        start(edge)
        val dragged = page.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected the search toolbar to contract from $initial, saw $dragged",
            dragged.width < initial.width,
        )
    }

    fun cancel() = compose.runOnIdle { input.backCancelled() }

    fun commit() = compose.runOnIdle { input.backCompleted() }
}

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
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        val previewBack = compose.onNodeWithContentDescription("Back to chat resources")
        previewBack.assertIsDisplayed()
        val body = fixture.summaryBody.lineSequence().first().substringAfter(". ")
        awaitText(body, partial = true)
        val back = PredictiveBackGesture(compose)
        back.assertSlides(previewBack)
        compose.onNodeWithTag("chat_resources_list", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("chat_resources_list").assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        try {
            back.commit()
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("chat_resources_list").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(body, substring = true, useUnmergedTree = true).assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithText(body, substring = true, useUnmergedTree = true).assertDoesNotExist()
        val resources = compose.onNodeWithTag("chat_artifact_resources").assertIsDisplayed()
        awaitText(fixture.summary.title)
        back.assertSlides(resources)
        compose.onNodeWithTag("conversation", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("conversation").assertDoesNotExist()
        back.commit()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
    }

    @Test
    fun inlineArtifactReturnsToItsConversation() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        fixture.installInlineHistory()
        openChat(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        compose.onNode(hasText(fixture.summary.title) and hasClickAction()).performClick()

        awaitText(fixture.summaryBody.lineSequence().first().removePrefix("1. "), partial = true)
        val preview = compose.onNodeWithTag("artifact_preview_surface")
        val back = PredictiveBackGesture(compose)
        val bounds = preview.getUnclippedBoundsInRoot()
        back.assertSlides(preview)
        compose.onNodeWithTag("conversation", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("conversation").assertDoesNotExist()
        back.cancel()
        assertEquals(bounds, preview.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("conversation", useUnmergedTree = true).assertDoesNotExist()
        back.assertSlides(preview)
        back.commit()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        compose.onNodeWithText(fixture.summary.title).assertIsDisplayed()
    }

    @Test
    fun phoneFullCodeReturnsToTheConversation() {
        val code = openFullCode()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(code)
        compose.onNodeWithTag("conversation", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("conversation").assertDoesNotExist()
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
        val bounds = code.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, code.getUnclippedBoundsInRoot())
        back.commit()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideFullCodeMovesOnlyTheDetailPane() {
        val code = openFullCode()
        val list = compose.onNodeWithTag("chat_list")
        val startBounds = list.getUnclippedBoundsInRoot()
        val detailBounds = code.getUnclippedBoundsInRoot()
        val detailClippedLeft = code.fetchSemanticsNode().boundsInRoot.left
        val back = PredictiveBackGesture(compose)
        back.assertSlides(code, NavigationEvent.EDGE_RIGHT)
        assertTrue(code.fetchSemanticsNode().boundsInRoot.left >= detailClippedLeft)
        assertEquals(startBounds, list.getUnclippedBoundsInRoot())
        back.cancel()
        assertEquals(detailBounds, code.getUnclippedBoundsInRoot())
        back.assertSlides(code)
        back.commit()
        awaitText("View full code")
        assertEquals(startBounds, list.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun expandedFullCodeKeepsItsExitAfterPredictiveBackCommits() {
        val code = openFullCode()
        val list = compose.onNodeWithTag("chat_list")
        val listBounds = list.getUnclippedBoundsInRoot()
        compose.onNodeWithContentDescription("Expand code viewer").performClick()
        list.assertDoesNotExist()
        val expanded = code.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(code)
        back.cancel()
        assertEquals(expanded, code.getUnclippedBoundsInRoot())
        back.assertSlides(code, progress = 0.5f)
        compose.onNodeWithTag("conversation", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("conversation").assertDoesNotExist()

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
            val finishingBounds = list.getUnclippedBoundsInRoot()
            assertTrue(
                "Expected returning list underlay to parallax from left of $listBounds within " +
                    "25%, saw $finishingBounds",
                (listBounds.left - finishingBounds.left).value in
                    1f..(expanded.width.value * 0.255f),
            )
            assertEquals(listBounds.width.value, finishingBounds.width.value, 0.5f)
            assertEquals(listBounds.top, finishingBounds.top)
            assertEquals(listBounds.bottom, finishingBounds.bottom)
            val exitingCode =
                compose
                    .onNodeWithTag("conversation_full_code", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
            assertTrue(
                "Expected exiting code viewer to keep sliding right past $expanded, " +
                    "saw $exitingCode",
                exitingCode.left > expanded.left,
            )
            val finishing = listRow.captureToImage().toPixelMap()
            compose.mainClock.advanceTimeBy(250)
            assertEquals(listBounds, list.getUnclippedBoundsInRoot())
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
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.summary.title)

        assertSettingsBackRevealsWidePane("chat_artifact_resources")
        awaitText(fixture.summary.title)
    }

    @Test
    fun backDragPausesTheResourceVideoAndCancellationDoesNotRestartIt() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() }
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.video.title)
        compose.onNodeWithText(fixture.video.title).performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)
        compose.onNodeWithContentDescription("Play").performClick()
        compose.waitUntil(10_000) { compose.runOnIdle { players.current?.isPlaying == true } }
        val player = checkNotNull(players.current)
        val back = PredictiveBackGesture(compose)
        back.assertSlides(compose.onNodeWithTag("artifact_preview_surface"))
        compose.runOnIdle { assertTrue(!player.playWhenReady && !player.released) }
        back.cancel()
        compose.runOnIdle { assertTrue(!player.playWhenReady && players.current === player) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun settingsBackRevealsWideResourceVideoWithoutPreparingItBeforeCommit() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() }
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.video.title)
        compose.onNodeWithText(fixture.video.title).performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)
        compose.onNodeWithContentDescription("Play").performClick()
        compose.runOnIdle {
            val player = checkNotNull(players.current)
            player.pause()
            player.seekTo(3_750L)
        }

        compose.openChatListSettings()
        val settings = compose.onNodeWithText("Settings").assertIsDisplayed()
        val prepared = compose.runOnIdle {
            assertNull(players.current)
            players.created.size
        }
        val back = PredictiveBackGesture(compose)
        back.assertSlides(settings)
        compose
            .onNodeWithContentDescription("Back to chat resources", useUnmergedTree = true)
            .assertExists()
        compose.runOnIdle { assertEquals(prepared, players.created.size) }
        back.commit()

        compose.waitUntil(10_000) { compose.runOnIdle { players.current != null } }
        assertEquals(3_750L, compose.runOnIdle { players.current?.currentPosition })
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun settingsBackDefersThePresentationLoadUntilCommit() {
        val fixture = ArtifactApiFixture(app.fixture).apply { install() }
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.slides.title)
        compose.onNodeWithText(fixture.slides.title).performClick()
        compose.waitUntil(10_000) { loadedWebsiteUrl() != null }
        val initialUrl = loadedWebsiteUrl()

        compose.openChatListSettings()
        val settings = compose.onNodeWithText("Settings").assertIsDisplayed()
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
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        fixture.installInlineHistory()
        openChat(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        compose.onNode(hasText(fixture.summary.title) and hasClickAction()).performClick()
        awaitText(fixture.summaryBody.lineSequence().first().removePrefix("1. "), partial = true)

        assertSettingsBackRevealsWidePane("artifact_preview_surface")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun settingsBackRevealsWideFindWithItsQuery() {
        app.fixture.historyReply = "Launch checklist"
        openChat()
        awaitText("Launch checklist")
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        val query = compose.onNodeWithTag("conversation_find_query")
        query.performTextReplacement("checklist")

        assertSettingsBackRevealsWidePane("conversation_find")
        query.assertTextContains("checklist")
    }

    private fun assertSettingsBackRevealsWidePane(tag: String) {
        val pane = compose.onNodeWithTag(tag)
        val bounds = pane.getUnclippedBoundsInRoot()
        compose.openChatListSettings()
        val settings = compose.onNodeWithText("Settings").assertIsDisplayed()
        pane.assertDoesNotExist()

        val back = PredictiveBackGesture(compose)
        back.assertSlides(settings)
        val revealed = compose.onNodeWithTag(tag, useUnmergedTree = true)
        val revealedBounds = revealed.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected underlay pane to parallax left of $bounds, saw $revealedBounds",
            revealedBounds.left < bounds.left,
        )
        assertEquals(bounds.width.value, revealedBounds.width.value, 0.5f)
        assertEquals(bounds.top, revealedBounds.top)
        assertEquals(bounds.bottom, revealedBounds.bottom)
        pane.assertDoesNotExist()

        back.commit()
        assertEquals(bounds, pane.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun toolbarBackFromExpandedFullCodeAnimatesTheReturningWorkspace() {
        val code = openFullCode()
        val list = compose.onNodeWithTag("chat_list")
        val original = list.getUnclippedBoundsInRoot()
        compose.onNodeWithContentDescription("Expand code viewer").performClick()
        list.assertDoesNotExist()
        val expanded = code.getUnclippedBoundsInRoot()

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
            val returningList = list.getUnclippedBoundsInRoot()
            assertTrue(
                "Expected returning list underlay to parallax from left of $original, " +
                    "saw $returningList",
                returningList.left < original.left,
            )
            assertEquals(original.width.value, returningList.width.value, 0.5f)
            assertEquals(original.top, returningList.top)
            assertEquals(original.bottom, returningList.bottom)
            val exitingCode =
                compose
                    .onNodeWithTag("conversation_full_code", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
            assertTrue(
                "Expected exiting code viewer to slide right of $expanded, saw $exitingCode",
                exitingCode.left > expanded.left,
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
        awaitText("View full code")
        assertEquals(original, list.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideSearchOwnsPredictiveBackWithFindResultsAndWithAnOpenMatch() {
        app.fixture.historyReply = "Launch checklist"
        openChat()
        awaitText("Launch checklist")
        val entry = compose.onNodeWithTag("workspace_search_entry")
        val search = compose.onNodeWithTag("chat_search_query")
        val find = compose.onNodeWithTag("conversation_find")
        val findQuery = compose.onNodeWithTag("conversation_find_query")
        val back = PredictiveBackGesture(compose)
        entry.performClick()
        search.performTextReplacement("personal")
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        findQuery.performTextReplacement("checklist")
        waitUntilMainIdle(10_000) {
            compose.onAllNodes(hasFindMatchCount(1)).fetchSemanticsNodes().isNotEmpty()
        }

        val findBounds = find.getUnclippedBoundsInRoot()
        val searchBounds = search.getUnclippedBoundsInRoot()
        back.assertContracts(search)
        assertEquals(findBounds, find.getUnclippedBoundsInRoot())
        back.cancel()
        assertEquals(searchBounds, search.getUnclippedBoundsInRoot())
        search.assertTextContains("personal")
        back.assertContracts(search)
        back.commit()
        search.assertDoesNotExist()
        findQuery.assertTextContains("checklist")

        compose
            .onNode(hasText("Launch checklist", substring = true) and hasClickAction())
            .performClick()
        val hit = compose.onNodeWithTag("conversation_find_hit").assertIsDisplayed()
        entry.performClick()
        val hitBounds = hit.getUnclippedBoundsInRoot()
        back.assertContracts(search)
        assertEquals(hitBounds, hit.getUnclippedBoundsInRoot())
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
        val list = compose.onNodeWithTag("chat_list")
        val startBounds = list.getUnclippedBoundsInRoot()
        compose.onNodeWithText("Project update", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")
        val conversation = compose.onNodeWithTag("conversation")
        val back = PredictiveBackGesture(compose)
        val before = sourceRequests.toList()
        assertTrue(before.isNotEmpty())
        val source =
            compose.onNodeWithText("Project update", substring = true, useUnmergedTree = true)
        back.assertSlides(conversation)
        source.assertExists()
        compose.onNodeWithText("Project update", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Peer transcript").assertIsDisplayed()
        assertEquals(startBounds, list.getUnclippedBoundsInRoot())
        back.cancel()
        source.assertDoesNotExist()
        assertEquals(before, sourceRequests.toList())
        assertEquals(startBounds, list.getUnclippedBoundsInRoot())
        back.assertSlides(conversation)
        source.assertExists()
        assertEquals(startBounds, list.getUnclippedBoundsInRoot())
        back.commit()
        awaitText("Project update", partial = true)
        assertEquals(startBounds, list.getUnclippedBoundsInRoot())
    }

    @Test
    fun resourcesBackKeepsConversationInlineImagesCacheOnlyUntilCommit() {
        val image = InlineImageFixture(app.fixture)
        val imageSource = "/artifacts/${image.readyReference}"
        image.install(
            latest = "![${image.readyAlt}]($imageSource)",
            earlier = false,
        )
        openChat()
        val images = ready.chatArtifacts.inlineImages
        waitUntilMainIdle(8_000) { images.thumbnail(CHAT_PERSONAL, imageSource) != null }
        val beforeImages = image.references.toList()
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Chat resources").performClick()
        val resources = compose.onNodeWithTag("chat_artifact_resources").assertIsDisplayed()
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
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        waitUntilMainIdle(8_000) { images.thumbnail(CHAT_PERSONAL, imageSource) != null }
        assertTrue(image.references.size > beforeImages.size)
    }

    @Test
    fun sameChatAnchorConsumesBackBeforeThePhonePageMoves() {
        app.fixture.historyReply = "[Jump to reply](/chats/$CHAT_PERSONAL#run-$HISTORY_RUN)"
        openChat()
        awaitText("Jump to reply", partial = true)
        val link = compose.onNodeWithText("Jump to reply", substring = true)
        link.performFirstLinkClick()
        val chat = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val bounds = chat.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, chat.getUnclippedBoundsInRoot())
        link.performFirstLinkClick()
        back.commit()

        // Releasing the interrupted gesture must leave both jumps on the stack.
        repeat(2) {
            back.start()
            assertEquals(bounds, chat.getUnclippedBoundsInRoot())
            back.commit()
            chat.assertIsDisplayed()
        }
        back.assertSlides(chat)
        back.commit()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
    }

    @Test
    fun artifactSourceChatReturnsToItsHubPreview() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitSource()
        val body = fixture.summaryBody.lineSequence().first().substringAfter(". ")
        awaitText(body, partial = true)
        compose.onNodeWithTag("artifact_source_conversation").performClick()
        val chat = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(chat)
        compose.onNodeWithText(body, substring = true, useUnmergedTree = true).assertExists()
        compose.onNodeWithText(body, substring = true).assertDoesNotExist()
        back.commit()
        awaitSource()
        chat.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideArtifactSourceBackFromSettingsKeepsTheChatListInTheUnderlay() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitSource()
        compose.onNodeWithTag("artifact_source_conversation").performClick()
        val list = compose.onNodeWithTag("chat_list").assertIsDisplayed()
        val listBounds = list.getUnclippedBoundsInRoot()

        compose.openChatListSettings()
        val settings = compose.onNodeWithText("Settings").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(settings)
        val revealedList = compose.onNodeWithTag("chat_list", useUnmergedTree = true)
        val revealedBounds = revealedList.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected chat list underlay to parallax left of $listBounds, saw $revealedBounds",
            revealedBounds.left < listBounds.left,
        )
        assertEquals(listBounds.width.value, revealedBounds.width.value, 0.5f)
        assertEquals(listBounds.top, revealedBounds.top)
        assertEquals(listBounds.bottom, revealedBounds.bottom)
        compose.onNodeWithTag("chat_search", useUnmergedTree = true).assertDoesNotExist()

        back.commit()
        assertEquals(listBounds, list.getUnclippedBoundsInRoot())
    }

    private fun openChat(title: String = "Personal chat") {
        app.responseGate.countDown()
        awaitText(title)
        compose.onNodeWithText(title).performClick()
    }

    private fun openFullCode(): SemanticsNodeInteraction {
        val lines = (1..16).joinToString("\n") { "val item$it = $it" }
        app.fixture.historyReply = "```kt\n$lines\n```"
        openChat()
        awaitText("View full code")
        compose.onNodeWithText("View full code").performClick()
        return compose.onNodeWithTag("conversation_full_code").assertIsDisplayed()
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

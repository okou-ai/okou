package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

internal class WorkflowSearchRootTest : WorkflowRootTestFixture() {
    @Test
    fun compactCategoryBackReturnsToTheSearchPageBeforeTheInbox() {
        openHubWithCatalog()
        tag("search_type_Workflows").assertIsSelected()
        compose.pressBackAndExpect { tag("search_type_All").assertIsDisplayed().assertIsSelected() }
        tag("chat_search_query").assertIsDisplayed()
        tag("workflow_row_$WORKFLOW_RELEASE").assertDoesNotExist()
        selectTab("Workflows")
        waitForTag("workflow_row_$WORKFLOW_RELEASE")
        clickBackAndExpect { tag("search_type_All").assertIsDisplayed().assertIsSelected() }
        clickBackAndExpect { tag("workspace_search_entry").assertIsDisplayed() }
    }

    @Test
    fun workflowCountsFollowTheSameQueryAcrossBothViewsAndRespectTheDirectoryScope() {
        app.gate.countDown()
        openSearch("elease")
        val personal = app.fixture.releaseTitle
        val shared = app.fixture.sharedTitle
        fun checkAll() {
            assertSearchState("All", "elease")
            assertSearchCount("Workflows", 2)
            node(searchHit(personal)).assertIsDisplayed()
            node(searchHit(shared)).assertIsDisplayed()
        }
        checkAll()
        selectTab("Workflows")
        assertSearchState("Workflows", "elease")
        awaitTag("workflow_row_$WORKFLOW_RELEASE").assertTextContains(personal)
        awaitTag("workflow_row_$WORKFLOW_SHARED").assertTextContains(shared)
        selectScope("Only me")
        tag("workflow_row_$WORKFLOW_RELEASE").assertIsDisplayed()
        tag("workflow_row_$WORKFLOW_SHARED").assertDoesNotExist()
        selectTab("All")
        checkAll()
    }

    @Test
    fun connectorCountsIncludeEachServiceOnceAcrossBothViews() {
        app.gate.countDown()
        openSearch("oogle")
        fun checkAll() {
            assertSearchState("All", "oogle")
            assertSearchCount("Connectors", 2)
            node(searchHit("Google Calendar")).assertIsDisplayed()
            node(searchHit("Google Drive")).assertIsDisplayed()
        }
        checkAll()
        selectTab("Connectors")
        assertSearchState("Connectors", "oogle")
        awaitTag("connector-$CONNECTOR_CALENDAR").assertTextContains("Google Calendar")
        awaitTag("connector-google-drive").assertTextContains("Google Drive")
        tag("connector_filter").performClick()
        node(hasText("Connected only") and hasAnyAncestor(isPopup())).performClick()
        assertDisplayedWithout(tag("connector-$CONNECTOR_CALENDAR"), tag("connector-google-drive"))
        selectTab("All")
        checkAll()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideArtifactSearchPreviewKeepsTheWorkflowDraftReturnPath() {
        val fixture = ArtifactApiFixture(app.fixture.chats).also { it.install() }
        openAutomations()
        useInChat()
        openArtifactFromWorkspaceSearch("Product launch", fixture.summary.title)
        desc("Back to artifacts").performClick()
        assertSearchState("Artifacts", "Product launch")
        text(fixture.summary.title).assertIsFocused()
        leaveSearchCategory()
        tag("chat_search").assertDoesNotExist()
        tag("message_input").assertTextContains("/release-review Keep my existing draft")
        clickBackAndExpect { tag("workflow_tab_automations").assertIsSelected() }
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w1180dp-h800dp",
        application = WorkflowTriggerRootApplication::class,
    )
    fun returningFromAWorkflowDraftRestoresItsOriginalArtifactBrowse() {
        val fixture = openWorkflowDraftFromArtifactSource()
        openArtifactFromWorkspaceSearch("launch site", fixture.site.title)
        compose.activityRule.scenario.recreate()
        waitForArtifactPreview(fixture.site.title)
        back()
        leaveSearchCategory()
        clickBackAndExpect { waitForTag("workflow_detail_title") }
        back()
        desc("Back to artifact preview").performClick()
        waitForArtifactPreview(fixture.summary.title)
        desc("Back to artifacts").performClick()
        assertSearchState("Artifacts", "launch summary")
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w1180dp-h800dp",
        application = WorkflowTriggerRootApplication::class,
    )
    fun openingAnotherArtifactSourceKeepsItsOwnPreviewReturn() {
        val fixture = openWorkflowDraftFromArtifactSource()
        openArtifactFromWorkspaceSearch("launch site", fixture.site.title)
        openArtifactSource()
        desc("Back to artifact preview").performClick()
        waitForArtifactPreview(fixture.site.title)
        desc("Back to artifacts").clickAndExpect { assertSearchState("Artifacts", "launch site") }
    }

    private fun openWorkflowDraftFromArtifactSource(): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture.chats).also { it.install() }
        app.gate.countDown()
        openArtifactFromWorkspaceSearch("launch summary", fixture.summary.title)
        openArtifactSource()
        waitForWorkflowTrigger().performClick()
        awaitMatch(hasTestTag("workflow_use") and isEnabled()).performClick()
        waitExists(hasTestTag("message_input") and hasText("/release-review", substring = true))
        return fixture
    }

    private fun openArtifactFromWorkspaceSearch(query: String, title: String) {
        tag("workspace_search_entry").performClick()
        selectTab("Artifacts")
        tag("chat_search_query").performTextReplacement(query)
        awaitText(title).clickAndExpect { waitForArtifactPreview(title) }
    }

    private fun openArtifactSource() {
        val source = hasText("View source conversation")
        val menu = hasContentDescription("More actions") and inTag("artifact_image_toolbar")
        awaitMatch(menu).performClick()
        awaitMatch(source).performClick()
    }

    private fun waitForArtifactPreview(title: String) =
        waitExists(hasTestTag("artifact_preview_title") and hasText(title))

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideMessageSearchOpensAChatIndependentlyOfThePreviousWorkflow() {
        val reply = "Project handoff found by search"
        app.fixture.chats.historyReply = reply
        app.fixture.chats.searchMessages = {
            """{"results":[{"chatThreadId":"$CHAT_IN_PROJECT","agentName":"Okou","matchedMessage":{"chatThreadId":"$CHAT_IN_PROJECT","role":"assistant","content":"$reply","createdAt":"$CHAT_DATE","seqId":23,"runId":"$HISTORY_RUN"},"matchedRanges":[{"start":0,"end":7}]}]}"""
                .toJsonResponse()
        }
        openWorkflowDetail()
        useInChat()
        desc("Back").assertIsDisplayed()
        clickThrough(tag("workspace_search_entry"), tag("search_type_Messages"))
        tag("chat_search_query").performTextInput("Project")
        awaitAnyMatch(searchHit(reply)).clickAndExpect { waitForTag("conversation_find_hit") }
        assertDisplayedWithout(tag("chat_list"), tag("chat_search"), desc("Back"))
    }

    @Test
    fun blankAllHubIssuesZeroRemoteReads() {
        app.gate.signalAndAwait { waitFor("Personal chat") }
        val initialRequests = app.fixture.requests.size
        tag("workspace_search_entry").clickAndExpect { tag("search_type_All").assertIsSelected() }
        advance(400)
        val hubRequests = app.fixture.requests.drop(initialRequests)
        val blockedPrefixes =
            listOf("/api/workflows", "/api/connectors", "/api/custom-connectors", "/api/artifacts")
        assertTrue(
            "Expected zero remote requests on blank All, saw: ${hubRequests.map { it.requestUrl?.encodedPath }}",
            hubRequests.none { req ->
                val path = req.requestUrl?.encodedPath.orEmpty()
                path == "/api/chat-messages/search" || blockedPrefixes.any { path.startsWith(it) }
            },
        )
    }

    @Test
    fun allSearchOpensWorkflowDirectlyAndReturnsToQuery() {
        app.gate.countDown()
        openSearch("launch")
        val originalTitle = app.fixture.releaseTitle
        awaitText(originalTitle).performClick()
        awaitTag("workflow_detail_title").assertTextContains(originalTitle)
        val renamed = "Launch planning"
        text("Edit instructions").performClick()
        text(originalTitle).performTextReplacement(renamed)
        tag("workflow_save").performClick()
        awaitTag("workflow_detail_title").assertTextContains(renamed)
        compose.pressBackAndExpect { assertSearchState("All", "launch") }
        assertDisplayedWithout(text(renamed), text(originalTitle))
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideSearchRetainsAWorkflowInItsDirectoryAndClearsItOnSwitchingAway() {
        app.gate.countDown()
        openSearch("elease")
        val title = app.fixture.releaseTitle
        awaitAnyMatch(searchHit(title)).performClick()
        awaitTag("workflow_detail_title").assertTextContains(title)

        selectTab("Workflows")
        assertSearchState("Workflows", "elease")
        awaitTag("workflow_row_$WORKFLOW_RELEASE").assertIsDisplayed()
        tag("workflow_detail_title").assertTextContains(title)

        selectTab("Chats")
        assertSearchState("Chats", "elease")
        tag("workflow_detail_title").assertDoesNotExist()
        selectTab("Workflows")
        assertDisplayedWithout(
            awaitTag("workflow_row_$WORKFLOW_RELEASE"),
            tag("workflow_detail_title"),
        )
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideAllSearchBackReturnsToTheWorkflowResult() {
        app.gate.countDown()
        openSearch("launch")
        val result = searchHit(app.fixture.releaseTitle)
        val otherResult = searchHit(app.fixture.sharedTitle)
        waitExists(result)
        waitExists(otherResult)
        node(result).pressEnter()
        waitForTag("workflow_detail_title")
        // Cancelling a blocked navigation from another All hit must not steal return focus.
        text("Edit instructions").performClick()
        desc("Purpose").performTextReplacement("Updated purpose")
        node(otherResult).performClick()
        text("Keep editing").assertDisplayedAndClick()
        text("Cancel").performClick()
        text("Discard").assertIsDisplayed().clickAndExpect { waitForTag("workflow_detail_title") }
        compose.pressBackAndExpect { assertSearchState("All", "launch") }
        waitExists(result and isFocused())
    }

    @Test
    fun allSearchOpensConnectorDirectlyAndReturnsToQuery() {
        val connectorRow = node(searchForConnector())
        connectorRow.clickAndExpect { waitForTag("connector-detail") }
        compose.pressBackAndExpect { assertSearchState("All", "Calendar") }
        connectorRow.assertIsDisplayed()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideAllSearchBackReturnsToTheConnectorResult() {
        val result = searchForConnector()
        node(result).pressEnter()
        waitForTag("connector-detail")
        compose.pressBackAndExpect { assertSearchState("All", "Calendar") }
        waitExists(result and isFocused())
        selectTab("Connectors")
        val connector = awaitTag("connector-$CONNECTOR_CALENDAR")
        connector.pressEnter()
        waitForTag("connector-detail")
        compose.pressBackAndExpect { tag("connector-detail").assertDoesNotExist() }
        assertSearchState("Connectors", "Calendar")
        connector.assertDisplayedAndFocused()
    }

    private fun searchForConnector(): Matcher {
        app.gate.countDown()
        openSearch("Calendar")
        val result = searchHit("Google Calendar")
        waitExists(result)
        return result
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideUnsavedWorkflowEditPromptsDiscardWhenSwitchingHubChipOrClosing() {
        openEditInstructions()
        desc("Purpose").performTextReplacement("Updated purpose")
        selectTab("Artifacts")
        text(discardMessage(app.fixture.releaseTitle)).assertIsDisplayed()
        text("Cancel").clickAndExpect { tag("search_type_Workflows").assertIsSelected() }
        desc("Purpose").assertTextContains("Updated purpose")
        selectTab("Artifacts")
        text("Discard").clickAndExpect { tag("search_type_Artifacts").assertIsSelected() }
        tag("artifact_catalog").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun discardingAnEditBeforeOpeningMessagesFocusesTheBlankQuery() {
        openEditInstructions()
        desc("Purpose").performTextReplacement("Updated purpose")
        selectTab("Messages")
        text("Discard").clickAndExpect { tag("search_type_Messages").assertIsSelected() }
        waitExists(hasTestTag("chat_search_query") and isFocused())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideWorkflowSearchOpensADraftIndependentlyOfThePreviousWorkflow() {
        openWorkflowDetail()
        useInChat()
        desc("Back").assertIsDisplayed()
        openWorkflowsHub()
        tag("chat_search_query").performTextInput("launch")
        waitFor(app.fixture.releaseTitle)
        tag("workflow_row_$WORKFLOW_RELEASE").clickAndExpect { waitForTag("workflow_detail_title") }
        tag("workflow_use").clickAndExpect { await { !hasAny(hasTestTag("chat_search")) } }
        tag("chat_list").assertIsDisplayed()
        tag("message_input").assertTextContains("/release-review Keep my existing draft")
    }

    @Test
    fun predictiveBackFromDirectConnectorRevealsHubWorkflowDetail() {
        val _ = openDirectConnectorFromAutomations()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(tag("connector-detail"))
        unmergedTag("workflow_detail_title").assertExists()
        unmergedTag("chat_search").assertDoesNotExist()
        back.commit()
        tag("workflow_detail_title")
            .assertIsDisplayed()
            .assertTextContains(app.fixture.releaseTitle)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun widePredictiveBackFromDirectConnectorRevealsHubWorkflowDetail() {
        val workflowBounds = openDirectConnectorFromAutomations()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(tag("connector-detail"))
        val revealedBounds = unmergedTag("workflow_detail_title").bounds()
        val message =
            "Expected workflow underlay to parallax left of $workflowBounds, saw $revealedBounds"
        assertTrue(message, revealedBounds.left < workflowBounds.left)
        assertEquals(workflowBounds.width.value, revealedBounds.width.value, 0.5f)
        assertEquals(workflowBounds.top, revealedBounds.top)
        assertEquals(workflowBounds.bottom, revealedBounds.bottom)
        back.commit()
        assertEquals(workflowBounds, tag("workflow_detail_title").bounds())
    }

    private fun openDirectConnectorFromAutomations(): DpRect {
        openAutomations()
        waitFor("View connections")
        val workflowBounds = tag("workflow_detail_title").bounds()
        text("View connections").clickAndExpect { waitForTag("connector-detail") }
        return workflowBounds
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keywordEmptyStatesAlignAcrossWorkspaceSearchCategories() {
        ArtifactApiFixture(app.fixture.chats).install()
        app.gate.countDown()
        awaitTag("workspace_search_entry").performClick()
        tag("chat_search_query").performTextReplacement("unmatched-item")
        fun emptyTabArt(tab: String, title: String): DpRect {
            selectTab(tab)
            waitFor(title)
            return tag("content-empty-illustration").displayedBounds()
        }
        // Copy and action are centred with the art, so longer copy moves the art up a little.
        fun center(art: DpRect, action: String) =
            (art.top + node(hasText(action) and hasClickAction()).bounds().bottom).value / 2
        val chats = emptyTabArt("Chats", "Try another search.")
        val chatsCenter = center(chats, "Search all types")
        val tabBounds =
            listOf("Messages", "Artifacts", "Workflows", "Connectors").associateWith { tab ->
                val title =
                    if (tab == "Messages") "Recent messages may take time to appear in search."
                    else "No matching ${tab.lowercase()}"
                val bounds = emptyTabArt(tab, title)
                if (tab == "Workflows") tag("workflow_create").assertDoesNotExist()
                if (tab == "Connectors") tag("connector-new-custom").assertDoesNotExist()
                val action =
                    when (tab) {
                        "Messages" -> "Search all types"
                        "Artifacts" -> "Clear search"
                        else -> "Clear search"
                    }
                assertEquals("$tab center", chatsCenter, center(bounds, action), 1f)
                assertEquals("$tab left", chats.left.value, bounds.left.value, 1f)
                assertEquals("$tab right", chats.right.value, bounds.right.value, 1f)
                bounds
            }
        val connectors = tabBounds.getValue("Connectors")
        // Clearing search into an empty filtered catalog restores the + New header row above the
        // centered illustration.
        for (option in listOf("Connected only", "Email")) {
            tag("connector_filter").performClick()
            node(hasText(option) and hasAnyAncestor(isPopup())).performClick()
        }
        waitFor("No matching connectors")
        tag("connector-new-custom").assertDoesNotExist()
        text("Clear search").clickAndExpect { waitFor("No connectors in this category") }
        tag("connector-new-custom").assertIsDisplayed()
        val clearedConnectors = tag("content-empty-illustration").displayedBounds()
        assertEquals(connectors.left.value, clearedConnectors.left.value, 1f)
        assertEquals(connectors.right.value, clearedConnectors.right.value, 1f)
        assertTrue(clearedConnectors.top.value > connectors.top.value)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keywordNoMatchHidesWorkflowCreateErrorUntilSearchIsCleared() {
        app.fixture.disconnectDraftRead = true
        openHubWithCatalog()
        val error = app.getString(R.string.workflow_draft_unavailable)
        tag("workflow_create").clickAndExpect { compose.waitForRetryError(error) }
        tag("chat_search_query").performTextReplacement("unmatched-item")
        waitFor("No matching workflows")
        assertMissing(tag("workflow_create"), text(error))
        val workflowArt = tag("content-empty-illustration").displayedBounds()
        selectTab("Connectors")
        waitFor("No matching connectors")
        val connectorArt = tag("content-empty-illustration").displayedBounds()
        assertEquals(connectorArt.top.value, workflowArt.top.value, 1f)
        assertEquals(connectorArt.bottom.value, workflowArt.bottom.value, 1f)
        selectTab("Workflows")
        waitFor("No matching workflows")
        text("Clear search").clickAndExpect { waitForTag("workflow_row_$WORKFLOW_RELEASE") }
        assertDisplayed(tag("workflow_create"), text(error))
    }

    @Test
    @KeyboardInput
    fun returningFromWorkflowCreationToNoMatchesFallsBackWithoutStealingSearchFocus() {
        openWorkflowsHub()
        app.gate.signalAndAwait { waitForTag("workflow_row_$WORKFLOW_RELEASE") }
        val query = tag("chat_search_query")
        query.performTextInput("checklist")
        text(app.fixture.sharedTitle).assertDoesNotExist()
        tag("workflow_create").pressEnter()
        waitForTag("message_input")
        app.fixture.releaseInCatalog = false
        val workflows = checkNotNull(readySession().workflows)
        compose.runOnIdle { workflows.searchVisibilityChanged(true) }
        waitIdle { workflows.state.value.catalog?.none { it.id == WORKFLOW_RELEASE } == true }
        compose.runOnIdle { workflows.searchVisibilityChanged(false) }
        compose.pressBackAndExpect { waitFor("No matching workflows") }
        tag("workflow_create").assertDoesNotExist()
        tag("search_type_Workflows").assertIsFocused()
        text("Clear search").pressEnter()
        waitForTag("workflow_create")
        query.assertIsFocused()
        tag("workflow_create").assertIsNotFocused()
    }

    private fun assertSearchState(tab: String, query: String) {
        tag("search_type_$tab").assertIsSelected()
        tag("chat_search_query").assertTextContains(query)
    }
}

private fun searchHit(label: String) = hasText(label) and inTag("chat_search_results")

package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.feature.workflows.R as WorkflowsR
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

internal class WorkflowRootTest : WorkflowRootTestFixture() {
    @Test
    fun openSharedDetailTracksTheCurrentCommandWhileManagementDataStaysCached() {
        openWorkflowDetail(WORKFLOW_SHARED)
        val use = tag("workflow_use").assertIsEnabled()
        refreshCommand(WORKFLOW_RELEASE, "release-follow-up", "Private follow-up")
        awaitText("Command unavailable")
        use.assertIsNotEnabled()
        tag("workflow_detail_title").assertTextContains(app.fixture.sharedTitle)
        refreshCommand(WORKFLOW_SHARED, "release-follow-up", "Updated follow-up")
        awaitAnyMatch(hasTestTag("workflow_detail_title") and hasText("Updated follow-up"))
        use.assertEnabledAndClick()
        awaitTag("message_input").assertTextContains("/release-follow-up Keep my existing draft")
    }

    @Test
    fun blankWorkflowNameUsesTheCommandWithoutRenamingOnPurposeSave() {
        val blankTitle = "   "
        val command = "release-review"
        app.fixture.releaseTitle = blankTitle
        openHubWithCatalog()
        tag("chat_search_query").performTextInput("/$command")
        text(command).assertDisplayedAndClick()
        awaitTag("workflow_detail_title").assertTextContains(command)
        tag("workflow_use").assertIsEnabled()
        text("Edit instructions").performClick()
        desc("Display name").assertTextContains(command)
        val updatedPurpose = "Review the final launch assets."
        desc("Purpose").performTextReplacement(updatedPurpose)
        tag("workflow_save").assertEnabledAndClick()
        awaitTag("workflow_detail_title").assertTextContains(command)
        awaitText(updatedPurpose).assertIsDisplayed()
        assertEquals(
            setOf("description"),
            requestJson("PATCH") { it == "/api/workflows/$WORKFLOW_RELEASE" }.keys,
        )
        assertEquals(blankTitle, app.fixture.releaseTitle)
    }

    @Test
    @KeyboardInput
    fun compactWorkflowBackRestoresTheActivatedDirectoryRow() {
        openHubWithCatalog()
        val row = tag("workflow_row_$WORKFLOW_RELEASE")
        row.pressEnter()
        waitForTag("workflow_detail_title")
        compose.pressBackAndExpect { row.assertDisplayedAndFocused() }
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideWorkflowKeepsTheActivatedDirectoryRowFocused() {
        app.gate.countDown()
        tag("workspace_search_entry").performClick()
        val workflows = tag("search_type_Workflows").performScrollTo()
        workflows.pressEnter()
        workflows.assertIsSelected().assertIsFocused()
        val row = awaitTag("workflow_row_$WORKFLOW_RELEASE")
        row.pressEnter()
        waitForTag("workflow_detail_title")
        row.assertIsDisplayed().assertIsSelected().assertIsFocused()
        compose.pressBackAndExpect { tag("workflow_detail_title").assertDoesNotExist() }
        tag("search_type_Workflows").assertIsSelected()
        row.assertDisplayedAndFocused()
        // Back leaves the category for the search page first, then search itself.
        back()
        tag("search_type_All").assertIsDisplayed().assertIsSelected().assertIsFocused()
        row.assertDoesNotExist()
        compose.pressBackAndExpect { tag("workspace_search_entry").assertDisplayedAndFocused() }
    }

    @Test
    fun terminalCatalogFailureReplacesTheSkeletonBelowTheFilters() {
        val gate = app.gate
        interceptPath("/api/workflows") { _, _ ->
            gate.await()
            httpStatusResponse(400)
        }
        val query = tag("chat_search_query")
        val loading = tag("workflow_loading")
        tag("workspace_search_entry").performClick()
        val workflows = tag("search_type_Workflows").performScrollTo()
        compose.runWithManualClock {
            workflows.performClick()
            advanceFrame()
            query.assertIsDisplayed()
            advanceAndExpect(200) { loading.assertDoesNotExist() }
            advance(80)
            val loadingBounds = loading.displayedBounds()
            assertEquals(0.dp, loadingBounds.left)
            assertEquals(412.dp, loadingBounds.right)
            assertEquals(16.dp, loadingBounds.right - tag("chat_search_bar").bounds().right)
        }
        gate.countDown()
        val feedback = awaitText("Couldn’t load").assertIsDisplayed().assert(politeLiveRegion)
        assertMissingThenDisplayed(loading, query)
        tag("workflow_create").assertIsEnabled()
        val bounds = feedback.bounds()
        val viewport = tag("workflow_read_failure").bounds()
        val center = (viewport.left + viewport.right) / 2
        assertTrue((bounds.left + bounds.right) / 2 in (center - 1.dp)..(center + 1.dp))
        assertTrue(bounds.top > tag("search_type_Workflows").bounds().bottom)
        feedback.assertTypography(17.sp, lineHeight = 22.sp)
        selectScope("Workspace shared")
        feedback.assertIsDisplayed()
        leaveSearchCategory()
        tag("workspace_search_entry").assertIsDisplayed()
    }

    @Test
    fun cachedCatalogFailureOverlaysTheDirectoryWithoutMovingRowsOrReplaying() {
        app.gate.countDown()
        openWorkflowsHub()
        waitForSettledReleaseRow()
        leaveSearchCategory()
        val gate = CountDownLatch(1)
        val originalResponse = app.fixture.chats.commandResponse
        interceptPath("/api/workflows") { _, _ ->
            gate.await()
            httpStatusResponse(400)
        }
        openWorkflowsHub()
        val row = tag("workflow_row_$WORKFLOW_RELEASE")
        val original = releaseLatchesResult(gate) { row.displayedBounds() }
        val message = "Couldn’t refresh. Showing the last loaded workflows."
        waitFor(message)
        val feedbackBounds = tag("workflow_read_snackbar").displayedBounds()
        val directory = tag("workflow_directory").bounds()
        assertEquals(original, row.bounds())
        assertEquals(16.dp, feedbackBounds.left - directory.left)
        assertEquals(8.dp, directory.bottom - feedbackBounds.bottom)
        val snackText = text(message).assertIsDisplayed()
        assertEquals(12.dp, snackText.bounds().left - feedbackBounds.left)
        snackText.assertTypography(15.sp, lineHeight = 20.sp)
        val tabNode = tag("search_type_Workflows")
        assertTrue(tabNode.bounds().height >= 32.dp)
        val tallEnough =
            tabNode.fetchSemanticsNode().touchBoundsInRoot.height >=
                with(compose.density) { 48.dp.toPx() }
        assertTrue(tallEnough)
        selectScope("Workspace shared")
        assertMissing(row, text(message))
        tag("workflow_row_$WORKFLOW_SHARED").assertIsDisplayed()
        selectScope("All")
        assertDisplayedWithout(row, text(message))
        leaveSearchCategory()
        val nextRead = CountDownLatch(1)
        app.fixture.chats.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/workflows") nextRead.await()
            originalResponse(request)
        }
        releaseLatches(nextRead) {
            openWorkflowsHub()
            assertDisplayedWithout(row, text(message))
            compose.activityRule.scenario.recreate()
            assertDisplayedWithout(row, text(message))
        }
    }

    @Test
    fun leavingAutomationTabRetiresItsConnectionReadFeedback() {
        openHubWithCatalog(waitLabel = "Needs connection")
        tag("workflow_row_$WORKFLOW_RELEASE").clickAndExpect { waitForTag("workflow_detail_title") }
        val nextReadGate = LatchGate()
        val firstRefresh = AtomicBoolean(true)
        interceptPath("/api/connectors/connected") { request, respond ->
            if (firstRefresh.getAndSet(false)) httpStatusResponse(400)
            else {
                nextReadGate.hold()
                respond(request)
            }
        }
        releaseLatches(nextReadGate.release) {
            val automations = tag("workflow_tab_automations")
            automations.performClick()
            val feedback =
                awaitText(app.getString(WorkflowsR.string.workflow_refresh_failed))
                    .assertIsDisplayed()
            tag("workflow_tab_instructions").clickAndExpect { feedback.assertDoesNotExist() }
            automations.performClick().assertIsSelected()
            await { nextReadGate.started.count == 0L }
            feedback.assertDoesNotExist()
        }
    }

    @Test
    fun emptyDirectorySearchCentersTheIllustrationAndKeepsTheRecoveryAvailable() {
        openHubWithCatalog()
        tag("chat_search_query").performTextReplacement("unmatched workflow")
        val title = text("No matching workflows").assertIsDisplayed()
        tag("workflow_create").assertDoesNotExist()
        val clear = text("Clear search").assertIsEnabled()
        val titleBounds = title.bounds()
        val clearBounds = clear.bounds()
        val art = tag("content-empty-illustration").displayedBounds()
        assertTrue(art.top > tag("search_type_Workflows").bounds().bottom)
        assertEquals((art.left + art.right).value, (titleBounds.left + titleBounds.right).value, 2f)
        assertEquals(16f, (titleBounds.top - art.bottom).value, 1f)
        assertEquals(16.dp, clearBounds.top - titleBounds.bottom)
        assertTrue(clearBounds.height >= 48.dp)
        clear.performClick()
        assertDisplayed(tag("workflow_row_$WORKFLOW_RELEASE"), tag("workflow_create"))
    }

    @Test
    @KeyboardInput
    fun emptyWorkflowScopeReturnsFocusToTheFilter() {
        mapCatalog { catalog ->
            catalog.filter { it["id"]?.jsonPrimitive?.content == WORKFLOW_RELEASE }
        }
        openHubWithCatalog()
        selectScope("Workspace shared")
        waitFor("No workflows in this scope")
        text("Show all").pressEnter()
        tag("workflow_scope_filter").assertIsFocused()
        assertScopeState("All")
        tag("workflow_row_$WORKFLOW_RELEASE").assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun workflowDirectoryScopesRulesAndReturnsFromDraftWithoutSending() {
        assertEquals(0, requestCount("/api/workflows"))
        openWorkflowsHub()
        tag("chat_search_query").assertIsDisplayed()
        val newButton = tag("workflow_create").bounds()
        val newLabel = unmergedText("New")
        newLabel.assertButtonLabel()
        val newTextBounds = newLabel.bounds()
        // Inside the text button's own 12dp, the label ends on the search bar's edge.
        assertEquals(12f, (newButton.right - newTextBounds.right).value, 1f)
        assertEquals(tag("chat_search_bar").bounds().right.value, newTextBounds.right.value, 1f)
        app.gate.signalAndAwait { waitFor("Release checklist") }
        fun heading(label: String) =
            node(hasText(label) and Matcher.keyIsDefined(SemanticsProperties.Heading))
                .displayedBounds()
        assertTrue(heading("Workspace shared").top > heading("Only me").bottom)
        val row = tag("workflow_row_$WORKFLOW_RELEASE").bounds()
        assertTrue(row.height >= 80.dp)
        val barBounds = tag("chat_search_bar").bounds()
        assertEquals(16.dp, row.left)
        assertEquals(barBounds.right, row.right)
        assertEquals(barBounds.right, newTextBounds.right)
        selectScope("Workspace shared")
        assertMissing("Release checklist")
        tag("workflow_row_$WORKFLOW_SHARED").clickAndExpect { waitForTag("workflow_detail_title") }
        assertTrue(tag("workflow_use").bounds().height >= 48.dp)
        assertMissing("Edit instructions")
        back()
        selectScope("All")
        tag("chat_search_query").performTextInput("/release-review")
        assertMissing("Release follow-up")
        tag("workflow_row_$WORKFLOW_RELEASE").clickAndExpect { waitForTag("workflow_detail_title") }
        text("Edit instructions").performClick()
        val save = tag("workflow_save").assertIsNotEnabled()
        val name = desc("Display name")
        val purpose = desc("Purpose")
        val purposeTop = purpose.bounds().top
        name.replaceTextAndExpect(" ") { assertMissing("Enter a display name.") }
        name.performImeAction()
        assertDisplayed("Enter a display name.")
        name.assert(Matcher.expectValue(SemanticsProperties.Error, "Enter a display name."))
        assertEquals(purposeTop, purpose.bounds().top)
        save.assertIsNotEnabled()
        name.performTextReplacement("x".repeat(257))
        assertDisplayed("Use 256 characters or fewer.")
        save.assertIsNotEnabled()
        name.performTextReplacement("Release checklist")
        assertMissing("Use 256 characters or fewer.")
        assertEquals(purposeTop, purpose.bounds().top)
        name.performTextInputSelection(TextRange.Zero)
        name.performSemanticsAction(SemanticsActions.SetText) { setText ->
            assertTrue(setText(AnnotatedString("Temporary name")))
            assertTrue(setText(AnnotatedString("Release checklist")))
        }
        name.assertTextContains("Release checklist")
        save.assertIsNotEnabled()
        val instructions =
            "Confirm the release owner.\n![Launch screenshot](<https://example.test/release.png>)"
        text(
                "Review launch copy and product notes.\nCheck the website, email, and community assets.",
            )
            .performTextReplacement(instructions)
        save.clickAndExpect { waitForTag("workflow_detail_title") }
        text(instructions).assertIsDisplayed()
        assertEquals(instructions, app.fixture.instruction)
        tag("workflow_tab_automations").clickAndExpect { waitFor("Paused · Needs connection") }
        assertDisplayed("Your automations", "Time zone · Shanghai (UTC+8)")
        ruleNode("weekday", "Edit").clickAndExpect { assertDisplayed("Shanghai (UTC+8)") }
        val staysPaused = app.getString(WorkflowsR.string.workflow_rule_stays_paused)
        text(staysPaused).scrollAndAssertDisplayed()
        back()
        text("Add automation").performClick()
        selectGmailTrigger()
        desc("Subject contains").performTextInput("Release")
        assertDisplayed(
            "A Gmail connection is required to save this automation.",
            "View connections",
        )
        save.assertIsNotEnabled()
        compose.pressBackAndExpect { text(discardMessage()).assertIsDisplayed() }
        clickThrough(text("Discard"), tag("workflow_toggle_weekday"))
        waitFor("Enabled")
        partialText(" · Shanghai (UTC+8)").assertIsDisplayed()
        assertTrue(app.fixture.active.get())
        ruleNode("weekday", "Edit").performClick()
        assertDisplayedWithout(text("Shanghai (UTC+8)"), text(staysPaused))
        back()
        tag("workflow_use").performTouchInput { click() }
        awaitTag("message_input").assertTextContains("/release-review Keep my existing draft")
        val actual =
            requestCount("/api/chat-threads", "POST") + requestCount("/api/chat/events", "POST")
        assertEquals(0, actual)
        compose.pressBackAndExpect { tag("workflow_tab_automations").assertIsSelected() }
        tag("workflow_use").assertIsNotFocused()
        assertDisplayed("Enabled")
        back()
        tag("chat_search_query").assertTextContains("/release-review")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun detailLoadingSharesTheContentInsetAndKeepsTheUseButtonInPlace() {
        app.fixture.releasePurpose = "Check launch copy and assets."
        val use = tag("workflow_use")
        val (loadingBounds, pendingBounds, pendingTabs) =
            withGateResult({ app.fixture.beforeReleaseDetailRead = it }) {
                openHubWithCatalog(waitLabel = "Release checklist")
                tag("workflow_row_$WORKFLOW_RELEASE").performClick()
                Triple(
                    awaitTag("workflow_loading").displayedBounds(),
                    use.assertIsDisplayed().assertIsNotEnabled().bounds(),
                    tag("workflow_loading_tabs").bounds(),
                )
            }
        val title = awaitTag("workflow_detail_title").bounds()
        assertEquals(title.left, loadingBounds.left)
        assertEquals(title.top, loadingBounds.top)
        assertEquals(pendingBounds, use.assertIsEnabled().bounds())
        val tabs = tag("workflow_tab_instructions").bounds()
        assertEquals(tabs.top, pendingTabs.top)
        assertEquals(tabs.bottom, pendingTabs.bottom)
    }

    @Test
    @KeyboardInput
    fun returningFromWorkflowCreationRechecksTheFreshDirectory() {
        openHubWithCatalog(waitLabel = "Release checklist")
        selectScope("Workspace shared")
        val query = tag("chat_search_query")
        query.performTextInput("follow-up")
        assertEquals(1, requestCount("/api/workflows", "GET"))
        val create = tag("workflow_create")
        create.pressEnter()
        awaitTag("message_input")
            .assertTextContains("Help me create a private workflow.", substring = true)
        compose.pressBackAndExpect { waitFor("Release follow-up") }
        create.assertIsFocused()
        query.assertTextContains("follow-up")
        assertMissing("Release checklist")
        await { requestCount("/api/workflows", "GET") == 2 }
    }

    @Test
    @KeyboardInput
    fun keyboardUseReturnsToTheSameDetailTabAndFooter() {
        openWorkflowDetail()
        val automations = tag("workflow_tab_automations")
        automations.performClick().assertIsSelected()
        val use = tag("workflow_use")
        val before = use.bounds()
        // The action keeps its own width at the page's end edge.
        assertTrue(before.left > automations.bounds().left)
        assertEquals(automations.bounds().right, before.right)
        use.pressEnter()
        awaitTag("message_input").assertTextContains("/release-review Keep my existing draft")
        compose.pressBackAndExpect { automations.assertIsSelected() }
        assertEquals(before, use.assertIsFocused().bounds())
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun workflowCreationReturnsToTheDirectoryAfterTheWindowNarrows() {
        withWindowEnvironment {
            openAutomations()
            val create = tag("workflow_create").assertIsDisplayed()
            create.pressEnter()
            waitForTag("message_input")
            resizeWindow("en-rUS-w412dp-h892dp")
            waitForTag("message_input")
            back()
            assertDisplayedWithout(tag("workflow_directory"), tag("workflow_detail"))
            create.assertIsFocused()
        }
    }

    @Test
    @KeyboardInput
    fun detailExplainsADraftReadFailureBesideUse() {
        openWorkflowDetail()
        app.fixture.disconnectDraftRead = true
        val error = "Couldn’t open the new chat draft. Your draft is kept."
        assertDisplayedWithout(text("Workflow instructions"), text(error))
        val use = tag("workflow_use").assertIsEnabled()
        use.pressEnter()
        compose.waitForRetryError(error)
        assertTrue(
            text(error).displayedBounds().bottom <=
                use.assertIsEnabled().assertIsFocused().bounds().top,
        )
        assertTrue(requestCount("/api/chat-drafts/composer", "GET") > 0)
        assertEquals("Keep my existing draft", app.fixture.previousDraft)
        app.fixture.disconnectDraftRead = false
        tag("message_input").assertDoesNotExist()
        use.assertIsFocused().press(Key.Enter)
        awaitTag("message_input").assertTextContains("/release-review Keep my existing draft")
    }

    @Test
    @KeyboardInput
    fun failedDraftReadKeepsFocusOnTheTabTheUserMovedTo() {
        app.gate.signalAndAwait { waitFor("Personal chat") }
        openWorkflowDetail()
        app.fixture.disconnectDraftRead = true
        val use = tag("workflow_use")
        val automations = tag("workflow_tab_automations")
        val bounds = use.bounds()
        withGate({ app.fixture.beforeDraftRead = it }) { requested ->
            use.pressEnter()
            waitIdle { requested.count == 0L }
            assertEquals(bounds, use.assertIsNotEnabled().assertIsFocused().bounds())
            automations.focus().assertIsFocused()
        }
        compose.waitForRetryError(app.getString(R.string.workflow_draft_unavailable))
        use.assertIsEnabled()
        automations.assertIsFocused()
    }

    @Test
    fun saveReadsTheCurrentNativeInputBeforeTheNextFrame() {
        openEditInstructions()
        val instruction = desc("Workflow instructions")
        instruction.performTextReplacement("Check the launch owner.")
        val replace =
            checkNotNull(instruction.fetchSemanticsNode().config[SemanticsActions.SetText].action)
        val save = tag("workflow_save").assertIsEnabled()
        val submit = checkNotNull(save.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val latest = "Check the launch owner and date."
        compose.runOnIdle {
            assertTrue(replace(AnnotatedString(latest)))
            assertTrue(submit())
        }
        waitForTag("workflow_detail_title")
        assertEquals(latest, app.fixture.instruction)
    }

    @Test
    @KeyboardInput
    fun editorRetainsInputAndFocusAfterTransportFailure() {
        openWorkflowDetail()
        app.fixture.disconnectInstructionSave = true
        val original = app.fixture.instruction
        text("Edit instructions").assertEnabledAndClick()
        val instruction = desc("Workflow instructions")
        instruction.performTextReplacement("Check the launch owner.")
        instruction.performTextInputSelection(TextRange(4, 8))
        val error = "Couldn’t save. Your changes are kept."
        val save = tag("workflow_save").assertIsEnabled()
        val saveBounds = save.bounds()
        val fields = tag("workflow_editor_fields")
        val fieldsBounds = fields.bounds()
        val cancel = text("Cancel")
        val cancelBounds = cancel.bounds()
        for (label in listOf("Save", "Cancel")) unmergedText(label).assertButtonLabel()
        save.focus().assertIsFocused()
        val selection = instruction.selectionRange()
        text(error).assertDoesNotExist()
        withGate({ app.fixture.beforeInstructionSave = it }) {
            save.performClick()
            save
                .assertIsNotEnabled()
                .assertIsFocused()
                .assertContentDescriptionEquals("Save")
                .assert(Matcher.expectValue(SemanticsProperties.Role, Role.Button))
                .assert(stateDesc("Saving…"))
                .assert(politeLiveRegion)
            assertEquals(saveBounds, save.bounds())
            assertEquals(cancelBounds, cancel.assertIsNotEnabled().bounds())
            desc("Back").assertIsNotEnabled()
            assertEquals(fieldsBounds, fields.bounds())
            save.press(Key.Enter)
        }
        waitFor(error)
        instruction.assertTextContains("Check the launch owner.")
        assertEquals(selection, instruction.selectionRange())
        val actual =
            save.assertIsEnabled().assertIsFocused().bounds().top - text(error).bounds().bottom
        assertEquals(8.dp, actual)
        assertEquals(saveBounds, save.bounds())
        assertEquals(cancelBounds, cancel.bounds())
        assertEquals(fieldsBounds, fields.bounds())
        assertEquals(1, requestCount("/api/workflows/$WORKFLOW_RELEASE", "PATCH"))
        app.fixture.disconnectInstructionSave = false
        assertEquals(original, app.fixture.instruction)
        save.clickAndExpect { waitForTag("workflow_detail_title") }
        assertDisplayed("Check the launch owner.")
    }

    @Test
    fun instructionConflictShowsTheServerOutcomeAndPreservesTheEdit() {
        openWorkflowDetail()
        val model = checkNotNull(readySession().workflows)
        val fixture = app.fixture
        val latest = "Review the release checklist in the web app."
        val latestPurpose = "Check release notes and launch sign-off."
        fixture.beforeInstructionSave = {
            fixture.instruction = latest
            fixture.releasePurpose = latestPurpose
        }
        fixture.instructionSaveConflict = true
        val detailReadsBeforeSave = requestCount("/api/workflows/$WORKFLOW_RELEASE", "GET")
        text("Edit instructions").performClick()
        val instruction = desc("Workflow instructions")
        instruction.performTextReplacement("Check the launch owner.")
        val save = tag("workflow_save")
        save.performClick()
        val error = "This workflow changed while saving. Your changes are kept."
        waitFor(error)
        waitIdle {
            model.state.value.catalog?.firstOrNull { it.id == WORKFLOW_RELEASE }?.description ==
                latestPurpose
        }
        instruction.assertTextContains("Check the launch owner.")
        assertTrue(text(error).displayedBounds().bottom <= save.assertIsEnabled().bounds().top)
        instruction.performTextReplacement("Check the launch owner and date.")
        text(error).assertDoesNotExist()
        clickThrough("Cancel", "Discard")
        waitFor(latest)
        val expected = detailReadsBeforeSave + 1
        assertEquals(expected, requestCount("/api/workflows/$WORKFLOW_RELEASE", "GET"))
    }

    @Test
    @KeyboardInput
    fun keyboardArrowsSelectAndFocusTheAdjacentDetailTabs() {
        openWorkflowDetail()
        val instructions = tag("workflow_tab_instructions")
        val automations = tag("workflow_tab_automations")
        for (label in listOf("Instructions", "Automations")) unmergedText(label).assertLabelLarge()
        unmergedText("Use in chat").assertButtonLabel()
        instructions.focus().assertIsFocused()
        instructions.press(Key.DirectionRight)
        automations.assertIsSelected().assertIsFocused()
        automations.press(Key.DirectionRight)
        instructions.assertIsSelected().assertIsFocused()
        instructions.press(Key.MoveEnd)
        automations.assertIsSelected().assertIsFocused()
    }
}

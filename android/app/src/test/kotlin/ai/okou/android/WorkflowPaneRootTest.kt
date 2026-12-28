package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkflowPaneRootTest : WorkflowRootTestFixture() {
    @Test
    fun chatShowsBoundRulesBeforeAnyTriggerAndOpensTheMatchingRule() {
        app.fixture.additionalRules = fillerGithubRules(10)
        app.gate.countDown()
        awaitText("Personal chat").performClick()
        val actions = hasContentDescription("Chat actions")
        awaitAnyMatch(actions).assertIsDisplayed()
        val draft = "Review these changes before sending"
        val editor = hasTestTag("message_input") and hasSetTextAction() and isEnabled()
        awaitAnyMatch(editor).replaceTextAndExpect(draft) { waitExists(editor and hasText(draft)) }
        node(actions).performClick()
        val path = "/api/chat-threads/$CHAT_PERSONAL/workflow-automations"
        assertEquals(0, requestCount(path))
        inMenu("Automations").performClick()
        awaitTag("chat_automation_list").performScrollToKey("weekday")
        awaitTag("chat_run_weekday").assertIsEnabled().clickAndExpect { waitFor("Added to queue") }
        assertEquals(1, requestCount("/api/workflow-automations/weekday/run", "POST"))
        assertFalse(app.fixture.active.get())
        tag("chat_automation_list").performScrollToKey("gmail")
        unmergedNode(hasText("View automation") and ruleAncestor("gmail")).performClick()
        awaitTag("workflow_rule_gmail").assertIsDisplayed()
        tag("workflow_tab_automations").assertIsSelected()
        assertTrue(requestCount("/api/workflows/$WORKFLOW_RELEASE", "GET") > 0)
        compose.pressBackAndExpect { awaitTag("chat_automation_list") }
        awaitTag("chat_run_gmail").assertIsDisplayed()
        await { requestCount(path, "GET") >= 2 }
        compose.pressBackAndExpect { awaitAnyMatch(actions).assertIsDisplayed() }
        awaitAnyMatch(editor and hasText(draft)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1120dp-h800dp-night")
    fun emptyAutomationsPageSurvivesRecreationInTheDetailPane() {
        interceptPath("/api/chat-threads/$CHAT_PERSONAL/workflow-automations") { _, _ ->
            "[]".toJsonResponse()
        }
        awaitText("Personal chat").performClick()
        awaitAnyMatch(hasContentDescription("Chat actions")).performClick()
        inMenu("Automations").clickAndExpect { awaitText("No automations yet").assertIsDisplayed() }
        compose.activityRule.scenario.recreate()
        awaitText("No automations yet").assertIsDisplayed()
        back()
        awaitAnyMatch(hasContentDescription("Chat actions")).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1120dp-h800dp")
    fun closingSearchWithASelectedWorkflowRestoresHomeAfterRecreation() {
        app.gate.countDown()
        openSearch("launch")
        awaitText(app.fixture.releaseTitle).clickAndExpect { waitForTag("workflow_detail_title") }
        compose.runWithManualClock {
            node(hasContentDescription("Back") and inTag("chat_search")).performClick()
            advance(48)
            compose.activityRule.scenario.recreate()
        }
        waitForTag("workspace_search_entry")
        tag("workflow_detail_title").assertDoesNotExist()
    }

    @Test
    @KeyboardInput
    @Config(fontScale = 2f, qualifiers = "en-rUS-w320dp-h800dp")
    fun largeDetailTabsKeepEqualWidthsAndRevealTheKeyboardSelection() {
        val pendingTabHeight =
            withGateResult({ app.fixture.beforeReleaseDetailRead = it }) {
                openHubWithCatalog()
                tag("workflow_row_$WORKFLOW_RELEASE").performClick()
                awaitTag("workflow_loading_tabs").bounds().height
            }
        waitForTag("workflow_detail_title")
        val instructions = tag("workflow_tab_instructions")
        val automations = tag("workflow_tab_automations")
        fun verifyTab(tab: SemanticsNodeInteraction, label: String) {
            tab.assertIsSelected().assertIsFocused().assertIsDisplayed()
            val tabText = unmergedText(label)
            assertEquals(label, 1, tabText.textLayoutResult().lineCount)
            val fullWidth = with(compose.density) { tabText.bounds().width.toPx() }
            val actual = tabText.fetchSemanticsNode().boundsInRoot.width
            assertEquals(label, fullWidth, actual, 1f)
        }
        instructions.focus()
        verifyTab(instructions, "Instructions")
        val instructionBounds = instructions.bounds()
        assertEquals(pendingTabHeight.value, instructionBounds.height.value, 1f)
        instructions.press(Key.MoveEnd)
        verifyTab(automations, "Automations")
        val bounds = automations.bounds()
        assertEquals(instructionBounds.width, bounds.width)
        assertTrue(bounds.height >= 48.dp)
        automations.press(Key.MoveHome)
        verifyTab(instructions, "Instructions")
        tag("workflow_use").assertDisplayedAndEnabled()
    }

    @Test
    fun pinnedDetailTabsRestoreTheReadingPositionWhenReturningToInstructions() {
        val body = (1..35).joinToString("\n") { "Check release item $it." }
        app.fixture.instruction = body
        openWorkflowDetail()
        val use = tag("workflow_use")
        val useBounds = use.displayedBounds()
        val instructions = tag("workflow_tab_instructions")
        val tabTop = instructions.bounds().top
        val bodyText = text(body)
        node(hasScrollToIndexAction()).performTouchInput { swipeUp() }
        instructions.assertIsDisplayed()
        assertTrue(instructions.bounds().top < tabTop)
        val readingTop = bodyText.bounds().top
        assertTrue(readingTop < instructions.bounds().bottom)
        assertEquals(useBounds, use.bounds())
        tag("workflow_tab_automations").performClick().assertIsSelected()
        assertDisplayed("Your automations")
        compose.activityRule.scenario.recreate()
        awaitTag("workflow_tab_automations").assertIsSelected()
        instructions.performClick().assertIsSelected()
        assertEquals(readingTop, bodyText.bounds().top)
        assertEquals(useBounds, use.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h720dp", fontScale = 2f)
    fun wideDirectoryKeepsTheFullTitleAndNewActionAtLargeTextSize() {
        assertFontScale(2f)
        openHubWithCatalog(waitLabel = "Release checklist")
        val matcher = hasText("Only me") and Matcher.keyIsDefined(SemanticsProperties.Heading)
        assertEquals(1, unmergedNode(matcher).textLayoutResult().lineCount)
        val newAction = tag("workflow_create").assertIsEnabled()
        val newLabel = unmergedText("New").assertIsDisplayed()
        assertEquals(tag("chat_search_bar").bounds().right, newLabel.bounds().right)
        assertTrue(newAction.bounds().height >= 48.dp)
        leaveSearchCategory()
        tag("workspace_search_entry").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w800dp-h720dp")
    fun directoryNewLabelAlignsWithTheCappedSearchField() {
        app.gate.countDown()
        openWorkflowsHub()
        val searchBar = tag("chat_search_bar").bounds()
        assertEquals(720.dp - 32.dp - 48.dp - 8.dp, searchBar.width)
        assertEquals(searchBar.right, unmergedText("New").bounds().right)
    }

    @Test
    fun shortDirectoryKeepsFilteredResultsReachable() = withWindowEnvironment {
        app.gate.countDown()
        openWorkflowsHub()
        val rowTag = "workflow_row_$WORKFLOW_RELEASE"
        waitForSettledReleaseRow()
        val query = tag("chat_search_query")
        query.performTextReplacement("release")
        selectScope("Only me")
        resizeWindow("en-rUS-w360dp-h230dp", 2f)
        waitForTag("workflow_directory")
        query.assertTextContains("release")
        assertScopeState("Only me")
        tag("workflow_directory").performTouchInput {
            swipeUp(startY = height * .9f, endY = height * .45f)
        }
        val row = tag(rowTag).assertIsDisplayed()
        val resultBounds = row.fetchSemanticsNode().boundsInRoot
        val resultUnclippedBounds = row.bounds()
        val diagnostic = "Reachable result height: ${resultBounds.height} px"
        assertTrue(diagnostic, resultBounds.height >= with(compose.density) { 48.dp.toPx() })
        row.performTouchInput { click() }
        awaitTag("workflow_detail_title").assertTextContains(app.fixture.releaseTitle)
        compose.pressBackAndExpect { waitForTag(rowTag) }
        assertEquals(resultBounds, row.fetchSemanticsNode().boundsInRoot)
        assertEquals(resultUnclippedBounds, row.bounds())
    }

    @Test
    fun shortDetailKeepsTheEditActionClearOfTheTabs() = withWindowEnvironment {
        openWorkflowDetail()
        resizeWindow("en-rUS-w360dp-h210dp", 2f)
        waitForTag("workflow_detail_title")
        val editLabel = "Edit instructions"
        node(hasScrollToIndexAction()).performScrollToNode(hasText(editLabel))
        val edit = text(editLabel).performScrollTo().assertIsEnabled()
        val bounds = edit.fetchSemanticsNode().boundsInRoot
        val tabsBottom =
            compose
                .onAllNodesWithTag("workflow_tab_automations")
                .fetchSemanticsNodes()
                .singleOrNull()
                ?.boundsInRoot
                ?.bottom ?: bounds.top
        val visibleHeight = bounds.bottom - maxOf(bounds.top, tabsBottom)
        val diagnostic = "Edit action unobscured height: ${visibleHeight}px"
        assertTrue(diagnostic, visibleHeight >= with(compose.density) { 48.dp.toPx() })
        edit.performTouchInput { click() }
        waitForTag("workflow_editor_fields")
    }

    @Test
    fun shortAutomationEditorKeepsTheDraftActionsAndRefreshFeedbackReachable() =
        withWindowEnvironment {
            openAddAutomation(WORKFLOW_SHARED)
            selectGmailTrigger()
            val subject = desc("Subject contains")
            subject.performScrollTo().performTextReplacement("Release summary")
            waitFor("View connections")
            resizeWindow("en-rUS-w360dp-h230dp", 2f)
            val fields = awaitTag("workflow_editor_fields").bounds()
            assertTrue("Editor viewport: ${fields.height}", fields.height >= 48.dp)
            subject.scrollAndAssertDisplayed().assertTextContains("Release summary")
            text("View connections").scrollAndAssertDisplayed().assertIsEnabled()
            val save = tag("workflow_save")
            val saveBounds = save.scrollAndAssertDisplayed().assertIsNotEnabled().bounds()
            interceptPath("/api/connectors/connected") { _, _ -> httpStatusResponse(400) }
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            val feedback = "Couldn’t refresh. Showing the last loaded data."
            awaitText(feedback).assertIsDisplayed()
            assertEquals(saveBounds, save.bounds())
            desc("Dismiss").assertDoesNotExist()
            advanceAndExpect(5_500L) { text(feedback).assertDoesNotExist() }
            assertEquals(saveBounds, save.assertIsDisplayed().assertIsNotEnabled().bounds())
        }

    @Test
    fun cleanEditorPreviewsDetailsBeforeTheHubCanHandleBack() {
        openWorkflowDetail()
        text("Edit instructions").performClick()
        val editor = tag("workflow_editor_fields")
        val back = PredictiveBackGesture(compose)
        val original = editor.bounds()
        back.assertSlides(editor)
        val revealed = unmergedTag("workflow_detail_title")
        revealed.assertExists()
        tag("workflow_detail_title").assertDoesNotExist()
        back.cancel()
        revealed.assertDoesNotExist()
        assertEquals(original, editor.bounds())
        back.assertSlides(editor)
        back.commit()
        back.assertSlides(tag("workflow_detail_title").assertIsDisplayed())
        back.commit()
        tag("workflow_row_$WORKFLOW_RELEASE").assertIsDisplayed()
    }

    @Test
    fun dirtyEditorStaysStillAndAsksBeforeDiscarding() {
        openWorkflowDetail()
        text("Edit instructions").performClick()
        val purpose = desc("Purpose")
        purpose.performClick().performTextReplacement("Keep the new purpose")
        val selection = TextRange(5, 8)
        purpose.performTextInputSelection(selection)
        val editor = tag("workflow_editor_fields")
        val bounds = editor.bounds()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, editor.bounds())
        assertMissing(unmergedTag("workflow_detail_title"), text("Discard unsaved changes?"))
        back.commit()
        assertDisplayed("Discard unsaved changes?")
        text("Keep editing").clickAndExpect { purpose.assertIsFocused() }
        assertEquals(selection, purpose.selectionRange())

        text("Cancel").clickAndExpect { assertDisplayed("Discard unsaved changes?") }
        app.fixture.releasePurpose = "Keep the new purpose"
        val model = checkNotNull(readySession().workflows)
        compose.runOnIdle { model.realtimeChanged(resync = true) }
        waitIdle { !model.state.value.hasUnsavedEdits }
        assertMissing("Discard unsaved changes?")
        purpose.assertTextContains("Keep the new purpose")
        tag("workflow_save").assertIsNotEnabled()
        purpose.performTextReplacement("A later edit")
        assertMissing("Discard unsaved changes?")
    }

    @Test
    fun savingEditorNeitherPreviewsNorAsksToDiscard() {
        openWorkflowDetail()
        val saveGate = LatchGate()
        app.fixture.beforeInstructionSave = { saveGate.hold() }
        text("Edit instructions").performClick()
        desc("Purpose").performTextReplacement("Read the launch notes.")
        val editor = tag("workflow_editor_fields")
        val save = tag("workflow_save")
        releaseLatches(saveGate.release) {
            save.clickAndExpect { await { saveGate.started.count == 0L } }
            val bounds = editor.bounds()
            val back = PredictiveBackGesture(compose)
            back.start()
            assertEquals(bounds, editor.bounds())
            back.commit()
            save.assertIsNotEnabled()
            assertMissing("Discard unsaved changes?")
        }
        waitFor("Read the launch notes.")
    }

    @Test
    fun pendingWorkflowHandoffKeepsTheDetailPaneInPlace() {
        app.gate.signalAndAwait { waitFor("Personal chat") }
        openWorkflowDetail()
        val requestGate = LatchGate()
        app.fixture.beforeDraftRead = { requestGate.hold() }
        releaseLatches(requestGate.release) {
            tag("workflow_use").assertEnabledAndClick()
            waitIdle { requestGate.started.count == 0L }
            val title = tag("workflow_detail_title")
            val bounds = title.bounds()
            val back = PredictiveBackGesture(compose)
            back.start()
            assertEquals(bounds, title.bounds())
            back.commit()
            title.assertIsDisplayed()
        }
        waitForTag("message_input")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideWorkflowDeselectionWaitsForRelease() {
        openWorkflowDetail()
        val title = tag("workflow_detail_title")
        val directory = tag("workflow_directory")
        val titleBounds = title.bounds()
        val directoryBounds = directory.bounds()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(titleBounds, title.bounds())
        assertEquals(directoryBounds, directory.bounds())
        back.commit()
        title.assertDoesNotExist()
        tag("workflow_row_$WORKFLOW_RELEASE").assertIsDisplayed()
    }

    @Test
    @Config(application = WorkflowTriggerRootApplication::class)
    fun directConnectorAndDraftReturnToTheDirectWorkflowBeforeItsSource() {
        app.gate.countDown()
        awaitAnyMatch(hasText("Personal chat")).performClick()
        val source = waitForWorkflowTrigger()
        source.clickAndExpect { waitForTag("workflow_detail_title") }
        awaitAnyMatch(hasText("View connections")).scrollAndClick()
        waitForTag("connector-detail")
        val back = PredictiveBackGesture(compose)
        back.assertSlides(tag("connector-detail"))
        back.commit()
        val workflow = tag("workflow_detail_title").assertIsDisplayed()
        tag("workflow_use").clickAndExpect { waitForTag("message_input") }
        back.assertSlides(tag("message_input"))
        back.commit()
        workflow.assertIsDisplayed()
        back.assertSlides(workflow)
        back.commit()
        source.assertIsDisplayed()
    }

    @Test
    @KeyboardInput
    fun cancelledSectionEditorBackDoesNotScrollUnderlayBeforeCommit() {
        app.fixture.additionalRules = fillerGithubRules(10)
        openWorkflowDetail()
        val automationsTab = tag("workflow_tab_automations")
        automationsTab.performClick()
        val detailList = node(hasScrollToIndexAction() and inTag("workflow_detail"))
        val addAutomation = text("Add automation")
        addAutomation.focus().assertIsFocused()
        detailList.performScrollToKey("workflow_trigger_rules_heading")
        val tabsBottom = automationsTab.bounds().bottom
        val heading = text("Your automations")
        val beforeTop = heading.bounds().top
        val message =
            "Expected Your automations heading behind sticky tabs before opening editor " +
                "(top=$beforeTop, tabsBottom=$tabsBottom)"
        assertTrue(message, beforeTop < tabsBottom - 1.dp)
        addAutomation.assertIsFocused().press(Key.Enter)
        val editor = tag("workflow_editor_fields").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        val revealedHeading = unmergedText("Your automations")
        val revealedTabs = unmergedTag("workflow_tab_automations")

        back.assertSlides(editor)
        val diagnostic = "Expected underlay scroll to wait until Back commits"
        assertTrue(diagnostic, revealedHeading.bounds().top < revealedTabs.bounds().bottom - 1.dp)
        back.cancel()
        editor.assertIsDisplayed()
        back.assertSlides(editor)
        val reason = "Expected cancelled drag to leave underlay scroll unchanged"
        assertTrue(reason, revealedHeading.bounds().top < revealedTabs.bounds().bottom - 1.dp)
        back.commit()
        text("Add automation").assertDisplayedAndFocused()
        val failureMessage =
            "Expected committed Back to scroll Your automations clear of sticky tabs"
        assertTrue(failureMessage, heading.bounds().top >= automationsTab.bounds().bottom - 1.dp)
    }

    @Test
    fun phoneHubWorkflowKeepsDetailVisibleWhileExiting() {
        openWorkflowDetail()
        tag("workflow_detail_title").assertIsDisplayed()
        compose.runWithManualClock {
            clickBack()
            advanceAndExpect(80) { unmergedTag("workflow_detail_title").assertExists() }
            unmergedText("Select a workflow").assertDoesNotExist()
            advance(250)
        }
        tag("workflow_detail_title").assertDoesNotExist()
        tag("workflow_row_$WORKFLOW_RELEASE").assertIsDisplayed()
    }
}

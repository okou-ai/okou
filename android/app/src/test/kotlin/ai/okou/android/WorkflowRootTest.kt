package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.feature.workflows.R as WorkflowsR
import ai.okou.android.workflows.WorkflowDraftOutcome
import android.app.TimePickerDialog
import android.os.Looper
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.width
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

open class WorkflowRootApplication : TestOkouApplication() {
    internal lateinit var fixture: WorkflowApiFixture
    internal lateinit var connectorFixture: ConnectorApiFixture
    val gate = CountDownLatch(1)

    override fun onCreate() {
        fixture = WorkflowApiFixture(chats = ComposerApiFixture(simulateHistory = false).chats)
        fixture.beforeCatalog = { gate.await() }
        chatService = fixture.service
        composerService = fixture.service
        searchService = fixture.service
        workflows = fixture.service.workflowService
        connectorFixture = ConnectorApiFixture()
        connectorService = connectorFixture.service
        journalStore =
            ComposerJournalStore(this, noBackupFilesDir.resolve("workflow-${UUID.randomUUID()}"))
        super.onCreate()
    }
}

private const val WorkflowTriggerId = "a2251dc3-8888-4888-8888-888888888888"
private const val WorkflowTriggerTag = "trigger_source_$WorkflowTriggerId"

class WorkflowTriggerRootApplication : WorkflowRootApplication() {
    override fun onCreate() {
        super.onCreate()
        // Seed before MainActivity can warm Personal chat past the trigger's sequence.
        val payload =
            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowName":"Release checklist","workflowId":"$WORKFLOW_RELEASE"},{"type":"text","text":"This workflow started on schedule."}]}}"""
        fixture.chats.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    WorkflowTriggerId,
                    1,
                    type = "input.automation",
                    payload = payload,
                ),
            ),
        )
    }
}

internal abstract class WorkflowRootTestFixture {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    internal val app
        get() = compose.activity.application as WorkflowRootApplication

    @After
    fun tearDown() {
        val application = app
        application.gate.countDown()
        application.fixture.use {
            try {
                val jobs = compose.runOnIdle {
                    currentReadySession()
                        ?.let {
                            listOfNotNull(
                                it.chats.viewModelScope.coroutineContext[Job],
                                it.composer.viewModelScope.coroutineContext[Job],
                                it.search.viewModelScope.coroutineContext[Job],
                                it.workflows?.viewModelScope?.coroutineContext?.get(Job),
                                it.connectors?.viewModelScope?.coroutineContext?.get(Job),
                            )
                        }
                        .orEmpty()
                }
                compose.activityRule.scenario.close()
                compose.waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    jobs.all { it.isCompleted }
                }
            } finally {
                application.connectorFixture.use {
                    runBlocking { checkNotNull(application.journalStore).close() }
                }
            }
        }
    }

    protected fun openWorkflowsHub() {
        tag("workspace_search_entry").performClick()
        selectTab("Workflows")
    }

    protected fun openWorkflowDetail(id: String = WORKFLOW_RELEASE) {
        openHubWithCatalog(waitRowId = id)
        tag("workflow_row_$id").performClick()
        awaitAny(hasTestTag("workflow_detail_title"))
    }

    protected fun openAutomations(id: String = WORKFLOW_RELEASE) {
        openWorkflowDetail(id)
        tag("workflow_tab_automations").performClick()
    }

    protected fun openAddAutomation(id: String = WORKFLOW_RELEASE, keyboard: Boolean = false) {
        openAutomations(id)
        val add = text("Add automation")
        if (keyboard) add.pressEnter() else add.performClick()
    }

    protected fun openEditInstructions() {
        openWorkflowDetail()
        text("Edit instructions").performClick()
    }

    protected fun fillerGithubRules(count: Int): List<String> =
        List(count) { index ->
            """{"id":"filler-$index","ownerUserId":"user-a","enabled":false,"chatThreadId":"$CHAT_PERSONAL","nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"github-pull-request","eventConfig":{"provider":"github","event":"pull_request","repository":"example/repo-$index","action":"opened","filters":{}},"schedule":null,"scheduleSummary":null}"""
        }

    protected fun scrollToRule(id: String) {
        node(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag("workflow_detail")))
            .performScrollToKey(id)
    }

    protected fun withHardwareKeyboard(run: () -> Unit) = compose.withKeyboardInput(block = run)

    protected fun SemanticsNodeInteraction.pressEnter() = focus().assertIsFocused().press(Key.Enter)

    protected fun selectScope(label: String) {
        tag("workflow_scope_filter").performClick()
        node(hasText(label) and hasAnyAncestor(isPopup())).performClick()
    }

    protected fun assertScopeState(label: String) {
        tag("workflow_scope_filter").assert(hasState(label))
    }

    protected fun selectGmailTrigger() {
        text("Event").performClick()
        text("Google Calendar · Event created").performClick()
        text("Gmail · Message received").performClick()
    }

    protected fun waitFor(label: String) = awaitAny(hasText(label))

    protected fun waitForTag(tag: String) = awaitAny(hasTestTag(tag))

    protected fun waitForWorkflowTrigger(clickable: Boolean = false): SemanticsNodeInteraction {
        val tag = hasTestTag(WorkflowTriggerTag)
        val source = if (clickable) tag and hasClickAction() else tag
        try {
            waitExists(source)
        } catch (error: ComposeTimeoutException) {
            val history = compose.runOnUiThread {
                currentReadySession()?.chats?.history?.uiState?.value
            }
            val hasTrigger = history?.transcript?.persistedIds?.contains(WorkflowTriggerId)
            throw AssertionError(
                "Waiting for $WorkflowTriggerTag in $CHAT_PERSONAL, thread=${history?.thread?.id}, " +
                    "phase=${history?.phase}, source=${history?.source}, " +
                    "networkSeq=${history?.confirmation?.cursor?.seqId}, " +
                    "cachedSeq=${history?.cachedConfirmation?.cursor?.seqId}, " +
                    "triggerInHistory=$hasTrigger",
                error,
            )
        }
        return node(source)
    }

    // Wait for the directory row's async automation rules and connection status to settle.
    protected fun waitForSettledReleaseRow() =
        awaitAny(hasTestTag("workflow_row_$WORKFLOW_RELEASE") and hasText("Needs connection"))

    protected fun SemanticsNodeInteraction.assertLabelLarge() =
        assertTypography(14.sp, 20.sp, FontWeight.Medium)

    protected fun back() = compose.runOnIdle {
        compose.activity.onBackPressedDispatcher.onBackPressed()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h840dp",
    application = WorkflowRootApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkflowPaneRootTest : WorkflowRootTestFixture() {
    @Test
    fun chatShowsBoundRulesBeforeAnyTriggerAndOpensTheMatchingRule() {
        app.fixture.additionalRules = fillerGithubRules(10)
        app.gate.countDown()
        awaitText("Personal chat").performClick()
        val actions = hasContentDescription("Chat actions")
        awaitNode(actions).assertIsDisplayed()
        val draft = "Review these changes before sending"
        val editor = hasTestTag("message_input") and hasSetTextAction() and isEnabled()
        awaitNode(editor).performTextReplacement(draft)
        waitExists(editor and hasText(draft))
        node(actions).performClick()
        val path = "/api/chat-threads/$CHAT_PERSONAL/workflow-automations"
        assertEquals(0, requestCount(path))
        inMenu("Automations").performClick()
        awaitTag("chat_automation_list").performScrollToKey("weekday")
        awaitTag("chat_run_weekday").assertIsEnabled().performClick()
        waitFor("Added to queue")
        assertEquals(1, requestCount("/api/workflow-automations/weekday/run", "POST"))
        assertFalse(app.fixture.active.get())
        tag("chat_automation_list").performScrollToKey("gmail")
        node(hasText("View rule") and ruleAncestor("gmail"), useUnmergedTree = true).performClick()
        awaitTag("workflow_rule_gmail").assertIsDisplayed()
        tag("workflow_tab_automations").assertIsSelected()
        assertTrue(requestCount("/api/workflows/$WORKFLOW_RELEASE", "GET") > 0)
        back()
        awaitTag("chat_automation_list")
        awaitTag("chat_run_gmail").assertIsDisplayed()
        await { requestCount(path, "GET") >= 2 }
        back()
        awaitNode(actions).assertIsDisplayed()
        awaitNode(editor and hasText(draft)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1120dp-h800dp-night")
    fun emptyAutomationsPageSurvivesRecreationInTheDetailPane() {
        interceptPath("/api/chat-threads/$CHAT_PERSONAL/workflow-automations") { _, _ ->
            jsonResponse("[]")
        }
        awaitText("Personal chat").performClick()
        awaitNode(hasContentDescription("Chat actions")).performClick()
        inMenu("Automations").performClick()
        awaitText("No automations yet").assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        awaitText("No automations yet").assertIsDisplayed()
        back()
        awaitNode(hasContentDescription("Chat actions")).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1120dp-h800dp")
    fun closingSearchWithASelectedWorkflowRestoresHomeAfterRecreation() {
        openWorkflowDetail()
        compose.runWithManualClock {
            node(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("chat_search")))
                .performClick()
            compose.mainClock.advanceTimeBy(48)
            compose.activityRule.scenario.recreate()
        }
        waitForTag("workspace_search_entry")
        tag("workflow_detail_title").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    fun largeDetailTabsKeepEqualWidthsAndRevealTheKeyboardSelection() =
        withFontScale(2f, recreate = false) {
            withHardwareKeyboard {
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
                    val tabText = text(label, useUnmergedTree = true)
                    assertEquals(label, 1, tabText.textLayoutResult().lineCount)
                    val fullWidth = with(compose.density) { tabText.bounds().width.toPx() }
                    assertEquals(
                        label,
                        fullWidth,
                        tabText.fetchSemanticsNode().boundsInRoot.width,
                        1f,
                    )
                }
                instructions.focus()
                verifyTab(instructions, "Instructions")
                val instructionBounds = instructions.bounds()
                assertEquals(pendingTabHeight, instructionBounds.height)
                instructions.press(Key.MoveEnd)
                verifyTab(automations, "Automations")
                val bounds = automations.bounds()
                assertEquals(instructionBounds.width, bounds.width)
                assertTrue(bounds.height >= 48.dp)
                automations.press(Key.MoveHome)
                verifyTab(instructions, "Instructions")
                tag("workflow_use").assertIsDisplayed().assertIsEnabled()
            }
        }

    @Test
    fun pinnedDetailTabsRestoreTheReadingPositionWhenReturningToInstructions() {
        val body = (1..35).joinToString("\n") { "Check release item $it." }
        app.fixture.instruction = body
        openWorkflowDetail()
        val use = tag("workflow_use")
        val useBounds = use.assertIsDisplayed().bounds()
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
        text("Trigger rules").assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        awaitTag("workflow_tab_automations").assertIsSelected()
        instructions.performClick().assertIsSelected()
        assertEquals(readingTop, bodyText.bounds().top)
        assertEquals(useBounds, use.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h720dp")
    fun wideDirectoryKeepsTheFullTitleAndNewActionAtLargeTextSize() =
        withFontScale(2f) {
            openHubWithCatalog(waitLabel = "Release checklist")
            val heading =
                node(
                    hasText("Only me") and
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
                    useUnmergedTree = true,
                )
            assertEquals(1, heading.textLayoutResult().lineCount)
            val newAction = tag("workflow_create").assertIsEnabled()
            val newLabel = text("New", useUnmergedTree = true).assertIsDisplayed()
            assertEquals(tag("chat_search_bar").bounds().right, newLabel.bounds().right)
            assertTrue(newAction.bounds().height >= 48.dp)
            desc("Back").performClick()
            tag("workspace_search_entry").assertIsDisplayed()
        }

    @Test
    @Config(qualifiers = "en-rUS-w800dp-h720dp")
    fun directoryNewLabelAlignsWithTheCappedSearchField() {
        app.gate.countDown()
        openWorkflowsHub()
        val searchBar = tag("chat_search_bar").bounds()
        assertEquals(720.dp - 32.dp - 48.dp - 8.dp, searchBar.width)
        assertEquals(searchBar.right, text("New", useUnmergedTree = true).bounds().right)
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
        assertTrue(
            "Reachable result height: ${resultBounds.height} px",
            resultBounds.height >= with(compose.density) { 48.dp.toPx() },
        )
        row.performTouchInput { click() }
        awaitTag("workflow_detail_title").assertTextContains(app.fixture.releaseTitle)
        back()
        waitForTag(rowTag)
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
        assertTrue(
            "Edit action unobscured height: ${visibleHeight}px",
            visibleHeight >= with(compose.density) { 48.dp.toPx() },
        )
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
            subject.performScrollTo().assertIsDisplayed().assertTextContains("Release summary")
            text("View connections").performScrollTo().assertIsDisplayed().assertIsEnabled()
            val save = tag("workflow_save")
            val saveBounds =
                save.performScrollTo().assertIsDisplayed().assertIsNotEnabled().bounds()
            interceptPath("/api/connectors/connected") { _, _ -> httpStatusResponse(400) }
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            val feedback = "Couldn’t refresh. Showing the last loaded data."
            awaitText(feedback).assertIsDisplayed()
            assertEquals(saveBounds, save.bounds())
            desc("Dismiss").assertDoesNotExist()
            compose.mainClock.advanceTimeBy(5_500L)
            text(feedback).assertDoesNotExist()
            assertEquals(saveBounds, save.assertIsDisplayed().assertIsNotEnabled().bounds())
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h840dp",
    application = WorkflowTriggerRootApplication::class,
)
internal class WorkflowTriggerRootTest : WorkflowRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun catalogDenialMakesTheVisibleWorkflowTriggerStaticDuringSearch() {
        val gate = app.gate
        val requested = AtomicBoolean()
        interceptPath("/api/workflows") { _, _ ->
            requested.set(true)
            gate.await()
            httpStatusResponse(403)
        }
        awaitText("Personal chat").performClick()
        waitForWorkflowTrigger()
        openSearch("Personal")
        await { requested.get() }
        node(hasTestTag(WorkflowTriggerTag) and hasClickAction()).assertIsDisplayed()
        gate.countDown()
        val staticSource = hasTestTag(WorkflowTriggerTag) and !hasClickAction()
        waitExists(staticSource)
        node(staticSource).assertIsDisplayed()
    }

    @Test
    fun triggerSourceOpensAutomationDetailsAndReturnsFocusToTheSource() = withHardwareKeyboard {
        app.gate.countDown()
        awaitText("Personal chat").performClick()
        val source = waitForWorkflowTrigger()
        val position = source.bounds()
        source.pressEnter()
        assertAutomationsOpen("Release checklist")
        compose.activityRule.scenario.recreate()
        assertAutomationsOpen()
        back()
        waitExists(hasTestTag(WorkflowTriggerTag) and isFocused())
        assertEquals(position, source.bounds())
        text("Scheduled run started.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun triggerSourceReturnsToTheConversationWithWorkspaceSearchStillOpen() = withHardwareKeyboard {
        app.gate.countDown()
        awaitText("Personal chat").performClick()
        val source = waitForWorkflowTrigger()
        openSearch("Personal")
        source.pressEnter()
        assertAutomationsOpen()
        back()
        tag("chat_search_query").assertTextContains("Personal")
        waitExists(hasTestTag(WorkflowTriggerTag) and isFocused())
    }

    @Test
    fun triggerCanOpenAWorkflowCreatedSinceTheCatalogWasRead() {
        app.fixture.releaseInCatalog = false
        openHubWithCatalog(waitRowId = WORKFLOW_SHARED)
        back()
        app.fixture.releaseInCatalog = true
        awaitText("Personal chat").performClick()
        waitForWorkflowTrigger(clickable = true).performClick()
        assertAutomationsOpen("Release checklist")
    }

    private fun assertAutomationsOpen(title: String? = null) {
        val header = awaitTag("workflow_detail_title")
        if (title != null) header.assertTextContains(title)
        tag("workflow_tab_automations").assertIsSelected()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h840dp",
    application = WorkflowRootApplication::class,
)
internal class WorkflowRootTest : WorkflowRootTestFixture() {
    @Test
    fun blankWorkflowNameUsesTheCommandWithoutRenamingOnPurposeSave() {
        val blankTitle = "   "
        val command = "release-review"
        app.fixture.releaseTitle = blankTitle
        openHubWithCatalog()
        tag("chat_search_query").performTextInput("/$command")
        text(command).assertIsDisplayed().performClick()
        awaitTag("workflow_detail_title").assertTextContains(command)
        tag("workflow_use").assertIsEnabled()
        text("Edit instructions").performClick()
        desc("Display name").assertTextContains(command)
        val updatedPurpose = "Review the final launch assets."
        desc("Purpose").performTextReplacement(updatedPurpose)
        tag("workflow_save").assertIsEnabled().performClick()
        awaitTag("workflow_detail_title").assertTextContains(command)
        awaitText(updatedPurpose).assertIsDisplayed()
        assertEquals(
            setOf("description"),
            requestJson("PATCH") { it == "/api/workflows/$WORKFLOW_RELEASE" }.keys,
        )
        assertEquals(blankTitle, app.fixture.releaseTitle)
    }

    @Test
    fun compactWorkflowBackRestoresTheActivatedDirectoryRow() = withHardwareKeyboard {
        openHubWithCatalog()
        val row = tag("workflow_row_$WORKFLOW_RELEASE")
        row.pressEnter()
        waitForTag("workflow_detail_title")
        back()
        row.assertIsDisplayed().assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideWorkflowKeepsTheActivatedDirectoryRowFocused() = withHardwareKeyboard {
        app.gate.countDown()
        tag("workspace_search_entry").performClick()
        val entry = tag("search_directory_Workflows")
        entry.assertIsDisplayed().pressEnter()
        tag("search_type_Workflows").assertIsSelected().assertIsFocused()
        val row = awaitTag("workflow_row_$WORKFLOW_RELEASE")
        row.pressEnter()
        waitForTag("workflow_detail_title")
        row.assertIsDisplayed().assertIsSelected().assertIsFocused()
        back()
        tag("workflow_detail_title").assertDoesNotExist()
        tag("search_type_Workflows").assertIsSelected()
        row.assertIsDisplayed().assertIsFocused()
        tag("search_type_All").performScrollTo().pressEnter()
        entry.assertIsDisplayed().assertIsFocused()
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
            compose.mainClock.advanceTimeByFrame()
            query.assertIsDisplayed()
            compose.mainClock.advanceTimeBy(200)
            loading.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(80)
            val loadingBounds = loading.assertIsDisplayed().bounds()
            assertEquals(0.dp, loadingBounds.left)
            assertEquals(412.dp, loadingBounds.right)
            assertEquals(16.dp, loadingBounds.right - tag("chat_search_bar").bounds().right)
        }
        gate.countDown()
        val feedback = awaitText("Couldn’t load").assertIsDisplayed().assert(hasLiveRegion())
        loading.assertDoesNotExist()
        query.assertIsDisplayed()
        tag("workflow_create").assertIsEnabled()
        val bounds = feedback.bounds()
        val viewport = tag("workflow_read_failure").bounds()
        val center = (viewport.left + viewport.right) / 2
        assertTrue((bounds.left + bounds.right) / 2 in (center - 1.dp)..(center + 1.dp))
        assertTrue(bounds.top > tag("search_type_Workflows").bounds().bottom)
        feedback.assertTypography(16.sp, 24.sp)
        selectScope("Workspace shared")
        feedback.assertIsDisplayed()
        back()
        tag("workspace_search_entry").assertIsDisplayed()
    }

    @Test
    fun cachedCatalogFailureOverlaysTheDirectoryWithoutMovingRowsOrReplaying() {
        app.gate.countDown()
        openWorkflowsHub()
        waitForSettledReleaseRow()
        back()
        val gate = CountDownLatch(1)
        val originalResponse = app.fixture.chats.commandResponse
        interceptPath("/api/workflows") { _, _ ->
            gate.await()
            httpStatusResponse(400)
        }
        openWorkflowsHub()
        val row = tag("workflow_row_$WORKFLOW_RELEASE")
        val original = releaseLatchesResult(gate) { row.assertIsDisplayed().bounds() }
        val message = "Couldn’t refresh. Showing the last loaded workflows."
        waitFor(message)
        val feedbackBounds = tag("workflow_read_snackbar").assertIsDisplayed().bounds()
        val directory = tag("workflow_directory").bounds()
        assertEquals(original, row.bounds())
        assertEquals(12.dp, feedbackBounds.left - directory.left)
        assertEquals(8.dp, directory.bottom - feedbackBounds.bottom)
        val snackText = text(message).assertIsDisplayed()
        assertEquals(16.dp, snackText.bounds().left - feedbackBounds.left)
        snackText.assertTypography(14.sp, 20.sp)
        val tabNode = tag("search_type_Workflows")
        assertTrue(tabNode.bounds().height >= 32.dp)
        assertTrue(
            tabNode.fetchSemanticsNode().touchBoundsInRoot.height >=
                with(compose.density) { 48.dp.toPx() },
        )
        selectScope("Workspace shared")
        assertMissing(row, text(message))
        tag("workflow_row_$WORKFLOW_SHARED").assertIsDisplayed()
        selectScope("All")
        row.assertIsDisplayed()
        text(message).assertDoesNotExist()
        back()
        val nextRead = CountDownLatch(1)
        val chats = app.fixture.chats
        chats.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/workflows") nextRead.await()
            originalResponse(request)
        }
        releaseLatches(nextRead) {
            openWorkflowsHub()
            row.assertIsDisplayed()
            text(message).assertDoesNotExist()
            compose.activityRule.scenario.recreate()
            row.assertIsDisplayed()
            text(message).assertDoesNotExist()
        }
    }

    @Test
    fun leavingAutomationTabRetiresItsConnectionReadFeedback() {
        openHubWithCatalog(waitLabel = "Needs connection")
        tag("workflow_row_$WORKFLOW_RELEASE").performClick()
        waitForTag("workflow_detail_title")
        val nextRead = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        val firstRefresh = AtomicBoolean(true)
        interceptPath("/api/connectors/connected") { request, respond ->
            if (firstRefresh.getAndSet(false)) httpStatusResponse(400)
            else {
                nextRead.countDown()
                finishRead.await()
                respond(request)
            }
        }
        releaseLatches(finishRead) {
            val automations = tag("workflow_tab_automations")
            automations.performClick()
            val feedback =
                awaitText(app.getString(WorkflowsR.string.workflow_refresh_failed))
                    .assertIsDisplayed()
            tag("workflow_tab_instructions").performClick()
            feedback.assertDoesNotExist()
            automations.performClick().assertIsSelected()
            await { nextRead.count == 0L }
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
        val art = tag("content-empty-illustration").assertIsDisplayed().bounds()
        assertTrue(art.top > tag("search_type_Workflows").bounds().bottom)
        assertEquals((art.left + art.right).value, (titleBounds.left + titleBounds.right).value, 2f)
        assertEquals(16f, (titleBounds.top - art.bottom).value, 1f)
        assertEquals(8.dp, clearBounds.top - titleBounds.bottom)
        assertTrue(clearBounds.height >= 48.dp)
        clear.performClick()
        assertDisplayed(tag("workflow_row_$WORKFLOW_RELEASE"), tag("workflow_create"))
    }

    @Test
    fun emptyWorkflowScopeReturnsFocusToTheFilter() = withHardwareKeyboard {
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
    fun workflowDirectoryScopesRulesAndReturnsFromDraftWithoutSending() {
        assertEquals(0, requestCount("/api/workflows"))
        openWorkflowsHub()
        tag("chat_search_query").assertIsDisplayed()
        val newButton = tag("workflow_create").bounds()
        val newLabel = text("New", useUnmergedTree = true)
        newLabel.assertLabelLarge()
        val newTextBounds = newLabel.bounds()
        assertEquals(16.dp, newButton.right - newTextBounds.right)
        assertEquals(38.dp, newTextBounds.left - newButton.left)
        app.gate.countDown()
        waitFor("Release checklist")
        fun heading(label: String) =
            node(hasText(label) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
                .assertIsDisplayed()
                .bounds()
        assertTrue(heading("Workspace shared").top > heading("Only me").bottom)
        val row = tag("workflow_row_$WORKFLOW_RELEASE").bounds()
        assertTrue(row.height >= 80.dp)
        val barBounds = tag("chat_search_bar").bounds()
        assertEquals(16.dp, row.left)
        assertEquals(barBounds.right, row.right)
        assertEquals(barBounds.right, newTextBounds.right)
        selectScope("Workspace shared")
        text("Release checklist").assertDoesNotExist()
        tag("workflow_row_$WORKFLOW_SHARED").performClick()
        waitForTag("workflow_detail_title")
        assertTrue(tag("workflow_use").bounds().height >= 48.dp)
        text("Edit instructions").assertDoesNotExist()
        back()
        selectScope("All")
        tag("chat_search_query").performTextInput("/release-review")
        text("Release follow-up").assertDoesNotExist()
        tag("workflow_row_$WORKFLOW_RELEASE").performClick()
        waitForTag("workflow_detail_title")
        text("Edit instructions").performClick()
        val save = tag("workflow_save").assertIsNotEnabled()
        val name = desc("Display name")
        val purpose = desc("Purpose")
        val purposeTop = purpose.bounds().top
        name.performTextReplacement(" ")
        text("Enter a display name.").assertDoesNotExist()
        name.performImeAction()
        text("Enter a display name.").assertIsDisplayed()
        name.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.Error, "Enter a display name."),
        )
        assertEquals(purposeTop, purpose.bounds().top)
        save.assertIsNotEnabled()
        name.performTextReplacement("x".repeat(257))
        text("Use 256 characters or fewer.").assertIsDisplayed()
        save.assertIsNotEnabled()
        name.performTextReplacement("Release checklist")
        text("Use 256 characters or fewer.").assertDoesNotExist()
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
        save.performClick()
        waitForTag("workflow_detail_title")
        text(instructions).assertIsDisplayed()
        assertEquals(instructions, app.fixture.instruction)
        tag("workflow_tab_automations").performClick()
        waitFor("Paused · Needs connection")
        assertDisplayed(text("Trigger rules"), text("Time zone · Shanghai (UTC+8)"))
        ruleNode("weekday", "Edit").performClick()
        text("Shanghai (UTC+8)").assertIsDisplayed()
        val staysPaused = app.getString(WorkflowsR.string.workflow_rule_stays_paused)
        text(staysPaused).performScrollTo().assertIsDisplayed()
        back()
        text("Add automation").performClick()
        selectGmailTrigger()
        desc("Subject contains").performTextInput("Release")
        assertDisplayed(
            text("A Gmail connection is required to save this rule."),
            text("View connections"),
        )
        save.assertIsNotEnabled()
        back()
        text(discardMessage()).assertIsDisplayed()
        text("Discard").performClick()
        tag("workflow_toggle_weekday").performClick()
        waitFor("Enabled")
        text(" · Shanghai (UTC+8)", substring = true).assertIsDisplayed()
        assertTrue(app.fixture.active.get())
        ruleNode("weekday", "Edit").performClick()
        text("Shanghai (UTC+8)").assertIsDisplayed()
        text(staysPaused).assertDoesNotExist()
        back()
        tag("workflow_use").performTouchInput { click() }
        awaitTag("message_input").assertTextContains("/release-review Keep my existing draft")
        assertEquals(
            0,
            requestCount("/api/chat-threads", "POST") + requestCount("/api/chat/events", "POST"),
        )
        back()
        tag("workflow_tab_automations").assertIsSelected()
        tag("workflow_use").assertIsNotFocused()
        text("Enabled").assertIsDisplayed()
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
                    awaitTag("workflow_loading").assertIsDisplayed().bounds(),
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
    fun returningFromWorkflowCreationRechecksTheFreshDirectory() = withHardwareKeyboard {
        openHubWithCatalog(waitLabel = "Release checklist")
        selectScope("Workspace shared")
        val query = tag("chat_search_query")
        query.performTextInput("follow-up")
        assertEquals(1, requestCount("/api/workflows", "GET"))
        val create = tag("workflow_create")
        create.pressEnter()
        awaitTag("message_input")
            .assertTextContains("Help me create a private workflow.", substring = true)
        back()
        waitFor("Release follow-up")
        create.assertIsFocused()
        query.assertTextContains("follow-up")
        text("Release checklist").assertDoesNotExist()
        await { requestCount("/api/workflows", "GET") == 2 }
    }

    @Test
    fun keyboardUseReturnsToTheSameDetailTabAndFooter() = withHardwareKeyboard {
        openWorkflowDetail()
        val automations = tag("workflow_tab_automations")
        automations.performClick().assertIsSelected()
        val use = tag("workflow_use")
        val before = use.bounds()
        assertEquals(tag("workflow_tab_instructions").bounds().left, before.left)
        assertEquals(automations.bounds().right, before.right)
        use.pressEnter()
        awaitTag("message_input").assertTextContains("/release-review Keep my existing draft")
        back()
        automations.assertIsSelected()
        assertEquals(before, use.assertIsFocused().bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun workflowCreationReturnsToTheDirectoryAfterTheWindowNarrows() = withHardwareKeyboard {
        withWindowEnvironment {
            openAutomations()
            val create = tag("workflow_create").assertIsDisplayed()
            create.pressEnter()
            waitForTag("message_input")
            resizeWindow("en-rUS-w412dp-h892dp")
            waitForTag("message_input")
            back()
            tag("workflow_directory").assertIsDisplayed()
            tag("workflow_detail").assertDoesNotExist()
            create.assertIsFocused()
        }
    }

    @Test
    fun detailExplainsADraftReadFailureBesideUse() = withHardwareKeyboard {
        openWorkflowDetail()
        app.fixture.disconnectDraftRead = true
        val error = "Couldn’t open the new chat draft. Your draft is kept."
        text("Workflow instructions").assertIsDisplayed()
        text(error).assertDoesNotExist()
        val use = tag("workflow_use").assertIsEnabled()
        use.pressEnter()
        compose.waitForRetryError(error)
        assertTrue(
            text(error).assertIsDisplayed().bounds().bottom <=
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
    fun failedDraftReadKeepsFocusOnTheTabTheUserMovedTo() = withHardwareKeyboard {
        app.gate.countDown()
        waitFor("Personal chat")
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
    fun editorRetainsInputAndFocusAfterTransportFailure() = withHardwareKeyboard {
        openWorkflowDetail()
        app.fixture.disconnectInstructionSave = true
        val original = app.fixture.instruction
        text("Edit instructions").assertIsEnabled().performClick()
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
        for (label in listOf("Save", "Cancel")) text(label, useUnmergedTree = true)
            .assertLabelLarge()
        save.focus().assertIsFocused()
        val selection = instruction.selection()
        text(error).assertDoesNotExist()
        withGate({ app.fixture.beforeInstructionSave = it }) {
            save.performClick()
            save
                .assertIsNotEnabled()
                .assertIsFocused()
                .assertContentDescriptionEquals("Save")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .assert(hasState("Saving…"))
                .assert(hasLiveRegion())
            assertEquals(saveBounds, save.bounds())
            assertEquals(cancelBounds, cancel.assertIsNotEnabled().bounds())
            desc("Back").assertIsNotEnabled()
            assertEquals(fieldsBounds, fields.bounds())
            save.press(Key.Enter)
        }
        waitFor(error)
        instruction.assertTextContains("Check the launch owner.")
        assertEquals(selection, instruction.selection())
        assertEquals(
            8.dp,
            save.assertIsEnabled().assertIsFocused().bounds().top - text(error).bounds().bottom,
        )
        assertEquals(saveBounds, save.bounds())
        assertEquals(cancelBounds, cancel.bounds())
        assertEquals(fieldsBounds, fields.bounds())
        assertEquals(1, requestCount("/api/workflows/$WORKFLOW_RELEASE", "PATCH"))
        app.fixture.disconnectInstructionSave = false
        assertEquals(original, app.fixture.instruction)
        save.performClick()
        waitForTag("workflow_detail_title")
        text("Check the launch owner.").assertIsDisplayed()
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
        assertTrue(
            text(error).assertIsDisplayed().bounds().bottom <= save.assertIsEnabled().bounds().top,
        )
        instruction.performTextReplacement("Check the launch owner and date.")
        text(error).assertDoesNotExist()
        text("Cancel").performClick()
        text("Discard").performClick()
        waitFor(latest)
        assertEquals(
            detailReadsBeforeSave + 1,
            requestCount("/api/workflows/$WORKFLOW_RELEASE", "GET"),
        )
    }

    @Test
    fun keyboardArrowsSelectAndFocusTheAdjacentDetailTabs() = withHardwareKeyboard {
        openWorkflowDetail()
        val instructions = tag("workflow_tab_instructions")
        val automations = tag("workflow_tab_automations")
        for (label in listOf("Instructions", "Automations", "Use in chat")) {
            text(label, useUnmergedTree = true).assertLabelLarge()
        }
        instructions.focus().assertIsFocused()
        instructions.press(Key.DirectionRight)
        automations.assertIsSelected().assertIsFocused()
        automations.press(Key.DirectionRight)
        instructions.assertIsSelected().assertIsFocused()
        instructions.press(Key.MoveEnd)
        automations.assertIsSelected().assertIsFocused()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h840dp",
    application = WorkflowRootApplication::class,
)
internal class WorkflowRuleRootTest : WorkflowRootTestFixture() {
    @Test
    fun closingInstructionsEditorReturnsKeyboardFocusToItsAction() = withHardwareKeyboard {
        openWorkflowDetail()
        val edit = text("Edit instructions")
        edit.pressEnter()
        text("Cancel").pressEnter()
        edit.assertIsFocused().press(Key.Enter)
        val field = desc("Workflow instructions")
        val draft = "Prepare the release.\n![Checklist](<https://example.test/checklist.png>)"
        field.performTextReplacement(draft)
        text("Cancel").pressEnter()
        text(discardMessage()).assertIsDisplayed()
        text("Keep editing").pressEnter()
        field.assertTextContains(draft)
        text("Cancel").pressEnter()
        text("Discard").pressEnter()
        edit.assertIsFocused()
        tag("workflow_detail_title").assertTextContains(app.fixture.releaseTitle)
    }

    @Test
    fun frequencyMenuMarksItsValueAndReturnsKeyboardFocus() = withHardwareKeyboard {
        openAddAutomation(keyboard = true)
        val weekdays = text("Weekdays")
        val selected = inMenu("Weekdays")
        val daily = inMenu("Daily")
        weekdays.pressEnter()
        inMenu("Weekdays", useUnmergedTree = true).assertLabelLarge()
        val popup = tag("workspace_popup").bounds()
        val row = selected.bounds()
        assertEquals(244.dp, popup.width)
        assertEquals(popup.width, row.width)
        assertTrue(row.height >= 48.dp)
        selected.assertIsSelected().assertIsFocused().press(Key.Tab)
        weekdays.assertIsFocused().press(Key.Enter)
        selected.assertIsSelected().assertIsFocused().press(Key.Escape)
        weekdays.assertIsFocused().press(Key.Enter)
        selected.assertIsFocused().press(Key.DirectionDown)
        daily.assertIsFocused().press(Key.Enter)
        text("Daily").assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun schedulePresetsKeepTheirDraftsAndReturnToTheConfirmedRule() = withHardwareKeyboard {
        openAddAutomation(WORKFLOW_SHARED, keyboard = true)
        val frequency = desc("Frequency")
        val monthDay = desc("Day of month")
        val monday = desc("Monday")
        val wednesday = desc("Wednesday")
        val save = tag("workflow_save")
        val firstDay = inMenu("Day 1")
        val lastDay = inMenu("Day 31")
        fun chooseFrequency(label: String) {
            frequency.pressEnter()
            inMenu(label).performClick()
            frequency.assertIsFocused().assertTextContains(label)
        }
        fun chooseLastDay() {
            monthDay.pressEnter()
            firstDay.assertIsFocused().press(Key.MoveEnd)
            lastDay.assertIsFocused().press(Key.Enter)
            monthDay.assertIsFocused().assertTextContains("Day 31")
        }
        chooseFrequency("Weekly")
        save.assertIsNotEnabled()
        val neighbor = wednesday.bounds()
        monday.pressEnter().assertIsFocused().assertIsSelected()
        assertEquals(neighbor, wednesday.bounds())
        save.assertIsEnabled()
        wednesday.pressEnter().assertIsFocused().assertIsSelected()
        chooseFrequency("Monthly")
        save.assertIsNotEnabled()
        chooseLastDay()
        monthDay.pressEnter()
        lastDay.assertIsDisplayed().assertIsSelected().assertIsFocused().press(Key.Escape)
        monthDay.assertIsFocused().assertTextContains("Day 31")
        chooseFrequency("Weekly")
        monday.assertIsSelected()
        wednesday.assertIsSelected()
        chooseFrequency("Monthly")
        monthDay.assertTextContains("Day 31")
        chooseFrequency("Weekly")
        save.assertIsEnabled().pressEnter()
        val rule = "shared-weekday"
        val edit = ruleNode(rule, "Edit")
        waitForTag("workflow_rule_$rule")
        edit.assertIsFocused()
        ruleNode(rule, "Weekly on Mon and Wed at 09:00").assertIsDisplayed()
        val path = "/api/workflows/$WORKFLOW_SHARED/automations"
        assertScheduleRequest("POST", path, "0 9 * * 1,3", "UTC", enabled = false)
        edit.pressEnter()
        monday.assertIsSelected()
        wednesday.assertIsSelected()
        save.assertIsNotEnabled()
        monday.pressEnter().pressEnter()
        save.assertIsNotEnabled()
        chooseFrequency("Monthly")
        save.assertIsNotEnabled()
        chooseLastDay()
        save.assertIsEnabled().pressEnter()
        waitFor("Monthly on day 31 at 09:00")
        edit.assertIsFocused()
        assertScheduleRequest(
            "PATCH",
            "/api/workflow-automations/$rule",
            "0 9 31 * *",
            "UTC",
            setOf("schedule"),
        )
        text("Paused").assertIsDisplayed()
    }

    @Test
    fun newScheduleUsesTheLocalTimezoneBeforePreferencesSync() {
        openWorkflowDetail()
        val pendingWrite = CompletableDeferred<Unit>()
        app.preferenceWrite = { _, save ->
            pendingWrite.await()
            save()
        }
        try {
            val preferences = readySession().preferences
            compose.runOnIdle {
                preferences.selectTimezone("Asia/Tokyo")
                assertEquals("UTC", preferences.uiState.value.confirmed.timezone)
            }
            tag("workflow_tab_automations").performClick()
            text("Add automation").assertIsEnabled().performClick()
            text("Tokyo (UTC+9)").assertIsDisplayed()
        } finally {
            pendingWrite.complete(Unit)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun discardConfirmationKeepsBothActionsReachableAfterResizingAtLargeText() =
        withWindowEnvironment {
            openEditInstructions()
            val input = desc("Display name")
            input.performTextReplacement("Prepare the release")
            val selection = TextRange(2, 8)
            input.focus().assertIsFocused().performTextInputSelection(selection)
            text("Cancel").performClick()
            val heading = "Discard unsaved changes?"
            waitFor(heading)
            resizeWindow("en-rUS-w900dp-h280dp", 2f)
            compose.activityRule.scenario.onActivity {
                assertEquals(280, it.resources.configuration.screenHeightDp)
                assertEquals(2f, it.resources.configuration.fontScale, 0f)
            }
            waitFor(heading)
            assertDisplayed(text(heading), text(discardMessage()))
            text("Keep editing").performScrollTo().assertIsDisplayed().performClick()
            input.assertIsFocused().assertTextContains("Prepare the release")
            assertEquals(selection, input.selection())
            text("Cancel").performScrollTo().assertIsDisplayed().performClick()
            text("Discard").performScrollTo().assertIsDisplayed().performClick()
            awaitTag("workflow_detail_title").assertTextContains(app.fixture.releaseTitle)
        }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideEditorKeepsTheDirectoryVisibleAndRestoresItsInputOnReturn() = withHardwareKeyboard {
        openWorkflowDetail()
        val query = tag("chat_search_query")
        query.performTextReplacement("Release")
        selectScope("Only me")
        val row = tag("workflow_row_$WORKFLOW_RELEASE")
        waitForSettledReleaseRow()
        val originalRow = row.assertIsEnabled().bounds()
        val scope = tag("workflow_scope_filter")
        assertScopeState("Only me")
        val clear = desc("Clear search")
        val edit = text("Edit instructions")
        fun assertDirectoryState(enabled: Boolean) {
            fun SemanticsNodeInteraction.checkEnabled() =
                if (enabled) assertIsEnabled() else assertIsNotEnabled()
            query.checkEnabled().assertTextContains("Release")
            clear.checkEnabled()
            scope.checkEnabled()
            assertScopeState("Only me")
            assertEquals(originalRow, row.checkEnabled().bounds())
        }
        edit.pressEnter()
        assertDirectoryState(enabled = false)
        text("Cancel").pressEnter()
        edit.assertIsFocused()
        assertDirectoryState(enabled = true)
    }

    @Test
    @Config(qualifiers = "de-rDE-w900dp-h820dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideEditorPreservesTheScrolledFilterStripAtLargeText() =
        withFontScale(2f) {
            compose.activityRule.scenario.onActivity {
                assertEquals(2f, it.resources.configuration.fontScale, 0f)
            }
            openWorkflowDetail()
            selectScope("Nur ich")
            val tab = tag("search_type_Workflows").assertIsSelected()
            val scrolledBounds = tab.bounds()
            text("Anweisungen bearbeiten").performClick()
            assertEquals(scrolledBounds, tab.bounds())
            text("Abbrechen").performClick()
            assertEquals(scrolledBounds, tab.assertIsEnabled().bounds())
        }

    @Test
    @Config(qualifiers = "de-rDE-w360dp-h840dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun automationHeadingAndActionStayReadableInANarrowWindowAtLargeText() =
        withFontScale(2f) {
            compose.activityRule.scenario.onActivity {
                assertEquals(360, it.resources.configuration.screenWidthDp)
                assertEquals(2f, it.resources.configuration.fontScale, 0f)
            }
            openAutomations()
            val title = text("Auslöseregeln", useUnmergedTree = true)
            val add = text("Automatisierung hinzufügen")
            val layout = title.textLayoutResult()
            assertEquals("Heading ${layout.size} and action ${add.bounds()}", 1, layout.lineCount)
            title.assertIsDisplayed()
            add.assertIsDisplayed().assertIsEnabled().performClick()
            tag("workflow_save").assertIsDisplayed()
        }

    @Test
    fun pendingRuleKeepsTheConfirmedStatusAndFocusedActionUntilTheReceipt() = withHardwareKeyboard {
        val fixture = app.fixture
        fixture.active.set(true)
        openAutomations()
        val enabled = ruleNode("weekday", "Enabled")
        val toggle = tag("workflow_toggle_weekday")
        val bounds = toggle.assertIsEnabled().bounds()
        withGate({ fixture.beforeWeekdayToggle = it }) { requested ->
            toggle.pressEnter()
            waitIdle { requested.count == 0L }
            enabled.assertIsDisplayed()
            assertEquals(
                bounds,
                toggle
                    .assertIsNotEnabled()
                    .assertIsFocused()
                    .assertContentDescriptionEquals("Pause")
                    .assert(hasState("Saving…"))
                    .bounds(),
            )
            toggle.press(Key.Enter)
        }
        awaitNode(hasText("Paused") and ruleAncestor("weekday")).assertIsDisplayed()
        toggle.assertIsEnabled().assertIsFocused().assertTextContains("Enable")
        assertEquals(1, requestCount("/api/workflow-automations/weekday/disable"))
    }

    @Test
    fun connectorRuleWaitsForConnectionAvailabilityBeforeEnabling() {
        withGate({ app.fixture.beforeConnectionsRead = it }) {
            openAutomations()
            tag("workflow_toggle_gmail").assertIsNotEnabled()
            text("View connections").assertDoesNotExist()
        }
        waitFor("Paused · Needs connection")
        text("View connections").assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun workspaceGithubAppCanEnableTheRuleWithoutAPersonalConnector() {
        app.fixture.githubAppInstalled = true
        clickGithubRuleToggle { text("Repository · example/release").assertIsDisplayed() }
        awaitNode(hasText("Enabled") and ruleAncestor("github")).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun personalGithubConnectorCannotEnableTheRuleWithoutAWorkspaceApp() {
        app.fixture.githubAppInstalled = false
        app.fixture.githubAccountConnected = true
        clickGithubRuleToggle()
        await { requestCount("/api/workflow-automations/github/enable", "POST") > 0 }
        awaitNode(hasText("Couldn’t change this rule.") and ruleAncestor("github"))
            .assertIsDisplayed()
        ruleNode("github", "Paused").assertIsDisplayed()
    }

    private fun clickGithubRuleToggle(beforeClick: () -> Unit = {}) {
        openAutomations()
        waitFor("Paused · Needs connection")
        scrollToRule("github")
        beforeClick()
        tag("workflow_toggle_github")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun memberCanCreateEditEnableAndPauseTheirRuleOnASharedWorkflow() = withHardwareKeyboard {
        openWorkflowDetail(WORKFLOW_SHARED)
        text("Edit instructions").assertDoesNotExist()
        val useBounds = tag("workflow_use").bounds()
        tag("workflow_tab_automations").performClick()
        text("No automations yet").assertIsDisplayed()
        val add = text("Add automation").assertIsEnabled()
        val addBounds = add.bounds()
        assertTrue(addBounds.height >= 48.dp)
        val addLabel = text("Add automation", useUnmergedTree = true)
        addLabel.assertLabelLarge()
        val addTextBounds = addLabel.bounds()
        assertEquals(24.dp, addTextBounds.left - addBounds.left)
        assertEquals(24.dp, addBounds.right - addTextBounds.right)
        add.pressEnter()
        val save = tag("workflow_save").assertIsEnabled()
        val saveBounds = save.bounds()
        val mode = text("Schedule").assertIsSelected().assertIsEnabled()
        val modeBounds = mode.bounds()
        assertTrue(saveBounds.height >= 48.dp)
        assertEquals(useBounds.right, saveBounds.right)
        val time = desc("Time")
        assertTrue(time.bounds().height >= 56.dp)
        pickWorkflowTime(time, 9, 30)
        val timezone = tag("workflow_timezone")
        timezone.pressEnter()
        node(hasText("Coordinated Universal Time (UTC+0)") and isSelectable())
            .assertIsSelected()
            .assertIsFocused()
        val kathmandu = android.icu.util.TimeZone.getCanonicalID("Asia/Kathmandu")
        node(hasScrollToIndexAction() and hasAnyAncestor(isDialog())).performScrollToKey(kathmandu)
        node(hasText("Kathmandu (UTC+5:45)") and isSelectable()).pressEnter()
        timezone.assertIsFocused().assertTextContains("Kathmandu (UTC+5:45)")
        val createPath = "/api/workflows/$WORKFLOW_SHARED/automations"
        withGate({ app.fixture.beforeSharedScheduleCreate = it }) {
            save.pressEnter()
            await { requestCount(createPath, "POST") > 0 }
            save.assertIsNotEnabled().assertIsFocused()
            assertEquals(modeBounds, mode.assertIsSelected().assertIsNotEnabled().bounds())
            time.assertIsNotEnabled().assertTextContains("09:30")
        }
        waitFor("Weekdays at 09:30")
        waitFor("Paused")
        assertEquals(addBounds, add.bounds())
        assertScheduleRequest("POST", createPath, "30 9 * * 1-5", kathmandu, enabled = false)
        val edit = ruleNode("shared-weekday", "Edit")
        edit.assertIsFocused().pressEnter()
        pickWorkflowTime(time, 10, 0)
        save.assertIsEnabled().pressEnter()
        waitFor("Weekdays at 10:00")
        edit.assertIsFocused()
        val toggle = tag("workflow_toggle_shared-weekday")
        toggle.assertIsEnabled().pressEnter()
        waitFor("Enabled")
        toggle.assertIsFocused().assertIsEnabled().press(Key.Enter)
        waitFor("Paused")
        toggle.assertIsFocused()
        text("Weekdays at 10:00").assertIsDisplayed()
    }

    private fun pickWorkflowTime(field: SemanticsNodeInteraction, hour: Int, minute: Int) {
        field.pressEnter()
        compose.runOnIdle {
            val dialog = ShadowDialog.getLatestDialog() as TimePickerDialog
            assertTrue(dialog.isShowing)
            dialog.updateTime(hour, minute)
            dialog.getButton(TimePickerDialog.BUTTON_POSITIVE).performClick()
        }
    }

    @Test
    fun calendarRuleComparesAndValidatesTheSavedCalendarId() {
        app.fixture.calendarId = "primary"
        openAutomations()
        val ruleId = "calendar-created"
        scrollToRule(ruleId)
        awaitAny(hasTestTag("workflow_toggle_$ruleId") and isEnabled())
        val edit = ruleNode(ruleId, "Edit")
        val save = tag("workflow_save")
        val calendar = desc("Calendar ID")
        edit.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        waitForTag("workflow_save")
        calendar.performTextReplacement("  primary ")
        save.assertIsNotEnabled()
        back()
        save.assertDoesNotExist()
        edit.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        waitForTag("workflow_save")
        val longestId = "c".repeat(1024)
        calendar.performTextReplacement(" ${longestId}x ")
        save.assertIsNotEnabled()
        text("Use 1,024 characters or fewer.").assertDoesNotExist()
        calendar.performImeAction()
        text("Use 1,024 characters or fewer.").assertIsDisplayed()
        calendar.performTextReplacement(" $longestId ")
        text("Use 1,024 characters or fewer.").assertDoesNotExist()
        save.assertIsEnabled().performClick()
        waitForTag("workflow_rule_$ruleId")
        assertEquals(longestId, app.fixture.calendarId)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun calendarEventsCanBeCreatedAndEditedWithTheirOriginalEventType() {
        app.fixture.calendarConnected = true
        openAddAutomation()
        text("Event").performClick()
        val save = tag("workflow_save")
        val calendar = desc("Calendar ID")
        val updated = "Calendar event updated"
        text("Google Calendar · Event created").performClick()
        text("Calendar event canceled").assertIsDisplayed()
        text(updated).performClick()
        calendar.performTextReplacement("team@example.test")
        save.assertIsEnabled().performClick()
        val ruleId = "calendar-updated"
        waitForTag("workflow_rule_$ruleId")
        ruleNode(ruleId, "Paused").assertIsDisplayed()
        fun JsonObject.eventName() =
            getValue("eventConfig").jsonObject.getValue("event").jsonPrimitive.content
        val request = requestJson("POST") { it.endsWith("/automations") }
        assertEquals(
            "google-calendar-event-updated",
            request.getValue("eventType").jsonPrimitive.content,
        )
        assertEquals("event_updated", request.eventName())
        ruleNode(ruleId, "Edit").assertIsDisplayed().performClick()
        waitForTag("workflow_save")
        text(updated).assertIsDisplayed()
        calendar.performTextReplacement(" team@example.test ")
        save.assertIsNotEnabled()
        val editedCalendarId = "new@example.test"
        calendar.performTextReplacement(editedCalendarId)
        save.assertIsEnabled().performClick()
        waitExists(hasText(editedCalendarId) and ruleAncestor(ruleId))
        assertEquals(
            "event_updated",
            requestJson("PATCH") { it.endsWith("/calendar-updated") }.eventName(),
        )
    }

    @Test
    fun returningWithAConnectedAccountKeepsFocusOnTheSameRule() = withHardwareKeyboard {
        openDisconnectedGmailRule()
        val condition = text("Sender contains release@example.test").assertIsDisplayed()
        val guidance = text("Connect Gmail to resume this rule.").assertIsDisplayed()
        tag("workflow_toggle_gmail").assertIsEnabled().assertTextContains("Pause")
        text("View connections").focus().assertIsFocused().performClick()
        waitFor("Gmail")
        waitFor("Connect account")
        desc("Back").performClick()
        waitFor("Enabled · Needs connection")
        condition.assertIsDisplayed()
        text("View connections").assertIsFocused().performClick()
        waitFor("Connect account")
        authorizeGmailAndReturn()
        tag("workflow_tab_automations").assertIsSelected()
        tag("workflow_toggle_gmail").assertIsFocused()
        condition.assertIsDisplayed()
        guidance.assertDoesNotExist()
    }

    @Test
    fun disconnectedGmailRuleKeepsItsSenderConditionWhenPaused() {
        openDisconnectedGmailRule()
        scrollToRule("gmail")
        tag("workflow_toggle_gmail").assertIsDisplayed().assertTextContains("Pause").performClick()
        waitFor("Paused · Needs connection")
        assertDisplayed(
            text("Sender contains release@example.test"),
            text("Connect Gmail to enable this rule."),
        )
        text("View connections").assertIsEnabled()
    }

    private fun openDisconnectedGmailRule() {
        app.fixture.gmailEnabled.set(true)
        app.fixture.setGmailSenderContains("release@example.test")
        openAutomations()
        waitFor("Enabled · Needs connection")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun calendarRuleRetainsItsCalendarIdWhenTheServiceRequiresReconnection() {
        app.fixture.gmailConnected.set(true)
        app.fixture.calendarId = "launches@example.test"
        app.fixture.calendarWarning = "reconnect_required"
        openAutomations()
        val ruleId = "calendar-created"
        scrollToRule(ruleId)
        waitFor("Paused · Needs connection")
        assertDisplayed(
            ruleNode(ruleId, "launches@example.test"),
            ruleNode(ruleId, "Connect Google Calendar to enable this rule."),
        )
        ruleNode(ruleId, "View connections").assertIsEnabled()
        tag("workflow_toggle_$ruleId").assertDoesNotExist()
    }

    @Test
    fun connectingAnAccountPreservesTheSharedRuleEditorAndEnablesSave() = withHardwareKeyboard {
        val add = text("Add automation")
        val save = tag("workflow_save")
        val connection = text("View connections")
        val subject = desc("Subject contains")
        withGate({ app.fixture.beforeConnectionsRead = it }) {
            openAddAutomation(WORKFLOW_SHARED, keyboard = true)
            text(app.fixture.sharedTitle).assertIsDisplayed()
            selectGmailTrigger()
            subject.performTextInput("Release summary")
            text("Schedule").performClick().assertIsSelected()
            text("Event").performClick().assertIsSelected()
            text("Gmail · Message received").assertIsDisplayed()
            subject.assertTextContains("Release summary")
            save.assertIsNotEnabled()
            connection.assertDoesNotExist()
        }
        waitFor("View connections")
        save.assertIsNotEnabled()
        val connectionBounds = connection.bounds()
        assertTrue(
            text("Cancel").bounds().right < connectionBounds.left &&
                connectionBounds.right < save.bounds().left,
        )
        connection.focus().assertIsFocused().performClick()
        waitFor("Connect account")
        authorizeGmailAndReturn()
        subject.assertTextContains("Release summary")
        save.assertIsEnabled().assertIsFocused()
        text("Cancel").pressEnter()
        text("Discard").pressEnter()
        add.assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun calendarEditorOpensCalendarInTheWideConnectorPaneAndReturnsToItsDraft() {
        app.connectorFixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
        app.connectorFixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
        openAddAutomation()
        text("Event").performClick().assertIsSelected()
        text("Google Calendar · Event created").assertIsDisplayed()
        val calendar = desc("Calendar ID")
        calendar.performTextReplacement("test-calendar")
        awaitText("View connections").performClick()
        waitFor("Connect account")
        assertDisplayed(tag("connector-detail"), text("Google Calendar"))
        desc("Back").performClick()
        waitFor("View connections")
        calendar.assertTextContains("test-calendar")
        tag("workflow_save").assertIsNotEnabled()
    }

    private fun assertScheduleRequest(
        method: String,
        path: String,
        cron: String,
        timezone: String,
        exactKeys: Set<String>? = null,
        enabled: Boolean? = null,
    ) {
        val body = requestJson(method) { it == path }
        if (exactKeys != null) assertEquals(exactKeys, body.keys)
        if (enabled != null) assertEquals(enabled, body.getValue("enabled").jsonPrimitive.boolean)
        val schedule = body.getValue("schedule").jsonObject
        assertEquals(cron, schedule.getValue("cronExpression").jsonPrimitive.content)
        assertEquals(timezone, schedule.getValue("timezone").jsonPrimitive.content)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h840dp",
    application = WorkflowRootApplication::class,
)
internal class WorkflowReturnRootTest : WorkflowRootTestFixture() {
    @Test
    fun unavailableConnectorAnnouncesTheReadFailureAndReturnsToTheDraft() {
        app.connectorFixture.unavailableCatalogSlugs = setOf("gmail")
        openAddAutomation()
        selectGmailTrigger()
        val subject = desc("Subject contains")
        subject.performTextReplacement("Release summary")
        awaitText("View connections").performClick()
        val error = awaitText("Couldn’t load connectors.").assert(hasLiveRegion())
        val paneBounds = tag("connector-detail").bounds()
        val errorBounds = error.bounds()
        assertEquals(24.dp, errorBounds.top - paneBounds.top)
        assertEquals(20.dp, errorBounds.left - paneBounds.left)
        assertEquals(20.dp, paneBounds.right - errorBounds.right)
        desc("Back").performClick()
        waitFor("View connections")
        subject.assertTextContains("Release summary")
        tag("workflow_save").assertIsNotEnabled()
    }

    @Test
    fun pendingDraftHandoffSurvivesRecreationAndReturnsToItsOriginatingTab() {
        app.gate.countDown()
        waitFor("Personal chat")
        openWorkflowDetail()
        val instructions = tag("workflow_tab_instructions").assertIsSelected()
        val requested = CountDownLatch(1)
        val releaseDraft = CountDownLatch(1)
        app.fixture.beforeDraftRead = {
            requested.countDown()
            releaseDraft.await()
        }
        val scenario = compose.activityRule.scenario
        try {
            tag("workflow_use").assertIsEnabled().performClick()
            waitIdle { requested.count == 0L }
            tag("workflow_tab_automations").performClick().assertIsSelected()
            tag("workflow_toggle_weekday").assertIsNotEnabled()
            ruleNode("weekday", "Edit").assertIsNotEnabled()
            scenario.recreate()
            awaitTag("workflow_use").assertIsNotEnabled()
            val workflows = checkNotNull(readySession().workflows)
            scenario.moveToState(Lifecycle.State.CREATED)
            releaseDraft.countDown()
            await {
                shadowOf(Looper.getMainLooper()).idle()
                workflows.draftHandoff.value?.outcome == WorkflowDraftOutcome.Ready
            }
        } finally {
            releaseDraft.countDown()
            scenario.moveToState(Lifecycle.State.RESUMED)
        }
        awaitTag("message_input").assertTextContains("/release-review Keep my existing draft")
        back()
        instructions.assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideChatClosesSearchBeforeReturningToTheWorkflowTab() {
        openWorkflowDetail()
        val automations = tag("workflow_tab_automations")
        assertEquals(automations.bounds().right, tag("workflow_use").bounds().right)
        automations.performClick()
        useInChat("/release-review Keep my existing draft")
        openSearch("Release")
        back()
        tag("chat_search_query").assertDoesNotExist()
        tag("message_input").assertIsDisplayed()
        desc("Back").performClick()
        automations.assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun rejectedDeletionOfAWorkflowChatWaitsForReadFeedbackInTheWorkflow() =
        withPendingChatDeletion(failBeforeDelete = true) { chats, chat, releaseDelete ->
            tag("workflow_tab_instructions").assertIsSelected()
            tag("conversation").assertDoesNotExist()
            val readFeedback =
                awaitText(app.getString(WorkflowsR.string.workflow_refresh_failed))
                    .assertIsDisplayed()
            val feedback = text("Couldn’t finish changing the chat.")
            compose.runWithManualClock {
                releaseDelete.countDown()
                await {
                    compose.mainClock.advanceTimeByFrame()
                    compose.runOnIdle { chat !in chats.uiState.value.pendingRowActions }
                }
                compose.mainClock.advanceTimeByFrame()
                readFeedback.assertIsDisplayed()
                feedback.assertDoesNotExist()
                compose.mainClock.advanceTimeBy(5_300)
                readFeedback.assertDoesNotExist()
                feedback.assertIsDisplayed()
                compose.mainClock.advanceTimeBy(3_000)
                feedback.assertIsDisplayed()
                val automations = tag("workflow_tab_automations")
                automations.performClick()
                compose.mainClock.advanceTimeBy(250)
                automations.assertIsSelected()
                feedback.assertIsDisplayed()
                compose.mainClock.advanceTimeBy(2_250)
                feedback.assertDoesNotExist()
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun rejectedDeletionOfAWorkflowChatStaysInItsOriginatingWorkflow() =
        withPendingChatDeletion { chats, chat, releaseDelete ->
            tag("workflow_row_$WORKFLOW_SHARED").performClick().assertIsSelected()
            compose.runOnIdle { assertTrue(chat in chats.uiState.value.pendingRowActions) }
            releaseDelete.countDown()
            waitIdle { chat !in chats.uiState.value.pendingRowActions }
            text("Couldn’t finish changing the chat.").assertDoesNotExist()
        }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun workflowChatDeletionWaitsForConfirmedToolbarActions() {
        val requested = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val sendRecorded = CountDownLatch(1)
        val releaseSend = CountDownLatch(1)
        releaseLatches(releaseSend, releaseDelete) {
            val api = app.fixture.chats
            val started =
                holdStartedChatDeletion(
                    requested,
                    releaseDelete,
                    // A persisted first input would confirm the chat even with the receipt held.
                    beforeChatRecorded = { api.setHistoryEvents(it, emptyList()) },
                ) {
                    sendRecorded.countDown()
                    releaseSend.await()
                }
            openWorkflowDetail()
            useInChat()
            desc("Send").assertIsEnabled().performClick()
            val chats = readySession().chats
            await { sendRecorded.count == 0L }
            val chat = checkNotNull(started.get())
            compose.runOnIdle { chats.refreshList() }
            compose.waitUntil("workflow chat listed with its initial history loaded", 10_000) {
                compose.runOnIdle {
                    val history = chats.history.uiState.value
                    chats.uiState.value.threads.any { it.id == chat } &&
                        history.thread?.id == chat &&
                        history.confirmation != null
                }
            }
            awaitTag("conversation").assertIsDisplayed()
            desc("Chat actions").assertDoesNotExist()
            releaseSend.countDown()
            waitForChatActions()
            confirmChatDeletion()
            await { requested.count == 0L }
            tag("workflow_tab_instructions").assertIsSelected()
            tag("conversation").assertDoesNotExist()
            releaseDelete.countDown()
            waitIdle { chat !in chats.uiState.value.pendingRowActions }
            waitFor("Couldn’t finish changing the chat.")
        }
    }

    private fun withPendingChatDeletion(
        failBeforeDelete: Boolean = false,
        block: (chats: ChatListModel, chat: String, releaseDelete: CountDownLatch) -> Unit,
    ) {
        val requested = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val failDetailRefresh = AtomicBoolean(false)
        val started = holdStartedChatDeletion(requested, releaseDelete, failDetailRefresh)
        releaseLatches(releaseDelete) {
            val chats = startChatFromWorkflow(started)
            val chat = checkNotNull(started.get())
            if (failBeforeDelete) failDetailRefresh.set(true)
            confirmChatDeletion()
            await { requested.count == 0L }
            block(chats, chat, releaseDelete)
        }
    }

    /** Records the chat that Use in chat creates, then holds and rejects its deletion. */
    private fun holdStartedChatDeletion(
        requested: CountDownLatch,
        releaseDelete: CountDownLatch,
        failDetailRefresh: AtomicBoolean = AtomicBoolean(false),
        beforeChatRecorded: (String) -> Unit = {},
        afterChatRecorded: () -> Unit = {},
    ): AtomicReference<String?> {
        val started = AtomicReference<String?>(null)
        val chats = app.fixture.chats
        val respond = chats.commandResponse
        chats.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            val recorded =
                request.method == "POST" &&
                    path in setOf("/api/chat/events", "/api/chat-threads") &&
                    Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject.let { wire
                        ->
                        (path == "/api/chat-threads" || wire["destination"] != null) &&
                            wire["clientThreadId"]?.let {
                                started.compareAndSet(null, it.jsonPrimitive.content)
                            } == true
                    }
            if (recorded) beforeChatRecorded(checkNotNull(started.get()))
            when {
                request.method == "DELETE" &&
                    started.get()?.let { path == "/api/chat-threads/$it" } == true -> {
                    requested.countDown()
                    releaseDelete.await()
                    httpStatusResponse(400)
                }
                request.method == "GET" &&
                    path == "/api/workflows/$WORKFLOW_RELEASE" &&
                    failDetailRefresh.get() -> httpStatusResponse(400)
                else -> respond(request).also { if (recorded) afterChatRecorded() }
            }
        }
        return started
    }

    /**
     * Sends the Use in chat draft and waits until its confirmed conversation exposes toolbar
     * actions.
     */
    private fun startChatFromWorkflow(started: AtomicReference<String?>): ChatListModel {
        openWorkflowDetail()
        useInChat()
        desc("Send").assertIsEnabled().performClick()
        val chats = readySession().chats
        await {
            val id = started.get()
            id != null && compose.runOnIdle { chats.uiState.value.threads.any { it.id == id } }
        }
        waitForChatActions()
        return chats
    }

    private fun waitForChatActions() {
        waitExists(hasContentDescription("Chat actions") and isEnabled())
        tag("conversation").assertIsDisplayed()
    }

    private fun confirmChatDeletion() {
        desc("Chat actions").performClick()
        text("Delete chat").performClick()
        text("Delete chat").performClick()
    }

    @Test
    fun cancellingDiscardRestoresFocusToEditedScheduleControl() = withHardwareKeyboard {
        openAutomations()
        ruleNode("weekday", "Edit").performClick()
        val frequency = desc("Frequency")
        frequency.performClick()
        inMenu("Daily").performClick()
        frequency.assertTextContains("Daily")
        text("Cancel").performClick()
        text("Keep editing").assertIsDisplayed().performClick()
        frequency.assertIsFocused()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h840dp",
    application = WorkflowRootApplication::class,
)
internal class WorkflowSearchRootTest : WorkflowRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideArtifactSearchPreviewKeepsTheWorkflowDraftReturnPath() = withHardwareKeyboard {
        val fixture = ArtifactApiFixture(app.fixture.chats).also { it.install() }
        openAutomations()
        useInChat()
        openArtifactFromWorkspaceSearch("Product launch", fixture.summary.title)
        desc("Back to artifacts").performClick()
        assertSearchState("Artifacts", "Product launch")
        text(fixture.summary.title).assertIsFocused()
        back()
        tag("chat_search").assertDoesNotExist()
        tag("message_input").assertTextContains("/release-review Keep my existing draft")
        desc("Back").performClick()
        tag("workflow_tab_automations").assertIsSelected()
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
        back()
        desc("Back").performClick()
        waitForTag("workflow_detail_title")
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
        awaitTag("artifact_source_conversation").performClick()
        desc("Back to artifact preview").performClick()
        waitForArtifactPreview(fixture.site.title)
        desc("Back to artifacts").performClick()
        assertSearchState("Artifacts", "launch site")
    }

    private fun openWorkflowDraftFromArtifactSource(): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture.chats).also { it.install() }
        app.gate.countDown()
        openArtifactFromWorkspaceSearch("launch summary", fixture.summary.title)
        awaitTag("artifact_source_conversation").performClick()
        waitForWorkflowTrigger().performClick()
        val use = hasTestTag("workflow_use") and isEnabled()
        waitExists(use)
        node(use).performClick()
        waitExists(hasTestTag("message_input") and hasText("/release-review", substring = true))
        return fixture
    }

    private fun openArtifactFromWorkspaceSearch(query: String, title: String) {
        tag("workspace_search_entry").performClick()
        selectTab("Artifacts")
        tag("chat_search_query").performTextReplacement(query)
        awaitText(title).performClick()
        waitForArtifactPreview(title)
    }

    private fun waitForArtifactPreview(title: String) =
        waitExists(hasTestTag("artifact_preview_title") and hasText(title))

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideMessageSearchOpensAChatIndependentlyOfThePreviousWorkflow() {
        val reply = "Project handoff found by search"
        app.fixture.chats.historyReply = reply
        app.fixture.chats.searchMessages = {
            jsonResponse(
                """{"results":[{"chatThreadId":"$CHAT_IN_PROJECT","agentName":"Okou","matchedMessage":{"chatThreadId":"$CHAT_IN_PROJECT","role":"assistant","content":"$reply","createdAt":"$CHAT_DATE","seqId":23,"runId":"$HISTORY_RUN"},"matchedRanges":[{"start":0,"end":7}]}]}""",
            )
        }
        openWorkflowDetail()
        useInChat()
        desc("Back").assertIsDisplayed()
        tag("workspace_search_entry").performClick()
        tag("search_type_Messages").performClick()
        tag("chat_search_query").performTextInput("Project")
        awaitNode(searchHit(reply)).performClick()
        waitForTag("conversation_find_hit")
        tag("chat_list").assertIsDisplayed()
        assertMissing(tag("chat_search"), desc("Back"))
    }

    @Test
    fun blankAllHubIssuesZeroRemoteReads() {
        app.gate.countDown()
        waitFor("Personal chat")
        val initialRequests = app.fixture.requests.size
        tag("workspace_search_entry").performClick()
        tag("search_type_All").assertIsSelected()
        compose.mainClock.advanceTimeBy(400)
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
        back()
        assertSearchState("All", "launch")
        text(renamed).assertIsDisplayed()
        text(originalTitle).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideAllSearchBackReturnsToTheWorkflowResult() = withHardwareKeyboard {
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
        text("Keep editing").assertIsDisplayed().performClick()
        text("Cancel").performClick()
        text("Discard").assertIsDisplayed().performClick()
        waitForTag("workflow_detail_title")
        back()
        assertSearchState("All", "launch")
        waitExists(result and isFocused())
    }

    @Test
    fun allSearchOpensConnectorDirectlyAndReturnsToQuery() {
        val connectorRow = node(searchForConnector())
        connectorRow.performClick()
        waitForTag("connector-detail")
        back()
        assertSearchState("All", "Calendar")
        connectorRow.assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideAllSearchBackReturnsToTheConnectorResult() = withHardwareKeyboard {
        val result = searchForConnector()
        node(result).pressEnter()
        waitForTag("connector-detail")
        back()
        assertSearchState("All", "Calendar")
        waitExists(result and isFocused())
        selectTab("Connectors")
        val connector = awaitTag("connector-$CONNECTOR_CALENDAR")
        connector.pressEnter()
        waitForTag("connector-detail")
        back()
        tag("connector-detail").assertDoesNotExist()
        assertSearchState("Connectors", "Calendar")
        connector.assertIsDisplayed().assertIsFocused()
    }

    private fun searchForConnector(): SemanticsMatcher {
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
        text("Cancel").performClick()
        tag("search_type_Workflows").assertIsSelected()
        desc("Purpose").assertTextContains("Updated purpose")
        selectTab("Artifacts")
        text("Discard").performClick()
        tag("search_type_Artifacts").assertIsSelected()
        tag("artifact_catalog").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun discardingAnEditBeforeOpeningMessagesFocusesTheBlankQuery() {
        openEditInstructions()
        desc("Purpose").performTextReplacement("Updated purpose")
        selectTab("Messages")
        text("Discard").performClick()
        tag("search_type_Messages").assertIsSelected()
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
        tag("workflow_row_$WORKFLOW_RELEASE").performClick()
        waitForTag("workflow_detail_title")
        tag("workflow_use").performClick()
        await { compose.onAllNodesWithTag("chat_search").fetchSemanticsNodes().isEmpty() }
        tag("chat_list").assertIsDisplayed()
        tag("message_input").assertTextContains("/release-review Keep my existing draft")
    }

    @Test
    fun predictiveBackFromDirectConnectorRevealsHubWorkflowDetail() {
        val _ = openDirectConnectorFromAutomations()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(tag("connector-detail"))
        tag("workflow_detail_title", useUnmergedTree = true).assertExists()
        tag("chat_search", useUnmergedTree = true).assertDoesNotExist()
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
        val revealedBounds = tag("workflow_detail_title", useUnmergedTree = true).bounds()
        assertTrue(
            "Expected workflow underlay to parallax left of $workflowBounds, saw $revealedBounds",
            revealedBounds.left < workflowBounds.left,
        )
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
        text("View connections").performClick()
        waitForTag("connector-detail")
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
            return tag("content-empty-illustration").assertIsDisplayed().bounds()
        }
        val chats = emptyTabArt("Chats", "No matching chats")
        val tabBounds =
            listOf("Messages", "Artifacts", "Workflows", "Connectors").associateWith { tab ->
                val bounds = emptyTabArt(tab, "No matching ${tab.lowercase()}")
                if (tab == "Workflows") tag("workflow_create").assertDoesNotExist()
                if (tab == "Connectors") tag("connector-new-custom").assertDoesNotExist()
                assertEquals("$tab top", chats.top.value, bounds.top.value, 1f)
                assertEquals("$tab bottom", chats.bottom.value, bounds.bottom.value, 1f)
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
        text("Clear search").performClick()
        waitFor("No connectors in this category")
        tag("connector-new-custom").assertIsDisplayed()
        val clearedConnectors = tag("content-empty-illustration").assertIsDisplayed().bounds()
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
        tag("workflow_create").performClick()
        compose.waitForRetryError(error)
        tag("chat_search_query").performTextReplacement("unmatched-item")
        waitFor("No matching workflows")
        assertMissing(tag("workflow_create"), text(error))
        val workflowArt = tag("content-empty-illustration").assertIsDisplayed().bounds()
        selectTab("Connectors")
        waitFor("No matching connectors")
        val connectorArt = tag("content-empty-illustration").assertIsDisplayed().bounds()
        assertEquals(connectorArt.top.value, workflowArt.top.value, 1f)
        assertEquals(connectorArt.bottom.value, workflowArt.bottom.value, 1f)
        selectTab("Workflows")
        waitFor("No matching workflows")
        text("Clear search").performClick()
        waitForTag("workflow_row_$WORKFLOW_RELEASE")
        assertDisplayed(tag("workflow_create"), text(error))
    }

    @Test
    fun returningFromWorkflowCreationToNoMatchesFallsBackWithoutStealingSearchFocus() =
        withHardwareKeyboard {
            openWorkflowsHub()
            app.gate.countDown()
            waitForTag("workflow_row_$WORKFLOW_RELEASE")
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
            back()
            waitFor("No matching workflows")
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

private fun WorkflowRootTestFixture.tag(name: String, useUnmergedTree: Boolean = false) =
    compose.onNodeWithTag(name, useUnmergedTree = useUnmergedTree)

private fun WorkflowRootTestFixture.text(
    label: String,
    substring: Boolean = false,
    useUnmergedTree: Boolean = false,
) = compose.onNodeWithText(label, substring = substring, useUnmergedTree = useUnmergedTree)

private fun WorkflowRootTestFixture.desc(label: String) =
    compose.onNodeWithContentDescription(label)

private fun WorkflowRootTestFixture.node(
    matcher: SemanticsMatcher,
    useUnmergedTree: Boolean = false,
) = compose.onNode(matcher, useUnmergedTree = useUnmergedTree)

private fun WorkflowRootTestFixture.selectTab(name: String) {
    tag("search_type_$name").performScrollTo().performClick()
}

private fun WorkflowRootTestFixture.openSearch(query: String) {
    tag("workspace_search_entry").performClick()
    tag("chat_search_query").performTextInput(query)
}

private fun WorkflowRootTestFixture.openHubWithCatalog(
    waitLabel: String? = null,
    waitRowId: String = WORKFLOW_RELEASE,
) {
    app.gate.countDown()
    tag("workspace_search_entry").performClick()
    selectTab("Workflows")
    awaitAny(if (waitLabel != null) hasText(waitLabel) else hasTestTag("workflow_row_$waitRowId"))
}

private fun WorkflowRootTestFixture.useInChat(expectedDraft: String? = null) {
    tag("workflow_use").performClick()
    val input = awaitTag("message_input")
    if (expectedDraft != null) input.assertTextContains(expectedDraft)
}

private fun WorkflowRootTestFixture.authorizeGmailAndReturn() {
    app.connectorFixture.authorizeGmail()
    app.fixture.gmailConnected.set(true)
    desc("Back").performClick()
    await { compose.onAllNodesWithText("View connections").fetchSemanticsNodes().isEmpty() }
}

private fun WorkflowRootTestFixture.currentReadySession() =
    ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready

private fun WorkflowRootTestFixture.readySession() = compose.runOnIdle {
    checkNotNull(currentReadySession())
}

private fun WorkflowRootTestFixture.await(predicate: () -> Boolean) =
    compose.waitUntil(10_000, predicate)

private fun WorkflowRootTestFixture.waitIdle(condition: () -> Boolean) = await {
    compose.runOnIdle(condition)
}

private fun WorkflowRootTestFixture.awaitAny(matcher: SemanticsMatcher) = await {
    compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
}

private fun WorkflowRootTestFixture.awaitNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
    awaitAny(matcher)
    return node(matcher)
}

private fun WorkflowRootTestFixture.awaitTag(name: String) = awaitNode(hasTestTag(name))

private fun WorkflowRootTestFixture.awaitText(label: String) = awaitNode(hasText(label))

private fun WorkflowRootTestFixture.waitExists(matcher: SemanticsMatcher) =
    compose.waitUntilExactlyOneExists(matcher, 10_000)

private fun assertDisplayed(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
    it.assertIsDisplayed()
}

private fun assertMissing(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
    it.assertDoesNotExist()
}

private inline fun withGate(
    install: (() -> Unit) -> Unit,
    block: (CountDownLatch) -> Unit,
) {
    withGateResult(install, block)
}

private inline fun <T> withGateResult(
    install: (() -> Unit) -> Unit,
    block: (CountDownLatch) -> T,
): T {
    val requested = CountDownLatch(1)
    val release = CountDownLatch(1)
    install {
        requested.countDown()
        release.await()
    }
    return releaseLatchesResult(release) { block(requested) }
}

private fun WorkflowRootTestFixture.withFontScale(
    scale: Float,
    recreate: Boolean = true,
    block: () -> Unit,
) =
    withTestFontScale(
        scale,
        recreate =
            if (recreate) {
                { compose.activityRule.scenario.recreate() }
            } else {
                null
            },
        block = block,
    )

private fun WorkflowRootTestFixture.withWindowEnvironment(block: () -> Unit) {
    val originalQualifiers = RuntimeEnvironment.getQualifiers()
    val originalScale = RuntimeEnvironment.getFontScale()
    try {
        block()
    } finally {
        RuntimeEnvironment.setQualifiers(originalQualifiers)
        RuntimeEnvironment.setFontScale(originalScale)
    }
}

private fun WorkflowRootTestFixture.resizeWindow(qualifiers: String, fontScale: Float? = null) {
    RuntimeEnvironment.setQualifiers(qualifiers)
    if (fontScale != null) RuntimeEnvironment.setFontScale(fontScale)
    compose.activityRule.scenario.recreate()
}

private fun WorkflowRootTestFixture.interceptPath(
    path: String,
    handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
) {
    val chats = app.fixture.chats
    val original = chats.commandResponse
    chats.commandResponse = { req ->
        if (req.requestUrl?.encodedPath == path) handler(req, original) else original(req)
    }
}

private fun WorkflowRootTestFixture.mapCatalog(
    transform: (List<JsonObject>) -> List<JsonObject>,
) =
    interceptPath("/api/workflows") { request, respond ->
        val response = checkNotNull(respond(request))
        val catalog =
            Json.parseToJsonElement(checkNotNull(response.getBody()).readUtf8()).jsonArray.map {
                it.jsonObject
            }
        response.setBody(JsonArray(transform(catalog)).toString())
    }

private fun WorkflowRootTestFixture.requestCount(path: String, method: String? = null) =
    app.fixture.requests.count {
        (method == null || it.method == method) && it.requestUrl?.encodedPath == path
    }

private fun WorkflowRootTestFixture.requestJson(
    method: String,
    pathMatches: (String) -> Boolean,
): JsonObject {
    val req =
        app.fixture.requests.single {
            it.method == method && it.requestUrl?.encodedPath?.let(pathMatches) == true
        }
    return Json.parseToJsonElement(req.body.clone().readUtf8()).jsonObject
}

private fun WorkflowRootTestFixture.inMenu(label: String, useUnmergedTree: Boolean = false) =
    node(hasText(label) and hasAnyAncestor(hasTestTag("workspace_popup")), useUnmergedTree)

private fun WorkflowRootTestFixture.ruleNode(id: String, label: String) =
    node(hasText(label) and ruleAncestor(id))

private fun ruleAncestor(id: String) = hasAnyAncestor(hasTestTag("workflow_rule_$id"))

private fun searchHit(label: String) =
    hasText(label) and hasAnyAncestor(hasTestTag("chat_search_results"))

private fun hasState(value: String) =
    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)

private fun hasLiveRegion() =
    SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

private fun discardMessage(title: String = "Release checklist") =
    "Unsaved changes to “$title” on this device will be discarded."

private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

private fun SemanticsNodeInteraction.selection() =
    fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]

private fun SemanticsNodeInteraction.focus() = performSemanticsAction(SemanticsActions.RequestFocus)

private fun SemanticsNodeInteraction.press(key: Key) = performKeyInput { pressKey(key) }

private fun SemanticsNodeInteraction.assertTypography(
    fontSize: TextUnit,
    lineHeight: TextUnit,
    fontWeight: FontWeight? = null,
) {
    val style = textLayoutResult().layoutInput.style
    assertEquals(fontSize, style.fontSize)
    assertEquals(lineHeight, style.lineHeight)
    if (fontWeight != null) assertEquals(fontWeight, style.fontWeight)
}

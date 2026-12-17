package ai.okou.android

import ai.okou.android.api.generated.WorkflowAutomationVariant11Warning
import ai.okou.android.api.generated.Workflows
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
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.width
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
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
        workflows = fixture.service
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
    protected val app
        get() = compose.activity.application as WorkflowRootApplication

    @After
    fun tearDown() {
        val application = app
        application.gate.countDown()
        application.fixture.use {
            try {
                val jobs = compose.runOnIdle {
                    ViewModelProvider(compose.activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready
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
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("search_type_Workflows").performScrollTo().performClick()
    }

    protected fun openWorkflowDetail(id: String = WORKFLOW_RELEASE) {
        app.gate.countDown()
        openWorkflowsHub()
        val row = "workflow_row_$id"
        waitForTag(row)
        compose.onNodeWithTag(row).performClick()
        waitForTag("workflow_detail_title")
    }

    protected fun scrollToRule(id: String) {
        val inDetail = hasAnyAncestor(hasTestTag("workflow_detail"))
        compose.onNode(hasScrollToIndexAction() and inDetail).performScrollToKey(id)
    }

    protected fun withHardwareKeyboard(run: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            run()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    protected fun SemanticsNodeInteraction.pressEnter() =
        performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused().performKeyInput {
            pressKey(Key.Enter)
        }

    protected fun selectScope(label: String) {
        compose.onNodeWithTag("workflow_scope_filter").performClick()
        compose.onNode(hasText(label) and hasAnyAncestor(isPopup())).performClick()
    }

    protected fun assertScopeState(label: String) {
        compose
            .onNodeWithTag("workflow_scope_filter")
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label),
            )
    }

    protected fun selectGmailTrigger() {
        compose.onNodeWithText("Event").performClick()
        compose.onNodeWithText("Google Calendar · Event created").performClick()
        compose.onNodeWithText("Gmail · Message received").performClick()
    }

    protected fun waitFor(label: String) =
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }

    protected fun waitForTag(tag: String) =
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }

    protected fun waitForWorkflowTrigger(clickable: Boolean = false): SemanticsNodeInteraction {
        val tag = hasTestTag(WorkflowTriggerTag)
        val source = if (clickable) tag and hasClickAction() else tag
        try {
            compose.waitUntilExactlyOneExists(source, 10_000)
        } catch (error: ComposeTimeoutException) {
            val history = compose.runOnUiThread {
                val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
                session.uiState.value.ready?.chats?.history?.uiState?.value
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
        return compose.onNode(source)
    }

    // Wait for the directory row's async automation rules and connection status to settle.
    protected fun waitForSettledReleaseRow() {
        val settledRow =
            hasTestTag("workflow_row_$WORKFLOW_RELEASE") and hasText("Needs connection")
        compose.waitUntil(10_000) {
            compose.onAllNodes(settledRow).fetchSemanticsNodes().isNotEmpty()
        }
    }

    protected fun SemanticsNodeInteraction.assertLabelLarge() {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val style = layouts.single().layoutInput.style
        assertEquals(14.sp, style.fontSize)
        assertEquals(20.sp, style.lineHeight)
        assertEquals(FontWeight.Medium, style.fontWeight)
    }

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
    @Config(qualifiers = "en-rUS-w1120dp-h800dp")
    fun closingSearchWithASelectedWorkflowRestoresHomeAfterRecreation() {
        openWorkflowDetail()
        compose.mainClock.autoAdvance = false
        try {
            compose
                .onNode(
                    hasContentDescription("Back") and hasAnyAncestor(hasTestTag("chat_search")),
                )
                .performClick()
            compose.mainClock.advanceTimeBy(48)
            compose.activityRule.scenario.recreate()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        waitForTag("workspace_search_entry")
        compose.onNodeWithTag("workflow_detail_title").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    fun largeDetailTabsKeepEqualWidthsAndRevealTheKeyboardSelection() {
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            withHardwareKeyboard {
                val detailRead = CountDownLatch(1)
                app.fixture.beforeReleaseDetailRead = { detailRead.await() }
                val pendingTabHeight =
                    try {
                        app.gate.countDown()
                        openWorkflowsHub()
                        val row = "workflow_row_$WORKFLOW_RELEASE"
                        waitForTag(row)
                        compose.onNodeWithTag(row).performClick()
                        waitForTag("workflow_loading_tabs")
                        compose
                            .onNodeWithTag("workflow_loading_tabs")
                            .getUnclippedBoundsInRoot()
                            .height
                    } finally {
                        detailRead.countDown()
                    }
                waitForTag("workflow_detail_title")
                val instructions = compose.onNodeWithTag("workflow_tab_instructions")
                val automations = compose.onNodeWithTag("workflow_tab_automations")

                fun verifyTab(tab: SemanticsNodeInteraction, label: String) {
                    tab.assertIsSelected().assertIsFocused().assertIsDisplayed()
                    val text = compose.onNodeWithText(label, useUnmergedTree = true)
                    val layouts = mutableListOf<TextLayoutResult>()
                    text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                        assertTrue(it(layouts))
                    }
                    assertEquals(label, 1, layouts.single().lineCount)
                    val fullWidth =
                        with(compose.density) { text.getUnclippedBoundsInRoot().width.toPx() }
                    assertEquals(label, fullWidth, text.fetchSemanticsNode().boundsInRoot.width, 1f)
                }

                instructions.performSemanticsAction(SemanticsActions.RequestFocus)
                verifyTab(instructions, "Instructions")
                val instructionBounds = instructions.getUnclippedBoundsInRoot()
                assertEquals(pendingTabHeight, instructionBounds.height)
                instructions.performKeyInput { pressKey(Key.MoveEnd) }
                verifyTab(automations, "Automations")

                val bounds = automations.getUnclippedBoundsInRoot()
                assertEquals(instructionBounds.width, bounds.width)
                assertTrue(bounds.height >= 48.dp)
                automations.performKeyInput { pressKey(Key.MoveHome) }
                verifyTab(instructions, "Instructions")
                compose.onNodeWithTag("workflow_use").assertIsDisplayed().assertIsEnabled()
            }
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    fun pinnedDetailTabsRestoreTheReadingPositionWhenReturningToInstructions() {
        val body = (1..35).joinToString("\n") { "Check release item $it." }
        app.fixture.instruction = body
        openWorkflowDetail()
        val use = compose.onNodeWithTag("workflow_use")
        val useBounds = use.assertIsDisplayed().getUnclippedBoundsInRoot()
        val instructions = compose.onNodeWithTag("workflow_tab_instructions")
        val tabTop = instructions.getUnclippedBoundsInRoot().top
        val text = compose.onNodeWithText(body)

        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp() }
        instructions.assertIsDisplayed()
        assertTrue(instructions.getUnclippedBoundsInRoot().top < tabTop)
        val readingTop = text.getUnclippedBoundsInRoot().top
        assertTrue(readingTop < instructions.getUnclippedBoundsInRoot().bottom)
        assertEquals(useBounds, use.getUnclippedBoundsInRoot())

        compose.onNodeWithTag("workflow_tab_automations").performClick().assertIsSelected()
        compose.onNodeWithText("Trigger rules").assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        waitForTag("workflow_tab_automations")
        compose.onNodeWithTag("workflow_tab_automations").assertIsSelected()
        instructions.performClick().assertIsSelected()
        assertEquals(readingTop, text.getUnclippedBoundsInRoot().top)
        assertEquals(useBounds, use.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h720dp")
    fun wideDirectoryKeepsTheFullTitleAndNewActionAtLargeTextSize() {
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            app.gate.countDown()
            openWorkflowsHub()
            waitFor("Release checklist")

            val heading =
                compose.onNode(
                    hasText("Only me") and
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
                    useUnmergedTree = true,
                )
            val layouts = mutableListOf<TextLayoutResult>()
            heading.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            assertEquals(1, layouts.single().lineCount)
            val newAction = compose.onNodeWithTag("workflow_create").assertIsEnabled()
            val newLabel = compose.onNodeWithText("New", useUnmergedTree = true).assertIsDisplayed()
            val searchBar = compose.onNodeWithTag("chat_search_bar").getUnclippedBoundsInRoot()
            assertEquals(searchBar.right, newLabel.getUnclippedBoundsInRoot().right)
            assertTrue(newAction.getUnclippedBoundsInRoot().height >= 48.dp)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("workspace_search_entry").assertIsDisplayed()
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w800dp-h720dp")
    fun directoryNewLabelAlignsWithTheCappedSearchField() {
        app.gate.countDown()
        openWorkflowsHub()
        val searchBar = compose.onNodeWithTag("chat_search_bar").getUnclippedBoundsInRoot()
        val newLabel =
            compose.onNodeWithText("New", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(720.dp - 32.dp - 48.dp - 8.dp, searchBar.width)
        assertEquals(searchBar.right, newLabel.right)
    }

    @Test
    fun shortDirectoryKeepsFilteredResultsReachable() {
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            app.gate.countDown()
            openWorkflowsHub()
            val rowTag = "workflow_row_$WORKFLOW_RELEASE"
            waitForSettledReleaseRow()
            val query = compose.onNodeWithTag("chat_search_query")
            query.performTextReplacement("release")
            selectScope("Only me")

            RuntimeEnvironment.setQualifiers("en-rUS-w360dp-h230dp")
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            waitForTag("workflow_directory")
            query.assertTextContains("release")
            assertScopeState("Only me")

            compose.onNodeWithTag("workflow_directory").performTouchInput {
                swipeUp(startY = height * .9f, endY = height * .45f)
            }
            val row = compose.onNodeWithTag(rowTag).assertIsDisplayed()
            val resultBounds = row.fetchSemanticsNode().boundsInRoot
            val resultUnclippedBounds = row.getUnclippedBoundsInRoot()
            assertTrue(
                "Reachable result height: ${resultBounds.height} px",
                resultBounds.height >= with(compose.density) { 48.dp.toPx() },
            )
            row.performTouchInput { click() }
            waitForTag("workflow_detail_title")
            compose
                .onNodeWithTag("workflow_detail_title")
                .assertTextContains(app.fixture.releaseTitle)

            back()
            waitForTag(rowTag)
            assertEquals(resultBounds, row.fetchSemanticsNode().boundsInRoot)
            assertEquals(resultUnclippedBounds, row.getUnclippedBoundsInRoot())
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    fun shortDetailKeepsTheEditActionClearOfTheTabs() {
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            openWorkflowDetail()
            RuntimeEnvironment.setQualifiers("en-rUS-w360dp-h210dp")
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            waitForTag("workflow_detail_title")

            val editLabel = "Edit instructions"
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(editLabel))
            val edit = compose.onNodeWithText(editLabel).performScrollTo().assertIsEnabled()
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
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    fun shortAutomationEditorKeepsTheDraftActionsAndRefreshFeedbackReachable() {
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            openWorkflowDetail(WORKFLOW_SHARED)
            compose.onNodeWithTag("workflow_tab_automations").performClick()
            compose.onNodeWithText("Add automation").performClick()
            selectGmailTrigger()
            val subject = compose.onNodeWithContentDescription("Subject contains")
            subject.performScrollTo().performTextReplacement("Release summary")
            waitFor("View connections")

            RuntimeEnvironment.setQualifiers("en-rUS-w360dp-h230dp")
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            waitForTag("workflow_editor_fields")
            val fields = compose.onNodeWithTag("workflow_editor_fields").getUnclippedBoundsInRoot()
            assertTrue(
                "Editor viewport: ${fields.bottom - fields.top}",
                fields.bottom - fields.top >= 48.dp,
            )
            subject.performScrollTo().assertIsDisplayed().assertTextContains("Release summary")
            compose
                .onNodeWithText("View connections")
                .performScrollTo()
                .assertIsDisplayed()
                .assertIsEnabled()
            val save = compose.onNodeWithTag("workflow_save")
            val saveBounds =
                save
                    .performScrollTo()
                    .assertIsDisplayed()
                    .assertIsNotEnabled()
                    .getUnclippedBoundsInRoot()

            val fixture = app.fixture
            val respond = fixture.chats.commandResponse
            fixture.chats.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/connectors/connected")
                    MockResponse().setResponseCode(400)
                else respond(request)
            }
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            val feedback = "Couldn’t refresh. Showing the last loaded data."
            waitFor(feedback)
            compose.onNodeWithText(feedback).assertIsDisplayed()
            assertEquals(saveBounds, save.getUnclippedBoundsInRoot())
            compose.onNodeWithContentDescription("Dismiss").assertDoesNotExist()
            compose.mainClock.advanceTimeBy(5_500L)
            compose.onNodeWithText(feedback).assertDoesNotExist()
            save.assertIsDisplayed().assertIsNotEnabled()
            assertEquals(saveBounds, save.getUnclippedBoundsInRoot())
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
            RuntimeEnvironment.setFontScale(originalScale)
        }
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
        val chats = app.fixture.chats
        val respond = chats.commandResponse
        val gate = app.gate
        val requested = AtomicBoolean()
        chats.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/workflows") {
                requested.set(true)
                gate.await()
                MockResponse().setResponseCode(403)
            } else respond(request)
        }
        waitFor("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        waitForWorkflowTrigger()
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("chat_search_query").performTextInput("Personal")
        compose.waitUntil(10_000) { requested.get() }
        compose.onNode(hasTestTag(WorkflowTriggerTag) and hasClickAction()).assertIsDisplayed()

        gate.countDown()
        val staticSource = hasTestTag(WorkflowTriggerTag) and !hasClickAction()
        compose.waitUntilExactlyOneExists(staticSource, 10_000)
        compose.onNode(staticSource).assertIsDisplayed()
    }

    @Test
    fun triggerSourceOpensAutomationDetailsAndReturnsFocusToTheSource() = withHardwareKeyboard {
        app.gate.countDown()
        waitFor("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        val source = waitForWorkflowTrigger()
        val position = source.getUnclippedBoundsInRoot()
        source.pressEnter()
        waitForTag("workflow_detail_title")
        compose.onNodeWithTag("workflow_detail_title").assertTextContains("Release checklist")
        compose.onNodeWithTag("workflow_tab_automations").assertIsSelected()
        compose.activityRule.scenario.recreate()
        waitForTag("workflow_detail_title")
        compose.onNodeWithTag("workflow_tab_automations").assertIsSelected()
        back()
        compose.waitUntilExactlyOneExists(hasTestTag(WorkflowTriggerTag) and isFocused(), 10_000)
        assertEquals(position, source.getUnclippedBoundsInRoot())
        compose.onNodeWithText("Scheduled run started.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun triggerSourceReturnsToTheConversationWithWorkspaceSearchStillOpen() = withHardwareKeyboard {
        app.gate.countDown()
        waitFor("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        val source = waitForWorkflowTrigger()
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("chat_search_query").performTextInput("Personal")
        source.pressEnter()
        waitForTag("workflow_detail_title")
        compose.onNodeWithTag("workflow_tab_automations").assertIsSelected()

        back()

        compose.onNodeWithTag("chat_search_query").assertTextContains("Personal")
        compose.waitUntilExactlyOneExists(hasTestTag(WorkflowTriggerTag) and isFocused(), 10_000)
    }

    @Test
    fun triggerCanOpenAWorkflowCreatedSinceTheCatalogWasRead() {
        app.fixture.releaseInCatalog = false
        app.gate.countDown()
        openWorkflowsHub()
        waitForTag("workflow_row_$WORKFLOW_SHARED")
        back()

        app.fixture.releaseInCatalog = true
        waitFor("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        waitForWorkflowTrigger(clickable = true).performClick()
        waitForTag("workflow_detail_title")
        compose.onNodeWithTag("workflow_detail_title").assertTextContains("Release checklist")
        compose.onNodeWithTag("workflow_tab_automations").assertIsSelected()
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
        app.gate.countDown()
        openWorkflowsHub()
        val row = "workflow_row_$WORKFLOW_RELEASE"
        waitForTag(row)
        compose.onNodeWithTag("chat_search_query").performTextInput("/$command")
        compose.onNodeWithText(command).assertIsDisplayed().performClick()
        waitForTag("workflow_detail_title")
        compose.onNodeWithTag("workflow_detail_title").assertTextContains(command)
        compose.onNodeWithTag("workflow_use").assertIsEnabled()

        compose.onNodeWithText("Edit instructions").performClick()
        compose.onNodeWithContentDescription("Display name").assertTextContains(command)
        val updatedPurpose = "Review the final launch assets."
        compose.onNodeWithContentDescription("Purpose").performTextReplacement(updatedPurpose)
        compose.onNodeWithTag("workflow_save").assertIsEnabled().performClick()

        waitForTag("workflow_detail_title")
        waitFor(updatedPurpose)
        compose.onNodeWithTag("workflow_detail_title").assertTextContains(command)
        compose.onNodeWithText(updatedPurpose).assertIsDisplayed()
        val patch =
            app.fixture.requests.single {
                it.method == "PATCH" &&
                    it.requestUrl?.encodedPath == "/api/workflows/$WORKFLOW_RELEASE"
            }
        val fields = Json.parseToJsonElement(patch.body.clone().readUtf8()).jsonObject
        assertEquals(setOf("description"), fields.keys)
        assertEquals(blankTitle, app.fixture.releaseTitle)
    }

    @Test
    fun compactWorkflowBackRestoresTheActivatedDirectoryRow() = withHardwareKeyboard {
        app.gate.countDown()
        openWorkflowsHub()
        val tag = "workflow_row_$WORKFLOW_RELEASE"
        waitForTag(tag)
        val row = compose.onNodeWithTag(tag)
        row.pressEnter()
        waitForTag("workflow_detail_title")

        back()

        row.assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun workflowBackRestoresTheScrolledRowAfterWindowRecreation() = withHardwareKeyboard {
        val service = app.fixture.chats
        val respond = service.commandResponse
        service.commandResponse = { request ->
            val response = respond(request)
            if (request.requestUrl?.encodedPath == "/api/workflows") {
                checkNotNull(response)
                val catalog =
                    Json.decodeFromString<Workflows>(checkNotNull(response.getBody()).readUtf8())
                val leadingRows =
                    List(16) { index ->
                        catalog
                            .first()
                            .copy(
                                id = UUID(0, index.toLong()).toString(),
                                name = "directory-item-$index",
                                displayName = "Directory item $index",
                            )
                    }
                response.setBody(Json.encodeToString(leadingRows + catalog))
            } else response
        }
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            app.gate.countDown()
            openWorkflowsHub()
            waitFor("Directory item 0")
            val row = compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE")
            row.assertDoesNotExist()
            compose.onNode(hasScrollToIndexAction()).performScrollToKey(WORKFLOW_RELEASE)
            row.pressEnter()
            waitForTag("workflow_detail_title")

            RuntimeEnvironment.setQualifiers("en-rUS-w520dp-h800dp")
            compose.activityRule.scenario.recreate()
            waitForTag("workflow_detail_title")
            compose.onNodeWithTag("workflow_directory").assertDoesNotExist()
            back()

            row.assertIsDisplayed().assertIsFocused()
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideWorkflowKeepsTheActivatedDirectoryRowFocused() = withHardwareKeyboard {
        app.gate.countDown()
        compose.onNodeWithTag("workspace_search_entry").performClick()
        val entry = compose.onNodeWithTag("search_directory_Workflows")
        entry.assertIsDisplayed().pressEnter()
        compose.onNodeWithTag("search_type_Workflows").assertIsSelected().assertIsFocused()
        val tag = "workflow_row_$WORKFLOW_RELEASE"
        waitForTag(tag)
        val row = compose.onNodeWithTag(tag)
        row.pressEnter()
        waitForTag("workflow_detail_title")

        row.assertIsDisplayed().assertIsSelected().assertIsFocused()

        back()

        compose.onNodeWithTag("workflow_detail_title").assertDoesNotExist()
        compose.onNodeWithTag("search_type_Workflows").assertIsSelected()
        row.assertIsDisplayed().assertIsFocused()

        compose.onNodeWithTag("search_type_All").performScrollTo().pressEnter()
        entry.assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun terminalCatalogFailureReplacesTheSkeletonBelowTheFilters() {
        val fixture = app.fixture
        val gate = app.gate
        val response = fixture.chats.commandResponse
        fixture.chats.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/workflows") {
                gate.await()
                MockResponse().setResponseCode(400)
            } else response(request)
        }

        val query = compose.onNodeWithTag("chat_search_query")
        val searchBar = compose.onNodeWithTag("chat_search_bar")
        val loading = compose.onNodeWithTag("workflow_loading")
        compose.onNodeWithTag("workspace_search_entry").performClick()
        val workflows = compose.onNodeWithTag("search_type_Workflows").performScrollTo()
        compose.mainClock.autoAdvance = false
        try {
            workflows.performClick()
            compose.mainClock.advanceTimeByFrame()
            query.assertIsDisplayed()
            compose.mainClock.advanceTimeBy(200)
            loading.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(80)
            loading.assertIsDisplayed()
            val barBounds = searchBar.getUnclippedBoundsInRoot()
            val loadingBounds = loading.getUnclippedBoundsInRoot()
            assertEquals(0.dp, loadingBounds.left)
            assertEquals(412.dp, loadingBounds.right)
            assertEquals(16.dp, loadingBounds.right - barBounds.right)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        gate.countDown()
        waitFor("Couldn’t load")
        val feedback =
            compose
                .onNodeWithText("Couldn’t load")
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
        compose.onNodeWithTag("workflow_loading").assertDoesNotExist()
        compose.onNodeWithTag("chat_search_query").assertIsDisplayed()
        compose.onNodeWithTag("workflow_create").assertIsEnabled()
        val filter = compose.onNodeWithTag("search_type_Workflows").getUnclippedBoundsInRoot()
        val bounds = feedback.getUnclippedBoundsInRoot()
        val viewport = compose.onNodeWithTag("workflow_read_failure").getUnclippedBoundsInRoot()
        val center = (viewport.left + viewport.right) / 2
        assertTrue((bounds.left + bounds.right) / 2 in (center - 1.dp)..(center + 1.dp))
        assertTrue(bounds.top > filter.bottom)
        val layouts = mutableListOf<TextLayoutResult>()
        feedback.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val style = layouts.single().layoutInput.style
        assertEquals(16.sp, style.fontSize)
        assertEquals(24.sp, style.lineHeight)
        selectScope("Workspace shared")
        feedback.assertIsDisplayed()
        back()
        compose.onNodeWithTag("workspace_search_entry").assertIsDisplayed()
    }

    @Test
    fun cachedCatalogFailureOverlaysTheDirectoryWithoutMovingRowsOrReplaying() {
        app.gate.countDown()
        openWorkflowsHub()
        waitForSettledReleaseRow()
        back()

        val fixture = app.fixture
        val gate = CountDownLatch(1)
        val response = fixture.chats.commandResponse
        fixture.chats.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/workflows") {
                gate.await()
                MockResponse().setResponseCode(400)
            } else response(request)
        }
        openWorkflowsHub()
        val row = compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE")
        val original =
            try {
                row.assertIsDisplayed().getUnclippedBoundsInRoot()
            } finally {
                gate.countDown()
            }
        val message = "Couldn’t refresh. Showing the last loaded workflows."
        waitFor(message)
        val snackbar = compose.onNodeWithTag("workflow_read_snackbar").assertIsDisplayed()
        val feedbackBounds = snackbar.getUnclippedBoundsInRoot()
        val directory = compose.onNodeWithTag("workflow_directory").getUnclippedBoundsInRoot()
        assertEquals(original, row.getUnclippedBoundsInRoot())
        assertEquals(12.dp, feedbackBounds.left - directory.left)
        assertEquals(8.dp, directory.bottom - feedbackBounds.bottom)
        val text = compose.onNodeWithText(message).assertIsDisplayed()
        assertEquals(16.dp, text.getUnclippedBoundsInRoot().left - feedbackBounds.left)
        val layouts = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        assertEquals(14.sp, layouts.single().layoutInput.style.fontSize)
        assertEquals(20.sp, layouts.single().layoutInput.style.lineHeight)
        val tabNode = compose.onNodeWithTag("search_type_Workflows")
        val tabBounds = tabNode.getUnclippedBoundsInRoot()
        val tabTouch = tabNode.fetchSemanticsNode().touchBoundsInRoot
        assertTrue(tabBounds.bottom - tabBounds.top >= 32.dp)
        assertTrue(tabTouch.height >= with(compose.density) { 48.dp.toPx() })
        selectScope("Workspace shared")
        compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE").assertDoesNotExist()
        compose.onNodeWithTag("workflow_row_$WORKFLOW_SHARED").assertIsDisplayed()
        compose.onNodeWithText(message).assertDoesNotExist()
        selectScope("All")
        row.assertIsDisplayed()
        compose.onNodeWithText(message).assertDoesNotExist()

        back()
        val nextRead = CountDownLatch(1)
        fixture.chats.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/workflows") nextRead.await()
            response(request)
        }
        try {
            openWorkflowsHub()
            row.assertIsDisplayed()
            compose.onNodeWithText(message).assertDoesNotExist()
            compose.activityRule.scenario.recreate()
            row.assertIsDisplayed()
            compose.onNodeWithText(message).assertDoesNotExist()
        } finally {
            nextRead.countDown()
        }
    }

    @Test
    fun leavingAutomationTabRetiresItsConnectionReadFeedback() {
        app.gate.countDown()
        openWorkflowsHub()
        waitFor("Needs connection")
        compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE").performClick()
        waitForTag("workflow_detail_title")

        val nextRead = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        val firstRefresh = AtomicBoolean(true)
        val chats = app.fixture.chats
        val respond = chats.commandResponse
        chats.commandResponse = { request ->
            if (request.requestUrl?.encodedPath != "/api/connectors/connected") respond(request)
            else if (firstRefresh.getAndSet(false)) MockResponse().setResponseCode(400)
            else {
                nextRead.countDown()
                finishRead.await()
                respond(request)
            }
        }
        try {
            val automations = compose.onNodeWithTag("workflow_tab_automations")
            automations.performClick()
            val message = app.getString(WorkflowsR.string.workflow_refresh_failed)
            waitFor(message)
            val feedback = compose.onNodeWithText(message).assertIsDisplayed()

            compose.onNodeWithTag("workflow_tab_instructions").performClick()
            feedback.assertDoesNotExist()
            automations.performClick().assertIsSelected()
            compose.waitUntil(10_000) { nextRead.count == 0L }
            feedback.assertDoesNotExist()
        } finally {
            finishRead.countDown()
        }
    }

    @Test
    fun emptyDirectorySearchCentersTheIllustrationAndKeepsTheRecoveryAvailable() {
        app.gate.countDown()
        openWorkflowsHub()
        val rowTag = "workflow_row_$WORKFLOW_RELEASE"
        waitForTag(rowTag)

        compose.onNodeWithTag("chat_search_query").performTextReplacement("unmatched workflow")
        val title = compose.onNodeWithText("No matching workflows").assertIsDisplayed()
        compose.onNodeWithTag("workflow_create").assertDoesNotExist()
        val clear = compose.onNodeWithText("Clear search").assertIsEnabled()
        val tab = compose.onNodeWithTag("search_type_Workflows").getUnclippedBoundsInRoot()
        val titleBounds = title.getUnclippedBoundsInRoot()
        val clearBounds = clear.getUnclippedBoundsInRoot()
        val art =
            compose
                .onNodeWithTag("content-empty-illustration")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue(art.top > tab.bottom)
        assertEquals((art.left + art.right).value, (titleBounds.left + titleBounds.right).value, 2f)
        assertEquals(16f, (titleBounds.top - art.bottom).value, 1f)
        assertEquals(8.dp, clearBounds.top - titleBounds.bottom)
        assertTrue(clearBounds.bottom - clearBounds.top >= 48.dp)

        clear.performClick()
        compose.onNodeWithTag(rowTag).assertIsDisplayed()
        compose.onNodeWithTag("workflow_create").assertIsDisplayed()
    }

    @Test
    fun emptyWorkflowScopeReturnsFocusToTheFilter() = withHardwareKeyboard {
        val service = app.fixture.chats
        val respond = service.commandResponse
        service.commandResponse = { request ->
            val response = respond(request)
            if (request.requestUrl?.encodedPath == "/api/workflows") {
                checkNotNull(response)
                val catalog =
                    Json.decodeFromString<Workflows>(checkNotNull(response.getBody()).readUtf8())
                response.setBody(Json.encodeToString(catalog.filter { it.id == WORKFLOW_RELEASE }))
            } else response
        }
        app.gate.countDown()
        openWorkflowsHub()
        waitForTag("workflow_row_$WORKFLOW_RELEASE")
        selectScope("Workspace shared")
        waitFor("No workflows in this scope")
        compose.onNodeWithText("Show all").pressEnter()

        compose.onNodeWithTag("workflow_scope_filter").assertIsFocused()
        assertScopeState("All")
        compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE").assertIsDisplayed()
    }

    @Test
    fun workflowDirectoryScopesRulesAndReturnsFromDraftWithoutSending() {
        assertFalse(app.fixture.requests.any { it.requestUrl?.encodedPath == "/api/workflows" })
        openWorkflowsHub()
        val searchBar = compose.onNodeWithTag("chat_search_bar")
        compose.onNodeWithTag("chat_search_query").assertIsDisplayed()
        val newButton = compose.onNodeWithTag("workflow_create").getUnclippedBoundsInRoot()
        val newLabel = compose.onNodeWithText("New", useUnmergedTree = true)
        newLabel.assertLabelLarge()
        val newTextBounds = newLabel.getUnclippedBoundsInRoot()
        assertEquals(16.dp, newButton.right - newTextBounds.right)
        assertEquals(38.dp, newTextBounds.left - newButton.left)
        app.gate.countDown()
        waitFor("Release checklist")
        val privateHeading =
            compose
                .onNode(
                    hasText("Only me") and
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
                )
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val sharedHeading =
            compose
                .onNode(
                    hasText("Workspace shared") and
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
                )
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue(sharedHeading.top > privateHeading.bottom)
        val row = compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE").getUnclippedBoundsInRoot()
        assertTrue(row.bottom - row.top >= 80.dp)
        val barBounds = searchBar.getUnclippedBoundsInRoot()
        assertEquals(16.dp, row.left)
        assertEquals(barBounds.right, row.right)
        assertEquals(barBounds.right, newTextBounds.right)
        selectScope("Workspace shared")
        compose.onNodeWithText("Release checklist").assertDoesNotExist()
        compose.onNodeWithTag("workflow_row_$WORKFLOW_SHARED").performClick()
        waitForTag("workflow_detail_title")
        val use = compose.onNodeWithTag("workflow_use").getUnclippedBoundsInRoot()
        assertTrue(use.bottom - use.top >= 48.dp)
        compose.onNodeWithText("Edit instructions").assertDoesNotExist()
        back()
        selectScope("All")
        compose.onNodeWithTag("chat_search_query").performTextInput("/release-review")
        compose.onNodeWithText("Release follow-up").assertDoesNotExist()
        compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE").performClick()
        waitForTag("workflow_detail_title")
        compose.onNodeWithText("Edit instructions").performClick()
        compose.onNodeWithTag("workflow_save").assertIsNotEnabled()
        val name = compose.onNodeWithContentDescription("Display name")
        val purpose = compose.onNodeWithContentDescription("Purpose")
        val purposeTop = purpose.getUnclippedBoundsInRoot().top
        name.performTextReplacement(" ")
        compose.onNodeWithText("Enter a display name.").assertDoesNotExist()
        name.performImeAction()
        compose.onNodeWithText("Enter a display name.").assertIsDisplayed()
        name.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.Error, "Enter a display name."),
        )
        assertEquals(purposeTop, purpose.getUnclippedBoundsInRoot().top)
        compose.onNodeWithTag("workflow_save").assertIsNotEnabled()
        name.performTextReplacement("x".repeat(257))
        compose.onNodeWithText("Use 256 characters or fewer.").assertIsDisplayed()
        compose.onNodeWithTag("workflow_save").assertIsNotEnabled()
        name.performTextReplacement("Release checklist")
        compose.onNodeWithText("Use 256 characters or fewer.").assertDoesNotExist()
        assertEquals(purposeTop, purpose.getUnclippedBoundsInRoot().top)
        name.performTextInputSelection(TextRange.Zero)
        name.performSemanticsAction(SemanticsActions.SetText) { setText ->
            assertTrue(setText(AnnotatedString("Temporary name")))
            assertTrue(setText(AnnotatedString("Release checklist")))
        }
        name.assertTextContains("Release checklist")
        compose.onNodeWithTag("workflow_save").assertIsNotEnabled()
        val instructions =
            "Confirm the release owner.\n![Launch screenshot](<https://example.test/release.png>)"
        compose
            .onNodeWithText(
                "Review launch copy and product notes.\nCheck the website, email, and community assets.",
            )
            .performTextReplacement(instructions)
        compose.onNodeWithTag("workflow_save").performClick()
        waitForTag("workflow_detail_title")
        compose.onNodeWithText(instructions).assertIsDisplayed()
        assertEquals(instructions, app.fixture.instruction)
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        waitFor("Paused · Needs connection")
        compose.onNodeWithText("Trigger rules").assertIsDisplayed()
        compose.onNodeWithText("Time zone · Shanghai (UTC+8)").assertIsDisplayed()
        compose
            .onNode(hasText("Edit") and hasAnyAncestor(hasTestTag("workflow_rule_weekday")))
            .performClick()
        compose.onNodeWithText("Shanghai (UTC+8)").assertIsDisplayed()
        compose
            .onNodeWithText(app.getString(WorkflowsR.string.workflow_rule_stays_paused))
            .performScrollTo()
            .assertIsDisplayed()
        back()
        compose.onNodeWithText("Add automation").performClick()
        selectGmailTrigger()
        compose.onNodeWithContentDescription("Subject contains").performTextInput("Release")
        compose
            .onNodeWithText("A Gmail connection is required to save this rule.")
            .assertIsDisplayed()
        compose.onNodeWithText("View connections").assertIsDisplayed()
        compose.onNodeWithTag("workflow_save").assertIsNotEnabled()
        back()
        compose
            .onNodeWithText(
                "Unsaved changes to “Release checklist” on this device will be discarded.",
            )
            .assertIsDisplayed()
        compose.onNodeWithText("Discard").performClick()
        compose.onNodeWithTag("workflow_toggle_weekday").performClick()
        waitFor("Enabled")
        compose.onNodeWithText(" · Shanghai (UTC+8)", substring = true).assertIsDisplayed()
        assertTrue(app.fixture.active.get())
        compose
            .onNode(hasText("Edit") and hasAnyAncestor(hasTestTag("workflow_rule_weekday")))
            .performClick()
        compose.onNodeWithText("Shanghai (UTC+8)").assertIsDisplayed()
        compose
            .onNodeWithText(app.getString(WorkflowsR.string.workflow_rule_stays_paused))
            .assertDoesNotExist()
        back()
        compose.onNodeWithTag("workflow_use").performTouchInput { click() }
        waitForTag("message_input")
        compose
            .onNodeWithTag("message_input")
            .assertTextContains("/release-review Keep my existing draft")
        assertFalse(
            app.fixture.requests.any {
                it.method == "POST" &&
                    it.requestUrl?.encodedPath in setOf("/api/chat-threads", "/api/chat/events")
            },
        )
        back()
        compose.onNodeWithTag("workflow_tab_automations").assertIsSelected()
        compose.onNodeWithTag("workflow_use").assertIsNotFocused()
        compose.onNodeWithText("Enabled").assertIsDisplayed()
        back()
        compose.onNodeWithTag("chat_search_query").assertTextContains("/release-review")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun detailLoadingSharesTheContentInsetAndKeepsTheUseButtonInPlace() {
        val detail = CountDownLatch(1)
        app.fixture.releasePurpose = "Check launch copy and assets."
        app.fixture.beforeReleaseDetailRead = { detail.await() }
        val use = compose.onNodeWithTag("workflow_use")
        val (loadingBounds, pendingBounds, pendingTabs) =
            try {
                openWorkflowsHub()
                app.gate.countDown()
                waitFor("Release checklist")
                compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE").performClick()
                waitForTag("workflow_loading")
                val skeleton = compose.onNodeWithTag("workflow_loading").assertIsDisplayed()
                Triple(
                    skeleton.getUnclippedBoundsInRoot(),
                    use.assertIsDisplayed().assertIsNotEnabled().getUnclippedBoundsInRoot(),
                    compose.onNodeWithTag("workflow_loading_tabs").getUnclippedBoundsInRoot(),
                )
            } finally {
                detail.countDown()
            }

        waitForTag("workflow_detail_title")
        val title = compose.onNodeWithTag("workflow_detail_title").getUnclippedBoundsInRoot()
        assertEquals(title.left, loadingBounds.left)
        assertEquals(title.top, loadingBounds.top)
        assertEquals(pendingBounds, use.assertIsEnabled().getUnclippedBoundsInRoot())
        val tabs = compose.onNodeWithTag("workflow_tab_instructions").getUnclippedBoundsInRoot()
        assertEquals(tabs.top, pendingTabs.top)
        assertEquals(tabs.bottom, pendingTabs.bottom)
    }

    @Test
    fun returningFromWorkflowCreationRechecksTheFreshDirectory() = withHardwareKeyboard {
        openWorkflowsHub()
        app.gate.countDown()
        waitFor("Release checklist")
        selectScope("Workspace shared")
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextInput("follow-up")

        fun catalogReads() =
            app.fixture.requests.count {
                it.method == "GET" && it.requestUrl?.encodedPath == "/api/workflows"
            }

        assertEquals(1, catalogReads())
        val create = compose.onNodeWithTag("workflow_create")
        create.pressEnter()
        waitForTag("message_input")
        compose
            .onNodeWithTag("message_input")
            .assertTextContains("Help me create a private workflow.", substring = true)

        back()
        waitFor("Release follow-up")
        create.assertIsFocused()
        query.assertTextContains("follow-up")
        compose.onNodeWithText("Release checklist").assertDoesNotExist()
        compose.waitUntil(10_000) { catalogReads() == 2 }
    }

    @Test
    fun keyboardUseReturnsToTheSameDetailTabAndFooter() = withHardwareKeyboard {
        openWorkflowDetail()
        val automations = compose.onNodeWithTag("workflow_tab_automations")
        automations.performClick().assertIsSelected()
        val use = compose.onNodeWithTag("workflow_use")
        val before = use.getUnclippedBoundsInRoot()
        val instructions = compose.onNodeWithTag("workflow_tab_instructions")
        assertEquals(instructions.getUnclippedBoundsInRoot().left, before.left)
        assertEquals(automations.getUnclippedBoundsInRoot().right, before.right)
        use.pressEnter()
        waitForTag("message_input")
        compose
            .onNodeWithTag("message_input")
            .assertTextContains("/release-review Keep my existing draft")

        back()
        automations.assertIsSelected()
        assertEquals(before, use.assertIsFocused().getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun workflowCreationReturnsToTheDirectoryAfterTheWindowNarrows() = withHardwareKeyboard {
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            openWorkflowDetail()
            compose.onNodeWithTag("workflow_tab_automations").performClick()
            val create = compose.onNodeWithTag("workflow_create").assertIsDisplayed()
            create.pressEnter()
            waitForTag("message_input")

            RuntimeEnvironment.setQualifiers("en-rUS-w412dp-h892dp")
            compose.activityRule.scenario.recreate()
            waitForTag("message_input")
            back()

            compose.onNodeWithTag("workflow_directory").assertIsDisplayed()
            compose.onNodeWithTag("workflow_detail").assertDoesNotExist()
            create.assertIsFocused()
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test
    fun detailExplainsADraftReadFailureBesideUse() = withHardwareKeyboard {
        openWorkflowDetail()
        app.fixture.disconnectDraftRead = true
        val error = "Couldn’t open the new chat draft. Your draft is kept."
        compose.onNodeWithText("Workflow instructions").assertIsDisplayed()
        compose.onNodeWithText(error).assertDoesNotExist()
        val use = compose.onNodeWithTag("workflow_use").assertIsEnabled()
        use.pressEnter()
        compose.waitForRetryError(error)
        val notice = compose.onNodeWithText(error).assertIsDisplayed().getUnclippedBoundsInRoot()
        val action = use.assertIsEnabled().assertIsFocused().getUnclippedBoundsInRoot()
        assertTrue(notice.bottom <= action.top)
        assertTrue(
            app.fixture.requests.any {
                it.method == "GET" && it.requestUrl?.encodedPath == "/api/chat-drafts/composer"
            },
        )
        assertEquals("Keep my existing draft", app.fixture.previousDraft)

        app.fixture.disconnectDraftRead = false
        compose.onNodeWithTag("message_input").assertDoesNotExist()
        use.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        waitForTag("message_input")
        compose
            .onNodeWithTag("message_input")
            .assertTextContains("/release-review Keep my existing draft")
    }

    @Test
    fun failedDraftReadKeepsFocusOnTheTabTheUserMovedTo() = withHardwareKeyboard {
        app.gate.countDown()
        waitFor("Personal chat")
        openWorkflowDetail()
        app.fixture.disconnectDraftRead = true
        val requested = CountDownLatch(1)
        val releaseDraft = CountDownLatch(1)
        app.fixture.beforeDraftRead = {
            requested.countDown()
            releaseDraft.await()
        }
        val use = compose.onNodeWithTag("workflow_use")
        val automations = compose.onNodeWithTag("workflow_tab_automations")
        val bounds = use.getUnclippedBoundsInRoot()
        try {
            use.pressEnter()
            compose.waitUntil(10_000) { compose.runOnIdle { requested.count == 0L } }
            assertEquals(
                bounds,
                use.assertIsNotEnabled().assertIsFocused().getUnclippedBoundsInRoot(),
            )
            automations.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        } finally {
            releaseDraft.countDown()
        }
        compose.waitForRetryError(app.getString(R.string.workflow_draft_unavailable))
        use.assertIsEnabled()
        automations.assertIsFocused()
    }

    @Test
    fun saveReadsTheCurrentNativeInputBeforeTheNextFrame() {
        openWorkflowDetail()
        compose.onNodeWithText("Edit instructions").performClick()
        val instruction = compose.onNodeWithContentDescription("Workflow instructions")
        instruction.performTextReplacement("Check the launch owner.")
        val replace =
            checkNotNull(instruction.fetchSemanticsNode().config[SemanticsActions.SetText].action)
        val save = compose.onNodeWithTag("workflow_save").assertIsEnabled()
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
        compose.onNodeWithText("Edit instructions").assertIsEnabled().performClick()
        val instruction = compose.onNodeWithContentDescription("Workflow instructions")
        instruction.performTextReplacement("Check the launch owner.")
        instruction.performTextInputSelection(TextRange(4, 8))

        val error = "Couldn’t save. Your changes are kept."
        val save = compose.onNodeWithTag("workflow_save").assertIsEnabled()
        val saveBounds = save.getUnclippedBoundsInRoot()
        val fields = compose.onNodeWithTag("workflow_editor_fields")
        val fieldsBounds = fields.getUnclippedBoundsInRoot()
        val cancel = compose.onNodeWithText("Cancel")
        val cancelBounds = cancel.getUnclippedBoundsInRoot()
        for (label in listOf("Save", "Cancel")) {
            compose.onNodeWithText(label, useUnmergedTree = true).assertLabelLarge()
        }
        save.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val selection =
            instruction.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]
        compose.onNodeWithText(error).assertDoesNotExist()
        val releaseSave = CountDownLatch(1)
        app.fixture.beforeInstructionSave = { releaseSave.await() }
        try {
            save.performClick()
            save
                .assertIsNotEnabled()
                .assertIsFocused()
                .assertContentDescriptionEquals("Save")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.StateDescription,
                        "Saving…",
                    ),
                )
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            assertEquals(saveBounds, save.getUnclippedBoundsInRoot())
            assertEquals(cancelBounds, cancel.assertIsNotEnabled().getUnclippedBoundsInRoot())
            compose.onNodeWithContentDescription("Back").assertIsNotEnabled()
            assertEquals(fieldsBounds, fields.getUnclippedBoundsInRoot())
            save.performKeyInput { pressKey(Key.Enter) }
        } finally {
            releaseSave.countDown()
        }
        waitFor(error)
        instruction.assertTextContains("Check the launch owner.")
        assertEquals(
            selection,
            instruction.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        val notice = compose.onNodeWithText(error).getUnclippedBoundsInRoot()
        assertEquals(
            8.dp,
            save.assertIsEnabled().assertIsFocused().getUnclippedBoundsInRoot().top - notice.bottom,
        )
        assertEquals(saveBounds, save.getUnclippedBoundsInRoot())
        assertEquals(cancelBounds, cancel.getUnclippedBoundsInRoot())
        assertEquals(fieldsBounds, fields.getUnclippedBoundsInRoot())
        val saves =
            app.fixture.requests.filter {
                it.method == "PATCH" &&
                    it.requestUrl?.encodedPath == "/api/workflows/$WORKFLOW_RELEASE"
            }
        assertEquals(1, saves.size)

        app.fixture.disconnectInstructionSave = false
        assertEquals(original, app.fixture.instruction)
        save.performClick()
        waitForTag("workflow_detail_title")
        compose.onNodeWithText("Check the launch owner.").assertIsDisplayed()
    }

    @Test
    fun instructionConflictShowsTheServerOutcomeAndPreservesTheEdit() {
        openWorkflowDetail()
        val model = compose.runOnIdle {
            val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
            checkNotNull(session.uiState.value.ready?.workflows)
        }
        val fixture = app.fixture
        val latest = "Review the release checklist in the web app."
        fixture.beforeInstructionSave = { fixture.instruction = latest }
        fixture.instructionSaveConflict = true
        compose.onNodeWithText("Edit instructions").performClick()
        val instruction = compose.onNodeWithContentDescription("Workflow instructions")
        instruction.performTextReplacement("Check the launch owner.")
        val save = compose.onNodeWithTag("workflow_save")
        save.performClick()

        val error = "This workflow changed while saving. Your changes are kept."
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.state.value.detail?.instruction == latest }
        }
        instruction.assertTextContains("Check the launch owner.")
        assertTrue(
            compose.onNodeWithText(error).assertIsDisplayed().getUnclippedBoundsInRoot().bottom <=
                save.assertIsEnabled().getUnclippedBoundsInRoot().top,
        )

        instruction.performTextReplacement("Check the launch owner and date.")
        compose.onNodeWithText(error).assertDoesNotExist()
    }

    @Test
    fun keyboardArrowsSelectAndFocusTheAdjacentDetailTabs() = withHardwareKeyboard {
        openWorkflowDetail()
        val instructions = compose.onNodeWithTag("workflow_tab_instructions")
        val automations = compose.onNodeWithTag("workflow_tab_automations")

        for (label in listOf("Instructions", "Automations", "Use in chat")) {
            compose.onNodeWithText(label, useUnmergedTree = true).assertLabelLarge()
        }
        instructions.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        instructions.performKeyInput { pressKey(Key.DirectionRight) }
        automations.assertIsSelected().assertIsFocused()
        automations.performKeyInput { pressKey(Key.DirectionRight) }
        instructions.assertIsSelected().assertIsFocused()
        instructions.performKeyInput { pressKey(Key.MoveEnd) }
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
        val edit = compose.onNodeWithText("Edit instructions")
        edit.pressEnter()
        compose.onNodeWithText("Cancel").pressEnter()
        edit.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        val field = compose.onNodeWithContentDescription("Workflow instructions")
        val draft = "Prepare the release.\n![Checklist](<https://example.test/checklist.png>)"
        field.performTextReplacement(draft)
        compose.onNodeWithText("Cancel").pressEnter()
        compose
            .onNodeWithText(
                "Unsaved changes to “Release checklist” on this device will be discarded.",
            )
            .assertIsDisplayed()
        compose.onNodeWithText("Keep editing").pressEnter()
        field.assertTextContains(draft)
        compose.onNodeWithText("Cancel").pressEnter()
        compose.onNodeWithText("Discard").pressEnter()
        edit.assertIsFocused()
        compose.onNodeWithTag("workflow_detail_title").assertTextContains(app.fixture.releaseTitle)
    }

    @Test
    fun frequencyMenuMarksItsValueAndReturnsKeyboardFocus() = withHardwareKeyboard {
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        compose.onNodeWithText("Add automation").pressEnter()

        val weekdays = compose.onNodeWithText("Weekdays")
        val inMenu = hasAnyAncestor(hasTestTag("workspace_popup"))
        val selected = compose.onNode(hasText("Weekdays") and inMenu)
        val daily = compose.onNode(hasText("Daily") and inMenu)

        weekdays.pressEnter()
        compose.onNode(hasText("Weekdays") and inMenu, useUnmergedTree = true).assertLabelLarge()
        val popup = compose.onNodeWithTag("workspace_popup").getUnclippedBoundsInRoot()
        val row = selected.getUnclippedBoundsInRoot()
        assertEquals(244.dp, popup.right - popup.left)
        assertEquals(popup.right - popup.left, row.right - row.left)
        assertTrue(row.bottom - row.top >= 48.dp)
        selected.assertIsSelected().assertIsFocused().performKeyInput { pressKey(Key.Tab) }
        weekdays.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        selected.assertIsSelected().assertIsFocused().performKeyInput { pressKey(Key.Escape) }
        weekdays.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        selected.assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        daily.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        compose.onNodeWithText("Daily").assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun schedulePresetsKeepTheirDraftsAndReturnToTheConfirmedRule() = withHardwareKeyboard {
        openWorkflowDetail(WORKFLOW_SHARED)
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        compose.onNodeWithText("Add automation").pressEnter()

        val frequency = compose.onNodeWithContentDescription("Frequency")
        val monthDay = compose.onNodeWithContentDescription("Day of month")
        val monday = compose.onNodeWithContentDescription("Monday")
        val wednesday = compose.onNodeWithContentDescription("Wednesday")
        val save = compose.onNodeWithTag("workflow_save")
        val inMenu = hasAnyAncestor(hasTestTag("workspace_popup"))
        val firstDay = compose.onNode(hasText("Day 1") and inMenu)
        val lastDay = compose.onNode(hasText("Day 31") and inMenu)
        fun chooseFrequency(label: String) {
            frequency.pressEnter()
            compose.onNode(hasText(label) and inMenu).performClick()
            frequency.assertIsFocused().assertTextContains(label)
        }
        fun chooseLastDay() {
            monthDay.pressEnter()
            firstDay.assertIsFocused().performKeyInput { pressKey(Key.MoveEnd) }
            lastDay.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            monthDay.assertIsFocused().assertTextContains("Day 31")
        }

        chooseFrequency("Weekly")
        save.assertIsNotEnabled()
        val neighbor = wednesday.getUnclippedBoundsInRoot()
        monday.pressEnter().assertIsFocused().assertIsSelected()
        assertEquals(neighbor, wednesday.getUnclippedBoundsInRoot())
        save.assertIsEnabled()
        wednesday.pressEnter().assertIsFocused().assertIsSelected()

        chooseFrequency("Monthly")
        save.assertIsNotEnabled()
        chooseLastDay()
        monthDay.pressEnter()
        lastDay.assertIsDisplayed().assertIsSelected().assertIsFocused().performKeyInput {
            pressKey(Key.Escape)
        }
        monthDay.assertIsFocused().assertTextContains("Day 31")

        chooseFrequency("Weekly")
        monday.assertIsSelected()
        wednesday.assertIsSelected()
        chooseFrequency("Monthly")
        monthDay.assertTextContains("Day 31")
        chooseFrequency("Weekly")
        save.assertIsEnabled().pressEnter()

        val rule = "workflow_rule_shared-weekday"
        val edit = compose.onNode(hasText("Edit") and hasAnyAncestor(hasTestTag(rule)))
        waitForTag(rule)
        edit.assertIsFocused()
        compose
            .onNode(hasText("Weekly on Mon and Wed at 09:00") and hasAnyAncestor(hasTestTag(rule)))
            .assertIsDisplayed()
        val createPath = "/api/workflows/$WORKFLOW_SHARED/automations"
        val create = app.fixture.requests.single { it.method == "POST" && it.path == createPath }
        val created = Json.parseToJsonElement(create.body.clone().readUtf8()).jsonObject
        assertFalse(created.getValue("enabled").jsonPrimitive.boolean)
        val weekly = created.getValue("schedule").jsonObject
        assertEquals("0 9 * * 1,3", weekly.getValue("cronExpression").jsonPrimitive.content)
        assertEquals("UTC", weekly.getValue("timezone").jsonPrimitive.content)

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
        val patch =
            app.fixture.requests.single {
                it.method == "PATCH" && it.path == "/api/workflow-automations/shared-weekday"
            }
        val updated = Json.parseToJsonElement(patch.body.clone().readUtf8()).jsonObject
        assertEquals(setOf("schedule"), updated.keys)
        val monthly = updated.getValue("schedule").jsonObject
        assertEquals("0 9 31 * *", monthly.getValue("cronExpression").jsonPrimitive.content)
        assertEquals("UTC", monthly.getValue("timezone").jsonPrimitive.content)
        compose.onNodeWithText("Paused").assertIsDisplayed()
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
            compose.runOnIdle {
                val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
                val preferences = checkNotNull(session.uiState.value.ready).preferences
                preferences.selectTimezone("Asia/Tokyo")
                assertEquals("UTC", preferences.uiState.value.confirmed.timezone)
            }
            compose.onNodeWithTag("workflow_tab_automations").performClick()
            compose.onNodeWithText("Add automation").assertIsEnabled().performClick()

            compose.onNodeWithText("Tokyo (UTC+9)").assertIsDisplayed()
        } finally {
            pendingWrite.complete(Unit)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun discardConfirmationKeepsBothActionsReachableAfterResizingAtLargeText() {
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            openWorkflowDetail()
            compose.onNodeWithText("Edit instructions").performClick()
            val input = compose.onNodeWithContentDescription("Display name")
            input.performTextReplacement("Prepare the release")
            val selection = TextRange(2, 8)
            input
                .performSemanticsAction(SemanticsActions.RequestFocus)
                .assertIsFocused()
                .performTextInputSelection(selection)
            compose.onNodeWithText("Cancel").performClick()
            val heading = "Discard unsaved changes?"
            waitFor(heading)

            RuntimeEnvironment.setQualifiers("en-rUS-w900dp-h280dp")
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            compose.activityRule.scenario.onActivity {
                assertEquals(280, it.resources.configuration.screenHeightDp)
                assertEquals(2f, it.resources.configuration.fontScale, 0f)
            }
            waitFor(heading)
            compose.onNodeWithText(heading).assertIsDisplayed()
            compose
                .onNodeWithText(
                    "Unsaved changes to “Release checklist” on this device will be discarded.",
                )
                .assertIsDisplayed()
            compose
                .onNodeWithText("Keep editing")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            input
                .assertIsFocused()
                .assertTextContains("Prepare the release")
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.TextSelectionRange,
                        selection,
                    ),
                )

            compose.onNodeWithText("Cancel").performScrollTo().assertIsDisplayed().performClick()
            compose.onNodeWithText("Discard").performScrollTo().assertIsDisplayed().performClick()
            waitForTag("workflow_detail_title")
            compose
                .onNodeWithTag("workflow_detail_title")
                .assertTextContains(app.fixture.releaseTitle)
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideEditorKeepsTheDirectoryVisibleAndRestoresItsInputOnReturn() = withHardwareKeyboard {
        openWorkflowDetail()
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextReplacement("Release")
        selectScope("Only me")
        val row = compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE")
        waitForSettledReleaseRow()
        val originalRow = row.assertIsEnabled().getUnclippedBoundsInRoot()
        val scope = compose.onNodeWithTag("workflow_scope_filter")
        assertScopeState("Only me")
        val clear = compose.onNodeWithContentDescription("Clear search")
        val edit = compose.onNodeWithText("Edit instructions")
        edit.pressEnter()

        query.assertIsNotEnabled().assertTextContains("Release")
        clear.assertIsNotEnabled()
        scope.assertIsNotEnabled()
        assertScopeState("Only me")
        assertEquals(originalRow, row.assertIsNotEnabled().getUnclippedBoundsInRoot())

        compose.onNodeWithText("Cancel").pressEnter()
        edit.assertIsFocused()
        query.assertIsEnabled().assertTextContains("Release")
        clear.assertIsEnabled()
        scope.assertIsEnabled()
        assertScopeState("Only me")
        assertEquals(originalRow, row.assertIsEnabled().getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "de-rDE-w900dp-h820dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideEditorPreservesTheScrolledFilterStripAtLargeText() {
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            compose.activityRule.scenario.onActivity {
                assertEquals(2f, it.resources.configuration.fontScale, 0f)
            }
            openWorkflowDetail()
            selectScope("Nur ich")
            val tab = compose.onNodeWithTag("search_type_Workflows").assertIsSelected()
            val scrolledBounds = tab.getUnclippedBoundsInRoot()

            compose.onNodeWithText("Anweisungen bearbeiten").performClick()
            assertEquals(scrolledBounds, tab.getUnclippedBoundsInRoot())
            compose.onNodeWithText("Abbrechen").performClick()
            assertEquals(scrolledBounds, tab.assertIsEnabled().getUnclippedBoundsInRoot())
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    @Config(qualifiers = "de-rDE-w360dp-h840dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun automationHeadingAndActionStayReadableInANarrowWindowAtLargeText() {
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            compose.activityRule.scenario.onActivity {
                assertEquals(360, it.resources.configuration.screenWidthDp)
                assertEquals(2f, it.resources.configuration.fontScale, 0f)
            }
            openWorkflowDetail()
            compose.onNodeWithTag("workflow_tab_automations").performClick()
            val title = compose.onNodeWithText("Auslöseregeln", useUnmergedTree = true)
            val add = compose.onNodeWithText("Automatisierung hinzufügen")
            val layouts = mutableListOf<TextLayoutResult>()
            title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            val layout = layouts.single()
            assertEquals(
                "Heading ${layout.size} and action ${add.getUnclippedBoundsInRoot()}",
                1,
                layout.lineCount,
            )
            title.assertIsDisplayed()
            add.assertIsDisplayed().assertIsEnabled().performClick()
            compose.onNodeWithTag("workflow_save").assertIsDisplayed()
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    fun pendingRuleKeepsTheConfirmedStatusAndFocusedActionUntilTheReceipt() = withHardwareKeyboard {
        val fixture = app.fixture
        fixture.active.set(true)
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        val rule = hasAnyAncestor(hasTestTag("workflow_rule_weekday"))
        val enabled = compose.onNode(hasText("Enabled") and rule)
        val toggle = compose.onNodeWithTag("workflow_toggle_weekday")
        val bounds = toggle.assertIsEnabled().getUnclippedBoundsInRoot()
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.beforeWeekdayToggle = {
            requested.countDown()
            release.await()
        }
        try {
            toggle.pressEnter()
            compose.waitUntil(10_000) { compose.runOnIdle { requested.count == 0L } }
            enabled.assertIsDisplayed()
            assertEquals(
                bounds,
                toggle
                    .assertIsNotEnabled()
                    .assertIsFocused()
                    .assertContentDescriptionEquals("Pause")
                    .assert(
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            "Saving…",
                        ),
                    )
                    .getUnclippedBoundsInRoot(),
            )
            toggle.performKeyInput { pressKey(Key.Enter) }
        } finally {
            release.countDown()
        }

        val paused = hasText("Paused") and rule
        compose.waitUntil(10_000) { compose.onAllNodes(paused).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(paused).assertIsDisplayed()
        toggle.assertIsEnabled().assertIsFocused().assertTextContains("Enable")
        assertEquals(
            1,
            fixture.requests.count {
                it.requestUrl?.encodedPath == "/api/workflow-automations/weekday/disable"
            },
        )
    }

    @Test
    fun connectorRuleWaitsForConnectionAvailabilityBeforeEnabling() {
        val releaseConnections = CountDownLatch(1)
        app.fixture.beforeConnectionsRead = { releaseConnections.await() }
        try {
            openWorkflowDetail()
            compose.onNodeWithTag("workflow_tab_automations").performClick()
            compose.onNodeWithTag("workflow_toggle_gmail").assertIsNotEnabled()
            compose.onNodeWithText("View connections").assertDoesNotExist()
        } finally {
            releaseConnections.countDown()
        }
        waitFor("Paused · Needs connection")
        compose.onNodeWithText("View connections").assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun workspaceGithubAppCanEnableTheRuleWithoutAPersonalConnector() {
        app.fixture.githubAppInstalled = true
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        waitFor("Paused · Needs connection")
        scrollToRule("github")
        compose.onNodeWithText("Repository · example/release").assertIsDisplayed()
        compose
            .onNodeWithTag("workflow_toggle_github")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()

        val enabled = hasText("Enabled") and hasAnyAncestor(hasTestTag("workflow_rule_github"))
        compose.waitUntil(10_000) { compose.onAllNodes(enabled).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(enabled).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun personalGithubConnectorCannotEnableTheRuleWithoutAWorkspaceApp() {
        val fixture = app.fixture
        fixture.githubAppInstalled = false
        fixture.githubAccountConnected = true
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        waitFor("Paused · Needs connection")
        scrollToRule("github")
        compose
            .onNodeWithTag("workflow_toggle_github")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()

        compose.waitUntil(10_000) {
            fixture.requests.any {
                it.method == "POST" &&
                    it.requestUrl?.encodedPath == "/api/workflow-automations/github/enable"
            }
        }

        val failure =
            hasText("Couldn’t change this rule.") and
                hasAnyAncestor(hasTestTag("workflow_rule_github"))
        compose.waitUntil(10_000) { compose.onAllNodes(failure).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(failure).assertIsDisplayed()
        compose
            .onNode(hasText("Paused") and hasAnyAncestor(hasTestTag("workflow_rule_github")))
            .assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun memberCanCreateEditEnableAndPauseTheirRuleOnASharedWorkflow() = withHardwareKeyboard {
        val fixture = app.fixture
        val releaseCreate = CountDownLatch(1)
        fixture.beforeSharedScheduleCreate = { releaseCreate.await() }
        openWorkflowDetail(WORKFLOW_SHARED)
        compose.onNodeWithText("Edit instructions").assertDoesNotExist()
        val useBounds = compose.onNodeWithTag("workflow_use").getUnclippedBoundsInRoot()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        compose.onNodeWithText("No automations yet").assertIsDisplayed()
        val add = compose.onNodeWithText("Add automation").assertIsEnabled()
        val addBounds = add.getUnclippedBoundsInRoot()
        assertTrue(addBounds.bottom - addBounds.top >= 48.dp)
        val addLabel = compose.onNodeWithText("Add automation", useUnmergedTree = true)
        addLabel.assertLabelLarge()
        val addTextBounds = addLabel.getUnclippedBoundsInRoot()
        assertEquals(24.dp, addTextBounds.left - addBounds.left)
        assertEquals(24.dp, addBounds.right - addTextBounds.right)
        add.pressEnter()

        val save = compose.onNodeWithTag("workflow_save").assertIsEnabled()
        val saveBounds = save.getUnclippedBoundsInRoot()
        val mode = compose.onNodeWithText("Schedule").assertIsSelected().assertIsEnabled()
        val modeBounds = mode.getUnclippedBoundsInRoot()
        assertTrue(saveBounds.bottom - saveBounds.top >= 48.dp)
        assertEquals(useBounds.right, saveBounds.right)
        val time = compose.onNodeWithContentDescription("Time")
        val timeBounds = time.getUnclippedBoundsInRoot()
        assertTrue(timeBounds.bottom - timeBounds.top >= 56.dp)
        pickWorkflowTime(time, 9, 30)
        val timezone = compose.onNodeWithTag("workflow_timezone")
        timezone.pressEnter()
        compose
            .onNode(hasText("Coordinated Universal Time (UTC+0)") and isSelectable())
            .assertIsSelected()
            .assertIsFocused()
        val kathmandu = android.icu.util.TimeZone.getCanonicalID("Asia/Kathmandu")
        compose
            .onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
            .performScrollToKey(kathmandu)
        compose.onNode(hasText("Kathmandu (UTC+5:45)") and isSelectable()).pressEnter()
        timezone.assertIsFocused().assertTextContains("Kathmandu (UTC+5:45)")
        val createPath = "/api/workflows/$WORKFLOW_SHARED/automations"
        try {
            save.pressEnter()
            compose.waitUntil(10_000) {
                fixture.requests.any {
                    it.method == "POST" && it.requestUrl?.encodedPath == createPath
                }
            }
            save.assertIsNotEnabled().assertIsFocused()
            assertEquals(
                modeBounds,
                mode.assertIsSelected().assertIsNotEnabled().getUnclippedBoundsInRoot(),
            )
            time.assertIsNotEnabled().assertTextContains("09:30")
        } finally {
            releaseCreate.countDown()
        }

        waitFor("Weekdays at 09:30")
        waitFor("Paused")
        assertEquals(addBounds, add.getUnclippedBoundsInRoot())
        val create =
            fixture.requests.single {
                it.method == "POST" && it.requestUrl?.encodedPath == createPath
            }
        val body = Json.parseToJsonElement(create.body.clone().readUtf8()).jsonObject
        assertFalse(body.getValue("enabled").jsonPrimitive.boolean)
        val schedule = body.getValue("schedule").jsonObject
        assertEquals("30 9 * * 1-5", schedule.getValue("cronExpression").jsonPrimitive.content)
        assertEquals(kathmandu, schedule.getValue("timezone").jsonPrimitive.content)

        val edit =
            compose.onNode(
                hasText("Edit") and hasAnyAncestor(hasTestTag("workflow_rule_shared-weekday")),
            )
        edit.assertIsFocused()
        edit.pressEnter()
        pickWorkflowTime(time, 10, 0)
        save.assertIsEnabled().pressEnter()
        waitFor("Weekdays at 10:00")
        edit.assertIsFocused()
        val toggle = compose.onNodeWithTag("workflow_toggle_shared-weekday")
        toggle.assertIsEnabled().pressEnter()
        waitFor("Enabled")
        toggle.assertIsFocused().assertIsEnabled().performKeyInput { pressKey(Key.Enter) }
        waitFor("Paused")
        toggle.assertIsFocused()
        compose.onNodeWithText("Weekdays at 10:00").assertIsDisplayed()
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
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        val ruleTag = "workflow_rule_calendar-created"
        scrollToRule("calendar-created")
        compose.waitUntil(10_000) {
            compose
                .onAllNodesWithTag("workflow_toggle_calendar-created")
                .fetchSemanticsNodes()
                .any { !it.config.contains(SemanticsProperties.Disabled) }
        }
        val edit = compose.onNode(hasText("Edit") and hasAnyAncestor(hasTestTag(ruleTag)))
        val save = compose.onNodeWithTag("workflow_save")
        val calendar = compose.onNodeWithContentDescription("Calendar ID")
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
        compose.onNodeWithText("Use 1,024 characters or fewer.").assertDoesNotExist()
        calendar.performImeAction()
        compose.onNodeWithText("Use 1,024 characters or fewer.").assertIsDisplayed()
        calendar.performTextReplacement(" $longestId ")
        compose.onNodeWithText("Use 1,024 characters or fewer.").assertDoesNotExist()
        save.assertIsEnabled().performClick()
        waitForTag(ruleTag)
        assertEquals(longestId, app.fixture.calendarId)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun calendarEventsCanBeCreatedAndEditedWithTheirOriginalEventType() {
        app.fixture.calendarConnected = true
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        compose.onNodeWithText("Add automation").performClick()
        compose.onNodeWithText("Event").performClick()
        val save = compose.onNodeWithTag("workflow_save")
        val calendar = compose.onNodeWithContentDescription("Calendar ID")
        val updated = "Calendar event updated"
        val cancelled = "Calendar event canceled"
        compose.onNodeWithText("Google Calendar · Event created").performClick()
        compose.onNodeWithText(cancelled).assertIsDisplayed()
        compose.onNodeWithText(updated).performClick()
        calendar.performTextReplacement("team@example.test")
        save.assertIsEnabled().performClick()
        val rule = "workflow_rule_calendar-updated"
        val inRule = hasAnyAncestor(hasTestTag(rule))
        waitForTag(rule)
        compose.onNode(hasText("Paused") and inRule).assertIsDisplayed()
        val creation =
            app.fixture.requests.single {
                it.method == "POST" && it.requestUrl?.encodedPath?.endsWith("/automations") == true
            }
        val request = Json.parseToJsonElement(creation.body.clone().readUtf8()).jsonObject
        assertEquals(
            "google-calendar-event-updated",
            request.getValue("eventType").jsonPrimitive.content,
        )
        assertEquals(
            "event_updated",
            request.getValue("eventConfig").jsonObject.getValue("event").jsonPrimitive.content,
        )

        compose.onNode(hasText("Edit") and inRule).assertIsDisplayed().performClick()
        waitForTag("workflow_save")
        compose.onNodeWithText(updated).assertIsDisplayed()
        calendar.performTextReplacement(" team@example.test ")
        save.assertIsNotEnabled()
        val editedCalendarId = "new@example.test"
        calendar.performTextReplacement(editedCalendarId)
        save.assertIsEnabled().performClick()
        compose.waitUntilExactlyOneExists(hasText(editedCalendarId) and inRule, 10_000)
        val edit =
            app.fixture.requests.single {
                it.method == "PATCH" &&
                    it.requestUrl?.encodedPath?.endsWith("/calendar-updated") == true
            }
        val update = Json.parseToJsonElement(edit.body.clone().readUtf8()).jsonObject
        assertEquals(
            "event_updated",
            update.getValue("eventConfig").jsonObject.getValue("event").jsonPrimitive.content,
        )
    }

    @Test
    fun returningWithAConnectedAccountKeepsFocusOnTheSameRule() = withHardwareKeyboard {
        app.fixture.gmailEnabled.set(true)
        app.fixture.setGmailSenderContains("release@example.test")
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        val condition = compose.onNodeWithText("Sender contains release@example.test")
        val guidance = compose.onNodeWithText("Connect Gmail to resume this rule.")
        waitFor("Enabled · Needs connection")
        condition.assertIsDisplayed()
        guidance.assertIsDisplayed()
        compose.onNodeWithTag("workflow_toggle_gmail").assertIsEnabled().assertTextContains("Pause")
        compose
            .onNodeWithText("View connections")
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .assertIsFocused()
            .performClick()

        waitFor("Gmail")
        waitFor("Connect account")
        compose.onNodeWithContentDescription("Back").performClick()
        waitFor("Enabled · Needs connection")
        condition.assertIsDisplayed()
        compose.onNodeWithText("View connections").assertIsFocused().performClick()
        waitFor("Connect account")

        app.connectorFixture.authorizeGmail()
        app.fixture.gmailConnected.set(true)
        compose.onNodeWithContentDescription("Back").performClick()

        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("View connections").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag("workflow_tab_automations").assertIsSelected()
        compose.onNodeWithTag("workflow_toggle_gmail").assertIsFocused()
        condition.assertIsDisplayed()
        guidance.assertDoesNotExist()
    }

    @Test
    fun disconnectedGmailRuleKeepsItsSenderConditionWhenPaused() {
        app.fixture.gmailEnabled.set(true)
        app.fixture.setGmailSenderContains("release@example.test")
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()

        waitFor("Enabled · Needs connection")
        scrollToRule("gmail")
        compose
            .onNodeWithTag("workflow_toggle_gmail")
            .assertIsDisplayed()
            .assertTextContains("Pause")
            .performClick()

        waitFor("Paused · Needs connection")
        compose.onNodeWithText("Sender contains release@example.test").assertIsDisplayed()
        compose.onNodeWithText("Connect Gmail to enable this rule.").assertIsDisplayed()
        compose.onNodeWithText("View connections").assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun calendarRuleRetainsItsCalendarIdWhenTheServiceRequiresReconnection() {
        app.fixture.gmailConnected.set(true)
        app.fixture.calendarId = "launches@example.test"
        app.fixture.calendarWarning = WorkflowAutomationVariant11Warning.RECONNECT_REQUIRED
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        scrollToRule("calendar-created")

        waitFor("Paused · Needs connection")
        val inCalendarRow = hasAnyAncestor(hasTestTag("workflow_rule_calendar-created"))
        compose.onNode(hasText("launches@example.test") and inCalendarRow).assertIsDisplayed()
        compose
            .onNode(hasText("Connect Google Calendar to enable this rule.") and inCalendarRow)
            .assertIsDisplayed()
        compose.onNode(hasText("View connections") and inCalendarRow).assertIsEnabled()
        compose.onNodeWithTag("workflow_toggle_calendar-created").assertDoesNotExist()
    }

    @Test
    fun connectingAnAccountPreservesTheSharedRuleEditorAndEnablesSave() = withHardwareKeyboard {
        val releaseConnections = CountDownLatch(1)
        app.fixture.beforeConnectionsRead = { releaseConnections.await() }
        val add = compose.onNodeWithText("Add automation")
        val save = compose.onNodeWithTag("workflow_save")
        val connection = compose.onNodeWithText("View connections")
        val subject = compose.onNodeWithContentDescription("Subject contains")

        try {
            openWorkflowDetail(WORKFLOW_SHARED)
            compose.onNodeWithTag("workflow_tab_automations").performClick()
            add.pressEnter()
            compose.onNodeWithText(app.fixture.sharedTitle).assertIsDisplayed()
            selectGmailTrigger()
            subject.performTextInput("Release summary")
            compose.onNodeWithText("Schedule").performClick().assertIsSelected()
            compose.onNodeWithText("Event").performClick().assertIsSelected()
            compose.onNodeWithText("Gmail · Message received").assertIsDisplayed()
            subject.assertTextContains("Release summary")
            save.assertIsNotEnabled()
            connection.assertDoesNotExist()
        } finally {
            releaseConnections.countDown()
        }

        waitFor("View connections")
        save.assertIsNotEnabled()
        val cancelBounds = compose.onNodeWithText("Cancel").getUnclippedBoundsInRoot()
        val connectionBounds = connection.getUnclippedBoundsInRoot()
        val saveBounds = save.getUnclippedBoundsInRoot()
        assertTrue(
            cancelBounds.right < connectionBounds.left && connectionBounds.right < saveBounds.left,
        )
        connection
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .assertIsFocused()
            .performClick()

        waitFor("Connect account")
        app.connectorFixture.authorizeGmail()
        app.fixture.gmailConnected.set(true)
        compose.onNodeWithContentDescription("Back").performClick()

        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("View connections").fetchSemanticsNodes().isEmpty()
        }
        subject.assertTextContains("Release summary")
        save.assertIsEnabled().assertIsFocused()
        compose.onNodeWithText("Cancel").pressEnter()
        compose.onNodeWithText("Discard").pressEnter()
        add.assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun calendarEditorOpensCalendarInTheWideConnectorPaneAndReturnsToItsDraft() {
        app.connectorFixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
        app.connectorFixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        compose.onNodeWithText("Add automation").performClick()
        compose.onNodeWithText("Event").performClick().assertIsSelected()
        compose.onNodeWithText("Google Calendar · Event created").assertIsDisplayed()
        val calendar = compose.onNodeWithContentDescription("Calendar ID")
        calendar.performTextReplacement("test-calendar")
        waitFor("View connections")
        compose.onNodeWithText("View connections").performClick()

        waitFor("Connect account")
        compose.onNodeWithTag("connector-detail").assertIsDisplayed()
        compose.onNodeWithText("Google Calendar").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()

        waitFor("View connections")
        calendar.assertTextContains("test-calendar")
        compose.onNodeWithTag("workflow_save").assertIsNotEnabled()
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
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        compose.onNodeWithText("Add automation").performClick()
        selectGmailTrigger()
        val subject = compose.onNodeWithContentDescription("Subject contains")
        subject.performTextReplacement("Release summary")
        waitFor("View connections")
        compose.onNodeWithText("View connections").performClick()

        waitFor("Couldn’t load connectors.")
        val error = compose.onNodeWithText("Couldn’t load connectors.")
        error.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
        )
        val paneBounds = compose.onNodeWithTag("connector-detail").getUnclippedBoundsInRoot()
        val errorBounds = error.getUnclippedBoundsInRoot()
        assertEquals(24.dp, errorBounds.top - paneBounds.top)
        assertEquals(20.dp, errorBounds.left - paneBounds.left)
        assertEquals(20.dp, paneBounds.right - errorBounds.right)
        compose.onNodeWithContentDescription("Back").performClick()

        waitFor("View connections")
        subject.assertTextContains("Release summary")
        compose.onNodeWithTag("workflow_save").assertIsNotEnabled()
    }

    @Test
    fun pendingDraftHandoffSurvivesRecreationAndReturnsToItsOriginatingTab() {
        app.gate.countDown()
        waitFor("Personal chat")
        openWorkflowsHub()
        waitFor("Release checklist")
        compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE").performClick()
        waitForTag("workflow_detail_title")
        val instructions = compose.onNodeWithTag("workflow_tab_instructions")
        instructions.assertIsSelected()

        val requested = CountDownLatch(1)
        val releaseDraft = CountDownLatch(1)
        app.fixture.beforeDraftRead = {
            requested.countDown()
            releaseDraft.await()
        }
        val scenario = compose.activityRule.scenario
        try {
            compose.onNodeWithTag("workflow_use").assertIsEnabled().performClick()
            compose.waitUntil(10_000) { compose.runOnIdle { requested.count == 0L } }

            compose.onNodeWithTag("workflow_tab_automations").performClick().assertIsSelected()
            compose.onNodeWithTag("workflow_toggle_weekday").assertIsNotEnabled()
            compose
                .onNode(hasText("Edit") and hasAnyAncestor(hasTestTag("workflow_rule_weekday")))
                .assertIsNotEnabled()

            scenario.recreate()
            waitForTag("workflow_use")
            compose.onNodeWithTag("workflow_use").assertIsNotEnabled()
            val workflows = compose.runOnIdle {
                checkNotNull(
                    ViewModelProvider(compose.activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready
                        ?.workflows,
                )
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            releaseDraft.countDown()
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                workflows.draftHandoff.value?.outcome == WorkflowDraftOutcome.Ready
            }
        } finally {
            releaseDraft.countDown()
            scenario.moveToState(Lifecycle.State.RESUMED)
        }
        waitForTag("message_input")
        compose
            .onNodeWithTag("message_input")
            .assertTextContains("/release-review Keep my existing draft")

        back()
        instructions.assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideChatClosesSearchBeforeReturningToTheWorkflowTab() {
        app.gate.countDown()
        openWorkflowsHub()
        waitFor("Release checklist")
        compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE").performClick()
        waitForTag("workflow_detail_title")
        val use = compose.onNodeWithTag("workflow_use").getUnclippedBoundsInRoot()
        val automations = compose.onNodeWithTag("workflow_tab_automations")
        assertEquals(automations.getUnclippedBoundsInRoot().right, use.right)
        automations.performClick()
        compose.onNodeWithTag("workflow_use").performClick()
        waitForTag("message_input")
        compose
            .onNodeWithTag("message_input")
            .assertTextContains("/release-review Keep my existing draft")

        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("chat_search_query").performTextInput("Release")
        back()
        compose.onNodeWithTag("chat_search_query").assertDoesNotExist()
        compose.onNodeWithTag("message_input").assertIsDisplayed()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("workflow_tab_automations").assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun rejectedDeletionOfAWorkflowChatWaitsForReadFeedbackInTheWorkflow() {
        val requested = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val failDetailRefresh = AtomicBoolean(false)
        val started = holdStartedChatDeletion(requested, releaseDelete, failDetailRefresh)
        try {
            val chats = startChatFromWorkflow(started)
            val chat = checkNotNull(started.get())
            failDetailRefresh.set(true)
            confirmChatDeletion()

            compose.waitUntil(10_000) { requested.count == 0L }
            compose.onNodeWithTag("workflow_tab_instructions").assertIsSelected()
            compose.onNodeWithTag("conversation").assertDoesNotExist()

            val readMessage = app.getString(WorkflowsR.string.workflow_refresh_failed)
            waitFor(readMessage)
            val readFeedback = compose.onNodeWithText(readMessage).assertIsDisplayed()
            val feedback = compose.onNodeWithText("Couldn’t finish changing the chat.")

            compose.mainClock.autoAdvance = false
            try {
                releaseDelete.countDown()
                compose.waitUntil(10_000) {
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
                val automations = compose.onNodeWithTag("workflow_tab_automations")
                automations.performClick()
                compose.mainClock.advanceTimeBy(250)
                automations.assertIsSelected()
                feedback.assertIsDisplayed()

                compose.mainClock.advanceTimeBy(2_250)
                feedback.assertDoesNotExist()
            } finally {
                compose.mainClock.autoAdvance = true
            }
        } finally {
            releaseDelete.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun rejectedDeletionOfAWorkflowChatStaysInItsOriginatingWorkflow() {
        val requested = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val started = holdStartedChatDeletion(requested, releaseDelete)
        try {
            val chats = startChatFromWorkflow(started)
            val chat = checkNotNull(started.get())
            confirmChatDeletion()
            compose.waitUntil(10_000) { requested.count == 0L }

            compose.onNodeWithTag("workflow_row_$WORKFLOW_SHARED").performClick().assertIsSelected()
            compose.runOnIdle { assertTrue(chat in chats.uiState.value.pendingRowActions) }
            releaseDelete.countDown()
            compose.waitUntil(10_000) {
                compose.runOnIdle { chat !in chats.uiState.value.pendingRowActions }
            }
            compose.onNodeWithText("Couldn’t finish changing the chat.").assertDoesNotExist()
        } finally {
            releaseDelete.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun workflowChatDeletionWaitsForConfirmedToolbarActions() {
        val requested = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val sendRecorded = CountDownLatch(1)
        val releaseSend = CountDownLatch(1)
        try {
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
            compose.onNodeWithTag("workflow_use").performClick()
            waitForTag("message_input")
            compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
            val chats = compose.runOnIdle {
                val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
                checkNotNull(session.uiState.value.ready).chats
            }
            compose.waitUntil(10_000) { sendRecorded.count == 0L }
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
            waitForTag("conversation")
            compose.onNodeWithTag("conversation").assertIsDisplayed()
            compose.onNodeWithContentDescription("Chat actions").assertDoesNotExist()

            releaseSend.countDown()
            waitForChatActions()
            confirmChatDeletion()

            compose.waitUntil(10_000) { requested.count == 0L }
            compose.onNodeWithTag("workflow_tab_instructions").assertIsSelected()
            compose.onNodeWithTag("conversation").assertDoesNotExist()
            releaseDelete.countDown()
            compose.waitUntil(10_000) {
                compose.runOnIdle { chat !in chats.uiState.value.pendingRowActions }
            }
            waitFor("Couldn’t finish changing the chat.")
        } finally {
            releaseSend.countDown()
            releaseDelete.countDown()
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
        val workflowResponse = app.fixture.chats.commandResponse
        app.fixture.chats.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            val recorded =
                if (
                    request.method == "POST" &&
                        path in setOf("/api/chat/events", "/api/chat-threads")
                ) {
                    val wire = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    (path == "/api/chat-threads" || wire["destination"] != null) &&
                        wire["clientThreadId"]?.let {
                            started.compareAndSet(null, it.jsonPrimitive.content)
                        } == true
                } else false
            if (recorded) beforeChatRecorded(checkNotNull(started.get()))
            when {
                request.method == "DELETE" &&
                    started.get()?.let { path == "/api/chat-threads/$it" } == true -> {
                    requested.countDown()
                    releaseDelete.await()
                    MockResponse().setResponseCode(400)
                }
                request.method == "GET" &&
                    path == "/api/workflows/$WORKFLOW_RELEASE" &&
                    failDetailRefresh.get() -> MockResponse().setResponseCode(400)
                else -> workflowResponse(request).also { if (recorded) afterChatRecorded() }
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
        compose.onNodeWithTag("workflow_use").performClick()
        waitForTag("message_input")
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        val chats = compose.runOnIdle {
            val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
            checkNotNull(session.uiState.value.ready).chats
        }
        compose.waitUntil(10_000) {
            val id = started.get()
            id != null && compose.runOnIdle { chats.uiState.value.threads.any { it.id == id } }
        }
        waitForChatActions()
        return chats
    }

    private fun waitForChatActions() {
        compose.waitUntilExactlyOneExists(
            hasContentDescription("Chat actions") and isEnabled(),
            10_000,
        )
        compose.onNodeWithTag("conversation").assertIsDisplayed()
    }

    private fun confirmChatDeletion() {
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Delete chat").performClick()
        compose.onNodeWithText("Delete chat").performClick()
    }

    @Test
    fun cancellingDiscardRestoresFocusToEditedScheduleControl() = withHardwareKeyboard {
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        compose
            .onNode(hasText("Edit") and hasAnyAncestor(hasTestTag("workflow_rule_weekday")))
            .performClick()
        val frequency = compose.onNodeWithContentDescription("Frequency")
        frequency.performClick()
        val inMenu = hasAnyAncestor(hasTestTag("workspace_popup"))
        compose.onNode(hasText("Daily") and inMenu).performClick()
        frequency.assertTextContains("Daily")

        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Keep editing").assertIsDisplayed().performClick()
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
    fun managingConnectorsFromAnArtifactSourceKeepsThePreviewReturn() {
        val fixture = ArtifactApiFixture(app.fixture.chats).apply { install() }
        app.gate.countDown()
        waitForTag("workspace_search_entry")
        compose.onNodeWithTag("workspace_search_entry").performClick()
        val category = compose.onNodeWithTag("search_type_Artifacts")
        category.performScrollTo().performClick()
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextReplacement("Product launch")
        waitFor(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        val source = "artifact_source_conversation"
        waitForTag(source)
        compose.onNodeWithTag(source).performClick()

        waitForTag("chat-options-button")
        compose.onNodeWithTag("chat-options-button").performClick()
        compose.onNodeWithTag("chat-options-connectors").performScrollTo().performClick()
        val manage = compose.onNodeWithTag("chat-connector-manage")
        manage.assertIsDisplayed().performClick()
        waitForTag("connector_filter")
        compose.onNodeWithTag("search_type_Connectors").assertIsSelected()
        compose.onNodeWithTag("chat_search_query").assertIsNotFocused()

        category.performScrollTo().performClick()
        waitFor(fixture.checklist.title)
        compose.onNodeWithText(fixture.checklist.title).performClick()
        waitForTag("artifact_preview_title")
        compose.onNodeWithTag("artifact_preview_title").assertTextContains(fixture.checklist.title)
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        back()
        manage.assertIsDisplayed()
        compose
            .onNode(
                SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                    !hasAnyAncestor(isPopup()),
            )
            .performSemanticsAction(SemanticsActions.Dismiss)
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        waitForTag(source)
        compose.onNodeWithTag("artifact_preview_title").assertTextContains(fixture.summary.title)
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        category.assertIsSelected()
        query.assertTextContains("Product launch")
        compose.onNodeWithText(fixture.summary.title).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideArtifactSearchPreviewKeepsTheWorkflowDraftReturnPath() {
        val fixture = ArtifactApiFixture(app.fixture.chats).apply { install() }
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        compose.onNodeWithTag("workflow_use").performClick()
        waitForTag("message_input")

        compose.onNodeWithTag("workspace_search_entry").performClick()
        val scope = compose.onNodeWithTag("search_type_Artifacts")
        scope.performScrollTo().performClick()
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextInput("Product launch")
        waitFor(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_preview_title") and hasText(fixture.summary.title),
            10_000,
        )
        compose.onNodeWithContentDescription("Back to artifacts").performClick()

        query.assertTextContains("Product launch")
        scope.assertIsSelected()
        compose.onNodeWithText(fixture.summary.title).assertIsFocused()
        back()
        compose.onNodeWithTag("chat_search").assertDoesNotExist()
        compose
            .onNodeWithTag("message_input")
            .assertTextContains("/release-review Keep my existing draft")

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("workflow_tab_automations").assertIsSelected()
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
        compose.onNodeWithContentDescription("Back").performClick()
        waitForTag("workflow_detail_title")
        back()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()

        waitForArtifactPreview(fixture.summary.title)
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        compose.onNodeWithTag("search_type_Artifacts").assertIsSelected()
        compose.onNodeWithTag("chat_search_query").assertTextContains("launch summary")
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w1180dp-h800dp",
        application = WorkflowTriggerRootApplication::class,
    )
    fun openingAnotherArtifactSourceKeepsItsOwnPreviewReturn() {
        val fixture = openWorkflowDraftFromArtifactSource()
        openArtifactFromWorkspaceSearch("launch site", fixture.site.title)
        waitForTag("artifact_source_conversation")
        compose.onNodeWithTag("artifact_source_conversation").performClick()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()

        waitForArtifactPreview(fixture.site.title)
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        compose.onNodeWithTag("search_type_Artifacts").assertIsSelected()
        compose.onNodeWithTag("chat_search_query").assertTextContains("launch site")
    }

    private fun openWorkflowDraftFromArtifactSource(): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture.chats).apply { install() }
        app.gate.countDown()
        openArtifactFromWorkspaceSearch("launch summary", fixture.summary.title)
        waitForTag("artifact_source_conversation")
        compose.onNodeWithTag("artifact_source_conversation").performClick()
        waitForWorkflowTrigger().performClick()
        val use = hasTestTag("workflow_use") and isEnabled()
        compose.waitUntilExactlyOneExists(use, 10_000)
        compose.onNode(use).performClick()
        compose.waitUntilExactlyOneExists(
            hasTestTag("message_input") and hasText("/release-review", substring = true),
            10_000,
        )
        return fixture
    }

    private fun openArtifactFromWorkspaceSearch(query: String, title: String) {
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("search_type_Artifacts").performScrollTo().performClick()
        compose.onNodeWithTag("chat_search_query").performTextReplacement(query)
        waitFor(title)
        compose.onNodeWithText(title).performClick()
        waitForArtifactPreview(title)
    }

    private fun waitForArtifactPreview(title: String) =
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_preview_title") and hasText(title),
            10_000,
        )

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideMessageSearchOpensAChatIndependentlyOfThePreviousWorkflow() {
        val reply = "Project handoff found by search"
        app.fixture.chats.historyReply = reply
        app.fixture.chats.searchMessages = {
            jsonResponse(
                """
                {"results":[{"chatThreadId":"$CHAT_IN_PROJECT","agentName":"Okou",
                  "matchedMessage":{"chatThreadId":"$CHAT_IN_PROJECT","role":"assistant",
                    "content":"$reply","createdAt":"$CHAT_DATE","seqId":23,"runId":"$HISTORY_RUN"},
                  "matchedRanges":[{"start":0,"end":7}]}]}
                """,
            )
        }
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_use").performClick()
        waitForTag("message_input")
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()

        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("search_type_Messages").performClick()
        compose.onNodeWithTag("chat_search_query").performTextInput("Project")
        val hit = hasText(reply) and hasAnyAncestor(hasTestTag("chat_search_results"))
        compose.waitUntil(10_000) { compose.onAllNodes(hit).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hit).performClick()
        waitForTag("conversation_find_hit")
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
        compose.onNodeWithTag("chat_search").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
    }

    @Test
    fun blankAllHubIssuesZeroRemoteReads() {
        app.gate.countDown()
        waitFor("Personal chat")
        val initialRequests = app.fixture.requests.size
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("search_type_All").assertIsSelected()
        compose.mainClock.advanceTimeBy(400)
        val hubRequests = app.fixture.requests.drop(initialRequests)
        assertTrue(
            "Expected zero remote requests on blank All, saw: ${hubRequests.map { it.requestUrl?.encodedPath }}",
            hubRequests.none {
                val path = it.requestUrl?.encodedPath.orEmpty()
                path.startsWith("/api/workflows") ||
                    path.startsWith("/api/connectors") ||
                    path.startsWith("/api/artifacts") ||
                    path == "/api/chat-messages/search"
            },
        )
    }

    @Test
    fun allSearchOpensWorkflowDirectlyAndReturnsToQuery() {
        app.gate.countDown()
        compose.onNodeWithTag("workspace_search_entry").performClick()
        val all = compose.onNodeWithTag("search_type_All")
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextInput("launch")
        val originalTitle = app.fixture.releaseTitle
        waitFor(originalTitle)

        compose.onNodeWithText(originalTitle).performClick()
        waitForTag("workflow_detail_title")
        compose.onNodeWithTag("workflow_detail_title").assertTextContains(originalTitle)

        val renamed = "Launch planning"
        compose.onNodeWithText("Edit instructions").performClick()
        compose.onNodeWithText(originalTitle).performTextReplacement(renamed)
        compose.onNodeWithTag("workflow_save").performClick()
        waitForTag("workflow_detail_title")
        compose.onNodeWithTag("workflow_detail_title").assertTextContains(renamed)

        back()
        query.assertTextContains("launch")
        all.assertIsSelected()
        compose.onNodeWithText(renamed).assertIsDisplayed()
        compose.onNodeWithText(originalTitle).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideAllSearchBackReturnsToTheWorkflowResult() = withHardwareKeyboard {
        app.gate.countDown()
        compose.onNodeWithTag("workspace_search_entry").performClick()
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextInput("launch")
        val result =
            hasText(app.fixture.releaseTitle) and hasAnyAncestor(hasTestTag("chat_search_results"))
        val otherResult =
            hasText(app.fixture.sharedTitle) and hasAnyAncestor(hasTestTag("chat_search_results"))
        compose.waitUntilExactlyOneExists(result, 10_000)
        compose.waitUntilExactlyOneExists(otherResult, 10_000)

        compose.onNode(result).pressEnter()
        waitForTag("workflow_detail_title")
        // Cancelling a blocked navigation from another All hit must not steal return focus.
        compose.onNodeWithText("Edit instructions").performClick()
        compose.onNodeWithContentDescription("Purpose").performTextReplacement("Updated purpose")
        compose.onNode(otherResult).performClick()
        compose.onNodeWithText("Keep editing").assertIsDisplayed().performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Discard").assertIsDisplayed().performClick()
        waitForTag("workflow_detail_title")
        back()

        query.assertTextContains("launch")
        compose.onNodeWithTag("search_type_All").assertIsSelected()
        compose.waitUntilExactlyOneExists(result and isFocused(), 10_000)
    }

    @Test
    fun allSearchOpensConnectorDirectlyAndReturnsToQuery() {
        val connectorRow = compose.onNode(searchForConnector())
        connectorRow.performClick()
        waitForTag("connector-detail")
        back()

        compose.onNodeWithTag("chat_search_query").assertTextContains("Calendar")
        compose.onNodeWithTag("search_type_All").assertIsSelected()
        connectorRow.assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideAllSearchBackReturnsToTheConnectorResult() = withHardwareKeyboard {
        val result = searchForConnector()
        compose.onNode(result).pressEnter()
        waitForTag("connector-detail")
        back()

        compose.onNodeWithTag("chat_search_query").assertTextContains("Calendar")
        compose.onNodeWithTag("search_type_All").assertIsSelected()
        compose.waitUntilExactlyOneExists(result and isFocused(), 10_000)

        val category = compose.onNodeWithTag("search_type_Connectors")
        category.performScrollTo().performClick()
        val directoryRow = "connector-$CONNECTOR_CALENDAR"
        waitForTag(directoryRow)
        val connector = compose.onNodeWithTag(directoryRow)
        connector.pressEnter()
        waitForTag("connector-detail")
        back()

        compose.onNodeWithTag("connector-detail").assertDoesNotExist()
        category.assertIsSelected()
        connector.assertIsDisplayed().assertIsFocused()
        compose.onNodeWithTag("chat_search_query").assertTextContains("Calendar")
    }

    private fun searchForConnector(): SemanticsMatcher {
        app.gate.countDown()
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("chat_search_query").performTextInput("Calendar")
        val result =
            hasText("Google Calendar") and hasAnyAncestor(hasTestTag("chat_search_results"))
        compose.waitUntilExactlyOneExists(result, 10_000)
        return result
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideUnsavedWorkflowEditPromptsDiscardWhenSwitchingHubChipOrClosing() {
        openWorkflowDetail()
        compose.onNodeWithText("Edit instructions").performClick()
        compose.onNodeWithContentDescription("Purpose").performTextReplacement("Updated purpose")
        compose.onNodeWithTag("search_type_Artifacts").performScrollTo().performClick()
        compose
            .onNodeWithText(
                "Unsaved changes to “${app.fixture.releaseTitle}” on this device will be discarded.",
            )
            .assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("search_type_Workflows").assertIsSelected()
        compose.onNodeWithContentDescription("Purpose").assertTextContains("Updated purpose")

        compose.onNodeWithTag("search_type_Artifacts").performScrollTo().performClick()
        compose.onNodeWithText("Discard").performClick()
        compose.onNodeWithTag("search_type_Artifacts").assertIsSelected()
        compose.onNodeWithTag("artifact_catalog").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun discardingAnEditBeforeOpeningMessagesFocusesTheBlankQuery() {
        openWorkflowDetail()
        compose.onNodeWithText("Edit instructions").performClick()
        compose.onNodeWithContentDescription("Purpose").performTextReplacement("Updated purpose")
        val messages = compose.onNodeWithTag("search_type_Messages")
        messages.performScrollTo().performClick()
        compose.onNodeWithText("Discard").performClick()

        messages.assertIsSelected()
        compose.waitUntilExactlyOneExists(hasTestTag("chat_search_query") and isFocused(), 10_000)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideWorkflowSearchOpensADraftIndependentlyOfThePreviousWorkflow() {
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_use").performClick()
        waitForTag("message_input")
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()

        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("search_type_Workflows").performScrollTo().performClick()
        compose.onNodeWithTag("chat_search_query").performTextInput("launch")
        waitFor(app.fixture.releaseTitle)
        compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE").performClick()
        waitForTag("workflow_detail_title")
        compose.onNodeWithTag("workflow_use").performClick()

        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("chat_search").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
        compose
            .onNodeWithTag("message_input")
            .assertTextContains("/release-review Keep my existing draft")
    }

    @Test
    fun predictiveBackFromDirectConnectorRevealsHubWorkflowDetail() {
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        waitFor("View connections")
        compose.onNodeWithText("View connections").performClick()
        waitForTag("connector-detail")

        val connector = compose.onNodeWithTag("connector-detail")
        val back = PredictiveBackGesture(compose)
        back.assertSlides(connector)
        compose.onNodeWithTag("workflow_detail_title", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("chat_search", useUnmergedTree = true).assertDoesNotExist()

        back.commit()
        compose
            .onNodeWithTag("workflow_detail_title")
            .assertIsDisplayed()
            .assertTextContains(app.fixture.releaseTitle)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun widePredictiveBackFromDirectConnectorRevealsHubWorkflowDetail() {
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        waitFor("View connections")
        val workflowBounds =
            compose.onNodeWithTag("workflow_detail_title").getUnclippedBoundsInRoot()
        compose.onNodeWithText("View connections").performClick()
        waitForTag("connector-detail")

        val connector = compose.onNodeWithTag("connector-detail")
        val back = PredictiveBackGesture(compose)
        back.assertSlides(connector)
        val revealedTitle = compose.onNodeWithTag("workflow_detail_title", useUnmergedTree = true)
        val revealedBounds = revealedTitle.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected workflow underlay to parallax left of $workflowBounds, saw $revealedBounds",
            revealedBounds.left < workflowBounds.left,
        )
        assertEquals(workflowBounds.width.value, revealedBounds.width.value, 0.5f)
        assertEquals(workflowBounds.top, revealedBounds.top)
        assertEquals(workflowBounds.bottom, revealedBounds.bottom)

        back.commit()
        assertEquals(
            workflowBounds,
            compose.onNodeWithTag("workflow_detail_title").getUnclippedBoundsInRoot(),
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keywordEmptyStatesAlignAcrossWorkspaceSearchCategories() {
        ArtifactApiFixture(app.fixture.chats).apply { install() }
        app.gate.countDown()
        waitForTag("workspace_search_entry")
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("chat_search_query").performTextReplacement("unmatched-item")

        fun emptyArtBounds(tabTag: String, title: String) =
            compose
                .also {
                    it.onNodeWithTag(tabTag).performScrollTo().performClick()
                    waitFor(title)
                }
                .onNodeWithTag("content-empty-illustration")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()

        val chats = emptyArtBounds("search_type_Chats", "No matching chats")
        val messages = emptyArtBounds("search_type_Messages", "No matching messages")
        val artifacts = emptyArtBounds("search_type_Artifacts", "No matching artifacts")
        val workflows = emptyArtBounds("search_type_Workflows", "No matching workflows")
        compose.onNodeWithTag("workflow_create").assertDoesNotExist()
        val connectors = emptyArtBounds("search_type_Connectors", "No matching connectors")

        for (bounds in listOf(messages, artifacts, workflows, connectors)) {
            assertEquals(chats.top.value, bounds.top.value, 1f)
            assertEquals(chats.bottom.value, bounds.bottom.value, 1f)
            assertEquals(chats.left.value, bounds.left.value, 1f)
            assertEquals(chats.right.value, bounds.right.value, 1f)
        }

        // Clearing search into another headerless empty catalog keeps the illustration anchored.
        compose.onNodeWithTag("connector_filter").performClick()
        compose.onNode(hasText("Connected only") and hasAnyAncestor(isPopup())).performClick()
        compose.onNodeWithTag("connector_filter").performClick()
        compose.onNode(hasText("Email") and hasAnyAncestor(isPopup())).performClick()
        waitFor("No matching connectors")
        compose.onNodeWithText("Clear search").performClick()
        waitFor("No connectors in this category")
        val clearedConnectors =
            compose
                .onNodeWithTag("content-empty-illustration")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(connectors.top.value, clearedConnectors.top.value, 1f)
        assertEquals(connectors.bottom.value, clearedConnectors.bottom.value, 1f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keywordNoMatchHidesWorkflowCreateErrorUntilSearchIsCleared() {
        app.gate.countDown()
        app.fixture.disconnectDraftRead = true
        openWorkflowsHub()
        waitForTag("workflow_row_$WORKFLOW_RELEASE")

        val error = app.getString(R.string.workflow_draft_unavailable)
        compose.onNodeWithTag("workflow_create").performClick()
        compose.waitForRetryError(error)

        compose.onNodeWithTag("chat_search_query").performTextReplacement("unmatched-item")
        waitFor("No matching workflows")
        compose.onNodeWithTag("workflow_create").assertDoesNotExist()
        compose.onNodeWithText(error).assertDoesNotExist()
        val workflowArt =
            compose
                .onNodeWithTag("content-empty-illustration")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()

        compose.onNodeWithTag("search_type_Connectors").performScrollTo().performClick()
        waitFor("No matching connectors")
        val connectorArt =
            compose
                .onNodeWithTag("content-empty-illustration")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(connectorArt.top.value, workflowArt.top.value, 1f)
        assertEquals(connectorArt.bottom.value, workflowArt.bottom.value, 1f)

        compose.onNodeWithTag("search_type_Workflows").performScrollTo().performClick()
        waitFor("No matching workflows")
        compose.onNodeWithText("Clear search").performClick()
        waitForTag("workflow_row_$WORKFLOW_RELEASE")
        compose.onNodeWithTag("workflow_create").assertIsDisplayed()
        compose.onNodeWithText(error).assertIsDisplayed()
    }

    @Test
    fun returningFromWorkflowCreationToNoMatchesFallsBackWithoutStealingSearchFocus() =
        withHardwareKeyboard {
            openWorkflowsHub()
            app.gate.countDown()
            waitForTag("workflow_row_$WORKFLOW_RELEASE")

            val query = compose.onNodeWithTag("chat_search_query")
            query.performTextInput("checklist")
            compose.onNodeWithText(app.fixture.sharedTitle).assertDoesNotExist()
            compose.onNodeWithTag("workflow_create").pressEnter()
            waitForTag("message_input")

            app.fixture.releaseInCatalog = false
            val workflows = compose.runOnIdle {
                checkNotNull(
                    ViewModelProvider(compose.activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready
                        ?.workflows,
                )
            }
            compose.runOnIdle { workflows.searchVisibilityChanged(true) }
            compose.waitUntil(10_000) {
                compose.runOnIdle {
                    workflows.state.value.catalog?.none { it.id == WORKFLOW_RELEASE } == true
                }
            }
            compose.runOnIdle { workflows.searchVisibilityChanged(false) }

            back()
            waitFor("No matching workflows")
            compose.onNodeWithTag("workflow_create").assertDoesNotExist()
            compose.onNodeWithTag("search_type_Workflows").assertIsFocused()

            compose.onNodeWithText("Clear search").pressEnter()
            waitForTag("workflow_create")
            query.assertIsFocused()
            compose.onNodeWithTag("workflow_create").assertIsNotFocused()
        }
}

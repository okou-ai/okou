package ai.okou.android

import ai.okou.android.api.generated.CreateWorkflowAutomationRequest
import ai.okou.android.api.generated.UpdateWorkflowAutomationRequest
import ai.okou.android.api.generated.UpdateWorkflowRequest
import ai.okou.android.api.generated.WorkflowAutomation
import ai.okou.android.api.generated.WorkflowAutomationVariant3
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfig
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigEvent
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatch
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchSubject
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigProvider
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventType
import ai.okou.android.api.generated.WorkflowAutomationVariant3Kind
import ai.okou.android.api.generated.WorkflowDetail
import ai.okou.android.api.generated.WorkflowDetailVisibility
import ai.okou.android.api.generated.WorkflowSummary
import ai.okou.android.api.generated.WorkflowSummaryVisibility
import ai.okou.android.api.generated.Workflows
import ai.okou.android.api.generated.WorkspaceWorkflowAutomations
import ai.okou.android.api.generated.WorkspaceWorkflowAutomationsItem
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.TextDisposition
import ai.okou.android.connectors.ConnectorReadFailure
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.workflows.WorkflowService
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.BackEventCompat
import androidx.activity.ComponentDialog
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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
import org.robolectric.shadows.ShadowSystemClock

class ChatConnectorRootApplication : TestOkouApplication() {
    internal lateinit var connectors: ConnectorApiFixture
    internal lateinit var chats: ComposerApiFixture

    override fun onCreate() {
        connectors = ConnectorApiFixture()
        chats = ComposerApiFixture()
        connectorService = connectors.service
        chatService = chats.service
        composerService = chats.service
        workflows = EmptyWorkflowService
        journalStore =
            ComposerJournalStore(
                this,
                noBackupFilesDir.resolve("chat-options-${UUID.randomUUID()}"),
            )
        super.onCreate()
    }
}

private object EmptyWorkflowService : WorkflowService {
    private val summary =
        WorkflowSummary(
            id = "a1111111-1111-4111-8111-111111111111",
            name = "release-review",
            displayName = "Release review",
            description = null,
            visibility = WorkflowSummaryVisibility.PRIVATE,
            ownerUserId = "user-a",
            createdAt = CHAT_DATE,
            canManage = true,
            canPublish = true,
            official = null,
            importSource = null,
        )
    private val gmailRule =
        WorkflowAutomationVariant3(
            id = "rule-gmail",
            ownerUserId = "user-a",
            enabled = false,
            chatThreadId = null,
            nextRunAt = null,
            lastRunAt = null,
            official = null,
            kind = WorkflowAutomationVariant3Kind.EVENT,
            eventType = WorkflowAutomationVariant3EventType.GMAIL_NEW_MESSAGE,
            eventConfig =
                WorkflowAutomationVariant3EventConfig(
                    provider = WorkflowAutomationVariant3EventConfigProvider.GMAIL,
                    event = WorkflowAutomationVariant3EventConfigEvent.NEW_MESSAGE,
                    match =
                        WorkflowAutomationVariant3EventConfigMatch(
                            subject =
                                WorkflowAutomationVariant3EventConfigMatchSubject(
                                    contains = "Release",
                                ),
                        ),
                ),
            schedule = JsonNull,
            scheduleSummary = JsonNull,
        )
    private val detail =
        WorkflowDetail(
            id = summary.id,
            name = summary.name,
            displayName = summary.displayName,
            description = null,
            visibility = WorkflowDetailVisibility.PRIVATE,
            ownerUserId = summary.ownerUserId,
            createdAt = CHAT_DATE,
            canManage = true,
            canPublish = true,
            official = null,
            importSource = null,
            createdByUserId = summary.ownerUserId,
            updatedByUserId = summary.ownerUserId,
            updatedAt = CHAT_DATE,
            instruction = "Review release notes.",
            files = null,
            fileContents = null,
            automations = listOf(gmailRule),
        )

    override suspend fun workflows(): Workflows = listOf(summary)

    override suspend fun workflow(id: String): WorkflowDetail = detail

    override suspend fun workflowAutomations(): WorkspaceWorkflowAutomations =
        listOf(WorkspaceWorkflowAutomationsItem(workflow = summary, automation = gmailRule))

    override suspend fun workflowConnections() = emptySet<String>()

    override suspend fun updateWorkflow(
        id: String,
        request: UpdateWorkflowRequest,
    ): WorkflowDetail = error("unused")

    override suspend fun createAutomation(
        workflowId: String,
        request: CreateWorkflowAutomationRequest,
    ): WorkflowAutomation = error("unused")

    override suspend fun updateAutomation(
        id: String,
        request: UpdateWorkflowAutomationRequest,
    ): WorkflowAutomation = error("unused")

    override suspend fun setAutomationEnabled(id: String, enabled: Boolean): WorkflowAutomation =
        error("unused")
}

abstract class ChatConnectorOptionsTestFixture {
    @get:Rule
    val compose =
        createAndroidComposeRule<MainActivity>(ComposeUiTestConfig(inputMode = InputMode.Keyboard))
    protected val app
        get() = compose.activity.application as ChatConnectorRootApplication

    protected val primaryPolicy = policyRow("Allow always")
    protected val deniedPolicy = policyRow("Deny")
    protected val repairTag = "chat-connector-repair-$CONNECTOR_CALENDAR_SECONDARY"
    protected val calendarTag = "chat-connector-service-$CONNECTOR_CALENDAR"
    protected val slackTag = "chat-connector-service-slack"
    protected val manageTag = "chat-connector-manage"
    protected val overviewRead = "/api/connector-account-access" to null
    protected val policyError = "Couldn’t confirm the access policy change."
    protected val refreshError = "Couldn’t refresh. Showing the last loaded connectors."
    protected val calendarReads =
        listOf(
            overviewRead,
            "/api/connector-accounts/connections" to CONNECTOR_CALENDAR,
            "/api/connector-account-access/policies" to CONNECTOR_CALENDAR,
        )

    @After
    fun close() {
        val application = app
        application.connectors.overviewReplyGate?.countDown()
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
                            it.connectors?.viewModelScope?.coroutineContext?.get(Job),
                            it.workflows?.viewModelScope?.coroutineContext?.get(Job),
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
            application.connectors.use {
                application.chats.use {
                    runBlocking { checkNotNull(application.journalStore).close() }
                }
            }
        }
    }

    internal fun composer() =
        checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
            )
            .composer

    internal fun connectorOptions() =
        checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java]
                    .uiState
                    .value
                    .ready
                    ?.connectors,
            )
            .chatOptions

    protected fun openNewChat() {
        waitText("New chat")
        compose.onNodeWithText("New chat").performClick()
        waitForComposer()
    }

    protected fun openPersonalChat(waitComposer: Boolean = true) {
        waitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        if (waitComposer) waitForComposer()
    }

    protected fun openProjectDraftFromComposer() {
        clickBack()
        waitText("Research")
        compose.onNodeWithText("Research").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("New chat in this Project").performClick()
        waitForComposer()
    }

    protected fun waitForComposer() {
        waitTag("message_input")
        compose.waitUntil(10_000) { compose.runOnIdle { composer().uiState.value.journal != null } }
    }

    protected fun openPicker(expectedPolicy: SemanticsMatcher = primaryPolicy) {
        openOverview()
        compose.onNodeWithTag(calendarTag).performClick()
        waitPolicy(expectedPolicy)
    }

    protected fun openOverview(waitForRows: Boolean = true) {
        waitTag("chat-options-button")
        val options = compose.onNodeWithTag("chat-options-button")
        val bounds = options.getUnclippedBoundsInRoot()
        assertEquals(48.dp, bounds.bottom - bounds.top)
        options.performClick()
        waitTag("chat-options-connectors")
        compose
            .onNodeWithTag("chat-options-connectors")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        waitTag(if (waitForRows) calendarTag else manageTag)
    }

    protected fun openManageConnectors() {
        openOverview()
        compose.onNodeWithTag(manageTag).assertIsDisplayed().performClick()
        waitTag("connector_filter")
    }

    protected fun clickBack() {
        compose.onNodeWithContentDescription("Back").performClick()
    }

    protected fun clickSheetBack() {
        inSheet(hasContentDescription("Back")).performClick()
    }

    protected fun backToComposer() {
        clickSheetBack()
        waitPolicy(primaryPolicy)
        closeOptions()
    }

    protected fun closeOverview() {
        clickSheetBack()
        dismissParentOptions()
    }

    protected fun closeOptions() {
        clickSheetBack()
        waitTag(calendarTag)
        closeOverview()
    }

    protected fun dismissParentOptions() {
        waitTag("chat-options-connectors")
        compose.onNodeWithTag("chat-options-connectors").assertIsDisplayed()
        dismissSheet()
        waitTagGone("chat-options-connectors")
    }

    protected fun dismissConnectorSheet() {
        dismissSheet()
        waitTagGone("connector-sheet")
    }

    protected fun dismissSheet() {
        compose
            .onNode(
                SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                    !hasAnyAncestor(isPopup()),
            )
            .performSemanticsAction(SemanticsActions.Dismiss)
    }

    protected fun selectPolicy(choice: String, from: SemanticsMatcher = primaryPolicy) {
        compose.onNode(from).performClick()
        compose.onNodeWithText(choice).performClick()
    }

    protected fun <T> withGate(attach: (CountDownLatch) -> Unit, block: () -> T): T {
        val gate = CountDownLatch(1)
        attach(gate)
        return try {
            block()
        } finally {
            gate.countDown()
        }
    }

    protected fun withHeldDenySave(block: () -> Unit) =
        withGate({ app.connectors.policyWriteReplyGate = it }) {
            selectPolicy("Deny")
            compose.waitUntil(10_000) { app.connectors.policyWriteReplyStarted.count == 0L }
            block()
        }

    protected fun typeDraft(text: String, cursor: Int? = null) =
        compose.onNodeWithTag("message_input").apply {
            performClick().assertIsFocused()
            performTextReplacement(text)
            if (cursor != null) performTextInputSelection(TextRange(cursor))
        }

    protected fun assertDraftFocused(text: String, cursor: Int) {
        val input = compose.onNodeWithTag("message_input")
        input.assertTextContains(text).assertIsFocused()
        assertEquals(
            TextRange(cursor),
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
    }

    protected fun openSameDialog(toAccounts: Boolean = false): android.app.Dialog? {
        compose.onNodeWithTag("chat-options-button").performClick()
        waitTag("chat-options-connectors")
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        compose.onNodeWithTag("chat-options-connectors").performClick()
        waitTag(calendarTag)
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }
        if (toAccounts) {
            compose.onNodeWithTag(calendarTag).performClick()
            waitPolicy(primaryPolicy)
            compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }
        }
        return dialog
    }

    protected fun manualClock(block: () -> Unit) {
        compose.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    protected fun inSheet(matcher: SemanticsMatcher) =
        compose.onNode(matcher and hasAnyAncestor(hasTestTag("connector-sheet")))

    protected fun policyRow(summary: String, substring: Boolean = false) =
        hasText("工作日历") and hasText(summary, substring = substring)

    protected fun waitPolicy(policy: SemanticsMatcher) =
        compose.waitUntilAtLeastOneExists(policy, 10_000)

    protected fun waitTag(tag: String) =
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }

    protected fun waitTagGone(tag: String) =
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
        }

    protected fun waitText(label: String) =
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h892dp",
    application = ChatConnectorRootApplication::class,
)
class ChatConnectorOptionsTest : ChatConnectorOptionsTestFixture() {

    @Test
    fun coldConnectorReadsShowTheSharedFailureIllustrationOnBothLevels() {
        openNewChat()
        app.connectors.failChatOverview = true
        openOverview(waitForRows = false)
        waitText("Couldn’t load connectors")
        compose
            .onNodeWithTag("content-read-failure-illustration", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithTag(manageTag).assertIsDisplayed()
        assertEquals(3, app.connectors.chatConnectorReads.count { it == overviewRead })

        closeOverview()
        app.connectors.failChatOverview = false
        openOverview()
        app.connectors.failAccountReads = true
        app.connectors.accountRetryAfterSeconds = 0
        compose.onNodeWithTag(calendarTag).performClick()
        waitText("Couldn’t load")
        compose
            .onNodeWithTag("content-read-failure-illustration", useUnmergedTree = true)
            .assertIsDisplayed()
        clickSheetBack()
        compose.onNodeWithTag(calendarTag).assertIsDisplayed()
        assertEquals(4, app.connectors.chatConnectorReads.count { it == overviewRead })
    }

    @Test
    fun warmOverviewRefreshFailureKeepsRowsAndClearsItsSnackbarOnRecovery() {
        openNewChat()
        openOverview()
        val lastService = compose.onNodeWithTag(slackTag)
        val footer = compose.onNodeWithTag(manageTag)
        val serviceBounds = lastService.getUnclippedBoundsInRoot()
        val footerBounds = footer.getUnclippedBoundsInRoot()
        assertTrue(footerBounds.top - serviceBounds.bottom <= 16.dp)
        app.connectors.failChatOverview = true
        compose.runOnIdle { connectorOptions().invalidate("slack") }
        waitText(refreshError)
        val snackbar = compose.onNodeWithText(refreshError).assertIsDisplayed()
        compose.onNodeWithTag(calendarTag).assertIsDisplayed()
        lastService.assertIsDisplayed()
        footer.assertIsDisplayed()
        assertEquals(serviceBounds, lastService.getUnclippedBoundsInRoot())
        assertEquals(footerBounds, footer.getUnclippedBoundsInRoot())
        val messageNode = snackbar.fetchSemanticsNode()
        val serviceNode = lastService.fetchSemanticsNode()
        val footerTop = footer.fetchSemanticsNode().positionOnScreen.y
        assertTrue(
            messageNode.positionOnScreen.y <
                serviceNode.positionOnScreen.y + serviceNode.size.height,
        )
        assertTrue(messageNode.positionOnScreen.y + messageNode.size.height <= footerTop)
        assertEquals(4, app.connectors.chatConnectorReads.count { it == overviewRead })

        closeOverview()
        app.connectors.failChatOverview = false
        val recovered = app.connectors.chatConnectorReads.size + 1
        openOverview()
        compose.waitUntil(10_000) {
            app.connectors.chatConnectorReads.size == recovered &&
                compose.onAllNodesWithText(refreshError).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag(calendarTag).assertIsDisplayed()
        assertEquals(5, app.connectors.chatConnectorReads.count { it == overviewRead })
    }

    @Test
    @Config(qualifiers = "en-rUS-w240dp-h680dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun confirmedEmptyOverviewKeepsItsBoundsWhenRefreshFeedbackAppears() {
        val fontScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            openNewChat()
            app.connectors.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            app.connectors.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
            app.connectors.removeAccount(CONNECTOR_SLACK_ACCOUNT)
            openOverview(waitForRows = false)
            val empty = "No accounts connected yet"
            waitText(empty)
            compose
                .onNodeWithText(empty)
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            val footer = compose.onNodeWithTag(manageTag)
            val before = footer.getUnclippedBoundsInRoot()

            app.connectors.failChatOverview = true
            compose.runOnIdle { connectorOptions().invalidate("slack") }
            waitText(refreshError)
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(refreshError).assertIsDisplayed().performSemanticsAction(
                SemanticsActions.GetTextLayoutResult,
            ) {
                assertTrue(it(layouts))
            }
            val layout = layouts.single()
            assertTrue(layout.lineCount > 2)
            assertTrue(!layout.hasVisualOverflow)
            compose.onNodeWithText(empty).assertIsDisplayed()
            assertEquals(before, footer.getUnclippedBoundsInRoot())
        } finally {
            RuntimeEnvironment.setFontScale(fontScale)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h160dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortOverviewKeepsBackVisibleWhenReachingTheLastServiceAndManage() {
        openNewChat()
        openOverview()
        val back = inSheet(hasContentDescription("Back")).assertIsDisplayed()
        val before = back.getUnclippedBoundsInRoot()
        compose.onNodeWithTag("connector-sheet").performTouchInput {
            swipeUp(startY = height * 0.8f, endY = height * 0.2f)
        }
        compose.onNodeWithTag(slackTag).assertIsDisplayed()
        compose.onNodeWithTag(manageTag).assertIsDisplayed()
        assertEquals(before, back.assertIsDisplayed().getUnclippedBoundsInRoot())
        back.performClick()
        waitTag("chat-options-connectors")
    }

    @Test
    fun switchingChatsSharesPendingReadsAndReusesFreshServiceData() {
        openNewChat()
        withGate({ app.connectors.overviewReplyGate = it }) {
            openOverview(waitForRows = false)
            compose.waitUntil(10_000) { app.connectors.chatConnectorReads.contains(overviewRead) }
            closeOverview()
            clickBack()
            openPersonalChat()
            openOverview(waitForRows = false)
            assertEquals(listOf(overviewRead), app.connectors.chatConnectorReads.toList())
        }
        waitTag(calendarTag)
        assertEquals(listOf(overviewRead), app.connectors.chatConnectorReads.toList())
        compose.onNodeWithTag(slackTag).assertExists()
        val row = compose.onNodeWithTag(calendarTag).getUnclippedBoundsInRoot()
        assertTrue(row.bottom - row.top >= 72.dp)
        compose.onNodeWithText("1 saved account").assertIsDisplayed()
        compose.onNodeWithText("2 saved accounts").assertIsDisplayed()
        val title = compose.onNodeWithText("Google Calendar", useUnmergedTree = true)
        val count = compose.onNodeWithText("2 saved accounts", useUnmergedTree = true)
        assertTrue(title.getUnclippedBoundsInRoot().bottom <= count.getUnclippedBoundsInRoot().top)
        closeOverview()
        openOverview()
        compose.onNodeWithTag(slackTag).assertIsDisplayed()
        val accounts = "/api/connector-accounts/connections" to CONNECTOR_CALENDAR
        withGate({ app.connectors.accountsReplyGate = it }) {
            compose.onNodeWithTag(calendarTag).performClick()
            compose.waitUntil(10_000) { accounts in app.connectors.chatConnectorReads }
            closeOptions()
            clickBack()
            openNewChat()
            openOverview()
            compose.onNodeWithTag(calendarTag).performClick()
        }
        waitPolicy(primaryPolicy)
        assertEquals(calendarReads, app.connectors.chatConnectorReads.toList())
        clickSheetBack()
        waitTag(calendarTag)
        waitText("1 account available · Accounts need attention")
        compose.onNodeWithTag(calendarTag).assertIsFocused().performClick()
        waitPolicy(primaryPolicy)
        assertEquals(calendarReads, app.connectors.chatConnectorReads.toList())

        compose.runOnIdle { ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(10)) }
        compose.onNode(primaryPolicy).assertIsDisplayed()
        clickSheetBack()
        waitTag(calendarTag)
        compose.onNodeWithTag(calendarTag).performClick()
        compose.waitUntil(10_000) {
            app.connectors.chatConnectorReads.count { it == accounts } == 2
        }
        waitPolicy(primaryPolicy)
    }

    @Test
    fun aPolicyReadFailureLeavesTheSelectedServiceAndRepairVisible() {
        app.connectors.denyPolicyReads = true
        openNewChat()
        openOverview()
        assertEquals(listOf(overviewRead), app.connectors.chatConnectorReads.toList())
        withGate({ app.connectors.policyReadReplyGate = it }) {
            compose.onNodeWithTag(calendarTag).performClick()
            compose.waitUntil(10_000) { app.connectors.policyReadReplyStarted.count == 0L }
            waitTag(repairTag)
            compose.waitForIdle()
        }
        waitText("Couldn’t load access policies.")
        compose.onNodeWithText("calendar@example.com").assertIsDisplayed()
        compose.onNodeWithTag(repairTag).assertIsDisplayed()
        assertEquals(
            listOf("/api/connector-account-access/policies" to CONNECTOR_CALENDAR),
            app.connectors.chatConnectorReads.filter { it.first.endsWith("/policies") },
        )
    }

    @Test
    fun switchingWorkspaceStartsWithItsOwnOverviewAccountsAndPolicies() {
        openNewChat()
        openPicker()
        closeOptions()
        clickBack()
        compose.onNodeWithContentDescription("Switch workspace", substring = true).performClick()
        compose.onNodeWithText("Workspace B").performClick()
        compose.waitUntilAtLeastOneExists(
            hasContentDescription("Switch workspace, Workspace B"),
            10_000,
        )

        app.connectors.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
        withGate({ app.connectors.overviewReplyGate = it }) {
            openNewChat()
            openOverview(waitForRows = false)
            compose.onNodeWithTag(calendarTag).assertDoesNotExist()
        }
        waitTag(calendarTag)
        compose.onNodeWithTag(calendarTag).performClick()
        waitTag(repairTag)
        compose.onNode(primaryPolicy).assertDoesNotExist()
        compose.waitUntil(10_000) {
            app.connectors.chatConnectorReads.size >= 2 * calendarReads.size
        }
        assertEquals(calendarReads + calendarReads, app.connectors.chatConnectorReads.toList())
    }

    @Test
    fun unhealthyRowOpensTheExactAccountAndRetainsTheDraftAndCursor() {
        openNewChat()
        typeDraft("Review the release calendar", cursor = 11)
        openPicker()
        compose.onNodeWithTag(repairTag).performClick()
        waitText("Update permissions")
        inSheet(hasText("team@example.com")).assertExists()

        backToComposer()
        assertDraftFocused("Review the release calendar", cursor = 11)
        assertTrue(app.chats.inputs.isEmpty())
    }

    @Test
    fun aPolicyFailureRollsBackWithAPanelSnackbarAndDoesNotLeakToAnotherComposer() {
        openNewChat()
        openPicker()
        val repairBefore = compose.onNodeWithTag(repairTag).getUnclippedBoundsInRoot()
        val policyBefore = compose.onNode(primaryPolicy).getUnclippedBoundsInRoot()
        app.connectors.rejectPolicyWrite = 503
        withHeldDenySave {
            // Optimistic update shows Deny immediately with no layout shift or sibling locking.
            compose.onNode(deniedPolicy).assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag(repairTag).assertIsEnabled()
            assertEquals(repairBefore, compose.onNodeWithTag(repairTag).getUnclippedBoundsInRoot())
            assertEquals(policyBefore, compose.onNode(deniedPolicy).getUnclippedBoundsInRoot())

            closeOptions()
            openProjectDraftFromComposer()
            openPicker(deniedPolicy)
        }
        // Failure in the originating draft rolls back the shared state without leaking a Snackbar
        // into the unrelated Project draft.
        compose.waitUntilAtLeastOneExists(primaryPolicy and isEnabled(), 10_000)
        compose.onNodeWithText(policyError).assertDoesNotExist()

        // The phone sheet has room for feedback above it, leaving the restored row visible.
        val repairInProject = compose.onNodeWithTag(repairTag).getUnclippedBoundsInRoot()
        selectPolicy("Deny")
        val feedback = isPopup() and hasAnyDescendant(hasText(policyError))
        compose.waitUntilAtLeastOneExists(feedback, 10_000)
        compose.waitUntilAtLeastOneExists(primaryPolicy and isEnabled(), 10_000)
        val snackbar = compose.onNode(feedback).fetchSemanticsNode()
        val restoredRow =
            compose.onNode(primaryPolicy).assertIsDisplayed().assertIsEnabled().fetchSemanticsNode()
        assertTrue(
            "Save feedback must stay above the restored policy row",
            snackbar.positionOnScreen.y + snackbar.size.height <= restoredRow.positionOnScreen.y,
        )
        assertEquals(repairInProject, compose.onNodeWithTag(repairTag).getUnclippedBoundsInRoot())
        closeOptions()
        compose.onNodeWithText(policyError).assertDoesNotExist()
        openPicker()
        compose.onNodeWithText(policyError).assertDoesNotExist()
    }

    @Test
    fun missingAccountDuringOpenPickerSaveKeepsPopupSnackbarAndReturnsToOverview() {
        app.connectors.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
        openNewChat()
        openPicker()
        app.connectors.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
        selectPolicy("Deny")

        val popupError = hasText(policyError) and hasAnyAncestor(isPopup())
        compose.waitUntilAtLeastOneExists(popupError, 10_000)
        waitTag(slackTag)
        compose.onNodeWithTag(calendarTag).assertDoesNotExist()
        compose.onNode(popupError).assertIsDisplayed()
        closeOverview()
        compose.onNodeWithText(policyError).assertDoesNotExist()
    }

    @Test
    fun aPolicyFailureAfterClosingThePickerShowsASnackbarOnTheOriginatingDraft() {
        openNewChat()
        openPicker()
        app.connectors.rejectPolicyWrite = 400
        withHeldDenySave {
            compose.onNode(deniedPolicy).assertIsDisplayed()
            closeOptions()
            compose.onNodeWithText(policyError).assertDoesNotExist()
        }
        compose.waitUntilAtLeastOneExists(
            hasText(policyError) and hasAnyAncestor(hasTestTag("conversation_feedback")),
            10_000,
        )
        openPicker(primaryPolicy)
        compose.onNodeWithText(policyError).assertDoesNotExist()
    }

    @Test
    fun aPolicyFailureAfterClosingThePickerShowsASnackbarOnTheOriginatingChat() {
        openPersonalChat()
        openPicker()
        app.connectors.losePolicyReply = true
        withHeldDenySave {
            compose.onNode(deniedPolicy).assertIsDisplayed()
            closeOptions()
        }
        waitText(policyError)
        compose.onNodeWithText(policyError).assertIsDisplayed()
    }

    @Test
    fun consecutivePickerSelectionsCoalesceToTheLatestPolicy() {
        openNewChat()
        openPicker()
        val application = app
        val firstGate = CountDownLatch(1)
        val firstStarted = CountDownLatch(1)
        application.connectors.onPolicyWriteReply = {
            firstStarted.countDown()
            firstGate.await()
        }
        try {
            selectPolicy("Deny")
            compose.waitUntil(10_000) { firstStarted.count == 0L }
            compose.onNode(deniedPolicy).assertIsDisplayed()
            selectPolicy("Allow for 1h", from = deniedPolicy)
            compose.onNode(policyRow("Allowed ·", substring = true)).assertIsDisplayed()
            selectPolicy("Allow for 24h", from = policyRow("Allowed ·", substring = true))
            application.connectors.onPolicyWriteReply = null
        } finally {
            firstGate.countDown()
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                connectorOptions().state.value.pendingPolicies.isEmpty() &&
                    application.connectors.policyWriteChoices.size == 2
            }
        }
        assertEquals(
            listOf(
                CONNECTOR_CALENDAR_PRIMARY to "deny",
                CONNECTOR_CALENDAR_PRIMARY to "allow-24h",
            ),
            application.connectors.policyWriteChoices.toList(),
        )
    }

    @Test
    fun projectSendProceedsDuringAPolicySaveAndRecoversTheOriginalInput() {
        openNewChat()
        val message = "Summarize the Project calendar"
        val field = compose.onNodeWithTag("message_input")
        field.performTextReplacement(message)
        openPicker()
        val application = app
        withHeldDenySave {
            compose.onNode(deniedPolicy).assertIsDisplayed()
            clickSheetBack()
            waitTag(calendarTag)
            compose.onNodeWithTag(manageTag).assertIsEnabled()
            closeOverview()
            openProjectDraftFromComposer()
            field.assertTextContains(message)
            openPicker(deniedPolicy)
            closeOptions()

            application.chats.disconnectSend = true
            application.chats.inputDisposition = "queued"
            compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
            compose.waitUntil(10_000) {
                compose.runOnIdle { application.chats.inputs.size == 1 }
            }
        }
        val chat = app.chats.created.single()
        assertEquals(CHAT_PROJECT, chat.getValue("projectId").jsonPrimitive.content)
        val thread = chat.getValue("clientThreadId").jsonPrimitive.content
        val event = application.chats.inputs.keys.single()
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                val receipt =
                    composer().uiState.value.entry(ComposerTarget(threadId = thread)).receipt
                receipt?.eventId == event && receipt.disposition == TextDisposition.Queued
            }
        }
        assertEquals(
            1,
            application.chats.requests.count {
                it.method == "POST" && it.requestUrl?.encodedPath == "/api/chat/events"
            },
        )
        waitText("New conversation")
        openPicker(deniedPolicy)
        assertEquals(calendarReads, application.connectors.chatConnectorReads.toList())
    }

    @Test
    fun dismissingConnectorsOrServiceAccountClosesDirectlyAndRestoresComposer() {
        openNewChat()
        val input = typeDraft("Review the release calendar", cursor = 11)
        openSameDialog()

        // Dismiss directly from Connectors overview without reopening Chat options.
        dismissConnectorSheet()
        compose.onNodeWithTag("chat-options-connectors").assertDoesNotExist()
        assertDraftFocused("Review the release calendar", cursor = 11)

        // Dismissing when the editor was unfocused restores focus to the + trigger button.
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            val add = compose.onNodeWithTag("chat-options-button")
            add.performSemanticsAction(SemanticsActions.RequestFocus)
            add.assertIsFocused().performClick()
            waitTag("chat-options-connectors")
            compose.onNodeWithTag("chat-options-connectors").performClick()
            waitTag(calendarTag)
            dismissConnectorSheet()
            add.assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }

        // Dismiss directly from a single service during a pending save, then send immediately.
        input.performClick().assertIsFocused()
        input.performTextInputSelection(TextRange(11))
        openSameDialog(toAccounts = true)

        withHeldDenySave {
            compose.onNode(deniedPolicy).assertIsDisplayed()
            dismissConnectorSheet()
            compose.onNodeWithTag(calendarTag).assertDoesNotExist()
            compose.onNodeWithTag("chat-options-connectors").assertDoesNotExist()
            assertDraftFocused("Review the release calendar", cursor = 11)
            compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
            compose.waitUntil(10_000) { compose.runOnIdle { app.chats.inputs.size == 1 } }
        }
        waitText("New conversation")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCenteredConnectorDialogSeparatesOutsideDismissFromStepwiseBackInSameWindow() {
        waitForComposer()
        typeDraft("Wide draft", cursor = 4)
        val dialog = openSameDialog(toAccounts = true)

        val back = (dialog as ComponentDialog).onBackPressedDispatcher
        val headerBack =
            checkNotNull(
                inSheet(hasContentDescription("Back"))
                    .fetchSemanticsNode()
                    .config[SemanticsActions.OnClick]
                    .action,
            )
        // Return before Compose has rebound the dispatcher to the new page.
        compose.runOnIdle {
            back.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT))
            back.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.7f, BackEventCompat.EDGE_LEFT))
            assertTrue(headerBack())
            back.onBackPressed()
        }
        compose.onNodeWithTag(calendarTag).assertIsDisplayed()
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }

        // A fresh system Back returns from Connectors to Chat Options in the same window.
        compose.runOnIdle { back.onBackPressed() }
        waitTag("chat-options-connectors")
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }

        // Clicking outside the centered Dialog closes directly from ConnectorAccounts to composer.
        compose.onNodeWithTag("chat-options-connectors").performClick()
        waitTag(calendarTag)
        compose.onNodeWithTag(calendarTag).performClick()
        waitPolicy(primaryPolicy)
        compose.runOnIdle {
            val decor = checkNotNull(dialog.window).decorView
            val downTime = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(downTime, downTime, action, 1f, decor.height / 2f, 0)
                try {
                    decor.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
        }
        waitTagGone("connector-sheet")
        compose.onNodeWithTag(calendarTag).assertDoesNotExist()
        compose.onNodeWithTag("chat-options-connectors").assertDoesNotExist()
        assertDraftFocused("Wide draft", cursor = 4)
    }

    @Test
    fun chatOptionsHeadingsRowsAndAccountRowsAlignAtSixteenDpInset() {
        openNewChat()
        waitTag("chat-options-button")
        compose.onNodeWithTag("chat-options-button").performClick()
        waitTag("chat-options-connectors")

        val settingsHeading = compose.activity.getString(R.string.chat_options_settings)
        val heading =
            compose.onNodeWithText(settingsHeading).assertIsDisplayed().getUnclippedBoundsInRoot()
        val connectorsRow =
            compose
                .onNodeWithTag("chat-options-connectors")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val connectorsLabel =
            compose.onNodeWithText("Connectors", useUnmergedTree = true).getUnclippedBoundsInRoot()
        // ChatOptionsHeading has 16dp start inset, matching ConnectorOptionRow's 16dp start padding
        // before its 24dp leading icon + 12dp gap (= 52dp text start).
        assertEquals(16.dp, heading.left - connectorsRow.left)
        assertEquals(52.dp, connectorsLabel.left - connectorsRow.left)
        assertTrue((connectorsRow.bottom - connectorsRow.top) >= 56.dp)

        compose.onNodeWithTag("chat-options-connectors").performClick()
        waitTag(calendarTag)
        val accountHeading = compose.onNodeWithText("工作日历", useUnmergedTree = true)
        val repairRow = compose.onNodeWithTag(repairTag)
        val repairOffset =
            withGate({ app.connectors.policyReadReplyGate = it }) {
                compose.onNodeWithTag(calendarTag).performClick()
                compose.waitUntil(10_000) { app.connectors.policyReadReplyStarted.count == 0L }
                waitTag(repairTag)
                repairRow.getUnclippedBoundsInRoot().top -
                    accountHeading.getUnclippedBoundsInRoot().top
            }
        waitPolicy(primaryPolicy)

        val accountRowHeading = accountHeading.getUnclippedBoundsInRoot()
        val scopeNote = compose.activity.getString(ConnectorsR.string.connector_access_scope)
        val scopeFeedback =
            compose.onNodeWithText(scopeNote, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(scopeFeedback.left, accountRowHeading.left)
        assertEquals(repairOffset, repairRow.getUnclippedBoundsInRoot().top - accountRowHeading.top)
    }

    @Test
    fun accountUsernameFindsAConnectedServiceInAllAndConnectorsWhenEmailIsPresent() {
        waitText("Personal chat")
        compose.onNodeWithContentDescription("Search workspace").performClick()
        compose.onNodeWithTag("chat_search_query").performTextInput("SCHEDULE-OWNER")
        waitText("Google Calendar")
        compose.onNodeWithText("Google Calendar").assertIsDisplayed()
        compose.onNodeWithTag("search_type_Connectors").performScrollTo().performClick()
        waitTag("connector-$CONNECTOR_CALENDAR")
        compose.onNodeWithTag("connector-$CONNECTOR_CALENDAR").assertIsDisplayed()
        compose.onNodeWithText("Connected").assertIsDisplayed()
    }

    @Test
    fun manageConnectorsOpensHubConnectorsUnfocusedAndReturnsToChatOptions() {
        openNewChat()
        openManageConnectors()
        compose.onNodeWithTag("search_type_Connectors").assertIsSelected()
        compose.onNodeWithTag("chat_search_query").assertIsNotFocused()
        waitText("Google Calendar")

        // Detouring through a workflow's View connections must preserve the Manage connectors
        // origin when returning.
        compose.onNodeWithTag("search_type_Workflows").performScrollTo().performClick()
        waitText("Release review")
        compose.onNodeWithText("Release review").performClick()
        waitTag("workflow_tab_automations")
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        waitText("View connections")
        compose.onNodeWithText("View connections").performScrollTo().performClick()
        waitTag("connector-detail")
        clickBack()
        waitText("View connections")
        clickBack()
        waitText("Release review")

        clickBack()
        waitTag(calendarTag)
        compose.onNodeWithTag(manageTag).assertIsDisplayed()
    }

    @Test
    fun manageConnectorsExitsCleanlyIntoSearchedChatAndWorkflowCreationDraft() {
        // Navigating from New chat -> Manage connectors into a different searched chat must
        // dismiss New chat's Chat Options when returning, while preserving the searched tab/query.
        waitText("Personal chat")
        openNewChat()
        openManageConnectors()

        compose.onNodeWithTag("search_type_Chats").performClick()
        compose.onNodeWithTag("chat_search_query").performClick().performTextInput("Personal")
        waitText("Personal chat")
        compose.onNodeWithText("Personal chat").assertIsDisplayed().performClick()
        waitForComposer()
        compose.onNodeWithTag("connector-sheet").assertDoesNotExist()
        clickBack()
        waitTag("chat_search_query")
        compose.onNodeWithTag("search_type_Chats").assertIsSelected()
        compose.onNodeWithTag("chat_search_query").assertTextContains("Personal")
        clickBack()
        openNewChat()
        compose.onNodeWithTag("connector-sheet").assertDoesNotExist()
        clickBack()

        // Starting a workflow creation draft from an existing chat -> Manage connectors ->
        // Workflows must dismiss that originating chat's Chat Options when returning via Back.
        openPersonalChat()
        openManageConnectors()
        compose.onNodeWithTag("search_type_Workflows").performScrollTo().performClick()
        waitTag("workflow_create")
        compose.onNodeWithTag("workflow_create").assertIsEnabled().performClick()
        waitForComposer()
        compose.onNodeWithTag("connector-sheet").assertDoesNotExist()
        compose
            .onNodeWithTag("message_input")
            .assertTextContains(
                "${compose.activity.getString(R.string.workflow_creation_prompt)}\n\n",
            )
        clickBack()
        waitTag("workflow_create")
        compose.onNodeWithTag("search_type_Workflows").assertIsSelected()
        clickBack()
        waitForComposer()
        compose.onNodeWithText("Personal chat").assertIsDisplayed()
        compose.onNodeWithTag("connector-sheet").assertDoesNotExist()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h892dp",
    application = ChatConnectorRootApplication::class,
)
class DirectConnectorMotionTest : ChatConnectorOptionsTestFixture() {
    @Test
    fun contextualHubPredictiveBackRestoresTheNewChatDraftAndOptions() {
        openNewChat()
        val draft = compose.onNodeWithTag("message_input")
        draft.performTextInput("Keep this draft")
        openManageConnectors()
        val search = compose.onNodeWithTag("chat_search_query")
        val bounds = search.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(search)
        compose.onNodeWithTag("connector-sheet").assertDoesNotExist()
        back.cancel()
        assertEquals(bounds, search.getUnclippedBoundsInRoot())
        back.assertSlides(search)
        back.commit()
        waitTag("connector-sheet")
        compose.onNodeWithTag(manageTag).assertIsDisplayed()
        dismissSheet()
        draft.assertTextContains("Keep this draft")
    }

    @Test
    fun connectorDetailAndContextualHubBackRetainTheDirectoryAndReturnToTheChat() {
        openPersonalChat(waitComposer = false)
        openManageConnectors()
        val query = compose.onNodeWithTag("chat_search_query")
        val filter = compose.onNodeWithTag("connector_filter")
        val calendar = compose.onNodeWithTag("connector-$CONNECTOR_CALENDAR")
        filter.performClick()
        waitText("Meetings and scheduling")
        compose.onNodeWithText("Meetings and scheduling").performClick()
        filter.performClick()
        compose.onNodeWithText("Connected only").performClick()
        query.performTextReplacement("Calendar")
        waitTag("connector-$CONNECTOR_CALENDAR")
        val rowBounds = calendar.getUnclippedBoundsInRoot()
        val selectedFilters =
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                "Connected only · Meetings and scheduling",
            )

        calendar.performClick()
        waitTag("connector-detail")
        val back = PredictiveBackGesture(compose)
        back.assertSlides(compose.onNodeWithTag("connector-detail"))
        compose.onNodeWithTag("connector-directory", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("connector-directory").assertDoesNotExist()
        back.commit()
        query.assertTextContains("Calendar")
        filter.assert(selectedFilters)
        assertEquals(rowBounds, calendar.getUnclippedBoundsInRoot())

        back.assertSlides(compose.onNodeWithTag("chat_search"))
        back.cancel()
        query.assertTextContains("Calendar")
        filter.assert(selectedFilters)
        assertEquals(rowBounds, calendar.getUnclippedBoundsInRoot())
        back.assertSlides(compose.onNodeWithTag("chat_search"))
        back.commit()
        waitTag(calendarTag)
        compose.onNodeWithTag(manageTag).assertIsDisplayed()
        dismissSheet()
        compose.onNodeWithText("Personal chat").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideContextualDirectoryKeepsTheTwoPanesStationaryDuringBack() {
        openPersonalChat(waitComposer = false)
        openManageConnectors()
        val detailPrompt = "Select a connector to see details"
        waitText(detailPrompt)
        val searchPane = compose.onNodeWithTag("chat_search")
        val detail = compose.onNodeWithText(detailPrompt)
        val searchBounds = searchPane.getUnclippedBoundsInRoot()
        val detailBounds = detail.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(searchBounds, searchPane.getUnclippedBoundsInRoot())
        assertEquals(detailBounds, detail.getUnclippedBoundsInRoot())
        back.commit()
        waitTag(calendarTag)
        compose.onNodeWithTag(manageTag).assertIsDisplayed()
    }

    @Test
    fun closingDirectConnectorAccountDismissesAccountSheetDuringExit() {
        openNewChat()
        openPicker()
        compose.onNodeWithTag(repairTag).performClick()
        waitText("Update permissions")
        inSheet(hasText("team@example.com")).assertExists()

        manualClock {
            clickSheetBack()
            compose.mainClock.advanceTimeBy(48)
            compose.onNodeWithText("Update permissions").assertDoesNotExist()
            compose.onNodeWithTag(repairTag).assertExists()
            compose.mainClock.advanceTimeBy(250)
        }
        compose.onNodeWithTag("connector-detail").assertDoesNotExist()
        waitTag(repairTag)
    }

    @Test
    fun phoneHubConnectorKeepsDetailVisibleWhileExiting() {
        openPersonalChat(waitComposer = false)
        openManageConnectors()
        val calendar = compose.onNodeWithTag("connector-$CONNECTOR_CALENDAR")
        waitTag("connector-$CONNECTOR_CALENDAR")
        calendar.performClick()
        waitTag("connector-detail")
        waitText("team@example.com")

        manualClock {
            clickBack()
            compose.mainClock.advanceTimeBy(80)
            compose.onNodeWithTag("connector-detail", useUnmergedTree = true).assertExists()
            compose.onNodeWithText("team@example.com", useUnmergedTree = true).assertExists()
            compose.mainClock.advanceTimeBy(250)
        }
        compose.onNodeWithTag("connector-detail").assertDoesNotExist()
        waitTag("connector-$CONNECTOR_CALENDAR")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h892dp",
    application = ChatConnectorRootApplication::class,
)
class ChatConnectorPolicyDenialTest : ChatConnectorOptionsTestFixture() {
    @Test
    fun aPolicyDenialSettlingBeforeAccountEffectMakesOneRequestAndRecoversOnRevisit() {
        app.connectors.denyPolicyReads = true
        openNewChat()
        openOverview()
        assertEquals(listOf(overviewRead), app.connectors.chatConnectorReads.toList())
        val options = compose.runOnIdle { connectorOptions() }
        val policyRead = "/api/connector-account-access/policies" to CONNECTOR_CALENDAR

        manualClock {
            compose.onNodeWithTag(calendarTag).performClick()
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                val policies = options.state.value.details[CONNECTOR_CALENDAR]?.policies
                policies?.failure == ConnectorReadFailure.Unavailable && policies.startedAt == null
            }
            compose.onNodeWithTag(repairTag).assertDoesNotExist()
        }

        waitTag(repairTag)
        waitText("Couldn’t load access policies.")
        compose.onNodeWithText("calendar@example.com").assertIsDisplayed()
        compose.onNodeWithTag(repairTag).assertIsDisplayed()
        compose.waitForIdle()
        assertEquals(
            listOf(policyRead),
            app.connectors.chatConnectorReads.filter { it.first.endsWith("/policies") },
        )

        clickSheetBack()
        waitTag(calendarTag)
        app.connectors.denyPolicyReads = false
        compose.onNodeWithTag(calendarTag).performClick()
        waitPolicy(primaryPolicy)
        assertEquals(
            listOf(policyRead, policyRead),
            app.connectors.chatConnectorReads.filter { it.first.endsWith("/policies") },
        )
    }
}

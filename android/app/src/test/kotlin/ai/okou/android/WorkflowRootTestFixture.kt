package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.OkouLineHeightRatio
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.*
import org.junit.*
import org.robolectric.annotation.*

open class WorkflowRootApplication : TestOkouApplication() {
    internal lateinit var fixture: WorkflowApiFixture
    internal lateinit var connectorFixture: ConnectorApiFixture
    val gate = CountDownLatch(1)

    override fun onCreate() {
        fixture = WorkflowApiFixture(chats = ComposerApiFixture(simulateHistory = false).chats)
        fixture.beforeCatalog = { gate.await() }
        chatService = fixture.service
        composerService = fixture.service.composer
        searchService = fixture.service
        workflows = fixture.service.workflowService
        connectorFixture = ConnectorApiFixture()
        connectorService = connectorFixture.service
        journalStore =
            ComposerJournalStore(this, noBackupFilesDir.resolve("workflow-${UUID.randomUUID()}"))
        super.onCreate()
    }
}

internal const val WorkflowTriggerId = "a2251dc3-8888-4888-8888-888888888888"
internal const val WorkflowTriggerTag = "trigger_source_$WorkflowTriggerId"

class WorkflowTriggerRootApplication : WorkflowRootApplication() {
    override fun onCreate() {
        super.onCreate()
        // Seed before MainActivity can warm Personal chat past the trigger's sequence.
        val payload =
            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowName":"Release checklist","workflowId":"$WORKFLOW_RELEASE"},{"type":"text","text":"This workflow started on schedule."}]}}"""
        fixture.chats.setChatHistory(
            historyEventWire(WorkflowTriggerId, 1, type = "input.automation", payload = payload),
        )
    }
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h840dp",
    application = WorkflowRootApplication::class,
)
internal abstract class WorkflowRootTestFixture : MainActivityFixture() {
    internal val app
        get() = compose.activity.application as WorkflowRootApplication

    @After
    fun tearDown() {
        val application = app
        application.gate.countDown()
        application.fixture.use {
            try {
                closeAndDrainReadyJobs()
            } finally {
                application.connectorFixture.use {
                    runBlocking { checkNotNull(application.journalStore).close() }
                }
            }
        }
    }

    protected inline fun withGate(
        install: (() -> Unit) -> Unit,
        block: (CountDownLatch) -> Unit,
    ): Unit = withGateResult(install, block)

    protected inline fun <T> withGateResult(
        install: (() -> Unit) -> Unit,
        block: (CountDownLatch) -> T,
    ): T {
        val requestGate = LatchGate()
        install { requestGate.hold() }
        return releaseLatchesResult(requestGate.release) { block(requestGate.started) }
    }

    protected fun openWorkflowsHub() {
        tag("workspace_search_entry").performClick()
        selectTab("Workflows")
    }

    protected fun openWorkflowDetail(id: String = WORKFLOW_RELEASE) {
        openHubWithCatalog(waitRowId = id)
        tag("workflow_row_$id").clickAndExpect { waitAny(hasTestTag("workflow_detail_title")) }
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

    protected fun refreshCommand(id: String, name: String, title: String) {
        val repository = checkNotNull(readySession().workflows).repository
        app.fixture.chats.interceptCommandPath("/api/workflows/recent") {
            """{"workflowIds":[]}""".toJsonResponse()
        }
        app.fixture.chats.interceptCommandPath("/api/workflows/for-composer") {
            val body = """[{"id":"$id","name":"$name","displayName":"$title","description":null}]"""
            body.toJsonResponse()
        }
        compose.runOnIdle { repository.refresh() }
    }

    protected fun fillerGithubRules(count: Int): List<String> =
        List(count) { index ->
            """{"id":"filler-$index","ownerUserId":"user-a","enabled":false,"chatThreadId":"$CHAT_PERSONAL","nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"github-pull-request","eventConfig":{"provider":"github","event":"pull_request","repository":"example/repo-$index","action":"opened","filters":{}},"schedule":null,"scheduleSummary":null}"""
        }

    protected fun scrollToRule(id: String) {
        node(hasScrollToIndexAction() and inTag("workflow_detail")).performScrollToKey(id)
    }

    protected fun SemanticsNodeInteraction.pressEnter() = focus().assertIsFocused().press(Key.Enter)

    protected fun selectScope(label: String) {
        tag("workflow_scope_filter").performClick()
        node(hasText(label) and hasAnyAncestor(isPopup())).performClick()
    }

    protected fun assertScopeState(label: String) {
        tag("workflow_scope_filter").assert(stateDesc(label))
    }

    protected fun selectGmailTrigger() =
        clickThrough("Event", "Google Calendar · Event created", "Gmail · Message received")

    protected fun waitFor(label: String) = waitAny(hasText(label))

    protected fun waitForTag(tag: String) = waitAny(hasTestTag(tag))

    protected fun waitForWorkflowTrigger(clickable: Boolean = false): SemanticsNodeInteraction {
        val tag = hasTestTag(WorkflowTriggerTag)
        val source = if (clickable) tag and hasClickAction() else tag
        try {
            waitExists(source)
        } catch (error: ComposeTimeoutException) {
            val history = compose.runOnUiThread { currentReadySession()?.history?.uiState?.value }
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
        waitAny(hasTestTag("workflow_row_$WORKFLOW_RELEASE") and hasText("Needs connection"))

    protected fun SemanticsNodeInteraction.assertLabelLarge() =
        assertTypography(15.sp, 15.sp * OkouLineHeightRatio, FontWeight.Medium)

    protected fun SemanticsNodeInteraction.assertButtonLabel() =
        assertTypography(15.sp, 15.sp * OkouLineHeightRatio, FontWeight.SemiBold)

    /** Picks a time in the open dialog on its dial. */
    protected fun confirmWorkflowTime(hour: Int, minute: Int) {
        for ((part, label) in
            listOf("Select hour" to "$hour o'clock", "Select minutes" to "$minute minutes")) {
            node(hasContentDescription(part) and hasAnyAncestor(isDialog()))
                .performSemanticsAction(SemanticsActions.OnClick)
            // The dial's own mark: the field above also names the picked value.
            val mark =
                Matcher.expectValue(SemanticsProperties.ContentDescription, listOf(label)) and
                    hasAnyAncestor(isDialog())
            awaitAnyMatch(mark).performSemanticsAction(SemanticsActions.OnClick)
        }
        node(hasText("Select") and hasAnyAncestor(isDialog())).assertEnabledAndClick()
        node(isDialog()).assertDoesNotExist()
    }

    protected fun back() = compose.pressSystemBack()

    /** From a category: Back shows the search page, and the next one leaves search. */
    protected fun leaveSearchCategory() {
        compose.pressBackAndExpect { tag("search_type_All").assertIsSelected() }
        back()
    }
}

internal fun WorkflowRootTestFixture.selectTab(name: String) {
    tag("search_type_$name").scrollAndClick()
}

internal fun WorkflowRootTestFixture.openHubWithCatalog(
    waitLabel: String? = null,
    waitRowId: String = WORKFLOW_RELEASE,
) {
    app.gate.countDown()
    tag("workspace_search_entry").performClick()
    selectTab("Workflows")
    waitAny(if (waitLabel != null) hasText(waitLabel) else hasTestTag("workflow_row_$waitRowId"))
}

internal fun WorkflowRootTestFixture.currentReadySession() =
    compose.activity.sessionModel().uiState.value.ready

internal fun WorkflowRootTestFixture.readySession() = compose.runOnIdle {
    checkNotNull(currentReadySession())
}

internal fun WorkflowRootTestFixture.await(predicate: () -> Boolean) =
    compose.waitUntil(10_000, predicate)

package ai.okou.android.workflows

import ai.okou.android.*
import ai.okou.android.api.generated.workflows.*
import ai.okou.android.api.generated.workflows.WorkflowAccessOrganizationRole as OrgRole
import ai.okou.android.api.generated.workflows.WorkflowDetailFileContentsItem as FileContents
import ai.okou.android.api.generated.workflows.WorkflowDetailFilesItem as FileItem
import ai.okou.android.api.httpError
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.state.WorkflowTab
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.input.*
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.*
import java.time.LocalDate
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal fun testWorkflowDetail(
    id: String = "wf-1",
    name: String = "release-check",
    displayName: String? = "Release Check",
    description: String? = null,
    ownerUserId: String = "user-1",
    createdAt: String = "2026-04-01T12:00:00.000Z",
    canPublish: Boolean = false,
    instruction: String? = null,
    emptyFiles: Boolean = false,
    automations: List<WorkflowAutomation> = emptyList(),
): WorkflowDetail =
    WorkflowDetail(
        id = id,
        name = name,
        displayName = displayName,
        description = description,
        visibility = WorkflowDetailVisibility.PRIVATE,
        ownerUserId = ownerUserId,
        createdAt = createdAt,
        canManage = true,
        canPublish = canPublish,
        official = null,
        importSource = null,
        createdByUserId = ownerUserId,
        updatedByUserId = ownerUserId,
        updatedAt = createdAt,
        instruction = instruction,
        files = if (emptyFiles) emptyList() else null,
        recap = null,
        fileContents = if (emptyFiles) emptyList() else null,
        automations = automations,
    )

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w440dp-h800dp")
class WorkflowHostUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val gmailRule =
        WorkflowAutomationVariant3(
            id = "rule-1",
            ownerUserId = "user-1",
            enabled = true,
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
                ),
            schedule = JsonNull,
            scheduleSummary = JsonNull,
        )

    @Test
    fun touchReturnCompletesWithoutFocusingTheConnectionOrItsFallback() {
        val touch =
            object : InputModeManager {
                override val inputMode = InputMode.Touch

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }
        val pending = mutableStateOf(true)
        val connected = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides touch) {
                OkouTheme {
                    WorkflowRuleRow(
                        rule = gmailRule,
                        namedSource = null,
                        state =
                            WorkflowState()
                                .copy(
                                    connections =
                                        if (connected.value) setOf("gmail") else emptySet(),
                                ),
                        actionsEnabled = true,
                        timezone = "UTC",
                        onEdit = {},
                        restoreEditorFocus = false,
                        onEditorFocusRestored = {},
                        onToggle = {},
                        onDelete = { false },
                        onViewConnection = { _, _ -> },
                        restoreConnectionFocus = pending.value,
                        onConnectionFocusRestored = { pending.value = false },
                    )
                }
            }
        }
        compose.onNodeWithText("View connections").assertIsNotFocused()
        compose.runOnIdle {
            assertFalse(pending.value)
            connected.value = true
            pending.value = true
        }
        compose.onNodeWithTag("workflow_toggle_rule-1").assertIsNotFocused()
        compose.runOnIdle { assertFalse(pending.value) }
    }

    @Test
    fun importCopiesSensitiveInstructionsAndRetriesResultsWithoutACreate() {
        val service = WorkflowModelTestFixture.Service()
        val imports = WorkflowImports(service, { true }, { throw it }, {})
        service.startImport = { importSession("clip") }
        service.results = { error("offline") }
        imports.open()
        compose.setContent { OkouTheme { WorkflowImportDialog(imports) } }
        compose.onNodeWithText("Codex").performClick()
        compose.onNodeWithText("Copy instructions").performClick()
        compose.onNodeWithText("Couldn’t refresh imported skills.").assertExists()
        compose.runOnIdle {
            val clip =
                checkNotNull(
                    compose.activity.getSystemService(ClipboardManager::class.java).primaryClip,
                )
            assertTrue(
                clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true,
            )
            val text = clip.getItemAt(0).text.toString()
            assertTrue(text.contains("temporary-clip"))
            assertTrue(text.contains("~/.codex/skills/"))
            service.startImport = { throw AssertionError("unexpected renewal") }
            service.results = { listOf(service.summary) }
        }
        compose.onNodeWithText("temporary-clip", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Try again").performClick()
        compose.onNodeWithText("Release review").assertExists()
        compose.onNodeWithText("Copy again").assertIsEnabled()
    }

    @Test
    fun resumedImportDialogShowsCompletedSkillsEvenAfterUploadExpiry() {
        val service = WorkflowModelTestFixture.Service()
        var now = java.time.Instant.parse("2026-10-01T09:00:00Z")
        val imports = WorkflowImports(service, { true }, { throw it }, {}, { now })
        service.startImport = { importSession("expired", now) }
        service.results = { listOf(service.summary) }
        imports.open()
        runBlocking {
            imports.copy {}
            now = now.plusSeconds(61)
        }
        compose.setContent { OkouTheme { WorkflowImportDialog(imports) } }
        compose.onNodeWithText("Session expired. Copy new instructions to continue.").assertExists()
        compose.onNodeWithText("Release review").assertExists()
        compose.onNodeWithText("Copy instructions").assertIsEnabled()
    }

    @Test
    fun workflowDetailRetiresConnectionNoticesWithoutResettingAnIndependentFailure() {
        val detail =
            testWorkflowDetail(
                description = "Check releases",
                instruction = "Check release notes.",
                emptyFiles = true,
                automations = listOf(gmailRule),
            )
        val firstFailure = WorkflowReadFailure.Failed(1L)
        val state =
            mutableStateOf(WorkflowState().copy(detail = detail, connectionsFailure = firstFailure))
        val tab = mutableStateOf(WorkflowTab.Automations)
        val announcements = mutableStateOf(PaneReadAnnouncements())
        val switchFailure = mutableStateOf<FeedbackReceipt<String>?>(null)
        val positions = List(WorkflowTab.entries.size) { LazyListState() }
        compose.setContent {
            OkouTheme {
                WorkflowDetailHost(
                    model = null,
                    state = state.value,
                    workflowId = detail.id,
                    tab = tab.value,
                    draftReturn = null,
                    onTab = { tab.value = it },
                    positions = positions,
                    wide = false,
                    timezone = "UTC",
                    handoffPending = false,
                    useError = null,
                    detailReadAnnouncements = announcements.value,
                    detailPaneFeedback = { errors, snackbar ->
                        val failure =
                            switchFailure.value?.let { receipt ->
                                PaneFeedbackError(receipt.order) {
                                    PaneFeedbackFailure(snackbar, receipt, receipt.value) {
                                        switchFailure.value = null
                                    }
                                }
                            }
                        PaneFeedback(errors + failure, snackbar)
                    },
                    onBack = {},
                    onUse = {},
                    onDraftFocusRestored = {},
                    onViewConnection = null,
                    connectionReturn = null,
                    onConnectionFocusRestored = {},
                )
            }
        }
        val connectionError =
            compose.onNodeWithText(compose.activity.getString(UiR.string.connector_accounts_failed))
        connectionError.assertIsDisplayed()
        assertFalse(announcements.value.contains(firstFailure.feedbackOrder))
        // Leaving Automations (connectionReadApplies -> false) retires the connection notice.
        compose.runOnIdle { tab.value = WorkflowTab.Instructions }
        compose.runOnIdle { assertTrue(announcements.value.contains(firstFailure.feedbackOrder)) }
        // Returning to Automations must not re-announce the retired round.
        compose.runOnIdle { tab.value = WorkflowTab.Automations }
        connectionError.assertDoesNotExist()
        // A new read owner attaches to the same workflow during a separate switch error.
        val message = "Couldn’t switch workspaces."
        compose.runOnIdle {
            tab.value = WorkflowTab.Instructions
            switchFailure.value = FeedbackReceipt(message)
        }
        val switchError = compose.onNodeWithText(message).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(2_000)
        compose.runOnIdle { announcements.value = PaneReadAnnouncements() }
        compose.mainClock.advanceTimeBy(1_000)
        switchError.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(2_500)
        switchError.assertDoesNotExist()
        // The new owner can still report its connection failure on the applicable tab.
        compose.runOnIdle { tab.value = WorkflowTab.Automations }
        connectionError.assertIsDisplayed()
    }

    private fun withModel(
        service: WorkflowModelTestFixture.Service = WorkflowModelTestFixture.Service(),
        test: (WorkflowModel) -> Unit,
    ) {
        val store = ViewModelStore()
        try {
            val factory = viewModelFactory {
                initializer { WorkflowModel(WorkflowService(service), { true }, {}) }
            }
            test(ViewModelProvider(store, factory)[WorkflowModel::class.java])
        } finally {
            store.clear()
        }
    }

    @Test
    fun sharingPreservesLocalChoiceUntilConfirmedThenFollowsNewReads() = withModel { model ->
        val privateDetail = testWorkflowDetail()
        val shared = privateDetail.copy(visibility = WorkflowDetailVisibility.PUBLIC)
        val viewers =
            WorkflowAccess(WorkflowAccessVisibility.ORGANIZATION, OrgRole.VIEWER, true, true)
        val initial =
            WorkflowState().copy(detail = privateDetail, sharing = WorkflowSharing.Private)
        val state = mutableStateOf(initial)
        compose.setContent {
            OkouTheme {
                WorkflowOwnerActions(model, state.value, checkNotNull(state.value.detail), true)
            }
        }
        compose.onNodeWithContentDescription("Actions for Release Check").performClick()
        compose.onNodeWithText("Sharing").performClick()
        val save = compose.onNodeWithText("Save")
        save.assertIsNotEnabled()
        val editors = compose.onNodeWithText("Workspace members can edit")
        editors.performClick()
        // A lost receipt leaves the previous private detail visible during readback.
        compose.runOnIdle { state.value = state.value.copy(sharing = null) }
        editors.assertIsSelected().assertIsNotEnabled()
        save.assertIsNotEnabled()
        // The refreshed workflow can be shared before the separate role read completes.
        compose.runOnIdle { state.value = state.value.copy(detail = shared) }
        editors.assertIsSelected().assertIsNotEnabled()
        save.assertIsNotEnabled()
        compose.runOnIdle {
            state.value = state.value.copy(sharing = WorkflowSharing.Shared(viewers))
        }
        editors.assertIsSelected()
        save.assertIsEnabled()
        compose.runOnIdle {
            state.value =
                state.value.copy(
                    sharing =
                        WorkflowSharing.Shared(viewers.copy(organizationRole = OrgRole.EDITOR)),
                )
        }
        save.assertIsNotEnabled()
        compose.runOnIdle { state.value = initial }
        compose.onNodeWithText("Only me").assertIsSelected()
        save.assertIsNotEnabled()
    }

    @Test
    fun sharingSequencesFollowCleanUpdatesKeepDifferentDraftAndRetryFailedSave() {
        val service = WorkflowModelTestFixture.Service()
        val viewers =
            WorkflowAccess(WorkflowAccessVisibility.ORGANIZATION, OrgRole.VIEWER, true, true)
        val editors = viewers.copy(organizationRole = OrgRole.EDITOR)
        val privateAccess =
            WorkflowAccess(WorkflowAccessVisibility.PRIVATE, OrgRole.VIEWER, true, true)
        var currentDetail = service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC)
        var currentSummary = service.summary.copy(visibility = WorkflowSummaryVisibility.PUBLIC)
        var currentAccess = viewers
        val shareWrites = mutableListOf<UpdateWorkflowAccessRequest>()
        val rejectFirstShare = CompletableDeferred<Unit>()
        service.catalogRead = { listOf(currentSummary) }
        service.detailRead = { currentDetail }
        service.access = { currentAccess }
        service.share = { request ->
            shareWrites += request
            if (shareWrites.size == 1) {
                rejectFirstShare.await()
                throw httpError(503)
            }
            currentDetail = currentDetail.copy(visibility = WorkflowDetailVisibility.PRIVATE)
            currentSummary = currentSummary.copy(visibility = WorkflowSummaryVisibility.PRIVATE)
            currentAccess = privateAccess
            privateAccess
        }

        withModel(service) { model ->
            fun deliverSharing(
                detailVisibility: WorkflowDetailVisibility,
                summaryVisibility: WorkflowSummaryVisibility,
                access: WorkflowAccess,
                expected: WorkflowSharing,
            ) {
                currentDetail = currentDetail.copy(visibility = detailVisibility)
                currentSummary = currentSummary.copy(visibility = summaryVisibility)
                currentAccess = access
                compose.runOnIdle { model.realtimeChanged(resync = true) }
                compose.waitUntil(5_000) {
                    compose.runOnIdle { model.state.value.sharing == expected }
                }
            }

            compose.setContent {
                OkouTheme {
                    val ui by model.state.collectAsStateWithLifecycle()
                    ui.detail?.let { detail ->
                        WorkflowOwnerActions(model, ui, detail, enabled = !ui.writing)
                    }
                }
            }
            compose.runOnIdle {
                model.foregroundChanged(true)
                model.visibilityChanged(true)
                model.select(service.detail.id)
            }
            compose.waitUntil(5_000) {
                compose.runOnIdle { model.state.value.sharing == WorkflowSharing.Shared(viewers) }
            }

            compose.onNodeWithContentDescription("Actions for Release review").performClick()
            compose.onNodeWithText("Sharing").performClick()

            val onlyMe = compose.onNodeWithText("Only me")
            val canView = compose.onNodeWithText("Workspace members can view")
            val canEdit = compose.onNodeWithText("Workspace members can edit")
            val save = compose.onNodeWithText("Save")
            val revokeNote =
                compose.onNodeWithText("Other members will lose access to this workflow.")
            val sharingNote =
                compose.onNodeWithText(
                    "Viewers can use the workflow. Editors can also change its instructions and files.",
                )

            canView.assertIsSelected()
            sharingNote.assertIsDisplayed()
            revokeNote.assertDoesNotExist()
            save.assertIsNotEnabled()

            // Sequence 1: select Only me, return to Viewers, then follow remote Editors.
            onlyMe.performClick()
            onlyMe.assertIsSelected()
            revokeNote.assertIsDisplayed()
            save.assertIsEnabled()
            // Both taps reach the handlers before the Save button can be disabled.
            val saveClick =
                checkNotNull(save.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            canView.performSemanticsAction(SemanticsActions.OnClick) { select ->
                assertTrue(select())
                assertTrue(saveClick())
            }
            canView.assertIsSelected()
            sharingNote.assertIsDisplayed()
            revokeNote.assertDoesNotExist()
            save.assertIsNotEnabled()
            assertTrue(shareWrites.isEmpty())
            deliverSharing(
                WorkflowDetailVisibility.PUBLIC,
                WorkflowSummaryVisibility.PUBLIC,
                editors,
                WorkflowSharing.Shared(editors),
            )
            canEdit.assertIsSelected()
            canView.assertIsNotSelected()
            sharingNote.assertIsDisplayed()
            revokeNote.assertDoesNotExist()
            save.assertIsNotEnabled()
            assertTrue(shareWrites.isEmpty())

            // Sequence 2: from Viewers, select Only me, receive Private, then receive Editors.
            deliverSharing(
                WorkflowDetailVisibility.PUBLIC,
                WorkflowSummaryVisibility.PUBLIC,
                viewers,
                WorkflowSharing.Shared(viewers),
            )
            canView.assertIsSelected()
            onlyMe.performClick()
            onlyMe.assertIsSelected()
            revokeNote.assertIsDisplayed()
            save.assertIsEnabled()
            deliverSharing(
                WorkflowDetailVisibility.PRIVATE,
                WorkflowSummaryVisibility.PRIVATE,
                privateAccess,
                WorkflowSharing.Private,
            )
            onlyMe.assertIsSelected()
            sharingNote.assertIsDisplayed()
            revokeNote.assertDoesNotExist()
            save.assertIsNotEnabled()
            deliverSharing(
                WorkflowDetailVisibility.PUBLIC,
                WorkflowSummaryVisibility.PUBLIC,
                editors,
                WorkflowSharing.Shared(editors),
            )
            canEdit.assertIsSelected()
            onlyMe.assertIsNotSelected()
            sharingNote.assertIsDisplayed()
            revokeNote.assertDoesNotExist()
            save.assertIsNotEnabled()
            assertTrue(shareWrites.isEmpty())

            // Sequence 3: from Viewers, select Only me, receive Editors directly, keep draft.
            deliverSharing(
                WorkflowDetailVisibility.PUBLIC,
                WorkflowSummaryVisibility.PUBLIC,
                viewers,
                WorkflowSharing.Shared(viewers),
            )
            canView.assertIsSelected()
            onlyMe.performClick()
            onlyMe.assertIsSelected()
            revokeNote.assertIsDisplayed()
            save.assertIsEnabled()
            deliverSharing(
                WorkflowDetailVisibility.PUBLIC,
                WorkflowSummaryVisibility.PUBLIC,
                editors,
                WorkflowSharing.Shared(editors),
            )
            onlyMe.assertIsSelected()
            canEdit.assertIsNotSelected()
            revokeNote.assertIsDisplayed()
            save.assertIsEnabled()
            assertTrue(shareWrites.isEmpty())

            // A second click before recomposition must not hide the first save's failure.
            save.performSemanticsAction(SemanticsActions.OnClick) { click ->
                assertTrue(click())
                assertTrue(click())
            }
            rejectFirstShare.complete(Unit)
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    val ui = model.state.value
                    !ui.writing && ui.issue != null && ui.sharing == WorkflowSharing.Shared(editors)
                }
            }
            compose
                .onNodeWithText("Couldn’t complete this action. Check the result before retrying.")
                .assertIsDisplayed()
            assertFalse(checkNotNull(model.state.value.issue).confirmedFailure)
            onlyMe.assertIsSelected()
            revokeNote.assertIsDisplayed()
            save.assertIsEnabled()

            save.performClick()
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    val ui = model.state.value
                    !ui.writing && ui.sharing == WorkflowSharing.Private
                }
            }
            save.assertDoesNotExist()
            val expectedRequest =
                UpdateWorkflowAccessRequest(
                    UpdateWorkflowAccessRequestVisibility.PRIVATE,
                    UpdateWorkflowAccessRequestOrganizationRole.VIEWER,
                )
            assertEquals(listOf(expectedRequest, expectedRequest), shareWrites)
        }
    }

    private fun mountEditor(
        editing: WorkflowEditSession,
        model: WorkflowModel,
        now: () -> Instant = Clock.System::now,
        state: () -> WorkflowState,
    ) = compose.setContent {
        OkouTheme {
            WorkflowEditor(
                editing = editing,
                state = state(),
                model = model,
                wide = false,
                feedback = {},
                discarding = false,
                onCancel = {},
                onViewConnection = null,
                restoreConnectionFocus = false,
                onConnectionFocusRestored = {},
                now = now,
            )
        }
    }

    @Test
    fun openFileFollowsTheSharedRoleWithoutReopening() = withModel { model ->
        val file = FileContents("notes.txt", "one")
        val detail =
            testWorkflowDetail()
                .copy(
                    visibility = WorkflowDetailVisibility.PUBLIC,
                    canManage = false,
                    files = listOf(FileItem(file.path, 3.0)),
                    fileContents = listOf(file),
                )
        val editing = WorkflowEditSession.File(WorkflowEdit.File(file))
        val pending = WorkflowState().copy(detail = detail, editing = editing)
        val state = mutableStateOf(pending)
        mountEditor(editing, model) { state.value }
        val save = compose.onNodeWithTag("workflow_save")
        val field = compose.onNodeWithContentDescription("File content")
        compose.onNodeWithText(file.content).assertIsDisplayed()
        field.assertDoesNotExist()
        save.assertDoesNotExist()

        val editor = organizationEditorAccess(canManage = false)
        compose.runOnIdle { state.value = pending.copy(sharing = WorkflowSharing.Shared(editor)) }
        field.assertIsEnabled()
        save.assertIsNotEnabled()
        val viewer = editor.copy(organizationRole = OrgRole.VIEWER, canEdit = false)
        compose.runOnIdle { state.value = pending.copy(sharing = WorkflowSharing.Shared(viewer)) }
        field.assertDoesNotExist()
        save.assertDoesNotExist()
        compose.onNodeWithText(file.content).assertIsDisplayed()
    }

    @Test
    fun deletingAFileRequiresNewConfirmationOnlyWhenItsOwnContentsChange() = withModel { model ->
        val path = "notes.txt"
        fun detail(notes: String, other: String) =
            testWorkflowDetail()
                .copy(
                    files = listOf(FileItem(path, 3.0), FileItem("other.txt", 3.0)),
                    fileContents =
                        listOf(FileContents(path, notes), FileContents("other.txt", other)),
                )
        val current = mutableStateOf(detail("one", "one"))
        compose.setContent {
            OkouTheme {
                val workflow = current.value
                val state = WorkflowState().copy(detail = workflow)
                WorkflowFileRow(model, state, workflow, path, enabled = true)
            }
        }
        compose.onNodeWithContentDescription("Actions for $path").performClick()
        compose.onNodeWithText("Delete").performClick()
        val dialog = compose.onNodeWithText("Delete file")
        dialog.assertExists()
        // The row is visible but the model has no active detail to mutate.
        compose.onNodeWithText("Delete").performClick()
        dialog.assertExists()
        compose.runOnIdle { current.value = detail("one", "two") }
        dialog.assertExists()
        compose.runOnIdle { current.value = detail("two", "two") }
        dialog.assertDoesNotExist()
        compose.onNodeWithText(path).assertIsEnabled()
    }

    @Test
    fun onceDisablesSaveAtTheDeadlineWithoutAnotherEdit() = withModel { model ->
        val deadline = Instant.parse("2099-04-01T09:00:00Z")
        var now = deadline - 2.seconds
        val fields = ScheduleFields("UTC", RuleFrequency.Once, date = LocalDate.of(2099, 4, 1))
        val editing = WorkflowEditSession.Rule(WorkflowEdit.Rule(null, RuleFields(fields)))
        val state = WorkflowState().copy(detail = testWorkflowDetail())
        mountEditor(editing, model, now = { now }) { state }
        val save = compose.onNodeWithTag("workflow_save")
        save.assertIsEnabled()
        now = deadline
        compose.mainClock.advanceTimeBy(2_100L)
        save.assertIsNotEnabled()
        compose.onNodeWithText("Choose a valid future date and time.").assertExists()
        compose.runOnIdle { editing.editSchedule { it.copy(time = "09:01") } }
        save.assertIsEnabled()
        compose.onNodeWithText("Choose a valid future date and time.").assertDoesNotExist()
    }

    @Test
    fun workflowTimePickerClosesWithoutReopeningWhenEditorBecomesDisabled() = withModel { model ->
        val detail =
            testWorkflowDetail(
                id = "33333333-3333-4333-8333-333333333333",
                name = "daily-check",
                displayName = "Daily check",
                ownerUserId = "user-a",
                createdAt = "2026-12-06T00:00:00.000Z",
                canPublish = true,
            )
        val rule = WorkflowEdit.Rule(id = null, original = RuleFields(ScheduleFields("UTC")))
        val editing = WorkflowEditSession.Rule(rule)
        val writing = mutableStateOf(false)
        val state = WorkflowState().copy(detail = detail)
        mountEditor(editing, model) { state.copy(writing = writing.value) }
        compose.onNodeWithText("09:00").performClick()
        val picker = compose.onNode(isDialog())
        picker.assertIsDisplayed()
        compose.runOnIdle { writing.value = true }
        picker.assertDoesNotExist()
        compose.runOnIdle { writing.value = false }
        picker.assertDoesNotExist()
    }
}

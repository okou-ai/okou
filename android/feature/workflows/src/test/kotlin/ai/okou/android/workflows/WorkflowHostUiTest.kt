package ai.okou.android.workflows

import ai.okou.android.FeedbackReceipt
import ai.okou.android.OkouTheme
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.api.generated.workflows.WorkflowAccess
import ai.okou.android.api.generated.workflows.WorkflowAccessOrganizationRole
import ai.okou.android.api.generated.workflows.WorkflowAccessVisibility
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfig
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfigEvent
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfigProvider
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventType
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3Kind
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailFileContentsItem
import ai.okou.android.api.generated.workflows.WorkflowDetailFilesItem
import ai.okou.android.api.generated.workflows.WorkflowDetailVisibility
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.state.WorkflowTab
import android.app.TimePickerDialog
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.time.LocalDate
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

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
                        onEdit = { _, _ -> },
                        restoreEditorFocus = false,
                        onEditorFocusRestored = {},
                        onToggle = {},
                        onDelete = {},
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
        val imports = WorkflowImports(service, emptyFlow(), { true }, { throw it }, {})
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
        val imports = WorkflowImports(service, emptyFlow(), { true }, { throw it }, {}, { now })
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
            mutableStateOf(
                WorkflowState().copy(detail = detail, connectionsFailure = firstFailure),
            )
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
                    onUse = { _, _ -> },
                    onDraftFocusRestored = {},
                    onViewConnection = null,
                    connectionReturn = null,
                    onConnectionFocusRestored = {},
                )
            }
        }
        val connectionError =
            compose.onNodeWithText(
                compose.activity.getString(UiR.string.connector_accounts_failed),
            )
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

    private fun withModel(test: (WorkflowModel) -> Unit) {
        val store = ViewModelStore()
        try {
            val model =
                ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer {
                            WorkflowModel(
                                WorkflowService(WorkflowModelTestFixture.Service()),
                                { true },
                                {},
                            )
                        }
                    },
                )[WorkflowModel::class.java]
            test(model)
        } finally {
            store.clear()
        }
    }

    @Test
    fun sharingPreservesLocalChoiceUntilConfirmedThenFollowsNewReads() = withModel { model ->
        val privateDetail = testWorkflowDetail()
        val shared = privateDetail.copy(visibility = WorkflowDetailVisibility.PUBLIC)
        val viewers =
            WorkflowAccess(
                WorkflowAccessVisibility.ORGANIZATION,
                WorkflowAccessOrganizationRole.VIEWER,
                true,
                true,
            )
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
                        WorkflowSharing.Shared(
                            viewers.copy(organizationRole = WorkflowAccessOrganizationRole.EDITOR),
                        ),
                )
        }
        save.assertIsNotEnabled()
        compose.runOnIdle { state.value = initial }
        compose.onNodeWithText("Only me").assertIsSelected()
        save.assertIsNotEnabled()
    }

    @Test
    fun openFileFollowsTheSharedRoleWithoutReopening() = withModel { model ->
        val file = WorkflowDetailFileContentsItem("notes.txt", "one")
        val detail =
            testWorkflowDetail()
                .copy(
                    visibility = WorkflowDetailVisibility.PUBLIC,
                    canManage = false,
                    files = listOf(WorkflowDetailFilesItem(file.path, 3.0)),
                    fileContents = listOf(file),
                )
        val editing = WorkflowEditSession.File(WorkflowEdit.File(file))
        val pending = WorkflowState().copy(detail = detail, editing = editing)
        val state = mutableStateOf(pending)
        compose.setContent {
            OkouTheme {
                WorkflowEditor(
                    detail = detail,
                    editing = editing,
                    state = state.value,
                    model = model,
                    wide = false,
                    feedback = {},
                    discarding = false,
                    onCancel = {},
                    onViewConnection = null,
                    restoreConnectionFocus = false,
                    onConnectionFocusRestored = {},
                )
            }
        }
        val save = compose.onNodeWithTag("workflow_save")
        val field = compose.onNodeWithContentDescription("File content")
        compose.onNodeWithText(file.content).assertIsDisplayed()
        field.assertDoesNotExist()
        save.assertDoesNotExist()

        val editor =
            WorkflowAccess(
                WorkflowAccessVisibility.ORGANIZATION,
                WorkflowAccessOrganizationRole.EDITOR,
                true,
                false,
            )
        compose.runOnIdle { state.value = pending.copy(sharing = WorkflowSharing.Shared(editor)) }
        field.assertIsEnabled()
        save.assertIsNotEnabled()
        val viewer =
            editor.copy(organizationRole = WorkflowAccessOrganizationRole.VIEWER, canEdit = false)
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
                    files =
                        listOf(
                            WorkflowDetailFilesItem(path, 3.0),
                            WorkflowDetailFilesItem("other.txt", 3.0),
                        ),
                    fileContents =
                        listOf(
                            WorkflowDetailFileContentsItem(path, notes),
                            WorkflowDetailFileContentsItem("other.txt", other),
                        ),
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
        val fields =
            ScheduleFields(
                timezone = "UTC",
                frequency = RuleFrequency.Once,
                date = LocalDate.of(2099, 4, 1),
            )
        val editing = WorkflowEditSession.Rule(WorkflowEdit.Rule(null, RuleFields(fields)))
        val detail = testWorkflowDetail()
        compose.setContent {
            OkouTheme {
                WorkflowEditor(
                    detail = detail,
                    editing = editing,
                    state = WorkflowState(),
                    model = model,
                    wide = false,
                    feedback = {},
                    discarding = false,
                    onCancel = {},
                    onViewConnection = null,
                    restoreConnectionFocus = false,
                    onConnectionFocusRestored = {},
                    now = { now },
                )
            }
        }
        val save = compose.onNodeWithTag("workflow_save")
        save.assertIsEnabled()
        now = deadline
        compose.mainClock.advanceTimeBy(2_100L)
        save.assertIsNotEnabled()
        compose.onNodeWithText("Choose a valid future date and time.").assertExists()
        compose.runOnIdle {
            editing.editSchedule { it.copy(time = "09:01") }
        }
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
        val editing =
            WorkflowEditSession.Rule(
                WorkflowEdit.Rule(id = null, original = RuleFields(ScheduleFields("UTC"))),
            )
        val writing = mutableStateOf(false)
        compose.setContent {
            OkouTheme {
                WorkflowEditor(
                    detail = detail,
                    editing = editing,
                    state = WorkflowState().copy(writing = writing.value),
                    model = model,
                    wide = false,
                    feedback = {},
                    discarding = false,
                    onCancel = {},
                    onViewConnection = null,
                    restoreConnectionFocus = false,
                    onConnectionFocusRestored = {},
                )
            }
        }

        compose.onNodeWithText("09:00").performClick()
        var dialog: TimePickerDialog? = null
        compose.runOnIdle {
            dialog = ShadowDialog.getLatestDialog() as TimePickerDialog
            assertTrue(checkNotNull(dialog).isShowing)
        }

        compose.runOnIdle { writing.value = true }
        compose.runOnIdle { assertFalse(checkNotNull(dialog).isShowing) }

        compose.runOnIdle { writing.value = false }
        compose.runOnIdle {
            assertSame(dialog, ShadowDialog.getLatestDialog())
            assertFalse(checkNotNull(dialog).isShowing)
        }
    }
}

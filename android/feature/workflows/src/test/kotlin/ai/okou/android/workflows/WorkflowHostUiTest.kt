package ai.okou.android.workflows

import ai.okou.android.OkouTheme
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowRequest
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfig
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfigEvent
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfigProvider
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventType
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3Kind
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailVisibility
import ai.okou.android.api.generated.workflows.Workflows
import ai.okou.android.api.generated.workflows.WorkspaceWorkflowAutomations
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.state.WorkflowTab
import android.app.TimePickerDialog
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w440dp-h800dp")
class WorkflowHostUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun workflowDetailHostRetiresConnectionNoticeOnScopeExitAndResetsSnackbarOnAnnouncementsChange() {
        val gmailRule =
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
        val detail =
            WorkflowDetail(
                id = "wf-1",
                name = "release-check",
                displayName = "Release Check",
                description = "Check releases",
                visibility = WorkflowDetailVisibility.PRIVATE,
                ownerUserId = "user-1",
                createdAt = "2026-04-01T12:00:00.000Z",
                canManage = true,
                canPublish = false,
                official = null,
                importSource = null,
                createdByUserId = "user-1",
                updatedByUserId = "user-1",
                updatedAt = "2026-04-01T12:00:00.000Z",
                instruction = "Check release notes.",
                files = emptyList(),
                recap = null,
                fileContents = emptyList(),
                automations = listOf(gmailRule),
            )
        val firstFailure = WorkflowReadFailure.Failed(1L)
        val state =
            mutableStateOf(
                WorkflowState()
                    .copy(
                        detail = detail,
                        connectionsFailure = firstFailure,
                    ),
            )
        val tab = mutableStateOf(WorkflowTab.Automations)
        val announcements = mutableStateOf(PaneReadAnnouncements())
        val observedSnackbars = mutableListOf<SnackbarHostState>()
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
                        if (observedSnackbars.lastOrNull() !== snackbar) {
                            observedSnackbars.add(snackbar)
                        }
                        PaneFeedback(errors)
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

        // Replacing detailReadAnnouncements for the same workflowId resets detailSnackbar and
        // replays.
        val firstSnackbar = observedSnackbars.last()
        compose.runOnIdle { announcements.value = PaneReadAnnouncements() }
        connectionError.assertIsDisplayed()
        assertNotSame(firstSnackbar, observedSnackbars.last())
    }

    @Test
    fun workflowTimePickerClosesWithoutReopeningWhenEditorBecomesDisabled() {
        val store = ViewModelStore()
        try {
            val detail =
                WorkflowDetail(
                    id = "33333333-3333-4333-8333-333333333333",
                    name = "daily-check",
                    displayName = "Daily check",
                    description = null,
                    visibility = WorkflowDetailVisibility.PRIVATE,
                    ownerUserId = "user-a",
                    createdAt = "2026-12-06T00:00:00.000Z",
                    canManage = true,
                    canPublish = true,
                    official = null,
                    importSource = null,
                    createdByUserId = "user-a",
                    updatedByUserId = "user-a",
                    updatedAt = "2026-12-06T00:00:00.000Z",
                    instruction = null,
                    files = null,
                    recap = null,
                    fileContents = null,
                    automations = emptyList(),
                )
            val operations =
                object : WorkflowOperations {
                    override suspend fun workflows(): Workflows = error("unused")

                    override suspend fun workflow(id: String): WorkflowDetail = error("unused")

                    override suspend fun workflowAutomations(): WorkspaceWorkflowAutomations =
                        error("unused")

                    override suspend fun workflowConnections(): Set<String> = error("unused")

                    override suspend fun workflowAutomation(id: String): WorkflowAutomation =
                        error("unused")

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

                    override suspend fun setAutomationEnabled(
                        id: String,
                        enabled: Boolean,
                    ): WorkflowAutomation = error("unused")
                }
            val model =
                ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer { WorkflowModel(WorkflowService(operations), { true }, {}) }
                    },
                )[WorkflowModel::class.java]
            val editing =
                WorkflowEditSession.Rule(
                    WorkflowEdit.Rule(id = null, original = RuleFields(timezone = "UTC")),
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
        } finally {
            store.clear()
        }
    }
}

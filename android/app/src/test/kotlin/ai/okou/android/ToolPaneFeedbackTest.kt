package ai.okou.android

import ai.okou.android.api.generated.WorkflowAutomationVariant3
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfig
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigEvent
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigProvider
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventType
import ai.okou.android.api.generated.WorkflowAutomationVariant3Kind
import ai.okou.android.api.generated.WorkflowDetail
import ai.okou.android.api.generated.WorkflowDetailVisibility
import ai.okou.android.artifacts.ArtifactActionFeedback
import ai.okou.android.artifacts.ArtifactExportFeedback
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.connectors.ConnectorReadFeedbackHost
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.workflows.WorkflowDetailHost
import ai.okou.android.workflows.WorkflowReadFailure
import ai.okou.android.workflows.WorkflowState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w440dp-h800dp")
class ToolPaneFeedbackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun artifactExportRejectionPreemptsSavedAndDoesNotRequeueIt() {
        val saved =
            mutableStateOf<Pair<String, ArtifactSaveResult>?>(
                "preview" to ArtifactSaveResult.Saved,
            )
        val failure = mutableStateOf<FeedbackReceipt<Int>?>(null)
        val snackbar = SnackbarHostState()
        compose.setContent {
            OkouTheme {
                ArtifactExportFeedback(
                    snackbar,
                    failure.value,
                    dismissFailure = { failure.value = null },
                    saveResult = saved.value,
                    dismissSaveResult = { if (saved.value == it) saved.value = null },
                    copyResult = null,
                    dismissCopied = {},
                )
                ArtifactActionFeedback(snackbar)
            }
        }
        val savedMessage =
            compose.onNodeWithText(compose.activity.getString(MediaR.string.artifact_saved))
        val failureMessage =
            compose.onNodeWithText(compose.activity.getString(MediaR.string.artifact_share_denied))
        savedMessage.assertIsDisplayed()

        compose.runOnIdle { failure.value = FeedbackReceipt(MediaR.string.artifact_share_denied) }
        failureMessage.assertIsDisplayed()
        savedMessage.assertDoesNotExist()
        compose.runOnIdle { snackbar.currentSnackbarData?.dismiss() }
        failureMessage.assertDoesNotExist()
        savedMessage.assertDoesNotExist()
    }

    @Test
    fun connectorPaneShowsBothEligibleReadRoundsInConfirmationOrder() {
        val announcements = PaneReadAnnouncements()
        val older = PaneReadNotice(1, ConnectorsR.string.connector_refresh_failed)
        val newer = PaneReadNotice(2, UiR.string.connector_accounts_failed)
        val notices = mutableStateOf(listOf(newer, older))
        compose.setContent {
            OkouTheme {
                ConnectorReadFeedbackHost(notices.value, announcements, Modifier)
            }
        }
        val first = compose.onNodeWithText(compose.activity.getString(older.message))
        val second = compose.onNodeWithText(compose.activity.getString(newer.message))
        first.assertIsDisplayed()
        second.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(5_300)
        second.assertIsDisplayed()

        // A successful refresh retires the active notice immediately.
        compose.runOnIdle { notices.value = listOf(older) }
        first.assertDoesNotExist()
        second.assertDoesNotExist()
    }

    @Test
    fun leavingAConnectorScopeRetiresTheDisplayedAndWaitingReadNotices() {
        val announcements = PaneReadAnnouncements()
        val older = PaneReadNotice(1, ConnectorsR.string.connector_refresh_failed)
        val newer = PaneReadNotice(2, UiR.string.connector_accounts_failed)
        val notices = mutableStateOf(listOf(older, newer))
        val scope = mutableStateOf(0)
        compose.setContent {
            OkouTheme {
                key(scope.value) { ConnectorReadFeedbackHost(notices.value, announcements) }
            }
        }
        val first = compose.onNodeWithText(compose.activity.getString(older.message))
        val second = compose.onNodeWithText(compose.activity.getString(newer.message))
        first.assertIsDisplayed()
        second.assertDoesNotExist()

        compose.runOnIdle { scope.value++ }
        first.assertDoesNotExist()
        second.assertDoesNotExist()

        compose.runOnIdle { notices.value = listOf(newer.copy(order = 3)) }
        second.assertIsDisplayed()
    }

    @Test
    fun paneReadFeedbackQueuesNoticesGatedByInteractiveAndRetiresChildScopeWithoutDroppingParentRetain() {
        val announcements = PaneReadAnnouncements()
        val older = PaneReadNotice(1, ConnectorsR.string.connector_refresh_failed)
        val newer = PaneReadNotice(2, UiR.string.connector_accounts_failed)
        val notices = mutableStateOf(listOf(newer, older))
        val interactive = mutableStateOf(false)
        val childScope = mutableStateOf(0)
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides interactive.value) {
                    key(childScope.value) {
                        val snackbar =
                            rememberPaneReadFeedback(
                                announcements = announcements,
                                notices = notices.value,
                                retainOrders = null,
                            )
                        WorkspaceFeedbackHost(snackbar, Modifier, manageTimeout = false)
                    }
                }
            }
        }
        val first = compose.onNodeWithText(compose.activity.getString(older.message))
        val second = compose.onNodeWithText(compose.activity.getString(newer.message))
        first.assertDoesNotExist()
        second.assertDoesNotExist()

        compose.runOnIdle { interactive.value = true }
        first.assertIsDisplayed()
        second.assertDoesNotExist()

        compose.mainClock.advanceTimeBy(5_300)
        second.assertIsDisplayed()

        // Exiting the child scope retires displayed and waiting notices while preserving
        // any unrelated orders the parent still retains.
        compose.runOnIdle {
            announcements.dismiss(99L)
            announcements.retain(listOf(1L, 2L, 99L))
            notices.value = listOf(older.copy(order = 10), newer.copy(order = 11))
        }
        first.assertIsDisplayed()
        compose.runOnIdle { childScope.value++ }
        first.assertDoesNotExist()
        second.assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(announcements.contains(99L))
            assertTrue(announcements.contains(10L))
            assertTrue(announcements.contains(11L))
            assertFalse(announcements.contains(12L))
        }

        // A new round in the remounted scope still announces normally.
        compose.runOnIdle { notices.value = listOf(newer.copy(order = 12)) }
        second.assertIsDisplayed()
    }

    @Test
    fun nonInteractiveRememberPaneReadFeedbackDoesNotPruneDismissedOrders() {
        val announcements = PaneReadAnnouncements()
        announcements.dismiss(42L)
        val interactive = mutableStateOf(false)
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides interactive.value) {
                    val snackbar =
                        rememberPaneReadFeedback(
                            announcements = announcements,
                            notices = emptyList(),
                        )
                    WorkspaceFeedbackHost(snackbar, Modifier, manageTimeout = false)
                }
            }
        }
        compose.runOnIdle { assertTrue(announcements.contains(42L)) }
        compose.runOnIdle { interactive.value = true }
        compose.runOnIdle { assertFalse(announcements.contains(42L)) }
    }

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
                WorkflowState(
                    detail = detail,
                    connectionsFailure = firstFailure,
                ),
            )
        val route = mutableStateOf(WorkflowsRoute(id = detail.id, tab = WorkflowTab.Automations))
        val announcements = mutableStateOf(PaneReadAnnouncements())
        val observedSnackbars = mutableListOf<SnackbarHostState>()
        val positions = List(WorkflowTab.entries.size) { LazyListState() }
        compose.setContent {
            OkouTheme {
                WorkflowDetailHost(
                    model = null,
                    state = state.value,
                    workflowId = route.value.id,
                    tab = route.value.tab,
                    draftReturn = route.value.draftReturn,
                    onTab = { route.value = route.value.copy(tab = it) },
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
        compose.runOnIdle { route.value = route.value.copy(tab = WorkflowTab.Instructions) }
        compose.runOnIdle { assertTrue(announcements.value.contains(firstFailure.feedbackOrder)) }

        // Returning to Automations must not re-announce the retired round.
        compose.runOnIdle { route.value = route.value.copy(tab = WorkflowTab.Automations) }
        connectionError.assertDoesNotExist()

        // Replacing detailReadAnnouncements for the same route.id resets detailSnackbar and
        // replays.
        val firstSnackbar = observedSnackbars.last()
        compose.runOnIdle { announcements.value = PaneReadAnnouncements() }
        connectionError.assertIsDisplayed()
        assertNotSame(firstSnackbar, observedSnackbars.last())
    }
}

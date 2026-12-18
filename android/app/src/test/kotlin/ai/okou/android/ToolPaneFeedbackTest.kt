package ai.okou.android

import ai.okou.android.artifacts.ArtifactActionFeedback
import ai.okou.android.artifacts.ArtifactExportFeedback
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.connectors.ConnectorReadFeedbackHost
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R as ConnectorsR
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertFalse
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
}

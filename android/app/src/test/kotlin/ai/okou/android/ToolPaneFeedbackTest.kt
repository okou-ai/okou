package ai.okou.android

import ai.okou.android.artifacts.ArtifactActionFeedback
import ai.okou.android.artifacts.ArtifactExportFeedback
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.connectors.ConnectorReadFeedbackHost
import ai.okou.android.connectors.ConnectorReadNotice
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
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
    fun artifactLinkCopyFailurePreemptsSavedAndDoesNotRequeueIt() {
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
                    dismissSaved = { if (saved.value == it) saved.value = null },
                    copyResult = null,
                    dismissCopied = {},
                )
                ArtifactActionFeedback(snackbar)
            }
        }
        val savedMessage =
            compose.onNodeWithText(compose.activity.getString(R.string.artifact_saved))
        val failureMessage =
            compose.onNodeWithText(compose.activity.getString(R.string.artifact_link_copy_failed))
        savedMessage.assertIsDisplayed()

        compose.runOnIdle { failure.value = FeedbackReceipt(R.string.artifact_link_copy_failed) }
        failureMessage.assertIsDisplayed()
        savedMessage.assertDoesNotExist()
        compose.runOnIdle { snackbar.currentSnackbarData?.dismiss() }
        failureMessage.assertDoesNotExist()
        savedMessage.assertDoesNotExist()
    }

    @Test
    fun connectorPaneShowsBothEligibleReadRoundsInConfirmationOrder() {
        val announcements = PaneReadAnnouncements()
        val older = ConnectorReadNotice(1, R.string.connector_refresh_failed)
        val newer = ConnectorReadNotice(2, R.string.connector_accounts_failed)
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
        val older = ConnectorReadNotice(1, R.string.connector_refresh_failed)
        val newer = ConnectorReadNotice(2, R.string.connector_accounts_failed)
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

        compose.runOnIdle { notices.value = listOf(newer.copy(round = 3)) }
        second.assertIsDisplayed()
    }
}

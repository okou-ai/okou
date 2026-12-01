package ai.okou.android

import ai.okou.android.connectors.ConnectorsPage
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.rememberChatSearchState
import ai.okou.android.workflows.WorkflowReadAnnouncements
import ai.okou.android.workflows.WorkflowScreen
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class ColdStartDirectoryDetailTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun restoredConnectorDetailShowsBackAndLoadingBeforeWorkspaceAccess() {
        var failed by mutableStateOf(false)
        var closed = false
        compose.setContent {
            OkouTheme(false) {
                ConnectorsPage(
                    model = null,
                    listWidth = null,
                    actionsEnabled = false,
                    startupRecovery = if (failed) ({ Text("Workspace recovery") }) else null,
                    initialSlug = "github",
                    close = { closed = true },
                )
            }
        }

        val back = compose.onNodeWithContentDescription("Back")
        back.assertIsDisplayed().assertIsEnabled()
        val loading = compose.onNodeWithContentDescription("Loading connectors…")
        loading.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        loading.assertIsDisplayed()

        compose.runOnIdle { failed = true }
        compose.onNodeWithText("Workspace recovery").assertIsDisplayed()
        loading.assertDoesNotExist()
        back.performClick()
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test
    fun restoredWorkflowDetailShowsLoadingAndWorkspaceRecovery() {
        var route by mutableStateOf(WorkflowsRoute(mode = WorkflowsMode.Directory, id = "workflow"))
        var failed by mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                WorkflowScreen(
                    model = null,
                    state = null,
                    actionsEnabled = false,
                    startupRecovery = if (failed) ({ Text("Workspace recovery") }) else null,
                    route = route,
                    changeRoute = { route = it },
                    query = rememberChatSearchState(),
                    positions = emptyList(),
                    listWidth = null,
                    timezone = "UTC",
                    handoffPending = false,
                    createError = null,
                    useError = null,
                    readAnnouncements = remember { WorkflowReadAnnouncements() },
                    detailPaneFeedback = { _, _ -> },
                    onClose = {},
                    onCreate = {},
                    onUse = { _, _ -> },
                    onDraftFocusRestored = {},
                    onViewConnection = null,
                    connectionReturn = null,
                    onConnectionFocusRestored = {},
                    sourceChatAvailable = { false },
                    historyReturnFocus = remember { DirectoryReturnFocus() },
                    onOpenChat = { _, _ -> },
                )
            }
        }

        val back = compose.onNodeWithContentDescription("Back")
        back.assertIsDisplayed().assertIsEnabled()
        val use = compose.onNodeWithTag("workflow_use")
        use.assertIsDisplayed().assertIsNotEnabled()
        val loading = compose.onNodeWithTag("workflow_loading")
        loading.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        loading.assertIsDisplayed()

        compose.runOnIdle { failed = true }
        compose.onNodeWithText("Workspace recovery").assertIsDisplayed()
        loading.assertDoesNotExist()
        use.assertIsNotEnabled()
        back.performClick()
        compose.onNodeWithTag("workflow_directory").assertIsDisplayed()
    }
}

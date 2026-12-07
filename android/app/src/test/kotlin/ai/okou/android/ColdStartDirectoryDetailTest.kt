package ai.okou.android

import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.connectors.DirectConnectorDetailScreen
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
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
                DirectConnectorDetailScreen(
                    model = null,
                    slug = "github",
                    actionsEnabled = false,
                    startupRecovery = if (failed) ({ Text("Workspace recovery") }) else null,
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
        var failed by mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Workflows,
                    initialWorkflowId = "workflow",
                    actionsEnabled = false,
                    startupRecovery = if (failed) ({ Text("Workspace recovery") }) else null,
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

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideRestoredArtifactPreviewRendersSingleWorkspaceRecoveryAcrossHubTabs() {
        var failed by mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.All,
                    listWidth = 360,
                    initialArtifactId = "restored-artifact",
                    actionsEnabled = false,
                    startupRecovery = if (failed) ({ Text("Workspace recovery") }) else null,
                )
            }
        }

        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        compose.onNodeWithTag("artifact_preview_loading").assertIsDisplayed()

        compose.runOnIdle { failed = true }
        assertEquals(1, compose.onAllNodesWithText("Workspace recovery").fetchSemanticsNodes().size)
        compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()

        listOf(
                "search_type_Artifacts",
                "search_type_Workflows",
                "search_type_Connectors",
            )
            .forEach { tabTag ->
                compose.onNodeWithTag(tabTag).performScrollTo().performClick()
                assertEquals(
                    1,
                    compose.onAllNodesWithText("Workspace recovery").fetchSemanticsNodes().size,
                )
            }
    }
}

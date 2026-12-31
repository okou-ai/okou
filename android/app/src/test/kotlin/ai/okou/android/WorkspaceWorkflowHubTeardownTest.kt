package ai.okou.android

import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import org.junit.Test
import org.robolectric.annotation.Config

internal class WorkspaceWorkflowHubTeardownTest : WorkflowRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideSearchRetainsAWorkflowInItsDirectoryAndClearsItOnSwitchingAway() {
        app.gate.countDown()
        openSearch("elease")
        val title = app.fixture.releaseTitle
        awaitAnyMatch(hasText(title) and inTag("chat_search_results")).performClick()
        awaitTag("workflow_detail_title").assertTextContains(title)

        selectTab("Workflows")
        tag("search_type_Workflows").assertIsSelected()
        tag("chat_search_query").assertTextContains("elease")
        awaitTag("workflow_row_$WORKFLOW_RELEASE").assertIsSelected()
        tag("workflow_detail_title").assertTextContains(title)

        selectTab("Chats")
        tag("search_type_Chats").assertIsSelected()
        tag("chat_search_query").assertTextContains("elease")
        tag("workflow_detail_title").assertDoesNotExist()
        selectTab("Workflows")
        awaitTag("workflow_row_$WORKFLOW_RELEASE").assertIsNotSelected()
        tag("workflow_detail_title").assertDoesNotExist()
    }
}

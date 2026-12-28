package ai.okou.android

import ai.okou.android.entry.AppEntryAction
import ai.okou.android.entry.AppEntryRequest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.RuntimeEnvironment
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

    @Test
    fun searchDeepLinkWhileEditingWorkflowClearsStaleEditAndUnblocksSearch() {
        openEditInstructions()
        desc("Workflow instructions").performTextReplacement("Draft edit before search deep link.")
        val catalogReadsBeforeDeepLink = catalogReadCount()

        val request = AppEntryRequest(action = AppEntryAction.Search)
        compose.runOnIdle { app.appEntries.submit(request) }
        waitForTag("chat_search_query")
        assertEquals(catalogReadsBeforeDeepLink, catalogReadCount())
        tag("chat_search_query").assertIsEnabled().performTextInput("Personal")

        tag("search_type_Workflows").scrollAndClick()
        tag("search_type_Workflows").assertIsSelected()
        tag("search_type_All").scrollAndClick()
        tag("search_type_All").assertIsSelected()

        back()
        waitForTag("workspace_search_entry")
        tag("chat_search_query").assertDoesNotExist()
    }

    @Test
    fun workflowViewConnectionsRetainsDetailFilesAcrossConnectorDetour() {
        val fileName = "release-notes.md"
        val fileBody = "Verify Android release build before publishing."
        app.fixture.releaseFiles = mapOf(fileName to fileBody)

        openAutomations()
        waitFor("View connections")
        text("View connections").scrollAndClick()
        waitForTag("connector-detail")

        val detailGate = LatchGate()
        app.fixture.beforeReleaseDetailRead = { detailGate.hold() }
        try {
            releaseLatches(detailGate.release) {
                clickBack()
                waitForTag("workflow_detail_title")
                tag("workflow_tab_instructions").performClick()
                awaitAnyMatch(hasText(fileName) and isEnabled()).scrollAndClick()
                desc("File content").assertTextContains(fileBody)
            }
        } finally {
            app.fixture.beforeReleaseDetailRead = {}
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h840dp")
    fun wideSearchAfterUseInChatClearsWorkflowChatModeForReentryAndPhoneResize() {
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            openWorkflowDetail()
            val catalogReadsBeforeUse = catalogReadCount()
            tag("workflow_use").performClick()
            waitForTag("message_input")
            assertEquals(catalogReadsBeforeUse, catalogReadCount())

            tag("workspace_search_entry").performClick()
            tag("search_type_Workflows").scrollAndClick()
            waitForTag("workflow_row_$WORKFLOW_RELEASE")
            tag("workflow_detail_title").assertDoesNotExist()
            text("Select a workflow to see its details").assertIsDisplayed()
            tag("workflow_row_$WORKFLOW_RELEASE").assertIsNotSelected()
            tag("workflow_row_$WORKFLOW_RELEASE").performClick()
            waitForTag("workflow_detail_title")
            tag("workflow_row_$WORKFLOW_RELEASE").assertIsSelected()

            // System Back exits the workflow editor instead of jumping Search to All.
            text("Edit instructions").performClick()
            desc("Workflow instructions").assertIsEnabled()
            back()
            waitForTag("workflow_detail_title")
            tag("search_type_Workflows").assertIsSelected()

            // Re-entering Search after Use in chat and resizing to phone still opens detail.
            tag("workflow_use").performClick()
            waitForTag("message_input")
            tag("workspace_search_entry").performClick()
            tag("search_type_Workflows").scrollAndClick()
            waitForTag("workflow_row_$WORKFLOW_RELEASE")
            tag("workflow_detail_title").assertDoesNotExist()
            text("Select a workflow to see its details").assertIsDisplayed()
            tag("workflow_row_$WORKFLOW_RELEASE").assertIsNotSelected()

            RuntimeEnvironment.setQualifiers("en-rUS-w412dp-h840dp")
            compose.activityRule.scenario.recreate()
            waitForTag("workflow_row_$WORKFLOW_RELEASE")
            tag("workflow_row_$WORKFLOW_RELEASE").performClick()
            waitForTag("workflow_detail_title")
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    private fun catalogReadCount(): Int =
        app.fixture.requests.count {
            it.method == "GET" && it.requestUrl?.encodedPath == "/api/workflows"
        }
}

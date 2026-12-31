package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkflowPaneRootTest : WorkflowRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w1120dp-h800dp-night")
    fun emptyAutomationsPageSurvivesRecreationInTheDetailPane() {
        interceptPath("/api/chat-threads/$CHAT_PERSONAL/workflow-automations") { _, _ ->
            "[]".toJsonResponse()
        }
        awaitText("Personal chat").performClick()
        awaitAnyMatch(hasContentDescription("Chat actions")).performClick()
        inMenu("Automations").clickAndExpect { awaitText("No automations yet").assertIsDisplayed() }
        compose.activityRule.scenario.recreate()
        awaitText("No automations yet").assertIsDisplayed()
        back()
        awaitAnyMatch(hasContentDescription("Chat actions")).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1120dp-h800dp")
    fun closingSearchWithASelectedWorkflowRestoresHomeAfterRecreation() {
        app.gate.countDown()
        openSearch("launch")
        awaitText(app.fixture.releaseTitle).clickAndExpect { waitForTag("workflow_detail_title") }
        compose.runWithManualClock {
            node(hasContentDescription("Back") and inTag("chat_search")).performClick()
            advance(48)
            compose.activityRule.scenario.recreate()
        }
        waitForTag("workspace_search_entry")
        tag("workflow_detail_title").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w800dp-h720dp")
    fun directoryNewLabelAlignsWithTheCappedSearchField() {
        app.gate.countDown()
        openWorkflowsHub()
        val searchBar = tag("chat_search_bar").bounds()
        assertEquals(720.dp - 32.dp - 48.dp - 8.dp, searchBar.width)
        assertEquals(searchBar.right, unmergedText("New").bounds().right)
    }

    @Test
    fun shortAutomationEditorKeepsTheDraftActionsAndRefreshFeedbackReachable() =
        withWindowEnvironment {
            openAddAutomation(WORKFLOW_SHARED)
            selectGmailTrigger()
            val subject = desc("Subject contains")
            subject.performScrollTo().performTextReplacement("Release summary")
            waitFor("View connections")
            resizeWindow("en-rUS-w360dp-h230dp", 2f)
            val fields = awaitTag("workflow_editor_fields").bounds()
            assertTrue("Editor viewport: ${fields.height}", fields.height >= 48.dp)
            subject.scrollAndAssertDisplayed().assertTextContains("Release summary")
            text("View connections").scrollAndAssertDisplayed().assertIsEnabled()
            val save = tag("workflow_save")
            val saveBounds = save.scrollAndAssertDisplayed().assertIsNotEnabled().bounds()
            interceptPath("/api/connectors/connected") { _, _ -> httpStatusResponse(400) }
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            val feedback = "Couldn’t refresh. Showing the last loaded data."
            awaitText(feedback).assertIsDisplayed()
            assertEquals(saveBounds, save.bounds())
            desc("Dismiss").assertDoesNotExist()
            advanceAndExpect(5_500L) { text(feedback).assertDoesNotExist() }
            assertEquals(saveBounds, save.assertIsDisplayed().assertIsNotEnabled().bounds())
        }
}

package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

class SkillsRootApplication : WorkflowRootApplication() {
    override fun onCreate() {
        super.onCreate()
        fixture.chats.interceptCommandPath("/api/feature-switches/enabled", "GET") {
            """{"enabled":["workflowAsSkills"]}""".toJsonResponse()
        }
    }
}

internal class WorkflowRootTest : WorkflowRootTestFixture() {
    @Test
    @Config(application = SkillsRootApplication::class)
    fun skillsOpenTheSameSavedCommandFromWorkspaceSearch() {
        openHubWithCatalog()
        awaitAnyMatch(hasTestTag("search_type_Workflows") and hasText("Skills"))
        tag("workflow_row_$WORKFLOW_RELEASE").performClick()
        waitForTag("workflow_detail_title")
        awaitText("Skill instructions").assertIsDisplayed()
        tag("workflow_use").assertEnabledAndClick()
        awaitTag("message_input").assertTextContains("/release-review Keep my existing draft")
    }

    @Test
    fun openSharedDetailTracksTheCurrentCommandWhileManagementDataStaysCached() {
        openWorkflowDetail(WORKFLOW_SHARED)
        val use = tag("workflow_use").assertIsEnabled()
        refreshCommand(WORKFLOW_RELEASE, "release-follow-up", "Private follow-up")
        awaitText("Command unavailable")
        use.assertIsNotEnabled()
        tag("workflow_detail_title").assertTextContains(app.fixture.sharedTitle)
        refreshCommand(WORKFLOW_SHARED, "release-follow-up", "Updated follow-up")
        awaitAnyMatch(hasTestTag("workflow_detail_title") and hasText("Updated follow-up"))
        use.assertEnabledAndClick()
        awaitTag("message_input").assertTextContains("/release-follow-up Keep my existing draft")
    }

    @Test
    fun blankWorkflowNameUsesTheCommandWithoutRenamingOnPurposeSave() {
        val blankTitle = "   "
        val command = "release-review"
        app.fixture.releaseTitle = blankTitle
        openHubWithCatalog()
        tag("chat_search_query").performTextInput("/$command")
        text(command).assertDisplayedAndClick()
        awaitTag("workflow_detail_title").assertTextContains(command)
        tag("workflow_use").assertIsEnabled()
        text("Edit instructions").performClick()
        desc("Display name").assertTextContains(command)
        val updatedPurpose = "Review the final launch assets."
        desc("Purpose").performTextReplacement(updatedPurpose)
        tag("workflow_save").assertEnabledAndClick()
        awaitTag("workflow_detail_title").assertTextContains(command)
        awaitText(updatedPurpose).assertIsDisplayed()
        assertEquals(
            setOf("description"),
            requestJson("PATCH") { it == "/api/workflows/$WORKFLOW_RELEASE" }.keys,
        )
        assertEquals(blankTitle, app.fixture.releaseTitle)
    }

    @Test
    @KeyboardInput
    fun compactWorkflowBackRestoresTheActivatedDirectoryRow() {
        openHubWithCatalog()
        val row = tag("workflow_row_$WORKFLOW_RELEASE")
        row.pressEnter()
        waitForTag("workflow_detail_title")
        compose.pressBackAndExpect { row.assertDisplayedAndFocused() }
    }

    @Test
    @KeyboardInput
    fun emptyWorkflowScopeReturnsFocusToTheFilter() {
        mapCatalog { catalog ->
            catalog.filter { it["id"]?.jsonPrimitive?.content == WORKFLOW_RELEASE }
        }
        openHubWithCatalog()
        selectScope("Workspace shared")
        waitFor("No workflows in this scope")
        text("Show all").pressEnter()
        tag("workflow_scope_filter").assertIsFocused()
        assertScopeState("All")
        tag("workflow_row_$WORKFLOW_RELEASE").assertIsDisplayed()
    }

    @Test
    @KeyboardInput
    fun failedDraftReadKeepsFocusOnTheTabTheUserMovedTo() {
        app.gate.signalAndAwait { waitFor("Personal chat") }
        openWorkflowDetail()
        app.fixture.disconnectDraftRead = true
        val use = tag("workflow_use")
        val automations = tag("workflow_tab_automations")
        val bounds = use.bounds()
        withGate({ app.fixture.beforeDraftRead = it }) { requested ->
            use.pressEnter()
            waitIdle { requested.count == 0L }
            assertEquals(bounds, use.assertIsNotEnabled().assertIsFocused().bounds())
            automations.focus().assertIsFocused()
        }
        compose.waitForRetryError(app.getString(R.string.workflow_draft_unavailable))
        use.assertIsEnabled()
        automations.assertIsFocused()
    }
}

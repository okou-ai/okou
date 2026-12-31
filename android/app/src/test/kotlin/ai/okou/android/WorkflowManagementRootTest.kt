package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.feature.workflows.R as WorkflowsR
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

internal class WorkflowManagementRootTest : WorkflowRootTestFixture() {
    @Test
    fun choosingAnImportProviderIsLocalAndReopeningStartsFresh() {
        openHubWithCatalog(waitLabel = "Release checklist")
        text("Import skills").performClick()
        text("Codex").performClick().assertIsSelected()
        text("Copy instructions").assertIsEnabled()
        text("Close").clickAndExpect { text("Copy instructions").assertDoesNotExist() }
        text("Import skills").clickAndExpect { text("Claude Code").assertIsSelected() }
        text("Close").clickAndExpect { assertEquals(0, requestCount("/api/skill-import/sessions")) }
        tag("workflow_create").assertIsEnabled()
    }

    @Test
    @Config(shadows = [NoOpMagnifierShadow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun addingTextAtAnExistingPathWaitsForExplicitReplacement() {
        val path = "release notes.txt"
        app.fixture.releaseFiles = mapOf(path to "old")
        openWorkflowDetail()
        text("Add file").scrollAndClick()
        inMenu("New").performClick()
        // The single-line field displays this pasted CRLF as one space.
        desc("Relative path").performTextInput("release\r\nnotes.txt")
        desc("File content").performTextInput("new")
        tag("workflow_save").assertEnabledAndClick()
        assertDisplayed("Replace existing file?")
        val original =
            unmergedNode(hasText("old") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        original.assertTextColor(colors.onSurfaceVariant)
        val point = original.textLayoutResult().getBoundingBox(1).center
        original.performTouchInput { longClick(point) }
        original.assertTextColor(colors.onSurfaceVariant)
        val highlight = OkouLightColors.textSelection.backgroundColor
        assertTrue(original.pixels().containsColor(highlight))
        original.performTouchInput { click(point) }
        original.assertTextColor(colors.onSurfaceVariant)
        assertFalse(original.pixels().containsColor(highlight))
        app.fixture.releaseFiles = mapOf(path to "two")
        text("Replace").performClick()
        awaitText(str(WorkflowsR.string.workflow_write_conflict)).assertIsDisplayed()
        tag("workflow_save").assertEnabledAndClick()
        node(hasText("two") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        node(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        desc("File content").assertTextContains("new")
        assertEquals("two", app.fixture.releaseFiles[path])
        tag("workflow_save").assertEnabledAndClick()
        text("Replace").clickAndExpect { awaitTag("workflow_detail_title") }
        assertEquals(mapOf(path to "new"), app.fixture.releaseFiles)
        awaitAnyMatch(hasText(path) and isEnabled()).scrollAndClick()
        desc("File content").assertTextContains("new")
    }

    @Test
    fun failedWorkflowDeletionReportsTheErrorWhenRefreshRenamesTheWorkflow() {
        openWorkflowDetail()
        val fixture = app.fixture
        val renamed = "Weekly payroll"
        fixture.chats.interceptCommandPath("/api/workflows/$WORKFLOW_RELEASE", "DELETE") {
            fixture.releaseTitle = renamed
            errorResponse("CONFLICT", "Workflow changed", 409)
        }
        desc("Actions for Release checklist").performClick()
        inMenu("Delete workflow").clickAndExpect { text("Delete").assertIsEnabled() }
        text("Delete").performClick()

        awaitAnyMatch(hasTestTag("workflow_detail_title") and hasText(renamed))
        text("Delete").assertDoesNotExist()
        val failure = str(WorkflowsR.string.workflow_change_failed)
        awaitAnyMatch(hasText(failure) and !hasAnyAncestor(isDialog())).assertIsDisplayed()
        desc("Actions for $renamed").performClick()
        inMenu("Delete workflow").clickAndExpect { text("Delete").assertIsEnabled() }
        text(failure).assertDoesNotExist()
    }

    @Test
    fun ownersCanReviewSharingAndCancelWorkflowDeletion() {
        openWorkflowDetail()
        desc("Actions for Release checklist").performClick()
        clickThrough(inMenu("Sharing"), text("Workspace members can edit"))
        text("Save").assertIsEnabled()
        clickThrough(text("Cancel"), desc("Actions for Release checklist"))
        inMenu("Delete workflow").clickAndExpect { text("Delete").assertIsEnabled() }
        text("Cancel").performClick()
        tag("workflow_detail_title").assertTextContains("Release checklist")
    }
}

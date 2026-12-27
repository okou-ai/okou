package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.feature.workflows.R as WorkflowsR
import android.app.Activity
import android.content.Intent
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
import org.robolectric.Shadows.shadowOf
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
    fun importExplainsAMissingPickerOrUnreadableTextThenOpensTheChosenFile() {
        openWorkflowDetail()
        val failure = str(WorkflowsR.string.workflow_file_failed)
        fun chooseFile() {
            text("Add file").scrollAndClick()
            inMenu("Choose file").performClick()
        }
        fun pick(bytes: ByteArray) {
            chooseFile()
            val uri =
                registerTestContentProvider(
                    context = app,
                    authority = "com.external.workflow",
                    path = "notes",
                    displayName = "notes.txt",
                    mimeType = "text/plain",
                    bytes = bytes,
                    contentResolver = compose.activity.contentResolver,
                )
            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, launch.intent.action)
            compose.activityRule.scenario.onActivity {
                val handled =
                    it.activityResultRegistry.dispatchResult(
                        launch.requestCode,
                        Activity.RESULT_OK,
                        Intent().setData(uri),
                    )
                assertTrue(handled)
            }
        }
        withCheckedActivities(app) {
            chooseFile()
            awaitText(failure)
        }
        pick(byteArrayOf(-1))
        awaitText(failure)
        pick("Release steps".encodeToByteArray())
        awaitAnyMatch(hasContentDescription("Relative path")).assertTextContains("notes.txt")
        desc("File content").assertTextContains("Release steps")
        tag("workflow_save").assertIsEnabled()
    }

    @Test
    fun renamingAWorkflowShowsASameSizeAttachmentChangeFromAnotherEditor() {
        val path = "notes.txt"
        app.fixture.releaseFiles = mapOf(path to "old")
        openEditInstructions()
        desc("Display name").performTextReplacement("Renamed checklist")
        app.fixture.releaseFiles = mapOf(path to "new")
        tag("workflow_save").assertEnabledAndClick()
        awaitTag("workflow_detail_title").assertTextContains("Renamed checklist")
        awaitAnyMatch(hasText(path) and isEnabled()).scrollAndClick()
        desc("File content").assertTextContains("new")
    }

    @Test
    fun editingOneAttachmentKeepsSiblingsAndShowsALaterServerEdit() {
        val fixture = app.fixture
        val path = "docs/checks.md"
        fixture.releaseFiles = mapOf(path to "Review the notes", "template.txt" to "Summary")
        openWorkflowDetail()
        text(path).scrollAndClick()
        val field = desc("File content")
        field.assertTextContains("Review the notes").performTextReplacement("Review the changes")
        // Another client edits the same path between the PATCH and the detail refresh.
        fixture.beforeReleaseDetailRead = {
            val files = fixture.releaseFiles
            if (files[path] == "Review the changes")
                fixture.releaseFiles = files + (path to "Later server edit")
        }
        tag("workflow_save").assertEnabledAndClick()
        waitForTag("workflow_detail_title")
        awaitAnyMatch(hasText(path) and isEnabled()).scrollAndClick()
        val expected = mapOf(path to "Later server edit", "template.txt" to "Summary")
        assertEquals(expected, fixture.releaseFiles)
        field.assertTextContains("Later server edit")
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

package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
import android.os.*
import android.view.*
import android.webkit.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.math.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.*
import org.robolectric.annotation.*

internal class ArtifactCatalogRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun touchBackFromAnArtifactKeepsTheDirectorySearchUnfocused() {
        val fixture = installAndOpen(HUB, awaitItem = { it.summary.title })
        text(fixture.summary.title).clickAndExpect { awaitPreview(fixture.summary.title) }
        backToArtifacts()
        text(fixture.summary.title).assertIsDisplayed().assertIsNotFocused()
        tag("search_type_Artifacts").assertIsSelected().assertIsNotFocused()
        tag("chat_search_query").assertIsNotFocused()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun catalogBackKeepsFindWithoutReplayingKeyboardFocus() {
        installAndOpen(CHAT, awaitItem = { "Native history reply" })
        openChatAction("Find messages")
        val query = tag("conversation_find_query")
        query.assertIsFocused().performTextReplacement("Native history")
        waitExists(hasFindMatchCount(1))
        openArtifactsHub()
        assertToolbarButtonSize("Back")
        leaveArtifactsHub()
        query.assertTextContains("Native history").assertIsNotFocused()
        waitExists(hasFindMatchCount(1))
        val result = text("Native history reply")
        result.clickAndExpect { waitTag("conversation_find_hit") }
        clickBackAndExpect { waitExists(hasFindMatchCount(1)) }
        result.assertIsFocused()
        openArtifactsHub()
        leaveArtifactsHub()
        query.assertTextContains("Native history").assertIsNotFocused()
        waitExists(hasFindMatchCount(1))
        result.assertIsNotFocused()
    }

    private fun checkSaveFileAction(enabled: Boolean? = null, close: Boolean = false) {
        awaitFileAction("Save file")
        when (enabled) {
            true -> text("Save file").assertIsEnabled()
            false -> text("Save file").assertIsNotEnabled()
            null -> text("Save file").assertIsDisplayed()
        }
        if (close) closeArtifactActions()
    }

    private fun saveChecklist(
        fixture: ArtifactApiFixture,
        openDestination: () -> OutputStream,
    ): Unit = compose.runOnIdle { artifactModel.save(fixture.checklist.id, openDestination) }

    private fun ByteArrayOutputStream.assertChecklistSaved(fixture: ArtifactApiFixture) =
        assertEquals(fixture.checklistBody, toString(Charsets.UTF_8.name()))

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideFiltersKeepThePreviewAndDownloadRechecksTheGrant() {
        val fixture = installAndOpen(HUB, awaitItem = { it.image.title })
        text(fixture.checklist.title).clickAndExpect { awaitFileAction("Save file") }
        closeArtifactActions()
        val previewTitle = tag("artifact_preview_title").assertTextEquals(fixture.checklist.title)
        selectArtifactFilter("Images")
        assertArtifactFilterSelected("Images")
        waitGone(row(fixture.checklist.title))
        awaitMatch(row(fixture.image.title)).assertIsDisplayed()
        previewTitle.assertTextEquals(fixture.checklist.title).assertIsDisplayed()
        checkSaveFileAction(close = true)
        val model = artifactModel
        fun awaitSaveResult(result: ArtifactSaveResult) {
            val expected = fixture.checklist.id to result
            // Deliver the network result before asking Compose to synchronize the UI.
            waitMainIdle { model.saveResult.value == expected }
        }
        val saved = ByteArrayOutputStream()
        saveChecklist(fixture) { saved }
        awaitSaveResult(ArtifactSaveResult.Saved)
        assertDisplayed("File saved")
        saved.assertChecklistSaved(fixture)
        fixture.downloadGranted = false
        saveChecklist(fixture) { error("Denied save opened the destination") }
        awaitSaveResult(ArtifactSaveResult.Denied)
        assertDisplayedWithout("Download access is unavailable.", "Save file")
        assertEquals(2, fixture.requestedDownloads.size)
    }

    @Test
    fun saveRetriesTheGrantButDoesNotReplayADestinationWrite() {
        val grantAttempts = AtomicInteger()
        val fixture = installAndOpen(HUB, clickItem = { it.checklist.title })
        interceptPath("/api/artifact-references/checklist1.md/download") { req, respond ->
            if (grantAttempts.incrementAndGet() <= 2) httpStatusResponse(503, "0") else respond(req)
        }
        awaitFileAction("Save file")
        closeArtifactActions()
        val saved = ByteArrayOutputStream()
        val destinationAttempts = AtomicInteger()
        saveChecklist(fixture) {
            destinationAttempts.incrementAndGet()
            saved
        }
        awaitText("File saved")
        assertEquals(3, grantAttempts.get())
        assertEquals(1, destinationAttempts.get())
        saved.assertChecklistSaved(fixture)
        saveChecklist(fixture) {
            destinationAttempts.incrementAndGet()
            throw IOException("Document provider failed after being invoked")
        }
        awaitText("Couldn’t save the file.")
        checkSaveFileAction(enabled = true)
        assertEquals(4, grantAttempts.get())
        assertEquals(2, destinationAttempts.get())
    }

    @Test
    fun workspaceCatalogHandlesPickerCancellationAfterLeavingThePreview() {
        val fixture = installAndOpen(HUB)
        cancelSaveAfterLeavingPreview(fixture.checklist.title, "Back to artifacts")
        assertTrue(fixture.requestedDownloads.isEmpty())
    }

    @Test
    fun chatResourcesHandlesPickerCancellationAfterLeavingThePreview() {
        val fixture = installAndOpen(RESOURCES)
        cancelSaveAfterLeavingPreview(fixture.checklist.title, "Back to chat resources")
        assertTrue(fixture.requestedDownloads.isEmpty())
    }
}

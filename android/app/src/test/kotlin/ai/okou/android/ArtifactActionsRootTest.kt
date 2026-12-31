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

@Config(qualifiers = "en-rUS-w411dp-h850dp")
internal class ArtifactActionsRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun syncedFavoritesDropRemovedTargetsAndAcceptRemoteChangesInTheOpenWorkspace() {
        val api =
            installAndOpen(HUB, filter = "Favorites") {
                syncFavorites = true
                favoriteIds = setOf(checklist.id)
            }
        awaitText(api.checklist.title)

        api.removedCatalogIds = setOf(api.checklist.id)
        api.favoriteIds = setOf(api.checklist.id, api.summary.id)
        realtime.invalidate()
        awaitText(api.summary.title)
        assertMissing(api.checklist.title, "Unavailable")

        actionsFor(api.summary.title)
        clickAfter("Remove from favorites")
        awaitText("No favorites yet")
        assertEquals(setOf(api.checklist.id), api.favoriteIds)
    }

    @Test
    fun editorCanFavoriteFromResourcesAndRemoveFromTheDirectoryWithoutOwnerControls() {
        val api = installAndOpen(RESOURCES) { editorIds = setOf(checklist.id) }
        actionsFor(api.checklist.title)
        awaitText("Add to favorites")
        assertMissing("Delete")
        text("Add to favorites").performClick()
        waitMainIdle("favorite confirmed") { api.checklist.id in api.favoriteIds }
        waitExists(row(api.checklist.title) and hasContentDescription("Favorites"))
        back()
        back()
        openArtifactsHub()
        selectArtifactFilter("Favorites")
        actionsFor(api.checklist.title)
        awaitText("Remove from favorites")
        assertMissing("Delete")
        text("Remove from favorites").clickAndExpect { awaitText("No favorites yet") }
        assertFalse(api.checklist.id in api.removedCatalogIds)
    }

    @Test
    fun ownerDeletionRequiresConfirmationAndKeepsTheUnavailableRelation() {
        val api = installAndOpen(HUB) { favoriteIds = setOf(site.id) }
        actionsFor(api.site.title)
        clickAfter("Delete")
        awaitText("“${api.site.title}” and all its published versions will go offline.")
        text("Cancel").clickAndExpect { waitTextGone("Delete artifact?") }
        actionsFor(api.site.title)
        clickAfter("Delete")
        awaitText("Delete artifact?")
        assertTrue(api.removedCatalogIds.isEmpty())
        text("Delete").clickAndExpect { waitTextGone(api.site.title) }
        selectArtifactFilter("Favorites")
        actionsFor("Unavailable")
        assertMissing(api.site.title, "Delete")
        clickAfter("Remove from favorites")
        awaitText("No favorites yet")
        assertTrue(api.favoriteIds.isEmpty())
    }

    @Test
    fun sharedFavoriteShowsTheFileWithoutGrantingExportOrManagement() {
        val api =
            installAndOpen(HUB, filter = "Favorites") {
                favoriteIds = setOf(checklist.id)
                editorIds = setOf(checklist.id)
            }
        clickAfter(api.checklist.title)
        awaitText("Check the release notes", partial = true)
        openArtifactActions()
        awaitText("Remove from favorites")
        assertMissing("Save file", "Share file", "Manage access", "Delete")
    }

    @Test
    fun favoritePreviewKeepsFailedDeleteOpenAndReturnsToTheDirectoryOnRetry() {
        val api = installAndOpen(HUB, filter = "Favorites") { favoriteIds = setOf(checklist.id) }
        failPath("/api/artifacts/catalog/${api.checklist.id}", 403, oneShot = true)
        app.fixture.interceptCommandPath("/api/artifacts/${api.checklist.id}/visibility") {
            """{"artifactId":"${api.checklist.id}","kind":"file","visibility":"private","ownerUrl":"https://app.okou.ai/artifacts/checklist1.md","shareUrl":null,"shortUrl":null,"organization":{"id":"org","name":"Launch team"}}"""
                .toJsonResponse()
        }
        clickAfter(api.checklist.title)
        awaitText("Check the release notes", partial = true)
        openArtifactActions()
        awaitText("Remove from favorites")
        text("Save file").assertIsEnabled()
        desc("Share file").assertExists()
        awaitText("Manage access")
        text("Delete").scrollAndClick()
        awaitText("Delete artifact?")
        text("Delete").clickAndExpect { awaitText("Couldn’t delete artifact.") }
        assertTrue(api.removedCatalogIds.isEmpty())
        text("Delete").assertIsEnabled().clickAndExpect { awaitText("Unavailable") }
        assertArtifactFilterSelected("Favorites")
        assertMissing(api.checklist.title, "Delete artifact?")
        assertTrue(api.checklist.id in api.removedCatalogIds)
    }
}

package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.*
import android.os.*
import android.view.*
import android.webkit.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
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

@Config(qualifiers = "en-rUS-w1180dp-h820dp")
internal class ArtifactSearchCatalogRootTest : ArtifactCatalogRootTestFixture() {
    /** The heading of the artifacts among all results, which carries their count. */
    private val artifactsHeading = hasText("Artifacts") and inTag("chat_search_results")

    private fun findSummary(): ArtifactApiFixture {
        val fixture = installAndOpen()
        openWorkspaceSearch("summary")
        awaitText(fixture.summary.title)
        waitExists(artifactsHeading and stateDesc("Results: 1"))
        return fixture
    }

    private fun denyCatalog() = failPath("/api/artifacts/catalog", 403)

    private fun assertNoArtifactCount() = node(artifactsHeading).assertDoesNotExist()

    private fun assertArtifactAccessLost() {
        assertNoArtifactCount()
        val results = ready.search.results.value
        assertEquals(SearchRead.AccessLost, results.artifacts)
        assertNull(results.artifactsReadStartedAt)
        val directory = artifactModel.observeCatalog(ArtifactQuery(keyword = "summary")).value
        for (catalog in listOf(directory, chatCatalog.value)) {
            assertEquals(ArtifactCatalogFailure.Denied, catalog.failedRead)
            assertNull(catalog.page)
            assertNull(catalog.reading)
        }
    }

    @Test
    fun returningToAllAfterDirectoryRemovalRechecksTheSameKeyword() {
        val fixture = findSummary()
        fixture.removedCatalogIds = setOf(fixture.summary.id)
        selectTab("Artifacts")
        awaitText("No matching artifacts")
        assertNoArtifactCount()
        selectTab("All")
        waitExists(hasText("No results"))
        assertNoArtifactCount()
        text(fixture.summary.title).assertDoesNotExist()
    }

    @Test
    fun directoryDenialWithdrawsTheAllCountBeforeReturningAndAllowsRecovery() {
        val fixture = findSummary()
        val respond = denyCatalog()
        selectTab("Artifacts")
        awaitText("You don’t have access to this artifact catalog")
        assertArtifactAccessLost()
        app.fixture.commandResponse = respond
        selectTab("All")
        awaitText(fixture.summary.title)
        waitExists(artifactsHeading and stateDesc("Results: 1"))
    }

    @Test
    fun allDenialWithdrawsTheRetainedDirectoryAndChatCatalogs() {
        val fixture = findSummary()
        selectTab("Artifacts")
        waitExists(row(fixture.summary.title))
        denyCatalog()
        selectTab("All")
        val matcher =
            hasText(app.getString(UiR.string.chat_list_first_load_failed)) and
                inTag("chat_search_results")
        waitExists(matcher)
        assertArtifactAccessLost()
    }

    @Test
    @KeyboardInput
    fun recreatedArtifactHubReturnsKeyboardFocusToWorkspaceSearch() {
        installAndOpen()
        val entry = tag("workspace_search_entry")
        entry.focus().assertIsFocused().press(Key.Enter)
        val category = selectTab("Artifacts").assertIsSelected()
        recreate()
        category.assertIsDisplayed().assertIsSelected()
        val back = node(hasContentDescription("Back") and inTag("chat_search"))
        back.clickAndExpect { tag("search_type_All").assertIsSelected().assertIsFocused() }
        back.clickAndExpect { entry.assertDisplayedAndFocused() }
    }

    @Test
    @KeyboardInput
    fun catalogDenialClosesThePreviewWithoutRereadingItsOpeningSearch() {
        openImageFromLaunchSearch()
        val openingReads = AtomicInteger()
        interceptPath("/api/artifacts/catalog") { req, _ ->
            if (req.requestUrl?.queryParameter("keyword") == "launch")
                openingReads.incrementAndGet()
            httpStatusResponse(403)
        }
        resumeArtifactRoute()
        waitGone(hasTestTag("artifact_image_toolbar"))
        tag("chat_search_query").assertTextContains("checklist")
        val actual =
            artifactModel.observeCatalog(ArtifactQuery(keyword = "checklist")).value.failedRead
        assertEquals(ArtifactCatalogFailure.Denied, actual)
        assertEquals(0, openingReads.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h520dp")
    fun reopeningHubAndChangingSearchKeywordResetDirectoryScrollPosition() {
        val fixture = installAndOpen(HUB, extraFiles = 20, awaitItem = { it.checklist.title })
        val deepRow = row("Launch reference 18")
        tag("artifact_list").performScrollToNode(deepRow)
        assertDisplayedWithout(node(deepRow), text(fixture.checklist.title))
        selectTab("All")
        tag("chat_search_query").performTextReplacement("launch")
        selectTab("Artifacts")
        awaitText(fixture.summary.title)
        node(row(fixture.summary.title)).assertIsDisplayed()
        tag("artifact_list").performScrollToNode(deepRow)
        node(deepRow).assertIsDisplayed()
        clickBackAndExpect { tag("search_type_All").assertIsSelected() }
        clickBackAndExpect { tag("chat_search").assertDoesNotExist() }
        openArtifactsHub()
        awaitText(fixture.checklist.title)
        node(row(fixture.checklist.title)).assertIsDisplayed()
    }

    private fun openImageFromLaunchSearch(): ArtifactApiFixture {
        val fixture = installAndOpen(HUB)
        val query = search("launch")
        awaitAnyMatch(hasText(fixture.image.title)).focus().press(Key.Enter)
        waitTag("artifact_image_toolbar")
        query.replaceTextAndExpect("checklist") { awaitText(fixture.checklist.title) }
        return fixture
    }
}

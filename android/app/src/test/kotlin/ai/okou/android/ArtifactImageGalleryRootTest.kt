package ai.okou.android

import ai.okou.android.artifacts.ArtifactContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h850dp", application = ChatListApplication::class)
internal class ArtifactImageGalleryRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun catalogStartsAtTheTappedImageAndReturnsThereAfterPaging() {
        val fixture = installGallery()
        compose.onNodeWithContentDescription("Artifacts").performClick()
        compose.onNodeWithText("Images").performClick()
        awaitText(fixture.image.title)
        compose.onNodeWithText(fixture.image.title).performClick()
        awaitPage(2, 3, fixture.image.title)
        pageRight()
        awaitPage(3, 3, fixture.galleryImages.last().title)
        compose.onNodeWithContentDescription("Image actions").performClick()
        awaitText("View source conversation")
        compose.onNodeWithText("View source conversation").performClick()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        awaitPage(3, 3, fixture.galleryImages.last().title)
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        compose.onNodeWithText(fixture.image.title).assertIsDisplayed()
    }

    @Test
    fun chatResourcesUsesOnlyItsLoadedResults() {
        val fixture = installGallery()
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        compose.onNodeWithContentDescription("Chat actions").performClick()
        awaitText("Chat resources")
        compose.onNodeWithText("Chat resources").performClick()
        val (first, last) = fixture.galleryImages
        awaitText(first.title)
        compose.onNodeWithText(first.title).performClick()
        awaitPage(4, 6, first.title, "Item")
        pageRight()
        compose.waitUntilExactlyOneExists(hasContentDescription("Item 5 of 6"), 8_000)
        awaitText(fixture.slides.title)
        pageRight()
        awaitPage(6, 6, last.title, "Item")
        compose.onNodeWithContentDescription("Back to chat resources").performClick()
        compose.onNodeWithText(first.title).assertIsDisplayed()
    }

    @Test
    fun chatResourcesRestoresFocusToTheNextArtifactWhenTheOpeningRowWasRemoved() {
        val fixture = installGallery()
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        compose.onNodeWithContentDescription("Chat actions").performClick()
        awaitText("Chat resources")
        compose.onNodeWithText("Chat resources").performClick()
        val opened = fixture.galleryImages.first()
        awaitText(opened.title)
        compose.onNodeWithText(opened.title).performClick()
        awaitPage(4, 6, opened.title, "Item")

        fixture.removedCatalogIds = setOf(opened.id)
        resumeArtifactRoute()
        val model = ready.chatArtifacts
        compose.waitUntil(8_000) {
            compose.runOnIdle { model.state.value.page?.items?.none { it.id == opened.id } == true }
        }
        compose.onNodeWithContentDescription("Back to chat resources").performClick()

        compose.onNodeWithText(opened.title).assertDoesNotExist()
        compose.onNodeWithText(fixture.slides.title).assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun searchKeepsTheQueryAndResultScopeAfterPaging() {
        val fixture = installGallery()
        compose.onNodeWithContentDescription("Search workspace").performClick()
        val scope = compose.onNodeWithTag("search_type_Artifacts")
        val query = compose.onNodeWithTag("chat_search_query")
        scope.performClick()
        query.performTextReplacement("Launch")
        val first = fixture.galleryImages.first()
        awaitText(first.title)
        compose.onNodeWithText(first.title).performClick()
        awaitPage(3, 5, first.title, "Item")
        pageRight()
        compose.waitUntilExactlyOneExists(hasContentDescription("Item 4 of 5"), 8_000)
        awaitText(fixture.slides.title)
        pageRight()
        awaitPage(5, 5, fixture.image.title, "Item")
        compose.onNodeWithContentDescription("Close artifact preview").performClick()
        query.assertTextContains("Launch")
        scope.assertIsSelected()
        compose.onNodeWithText(first.title).assertIsDisplayed()
    }

    @Test
    fun draggingKeepsTheCurrentPageAndPromotesThePreparedNeighborWithoutReadingItAgain() {
        val fixture = installGallery()
        val requests = CopyOnWriteArrayList<String>()
        val releaseSummary = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            if (path == "/artifact-bytes/checklist" || path == "/artifact-bytes/summary") {
                requests.add(path)
                if (path.endsWith("/summary")) check(releaseSummary.await(10, TimeUnit.SECONDS))
            }
            respond(request)
        }
        try {
            compose.onNodeWithContentDescription("Artifacts").performClick()
            awaitText(fixture.checklist.title)
            compose.onNodeWithText(fixture.checklist.title).performClick()
            val current = hasContentDescription("Item 1 of 7")
            compose.waitUntilExactlyOneExists(current, 8_000)
            awaitText("Check the release notes", partial = true)
            compose.waitUntil(8_000) { compose.runOnIdle { requests.size >= 2 } }
            assertEquals(
                setOf("/artifact-bytes/checklist", "/artifact-bytes/summary"),
                requests.toSet(),
            )
            val model = artifactModel
            val pager = compose.onNodeWithTag("image_viewer_pager")
            pager.performTouchInput {
                down(center)
                moveBy(Offset(-width * 0.35f, 0f))
            }
            compose.onNode(current).assertIsDisplayed()
            releaseSummary.countDown()
            compose.waitUntil(8_000) {
                compose.runOnIdle {
                    model.state.value.preview(fixture.summary.id)?.content is ArtifactContent.Text
                }
            }
            val prepared = model.state.value.preview(fixture.summary.id)?.content
            compose.onNode(current).assertIsDisplayed()
            pager.performTouchInput {
                moveBy(Offset(-width * 0.40f, 0f))
                up()
            }
            compose.waitUntilExactlyOneExists(hasContentDescription("Item 2 of 7"), 8_000)
            compose.waitUntil(8_000) {
                compose.runOnIdle { model.state.value.preview?.id == fixture.summary.id }
            }
            assertSame(prepared, model.state.value.preview?.content)
            assertEquals(1, requests.count { it == "/artifact-bytes/summary" })
        } finally {
            releaseSummary.countDown()
        }
    }

    @Test
    fun returningToAnAuthorizedPreviewResumesPreparingItsNeighbor() {
        val fixture = installGallery()
        val releaseChecklist = CountDownLatch(1)
        val releaseFirstSummary = CountDownLatch(1)
        val checklistReads = AtomicInteger()
        val summaryReads = AtomicInteger()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/artifact-bytes/checklist" -> {
                    checklistReads.incrementAndGet()
                    check(releaseChecklist.await(10, TimeUnit.SECONDS))
                }
                "/artifact-bytes/summary" ->
                    if (summaryReads.incrementAndGet() == 1) {
                        check(releaseFirstSummary.await(10, TimeUnit.SECONDS))
                    }
            }
            respond(request)
        }
        try {
            compose.onNodeWithContentDescription("Artifacts").performClick()
            awaitText(fixture.checklist.title)
            compose.onNodeWithText(fixture.checklist.title).performClick()
            compose.waitUntil(8_000) {
                compose.runOnIdle { checklistReads.get() >= 1 && summaryReads.get() >= 1 }
            }

            resumeArtifactRoute()
            compose.waitUntil(8_000) { compose.runOnIdle { checklistReads.get() >= 2 } }
            val model = artifactModel
            compose.waitUntil(4_000) {
                compose.runOnIdle {
                    model.state.value.preview(fixture.summary.id)?.content is ArtifactContent.Text
                }
            }
            pageRight()
            awaitText("help teams move ongoing work forward", partial = true)
            assertEquals(2, summaryReads.get())
        } finally {
            releaseChecklist.countDown()
            releaseFirstSummary.countDown()
        }
    }

    @Test
    fun catalogAccessLossClosesTheOpenPreviewSequence() {
        val fixture = installGallery()
        compose.onNodeWithContentDescription("Artifacts").performClick()
        awaitText(fixture.checklist.title)
        compose.onNodeWithText(fixture.checklist.title).performClick()
        awaitText("Check the release notes", partial = true)

        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog")
                MockResponse().setResponseCode(403)
            else respond(request)
        }
        resumeArtifactRoute()

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_catalog"), 8_000)
        compose.onNodeWithTag("image_viewer_pager").assertDoesNotExist()
    }

    private fun installGallery(): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture, includeGalleryImages = true)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        return fixture
    }

    private fun awaitPage(page: Int, size: Int, title: String, noun: String = "Image") {
        compose.waitUntilExactlyOneExists(hasContentDescription("$noun $page of $size"), 8_000)
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_image_transform") and hasContentDescription(title),
            8_000,
        )
    }

    private fun pageRight() {
        compose.onNodeWithTag("image_viewer_pager").performKeyInput { pressKey(Key.DirectionRight) }
    }
}

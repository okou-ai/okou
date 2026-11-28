package ai.okou.android

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsDisplayed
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
import androidx.compose.ui.test.pressKey
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h850dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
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
    fun chatResourcesUsesOnlyItsLoadedImages() {
        val fixture = installGallery()
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        compose.onNodeWithContentDescription("Chat actions").performClick()
        awaitText("Chat resources")
        compose.onNodeWithText("Chat resources").performClick()
        val (first, last) = fixture.galleryImages
        awaitText(first.title)
        compose.onNodeWithText(first.title).performClick()
        awaitPage(1, 2, first.title)
        pageRight()
        awaitPage(2, 2, last.title)
        compose.onNodeWithContentDescription("Back to chat resources").performClick()
        compose.onNodeWithText(first.title).assertIsDisplayed()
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
        awaitPage(1, 2, first.title)
        pageRight()
        awaitPage(2, 2, fixture.image.title)
        compose.onNodeWithContentDescription("Close artifact preview").performClick()
        query.assertTextContains("Launch")
        scope.assertIsSelected()
        compose.onNodeWithText(first.title).assertIsDisplayed()
    }

    private fun installGallery(): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture, includeGalleryImages = true)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        return fixture
    }

    private fun awaitPage(page: Int, size: Int, title: String) {
        compose.waitUntilExactlyOneExists(hasContentDescription("Image $page of $size"), 8_000)
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_image_transform") and hasContentDescription(title),
            8_000,
        )
    }

    private fun pageRight() {
        compose.onNodeWithTag("image_viewer_pager").performKeyInput { pressKey(Key.DirectionRight) }
    }
}

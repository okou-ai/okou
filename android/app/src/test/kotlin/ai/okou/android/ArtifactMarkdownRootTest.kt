package ai.okou.android

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactMarkdownRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun embeddedVideoWithAnUnreadablePosterOpensPlaybackAndReturnsToItsDocument() {
        val media =
            InlineImageFixture(app.fixture, "video00001", "video/mp4").apply {
                filename = "Walkthrough.mp4"
                invalidReadyThumbnail = true
            }
        openDocument(media)
        val tile = hasContentDescription("Launch measurement") and hasClickAction()
        compose.waitUntilExactlyOneExists(tile, 10_000)
        compose.onNode(tile).performClick()
        awaitVideoPlayback()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        compose.waitUntilExactlyOneExists(tile and isFocused(), 10_000)
    }

    @Test
    fun documentImagesPageInReadingOrderAndReturnToTheOpeningOccurrence() {
        openDocument()
        awaitText("https://example.com/report", partial = true)
        val first = hasContentDescription("Launch measurement") and hasClickAction()
        compose.waitUntilExactlyOneExists(first, 10_000)
        compose.onNode(first).performClick()
        val transform = hasTestTag("artifact_image_transform")
        val original = transform and hasContentDescription("Launch measurement")
        compose.waitUntilExactlyOneExists(original, 10_000)
        val actions =
            compose.onNode(original).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnIdle { assertTrue(actions.single { it.label == "Next image" }.action()) }
        compose.waitUntilExactlyOneExists(
            transform and hasContentDescription("Comparison image"),
            10_000,
        )
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        compose.waitUntilExactlyOneExists(first and isFocused(), 10_000)
        compose.onNode(first).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        compose.onNodeWithTag("artifact_catalog").assertIsDisplayed()
    }

    @Test
    fun losingDocumentAccessClosesItsImageVisitAndEvictsItsThumbnails() {
        val images = InlineImageFixture(app.fixture)
        openDocument(images)
        val first = hasContentDescription("Launch measurement") and hasClickAction()
        compose.waitUntilExactlyOneExists(first, 10_000)
        compose.onNode(first).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 10_000)

        val respond = app.fixture.commandResponse
        val documentDenied = AtomicBoolean(true)
        app.fixture.commandResponse = { request ->
            if (
                documentDenied.get() &&
                    request.requestUrl?.encodedPath == "/api/artifact-references/artifacts2.md"
            )
                MockResponse().setResponseCode(403)
            else respond(request)
        }
        resumeArtifactRoute()

        awaitText("You don’t have access to this artifact")
        compose.onNodeWithTag("artifact_image_transform").assertDoesNotExist()
        compose.onNodeWithContentDescription("Launch measurement").assertDoesNotExist()

        images.readyReferenceDenied = true
        documentDenied.set(false)
        resumeArtifactRoute()
        awaitUnavailableImage()
        compose.onNode(first).assertDoesNotExist()
    }

    @Test
    fun reopeningDocumentRetriesAnUnavailableEmbeddedImage() {
        val images = InlineImageFixture(app.fixture).apply { readyReferenceDenied = true }
        val fixture = openDocument(images)
        awaitUnavailableImage()

        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        images.readyReferenceDenied = false
        compose.onNodeWithText(fixture.summary.title).performClick()
        compose.waitUntilExactlyOneExists(
            hasContentDescription("Launch measurement") and hasClickAction(),
            10_000,
        )
    }

    private fun awaitUnavailableImage() {
        compose.waitUntilExactlyOneExists(
            hasContentDescription("Launch measurement") and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Image unavailable",
                ),
            10_000,
        )
    }

    private fun openDocument(
        images: InlineImageFixture = InlineImageFixture(app.fixture),
    ): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        images.install(earlier = false)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                MockResponse()
                    .setBody(
                        """# Review

                        |![Launch measurement](/artifacts/${images.readyReference})
                        |
                        |[![Release badge](/artifacts/${images.readyReference})](https://example.com/report)
                        |
                        |![Comparison image](/artifacts/${images.earlierReference})
                        |
                        |![Relative diagram](assets/diagram.png)
                    """
                            .trimMargin(),
                    )
            } else respond(request)
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithContentDescription("Artifacts").performClick()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        return fixture
    }
}

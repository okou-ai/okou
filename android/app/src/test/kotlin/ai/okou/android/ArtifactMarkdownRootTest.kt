package ai.okou.android

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
    fun documentImagesPageInReadingOrderAndReturnToTheOpeningOccurrence() {
        openDocument()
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
    fun losingDocumentAccessClosesItsImageVisit() {
        openDocument()
        val first = hasContentDescription("Launch measurement") and hasClickAction()
        compose.waitUntilExactlyOneExists(first, 10_000)
        compose.onNode(first).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 10_000)

        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifact-references/artifacts2.md")
                MockResponse().setResponseCode(403)
            else respond(request)
        }
        resumeArtifactRoute()

        awaitText("You don’t have access to this artifact")
        compose.onNodeWithTag("artifact_image_transform").assertDoesNotExist()
        compose.onNodeWithContentDescription("Launch measurement").assertDoesNotExist()
    }

    private fun openDocument() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val images = InlineImageFixture(app.fixture)
        images.install(earlier = false)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                MockResponse()
                    .setBody(
                        """# Review

                        |![Launch measurement](/artifacts/${images.readyReference})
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
    }
}

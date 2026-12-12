package ai.okou.android

import ai.okou.android.auth.SessionModel
import androidx.activity.ComponentDialog
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.TimeSource
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactMarkdownRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun predictiveBackFromADocumentImageReturnsToTheOpeningOccurrence() {
        openDocument()
        val image = hasContentDescription("Launch measurement") and hasClickAction()
        compose.waitUntilExactlyOneExists(image, 10_000)
        compose.onNode(image).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 10_000)

        val back = PredictiveBackGesture(compose)
        back.assertShrinks(compose.onNodeWithContentDescription("Back to artifact preview"))
        compose.onNode(image).assertDoesNotExist()
        back.commit()
        compose.waitUntilExactlyOneExists(image and isFocused(), 10_000)
        compose.onNode(image).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun expandedImageDialogCollapsesBeforeBackReturnsToTheDocument() {
        openDocument()
        val image = hasContentDescription("Launch measurement") and hasClickAction()
        compose.waitUntilExactlyOneExists(image, 10_000)
        compose.onNode(image).performClick()
        val viewer = compose.onNodeWithTag("artifact_image_transform")
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 10_000)
        val expand = compose.onNodeWithContentDescription("Expand image viewer")
        expand.performClick()
        compose.onNodeWithContentDescription("Collapse image viewer").assertIsDisplayed()
        compose.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog)
                .onBackPressedDispatcher
                .onBackPressed()
        }
        expand.assertIsDisplayed()
        viewer.assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.assertShrinks(compose.onNodeWithContentDescription("Back to artifact preview"))
        back.commit()
        compose.waitUntilExactlyOneExists(image and isFocused(), 10_000)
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
    fun reopeningAResizedDocumentOpensItsPreviouslyUnavailableImage() {
        val images = InlineImageFixture(app.fixture).apply { readyReferenceDenied = true }
        val fixture = openDocument(images)
        awaitUnavailableImage()

        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        images.readyReferenceDenied = false
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            RuntimeEnvironment.setQualifiers("+xhdpi")
            compose.activityRule.scenario.recreate()
            compose.onNodeWithText(fixture.summary.title).performClick()
            val image = hasContentDescription("Launch measurement")
            compose.waitUntilExactlyOneExists(image and hasClickAction(), 10_000)
            compose.onNode(image and hasClickAction()).performClick()
            compose.waitUntilExactlyOneExists(
                image and hasTestTag("artifact_image_transform"),
                10_000,
            )
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun sourceChatDetourPreservesExpandedPreviewAndChatListSelectionExitsHub() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val previousEvents = app.fixture.events
        app.fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                jsonResponse(
                    """{"events":[${chatEventWire(title = fixture.sourceTitle)},${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23, thread = CHAT_IN_PROJECT, title = "Second chat")}],"hasMore":false}""",
                )
            } else {
                previousEvents(request)
            }
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitSource()

        compose.onNodeWithContentDescription("Expand preview").performClick()
        compose.onNodeWithContentDescription("Collapse preview").assertIsDisplayed()

        compose.onNodeWithTag("artifact_source_conversation").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        compose.onNodeWithTag("chat_search").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()

        compose.waitUntilExactlyOneExists(hasContentDescription("Collapse preview"), 10_000)
        compose.onNodeWithContentDescription("Collapse preview").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to artifacts").performClick()

        compose.onNodeWithText(fixture.checklist.title).performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Expand preview"), 10_000)
        compose.onNodeWithContentDescription("Collapse preview").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to artifacts").performClick()

        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitSource()
        compose.onNodeWithTag("artifact_source_conversation").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        compose.onNodeWithText("Second chat").performClick()
        compose.onNodeWithTag("chat_search").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to artifact preview").assertDoesNotExist()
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
        awaitSourceChat(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        return fixture
    }

    private fun awaitSourceChat(title: String) {
        val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
        val api = app.fixture
        val timings = ConcurrentHashMap<String, Long>()
        val start = TimeSource.Monotonic.markNow()
        fun mark(stage: String) {
            timings.putIfAbsent(stage, start.elapsedNow().inWholeMilliseconds)
        }
        val respond = api.commandResponse
        api.commandResponse = { request ->
            when (val path = checkNotNull(request.requestUrl).encodedPath) {
                "/api/projects/snapshot",
                "/api/indicators",
                "/api/chat-thread-drafts",
                "/api/v2/models" -> mark(path)
            }
            respond(request)
        }
        val snapshot = api.snapshot
        api.snapshot = { snapshot().also { mark("snapshot") } }
        val events = api.events
        api.events = { request ->
            events(request).also {
                if (request.requestUrl?.queryParameter("sinceSeqId") == null) mark("events")
            }
        }
        app.responseGate.countDown()
        try {
            waitUntilMainIdle("Markdown source chat title", 10_000) {
                mark("first poll")
                val list = session.uiState.value.ready?.chats?.uiState?.value
                if (list == null || list.threads.none { it.title == title })
                    return@waitUntilMainIdle false
                mark("source row")
                compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()
            }
            mark("title")
        } catch (error: ComposeTimeoutException) {
            val list = session.uiState.value.ready?.chats?.uiState?.value
            throw AssertionError(
                "Markdown source chat missing. Startup (ms) $timings, list=${list?.listPhase}, failure=${list?.listReadFailure}",
                error,
            )
        } finally {
            println("Markdown source chat startup (ms) $timings")
        }
    }
}

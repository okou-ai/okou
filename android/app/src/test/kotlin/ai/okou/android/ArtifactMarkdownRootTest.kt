package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.media.R as MediaR
import android.os.Looper
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.TimeSource
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactMarkdownRootTest : ArtifactMarkdownRootFixture() {
    @Test
    @KeyboardInput
    fun predictiveBackRestoresFocusToTheDocumentImage() {
        assertPredictiveBack("Back to artifact preview", openDocumentImage())
    }

    @Test
    fun realtimeRevocationClearsTheImageOpenInsideADocument() {
        val images = InlineImageFixture(app.fixture)
        openDocumentImage(images)
        images.readyReferenceDenied = true
        realtime.invalidate(ChatChanges(artifactThreads = setOf(CHAT_IN_PROJECT)))
        awaitText("Image unavailable")
        tag("artifact_image_transform").assertDoesNotExist()
        clickPreviewBack()
        awaitUnavailableImage()
    }

    @Test
    fun losingDocumentAccessClosesItsImageVisitAndEvictsItsThumbnails() {
        val images = InlineImageFixture(app.fixture)
        val first = openDocumentImage(images)
        val documentDenied = AtomicBoolean(true)
        denySummaryRef(documentDenied)
        resumeArtifactRoute()
        awaitText("You don’t have access to this artifact")
        assertMissing(tag("artifact_image_transform"), desc("Launch measurement"))
        images.readyReferenceDenied = true
        documentDenied.set(false)
        resumeArtifactRoute()
        awaitUnavailableImage()
        node(first).assertDoesNotExist()
    }

    @Test
    fun reopeningAResizedDocumentOpensItsPreviouslyUnavailableImage() {
        val images = InlineImageFixture(app.fixture).apply { readyReferenceDenied = true }
        val fixture = openDocument(images)
        awaitUnavailableImage()
        clickPreviewBack("Back to artifacts")
        images.readyReferenceDenied = false
        withQualifiers("+xhdpi", recreate = ::recreate) {
            text(fixture.summary.title).performClick()
            val image = hasContentDescription("Launch measurement")
            awaitMatch(image and hasClickAction()).performClick()
            waitExists(image and hasTestTag("artifact_image_transform"))
        }
    }

    @Test
    fun fullCodeFromDocumentSurvivesRecreationAndClosesOnAccessLoss() {
        val source = (1..16).joinToString("\n", postfix = "\n") { "val item$it = $it" }
        openDocument(markdown = "~~~kotlin\n$source~~~")
        awaitAnyMatch(hasText("View full code")).scrollAndClick()
        awaitText("Full code")
        tag("conversation_full_code").assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        awaitText("Full code")
        tag("conversation_full_code").assertIsDisplayed()
        denySummaryRef()
        resumeArtifactRoute()
        awaitText("You don’t have access to this artifact")
        tag("conversation_full_code").assertDoesNotExist()
    }

    @Test
    fun unpreviewableAncestorReplacementRetiresNestedDocument() =
        verifyLinkedOverlayRetires(
            "/artifact-bytes/summary",
            { MockResponse().setBody(Buffer().write(byteArrayOf(0, 1, 2, 3))) },
            app.getString(MediaR.string.artifact_preview_unsupported),
        )

    private fun openDocumentImage(
        images: InlineImageFixture = InlineImageFixture(app.fixture),
    ): SemanticsMatcher {
        openDocument(images)
        val image = hasContentDescription("Launch measurement") and hasClickAction()
        awaitMatch(image).clickAndExpect { waitTag("artifact_image_transform") }
        return image
    }

    private fun awaitUnavailableImage() =
        waitExists(hasContentDescription("Launch measurement") and stateDesc("Image unavailable"))
}

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactMarkdownReaderRootTest : ArtifactMarkdownRootFixture() {
    @Test
    fun replacingOpeningDocumentRetiresLinkedOverlay() =
        verifyLinkedOverlayRetires(
            "/artifact-bytes/summary",
            { MockResponse().setBody("Updated summary body") },
            "Updated summary body",
        )

    @Test
    fun revokingOpeningDocumentRetiresLinkedOverlay() =
        verifyLinkedOverlayRetires(
            "/api/artifact-references/artifacts2.md",
            { httpStatusResponse(403) },
            "You don’t have access to this artifact",
        )

    @Test
    fun messageCardOpensRichDocumentAndAccessLossRetiresItsDiagram() {
        val denied = AtomicBoolean()
        openSummaryDocument(markdown = "~~~mermaid\nflowchart LR\nA --> B\n~~~", inline = true)
        denySummaryRef(denied)
        awaitTagNode("conversation_mermaid_preview").performClick()
        waitTag("artifact_image_transform")
        denied.set(true)
        resumeArtifactRoute()
        awaitText("You don’t have access to this artifact")
        assertMissing(tag("artifact_image_transform"), tag("conversation_mermaid_preview"))
    }
}

internal abstract class ArtifactMarkdownRootFixture : ArtifactCatalogRootTestFixture() {
    protected fun openDocument(
        images: InlineImageFixture = InlineImageFixture(app.fixture),
        markdown: String? = null,
    ): ArtifactApiFixture = openSummaryDocument(images, markdown)
}

private fun ArtifactMarkdownRootFixture.clickPreviewBack(to: String = "Back to artifact preview") =
    desc(to).performClick()

private fun ArtifactMarkdownRootFixture.openLink(label: String, partial: Boolean = false) {
    awaitText(label, partial = partial)
    text(label, substring = partial).performFirstLinkClick()
}

private fun ArtifactMarkdownRootFixture.denySummaryRef(whenFlag: AtomicBoolean? = null) =
    interceptPath("/api/artifact-references/artifacts2.md") { req, respond ->
        if (whenFlag?.get() != false) httpStatusResponse(403) else respond(req)
    }

private fun ArtifactMarkdownRootFixture.assertPredictiveBack(
    backDescription: String,
    target: SemanticsMatcher,
) {
    PredictiveBackGesture(compose).apply {
        assertSlides(desc(backDescription))
        compose.onNode(target, useUnmergedTree = true).assertExists()
        compose.onNode(target).assertDoesNotExist()
        commit()
    }
    waitExists(target and isFocused())
    compose.onNode(target).assertIsDisplayed()
}

private fun ArtifactMarkdownRootFixture.verifyLinkedOverlayRetires(
    path: String,
    response: () -> MockResponse,
    expectedText: String,
) {
    openSummaryDocument(markdown = "[Checklist](/artifacts/checklist1.md)")
    val trigger = AtomicBoolean()
    interceptPath(path) { req, respond -> if (trigger.get()) response() else respond(req) }
    openLink("Checklist")
    awaitText("Check the release notes")
    trigger.set(true)
    compose.activityRule.scenario.apply {
        moveToState(Lifecycle.State.CREATED)
        moveToState(Lifecycle.State.RESUMED)
    }
    awaitText(expectedText)
    assertMissing("Check the release notes")
}

private fun ArtifactMarkdownRootFixture.openSummaryDocument(
    images: InlineImageFixture = InlineImageFixture(app.fixture),
    markdown: String? = null,
    inline: Boolean = false,
    extraReply: ((ArtifactApiFixture) -> String)? = null,
): ArtifactApiFixture {
    val fixture =
        ArtifactApiFixture(app.fixture).apply {
            install()
            if (inline) installInlineHistory()
        }
    if (extraReply != null) app.fixture.historyReply += extraReply(fixture)
    if (!inline && markdown == null) images.install(earlier = false)
    val body =
        markdown
            ?: ("# Review\n\n![Launch measurement](/artifacts/${images.readyReference})\n\n" +
                "[![Release badge](/artifacts/${images.readyReference})](https://example.com/report)\n\n" +
                "![Comparison image](/artifacts/${images.earlierReference})\n\n![Relative diagram](assets/diagram.png)")
    interceptPath("/artifact-bytes/summary") { _, _ -> MockResponse().setBody(body) }
    awaitMarkdownSourceChat(fixture.sourceTitle)
    if (inline) text(fixture.sourceTitle).performClick()
    else {
        tag("workspace_search_entry").performClick()
        tag("search_type_Artifacts").scrollAndClick()
    }
    clickAfter(fixture.summary.title)
    return fixture
}

private fun ArtifactMarkdownRootFixture.awaitMarkdownSourceChat(title: String) {
    val session = compose.activity.sessionModel()
    val api = app.fixture
    val milestones = ConcurrentHashMap<String, Long>()
    val start = TimeSource.Monotonic.markNow()
    fun mark(stage: String) {
        milestones.putIfAbsent(stage, start.elapsedNow().inWholeMilliseconds)
    }
    val snapshot = api.snapshot
    api.snapshot = { snapshot().also { mark("snapshot prepared") } }
    val events = api.events
    api.events = { request ->
        events(request).also {
            if (request.requestUrl?.queryParameter("sinceSeqId") == null) mark("events prepared")
        }
    }
    app.responseGate.countDown()
    try {
        // Let the paused main looper publish the row before synchronizing the semantics tree.
        compose.waitUntil("Markdown source chat title", 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val list = session.uiState.value.ready?.chats?.uiState?.value
            if (list == null || list.threads.none { it.title == title }) return@waitUntil false
            mark("source row published")
            hasAny(hasText(title))
        }
    } catch (error: ComposeTimeoutException) {
        val list = session.uiState.value.ready?.chats?.uiState?.value
        throw AssertionError(
            "Markdown source chat title missing in Compose. " +
                "Completed stages (ms after gate): $milestones, " +
                "list=${list?.listPhase}, failure=${list?.listReadFailure}",
            error,
        )
    }
}

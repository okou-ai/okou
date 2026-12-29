package ai.okou.android

import ai.okou.android.artifacts.InlineImageRequest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.lifecycleScope
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

private val noImageState = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)

private fun imageState(description: String, state: String): SemanticsMatcher =
    hasContentDescription(description) and stateDesc(state)

private fun loadedImage(description: String, substring: Boolean = false): SemanticsMatcher =
    hasContentDescription(description, substring = substring) and hasClickAction() and noImageState

private fun unavailableImage(description: String): SemanticsMatcher =
    imageState(description, "Image unavailable")

private fun noThumbnailImage(description: String): SemanticsMatcher =
    imageState(description, "No thumbnail") and hasClickAction()

private fun viewerImage(description: String): SemanticsMatcher =
    hasTestTag("artifact_image_transform") and hasContentDescription(description)

internal abstract class InlineImageRootTestFixture : ArtifactCatalogRootTestFixture() {
    protected fun installInlineImage(
        earlier: Boolean = false,
        open: Boolean = true,
        configure: InlineImageFixture.() -> Unit = {},
        earlierText: (InlineImageFixture.() -> String)? = null,
        posterUrls: InlineImageFixture.() -> Map<String, String> = { emptyMap() },
        latest: InlineImageFixture.() -> String? = { null },
    ): InlineImageFixture =
        InlineImageFixture(app.fixture).apply {
            configure()
            val customEarlier = earlierText?.invoke(this)
            if (customEarlier != null) install(latest(), earlier, customEarlier, posterUrls())
            else install(latest = latest(), earlier = earlier, posterUrls = posterUrls())
            if (open) openConversation()
        }

    protected fun openConversation() {
        app.responseGate.countDown()
        clickAfter("Personal chat")
    }

    protected fun currentThumbnail(source: String) = onIdle {
        ready.chatArtifacts.inlineImages.thumbnail(CHAT_PERSONAL, source)
    }

    protected fun awaitThumbnail(source: String) =
        compose
            .waitUntil(8_000) { currentThumbnail(source) != null }
            .let { checkNotNull(currentThumbnail(source)) }

    protected fun awaitThumbnailReplaced(source: String, previous: Any?) =
        compose.waitUntil(8_000) { currentThumbnail(source)?.let { it !== previous } == true }

    protected fun assertUnavailableStatic(
        description: String,
        frame: DpRect? = null,
        any: Boolean = false,
        timeoutMillis: Long = 10_000,
    ) {
        val unavailable = unavailableImage(description)
        if (any) waitAny(unavailable, timeoutMillis) else waitExists(unavailable, timeoutMillis)
        node(unavailable).assert(!hasClickAction())
        if (frame != null) assertEquals(frame, node(unavailable).bounds())
    }

    protected fun openFallbackViewer(
        description: String,
        source: String? = null,
        beforeClick: () -> Unit = {},
    ) {
        val fallback = noThumbnailImage(description)
        waitExists(fallback)
        if (source != null) assertNull(currentThumbnail(source))
        beforeClick()
        node(fallback).clickAndExpect { waitExists(viewerImage(description)) }
    }

    protected fun unavailable503(message: String) = errorResponse("UNAVAILABLE", message, 503)
}

@Config(qualifiers = "en-rUS-w1180dp-h1000dp")
internal class ConversationInlineImageRootTest : InlineImageRootTestFixture() {
    @Test
    fun imageOnlyFootnoteShowsTheAuthorizedThumbnailWithoutOpeningAnotherLink() {
        val fixture = installInlineImage {
            "Evidence[^a]\n\n[^a]: [![](/artifacts/$readyReference)](https://example.com/report)"
        }
        waitExists(loadedImage(fixture.filename), 8_000)
        text("Evidence[1]").performFirstLinkClick()
        awaitText("Footnote 1")
        val preview = hasContentDescription(fixture.filename) and noImageState and !hasClickAction()
        awaitMatch(preview, 8_000).assertIsDisplayed()
        node(loadedImage(fixture.filename)).assertExists()
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun keepsTheThumbnailOnForegroundUntilTheServerRevokesAccess() {
        val fixture = installInlineImage()
        val source = "/artifacts/${fixture.readyReference}"
        val loaded = loadedImage(fixture.readyAlt)
        val frame = awaitMatch(loaded).displayedBounds()
        val images = ready.chatArtifacts.inlineImages
        val smallRequest = awaitSmallThumbnail(source)
        val previousReads = fixture.references.count { it == fixture.readyReference }
        val allowResponse = CountDownLatch(1)
        fixture.beforeReadyReference = { check(allowResponse.await(10, TimeUnit.SECONDS)) }
        releaseLatches(allowResponse) {
            resumeArtifactRoute()
            compose.waitUntil(5_000) {
                fixture.references.count { it == fixture.readyReference } > previousReads
            }
            assertEquals(frame, node(loaded).displayedBounds())
            assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
            fixture.readyReferenceDenied = true
        }
        assertUnavailableStatic(fixture.readyAlt, frame)
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        onIdle {
            images.revisit(CHAT_PERSONAL)
            assertNull(images.get(smallRequest)?.bitmap)
            assertNull(images.authorizedNames(CHAT_PERSONAL)[source])
        }
    }

    @Test
    fun refreshesTheAuthorizedFilenameWithoutDownloadingTheSameThumbnailAgain() {
        val fixture = installInlineImage { "![](/artifacts/$readyReference)" }
        val frame = awaitMatch(loadedImage(fixture.filename)).displayedBounds()
        val updatedName = "verified-rollout.png"
        fixture.filename = updatedName
        resumeArtifactRoute()
        val validated = loadedImage(updatedName)
        waitExists(validated)
        assertEquals(frame, node(validated).displayedBounds())
        assertEquals(listOf(fixture.readyReference, fixture.readyReference), fixture.references)
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails)
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun rechecksOriginalAccessOnForegroundWhenTheThumbnailIsMissing() {
        val fixture =
            installInlineImage(configure = { missingThumbnail = true }) {
                "![](/artifacts/$readyReference)"
            }
        val frame = awaitMatch(noThumbnailImage(fixture.filename)).displayedBounds()
        fixture.readyReferenceDenied = true
        resumeArtifactRoute()
        assertUnavailableStatic("Image", frame, timeoutMillis = 5_000)
        desc(fixture.filename).assertDoesNotExist()
        assertEquals(listOf(fixture.readyReference, fixture.readyReference), fixture.references)
        assertAllTrue(fixture.thumbnails.isEmpty(), fixture.originals.isEmpty())
    }

    @Test
    fun withdrawsAnInlineImageAndItsSearchableFilenameWhenOriginalAccessIsDenied() {
        val fixture = installInlineImage(earlier = true)
        val image = hasContentDescription(fixture.readyAlt)
        waitAny(loadedImage(fixture.readyAlt))
        val frame = node(image).bounds()
        fixture.readyReferenceDenied = true
        node(image).clickAndExpect { awaitText("Image unavailable") }
        compose.pressBackAndExpect { assertUnavailableStatic(fixture.readyAlt, frame, any = true) }
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
        val query = openFind(fixture.filename)
        awaitText("No matching messages")
        query.replaceTextAndExpect(fixture.readyAlt) { waitExists(hasFindMatchCount(1)) }
    }

    @Test
    fun cachedExternalBytesRemainUsableWhenTheOriginLaterRejectsReads() {
        val filename = "external-evidence.png"
        val url = app.fixture.server.url("/inline-thumbnail/$filename")
        val fixture = installInlineImage { "![](<$url>)" }
        val loaded = loadedImage(filename)
        val frame = awaitAnyMatch(loaded).bounds()
        fixture.deniedExternalFilename = filename
        node(loaded).clickAndExpect { waitExists(viewerImage(filename)) }
        tag("artifact_preview_title").assertTextEquals(filename)
        compose.pressBackAndExpect { waitExists(loaded) }
        assertEquals(frame, node(loaded).bounds())
        assertEquals(listOf(filename), fixture.thumbnails.toList())
        openFind(filename)
        waitExists(hasFindMatchCount(1))
    }

    @Test
    fun repeatedBareAndAngleBracketImagesShareAReadAndDeniedReferencesStayStatic() {
        // List tiles display both occurrences at the same size without a thumbnail strip.
        val fixture = installInlineImage {
            """
                ![$readyAlt](/artifacts/$readyReference "image_list") Release readiness

                ![Duplicate](<https://app.okou.ai/artifacts/$readyReference> "image_list") Same chart

                ![$deniedAlt](/artifacts/$deniedReference "image_list") Restricted report
            """
                .trimIndent()
        }
        awaitMatch(loadedImage(fixture.readyAlt)).assertIsDisplayed()
        awaitMatch(loadedImage("Duplicate")).assertIsDisplayed()
        assertUnavailableStatic(fixture.deniedAlt)
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        val expected = setOf(fixture.readyReference, fixture.deniedReference)
        assertEquals(expected, fixture.references.toSet())
        assertEquals(2, fixture.references.size)
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    @KeyboardInput
    fun linkedImageOpensTheViewerAndRestoresKeyboardFocus() {
        val fixture = installInlineImage {
            "[![Open comparison](/artifacts/$readyReference)](/artifacts/$earlierReference)"
        }
        val link = hasContentDescription("Open comparison") and hasClickAction()
        awaitMatch(link).clickAndExpect { waitExists(viewerImage("staging-baseline.png")) }
        waitMainIdle(8_000) { fixture.earlierReference in fixture.originals }
        assertEquals(listOf(fixture.earlierReference), fixture.originals.toList())
        compose.pressBackAndExpect { waitExists(link and isFocused()) }
    }

    private fun openFind(text: String) =
        openChatAction("Find messages").let {
            tag("conversation_find_query").apply { performTextReplacement(text) }
        }

    private fun awaitSmallThumbnail(source: String): InlineImageRequest {
        val smallRequest = InlineImageRequest(CHAT_PERSONAL, source, 80)
        val smallRead = onIdle {
            compose.activity.lifecycleScope.launch {
                ready.chatArtifacts.inlineImages.observe(smallRequest).first { it?.bitmap != null }
            }
        }
        waitIdle(8_000) { smallRead.isCompleted }
        return smallRequest
    }
}

@Config(qualifiers = "en-rUS-w1180dp-h1000dp")
internal class ConversationInlineCoverRootTest : InlineImageRootTestFixture() {
    private fun installCover(
        reference: InlineImageFixture.() -> String,
        posterPath: InlineImageFixture.() -> String,
        open: Boolean = true,
        configure: InlineImageFixture.() -> Unit = {},
    ): Pair<InlineImageFixture, String> {
        lateinit var source: String
        val fixture =
            installInlineImage(
                open = open,
                configure = configure,
                posterUrls = {
                    mapOf(reference() to app.fixture.server.url(posterPath()).toString())
                },
            ) {
                "/artifacts/${reference()}".also { source = it }.let { "![Comparison]($it)" }
            }
        return fixture to source
    }

    @Test
    fun aTemporaryReplacementCoverTransferKeepsThePreviousThumbnail() {
        val (fixture, source) =
            installCover({ earlierReference }, { "/artifacts/$readyReference" }, open = false)
        val transferFailed = AtomicBoolean(false)
        interceptPath("/inline-original/updated-cover.png") { _, _ ->
            transferFailed.set(true)
            unavailable503("Try again")
        }
        openConversation()
        val first = awaitThumbnail(source)
        fixture.revisedImage = "updated-cover.png"
        resumeArtifactRoute()
        waitIdle(8_000) {
            transferFailed.get() &&
                ready.chatArtifacts.inlineImages.thumbnail(CHAT_PERSONAL, source) === first
        }
        node(loadedImage("Comparison")).assertIsDisplayed()
    }

    @Test
    fun rechecksASeparateCoverAndKeepsTheOriginalActionAfterTheCoverIsRevoked() {
        val (fixture, source) = installCover({ earlierReference }, { "/artifacts/$readyReference" })
        val first = awaitThumbnail(source)
        assertEquals(listOf(fixture.readyReference), fixture.originals)
        fixture.revisedImage = "updated-cover.png"
        resumeArtifactRoute()
        awaitThumbnailReplaced(source, first)
        assertEquals(listOf(fixture.readyReference, "updated-cover.png"), fixture.originals)
        fixture.readyReferenceDenied = true
        resumeArtifactRoute()
        openFallbackViewer("Comparison", source)
        assertTrue(fixture.earlierReference in fixture.originals)
    }

    @Test
    fun deniedCoverTransferLeavesTheSeparatelyAuthorizedOriginalAvailable() {
        val cover = "unavailable-cover.png"
        val (fixture, _) =
            installCover({ earlierReference }, { "/inline-thumbnail/$cover" }) {
                deniedExternalFilename = cover
            }
        openFallbackViewer("Comparison") {
            assertEquals(listOf(cover), fixture.thumbnails.toList())
            assertTrue(fixture.originals.isEmpty())
        }
        assertTrue(fixture.earlierReference in fixture.originals)
    }
}

package ai.okou.android

import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.chat.ChatChanges
import android.content.ClipboardManager
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.lifecycle.lifecycleScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private val noImageState = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)

private fun imageState(description: String, state: String): SemanticsMatcher =
    hasContentDescription(description) and
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, state)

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
            if (customEarlier != null) {
                install(
                    latest = latest(),
                    earlier = earlier,
                    earlierText = customEarlier,
                    posterUrls = posterUrls(),
                )
            } else {
                install(latest = latest(), earlier = earlier, posterUrls = posterUrls())
            }
            if (open) openConversation()
        }

    protected fun openConversation() {
        app.responseGate.countDown()
        clickAfter("Personal chat")
    }

    protected fun awaitAny(matcher: SemanticsMatcher, timeoutMs: Long = 8_000) =
        waitAny(matcher, timeoutMs)

    protected fun awaitOne(matcher: SemanticsMatcher, timeoutMs: Long = 8_000) =
        waitExists(matcher, timeoutMs)

    protected fun currentThumbnail(source: String) = compose.runOnIdle {
        ready.chatArtifacts.inlineImages.thumbnail(CHAT_PERSONAL, source)
    }

    protected fun interceptPath(targetPath: String, respond: () -> MockResponse?) {
        interceptCommands { request, previous ->
            if (request.requestUrl?.encodedPath == targetPath) respond() ?: previous(request)
            else previous(request)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h1000dp", application = ChatListApplication::class)
internal class ConversationInlineImageRootTest : InlineImageRootTestFixture() {
    @Test
    fun imageOnlyFootnoteShowsTheAuthorizedThumbnailWithoutOpeningAnotherLink() {
        val fixture = installInlineImage {
            "Evidence[^a]\n\n[^a]: [![](/artifacts/$readyReference)](https://example.com/report)"
        }
        awaitOne(loadedImage(fixture.filename))
        compose.onNodeWithText("Evidence[1]").performFirstLinkClick()
        awaitText("Footnote 1")

        val preview = hasContentDescription(fixture.filename) and noImageState and !hasClickAction()
        awaitOne(preview)
        compose.onNode(preview).assertIsDisplayed()
        compose.onNode(loadedImage(fixture.filename)).assertExists()
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun authorizedPlaceholderKeepsItsBoundsAndShowsNoFallbackBeforeDecoding() {
        val decode = CountDownLatch(1)
        val fixture =
            installInlineImage(
                open = false,
                configure = {
                    beforeReadyThumbnail = { check(decode.await(10, TimeUnit.SECONDS)) }
                },
            )
        val image = hasContentDescription(fixture.readyAlt)
        val loading = imageState(fixture.readyAlt, "Loading image…") and hasClickAction()
        val followingText = compose.onNodeWithText("The release is ready for review.")
        val (frame, textBounds) =
            releaseLatchesResult(decode) {
                openConversation()
                awaitOne(loading)
                compose.onNodeWithText("View original", useUnmergedTree = true).assertDoesNotExist()
                compose.onNode(loading).getUnclippedBoundsInRoot() to
                    followingText.getUnclippedBoundsInRoot()
            }
        val loaded = image and noImageState
        awaitOne(loaded)
        assertEquals(frame, compose.onNode(loaded).getUnclippedBoundsInRoot())
        assertEquals(textBounds, followingText.getUnclippedBoundsInRoot())
        compose.onNodeWithText("View original", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun failedThumbnailDecodeShowsTheOriginalActionInsideTheSameFrame() {
        val fixture = installInlineImage(configure = { invalidReadyThumbnail = true })
        val fallback = noThumbnailImage(fixture.readyAlt)
        awaitOne(fallback)
        val frame = compose.onNode(fallback).getUnclippedBoundsInRoot()
        assertEquals(240.dp, frame.width)
        assertEquals(216.dp, frame.height)
        compose.onNodeWithText("View original", useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(fallback).performClick()
        awaitOne(viewerImage(fixture.readyAlt))
        awaitOriginalRequest(fixture)
    }

    @Test
    fun copiesAuthorizedImagesAndTableCellsInReadingOrder() {
        val outer = "https://example.com/rollout"
        val fixture = installInlineImage {
            val ready = "/artifacts/$readyReference"
            "Rollout checks\n\n- Build complete\n- Tests passed\n\n" +
                "![$readyAlt]($ready)\n\n" +
                "| Evidence | Note |\n| --- | --- |\n" +
                "| [![Linked chart]($ready)]($outer) | ![$deniedAlt](/artifacts/$deniedReference) |"
        }
        val ready = "/artifacts/${fixture.readyReference}"
        val mainImage = hasContentDescription(fixture.readyAlt) and hasClickAction()
        val linked = hasContentDescription("Linked chart") and hasClickAction()
        val denied = unavailableImage(fixture.deniedAlt)
        compose.waitUntil(8_000) {
            listOf(mainImage, linked, denied).all {
                compose.onAllNodes(it).fetchSemanticsNodes().isNotEmpty()
            }
        }
        val references = fixture.references.toList()
        desc("Copy reply").assertIsDisplayed().performClick()
        val clipboard =
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        compose.waitUntil(5_000) { clipboard.primaryClip != null }

        assertEquals(
            "Rollout checks\n\n• Build complete\n• Tests passed\n" +
                "${fixture.readyAlt} [${BuildConfig.WEB_ORIGIN.trimEnd('/')}$ready]\n\n" +
                "Evidence\tNote\nLinked chart [$outer]\t${fixture.deniedAlt}",
            clipboard.primaryClip?.getItemAt(0)?.text?.toString(),
        )
        assertEquals(references, fixture.references.toList())
        assertTrue(fixture.originals.isEmpty())
        compose.onNodeWithText("Reply copied").assertDoesNotExist()
    }

    @Test
    fun opensAuthorizedOriginalAndRestoresTheImageWithoutRefetchingItsThumbnail() {
        val fixture = installInlineImage(earlier = true)
        val image = hasContentDescription(fixture.readyAlt)
        awaitAny(loadedImage(fixture.readyAlt))
        val frame = compose.onNode(image).getUnclippedBoundsInRoot()
        assertEquals(240.dp, frame.width)
        assertEquals(216.dp, frame.height)
        assertEquals(listOf(fixture.readyReference), fixture.references.toList())
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())

        // The cached thumbnail can be displayed before the viewer's fresh grant returns.
        val releaseViewerGrant = CountDownLatch(1)
        fixture.beforeReadyReference = { check(releaseViewerGrant.await(10, TimeUnit.SECONDS)) }
        val viewer = viewerImage(fixture.readyAlt)
        releaseLatches(releaseViewerGrant) {
            compose.onNode(image).assertIsDisplayed().performClick()
            awaitOne(viewer)
            compose.onNode(viewer).assertIsDisplayed()
            compose.onNodeWithTag("artifact_preview_scope_title").assertTextEquals("Reply content")
            assertTrue(fixture.originals.isEmpty())
        }
        awaitOriginalRequest(fixture)
        back()
        awaitAny(image)
        compose.onNode(image).assertIsDisplayed().assertIsNotFocused()
        assertEquals(frame, compose.onNode(image).getUnclippedBoundsInRoot())
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertEquals(listOf(fixture.readyReference), fixture.originals.toList())
        assertEquals(
            listOf(fixture.readyReference, fixture.readyReference),
            fixture.references.toList(),
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pagesReplyImagesInOrderAndRefocusesTheOpeningOccurrence() = compose.withKeyboardInput {
        val _ = installInlineImage {
            val ready = "/artifacts/$readyReference"
            val second = "/artifacts/$earlierReference"
            """
                ![First chart]($ready)

                - [List chart]($second)
                - [![Linked chart]($ready)](https://example.com/rollout)

                | Chart |
                | --- |
                | ![Table chart]($ready) |
            """
                .trimIndent()
        }
        val first = hasContentDescription("First chart") and hasClickAction()
        awaitOne(first)
        compose.onNode(first).performClick()
        val pager = compose.onNodeWithTag("image_viewer_pager")
        fun awaitImage(name: String) {
            awaitOne(viewerImage(name))
            compose.onNodeWithTag("artifact_preview_scope_title").assertTextEquals("Reply content")
        }
        awaitImage("First chart")
        pager.performTouchInput { swipeLeft() }
        awaitImage("List chart")
        pager.performTouchInput { swipeLeft() }
        awaitImage("Table chart")
        back()
        awaitOne(first and isFocused())

        val card = hasText("List chart") and hasClickAction()
        compose.onNode(card).performScrollTo().performClick()
        awaitImage("List chart")
        val actions =
            compose
                .onNode(viewerImage("List chart"))
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
        assertTrue(
            actions.map { it.label }.containsAll(listOf("Previous image", "Next image", "Zoom in")),
        )
        val previousAction = actions.single { it.label == "Previous image" }
        compose.runOnIdle { assertTrue(previousAction.action()) }
        awaitImage("First chart")
        back()
        awaitOne(card and isFocused())

        val last = hasContentDescription("Table chart") and hasClickAction()
        compose.onNode(last).performScrollTo().performClick()
        awaitImage("Table chart")
        back()
        awaitOne(last and isFocused())
    }

    @Test
    fun keepsTheThumbnailOnForegroundUntilTheServerRevokesAccess() {
        val fixture = installInlineImage()
        val source = "/artifacts/${fixture.readyReference}"
        val loaded = loadedImage(fixture.readyAlt)
        awaitOne(loaded)
        val frame = compose.onNode(loaded).assertIsDisplayed().getUnclippedBoundsInRoot()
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
            assertEquals(
                frame,
                compose.onNode(loaded).assertIsDisplayed().getUnclippedBoundsInRoot(),
            )
            assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())

            fixture.readyReferenceDenied = true
        }
        val unavailable = unavailableImage(fixture.readyAlt)
        awaitOne(unavailable)
        compose.onNode(unavailable).assert(!hasClickAction())
        assertEquals(frame, compose.onNode(unavailable).getUnclippedBoundsInRoot())
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        compose.runOnIdle {
            images.revisit(CHAT_PERSONAL)
            assertNull(images.get(smallRequest)?.bitmap)
            assertNull(images.authorizedNames(CHAT_PERSONAL)[source])
        }
    }

    @Test
    fun refreshesTheAuthorizedFilenameWithoutDownloadingTheSameThumbnailAgain() {
        val fixture = installInlineImage { "![](/artifacts/$readyReference)" }
        val initial = loadedImage(fixture.filename)
        awaitOne(initial)
        val frame = compose.onNode(initial).assertIsDisplayed().getUnclippedBoundsInRoot()

        val updatedName = "verified-rollout.png"
        fixture.filename = updatedName
        resumeArtifactRoute()

        val validated = loadedImage(updatedName)
        awaitOne(validated)
        assertEquals(
            frame,
            compose.onNode(validated).assertIsDisplayed().getUnclippedBoundsInRoot(),
        )
        assertEquals(
            listOf(fixture.readyReference, fixture.readyReference),
            fixture.references.toList(),
        )
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun aNewDeliveryVersionReplacesTheInlineThumbnailWithTheSameFileId() {
        val fixture = installInlineImage { "![](/artifacts/$readyReference)" }
        val source = "/artifacts/${fixture.readyReference}"
        val images = ready.chatArtifacts.inlineImages
        compose.waitUntil(8_000) { currentThumbnail(source) != null }
        val first = currentThumbnail(source)
        val smallRequest = awaitSmallThumbnail(source)
        val small = compose.runOnIdle { images.get(smallRequest)?.bitmap }
        assertTrue(small != null)
        fixture.revisedImage = "edited.png"
        resumeArtifactRoute()
        compose.waitUntil(8_000) { currentThumbnail(source)?.let { it !== first } == true }
        assertTrue(currentThumbnail(source) !== small)
        assertEquals(listOf(fixture.readyReference, "edited.png"), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun rechecksOriginalAccessOnForegroundWhenTheThumbnailIsMissing() {
        val fixture =
            installInlineImage(configure = { missingThumbnail = true }) {
                "![](/artifacts/$readyReference)"
            }
        val missingThumbnail = noThumbnailImage(fixture.filename)
        awaitOne(missingThumbnail)
        val frame = compose.onNode(missingThumbnail).assertIsDisplayed().getUnclippedBoundsInRoot()

        fixture.readyReferenceDenied = true
        resumeArtifactRoute()

        val unavailable = unavailableImage("Image")
        awaitOne(unavailable, 5_000)
        desc(fixture.filename).assertDoesNotExist()
        compose.onNode(unavailable).assert(!hasClickAction())
        assertEquals(frame, compose.onNode(unavailable).getUnclippedBoundsInRoot())
        assertEquals(
            listOf(fixture.readyReference, fixture.readyReference),
            fixture.references.toList(),
        )
        assertTrue(fixture.thumbnails.isEmpty())
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun withdrawsAnInlineImageAndItsSearchableFilenameWhenOriginalAccessIsDenied() {
        val fixture = installInlineImage(earlier = true)
        val image = hasContentDescription(fixture.readyAlt)
        awaitAny(loadedImage(fixture.readyAlt))
        val frame = compose.onNode(image).getUnclippedBoundsInRoot()

        fixture.readyReferenceDenied = true
        compose.onNode(image).performClick()
        awaitText("Image unavailable")
        back()
        val unavailable = unavailableImage(fixture.readyAlt)
        awaitAny(unavailable)
        compose.onNode(unavailable).assert(!hasClickAction())
        assertEquals(frame, compose.onNode(unavailable).getUnclippedBoundsInRoot())
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())

        val query = openFind(fixture.filename)
        awaitText("No matching messages")
        query.performTextReplacement(fixture.readyAlt)
        awaitOne(hasFindMatchCount(1), 10_000)
    }

    @Test
    fun cachedExternalBytesRemainUsableWhenTheOriginLaterRejectsReads() {
        val filename = "external-evidence.png"
        val url = app.fixture.server.url("/inline-thumbnail/$filename")
        val fixture = installInlineImage { "![](<$url>)" }
        val loaded = loadedImage(filename)
        awaitAny(loaded)
        val frame = compose.onNode(loaded).getUnclippedBoundsInRoot()

        fixture.deniedExternalFilename = filename
        compose.onNode(loaded).performClick()
        awaitOne(viewerImage(filename))
        compose.onNodeWithTag("artifact_preview_title").assertDoesNotExist()
        back()
        awaitOne(loaded)
        assertEquals(frame, compose.onNode(loaded).getUnclippedBoundsInRoot())
        assertEquals(listOf(filename), fixture.thumbnails.toList())

        openFind(filename)
        awaitOne(hasFindMatchCount(1), 10_000)
    }

    @Test
    fun differentExternalThumbnailSizesReuseTheSamePersistentBytes() {
        val filename = "shared-evidence.png"
        val url = app.fixture.server.url("/inline-thumbnail/$filename")
        val fixture =
            installInlineImage(
                earlier = true,
                earlierText = {
                    "| Evidence | A | B | C | D |\n| --- | --- | --- | --- | --- |\n" +
                        "| ![Table evidence](<$url>) | a | b | c | d |"
                },
            ) {
                "![Full-width evidence](<$url>)"
            }
        val full = hasContentDescription("Full-width evidence")
        awaitAny(full and hasClickAction())
        val fullWidth = compose.onNode(full).getUnclippedBoundsInRoot().width
        assertEquals(listOf(filename), fixture.thumbnails.toList())

        fixture.deniedExternalFilename = filename
        compose.onNodeWithTag("conversation_reply_summary").performClick()
        val table = hasContentDescription("Table evidence")
        awaitAny(table)
        compose.onNode(table).performScrollTo()
        assertTrue(compose.onNode(table).getUnclippedBoundsInRoot().width < fullWidth)
        val available = hasClickAction() and noImageState
        awaitAny(table and available)
        compose.onNode(full).assert(available)
        assertEquals(listOf(filename), fixture.thumbnails.toList())
    }

    @Test
    fun restoresAnExternalPreviewAcrossRecreationWithoutSavingTheUrlInActivityState() {
        val filename = "external-preview.png"
        val url =
            app.fixture.server
                .url("/inline-thumbnail/$filename")
                .newBuilder()
                .addQueryParameter("test-signature", "a".repeat(26_000))
                .build()
        val fixture = installInlineImage { "![](<$url>)" }
        val loaded = loadedImage(filename)
        awaitAny(loaded)
        compose.onNode(loaded).performClick()
        val viewer = viewerImage(filename)
        awaitOne(viewer)
        assertEquals(listOf(filename), fixture.thumbnails.toList())

        compose.activityRule.scenario.recreate()
        awaitOne(viewer)
        compose.onNodeWithTag("artifact_preview").assertIsDisplayed()
        back()
        awaitAny(loaded)
        compose.onNode(loaded).assertIsDisplayed().assertIsNotFocused()
    }

    @Test
    fun hiddenImageLoadsAndGetsFocusOnlyWhenTheFindResultOpens() = compose.withKeyboardInput {
        val fixture = installInlineImage(earlier = true)
        awaitText("The release is ready for review.")
        val latestImage = hasContentDescription(fixture.readyAlt) and noImageState
        awaitAny(latestImage)
        compose.onNode(latestImage).assertIsDisplayed()
        assertTrue(fixture.earlierReference !in fixture.references)

        openFind("Staging baseline")
        awaitOne(hasFindMatchCount(1), 10_000)
        assertTrue(fixture.earlierReference !in fixture.references)
        compose
            .onNode(hasText(fixture.earlierAlt, substring = true) and hasClickAction())
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        val hit = hasTestTag("conversation_find_hit") and hasContentDescription(fixture.earlierAlt)
        try {
            awaitAny(hit and isFocused())
        } catch (error: ComposeTimeoutException) {
            throw AssertionError(compose.onRoot().printToString(), error)
        }
        awaitAny(hit and noImageState)
        assertTrue(fixture.earlierReference in fixture.thumbnails)
        compose.onNode(hit).assertIsDisplayed()
    }

    @Test
    fun repeatedBareAndAngleBracketImagesShareAReadAndDeniedReferencesStayStatic() {
        val fixture = installInlineImage {
            "![$readyAlt](/artifacts/$readyReference)\n\n" +
                "![Duplicate](<https://app.okou.ai/artifacts/$readyReference>)\n\n" +
                "![$deniedAlt](/artifacts/$deniedReference)"
        }
        val unavailable = unavailableImage(fixture.deniedAlt)
        awaitAny(unavailable)
        val ready = hasContentDescription(fixture.readyAlt)
        compose.onNode(unavailable).assert(!hasClickAction())
        compose.onNode(ready).performScrollTo()
        awaitAny(ready and noImageState)
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertEquals(
            setOf(fixture.readyReference, fixture.deniedReference),
            fixture.references.toSet(),
        )
        assertEquals(2, fixture.references.size)
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun removesAnInvalidatedFilenameFromAnOpenFindVisit() {
        val fixture = installInlineImage(earlier = true)
        awaitAny(loadedImage(fixture.readyAlt))
        val query = openFind(fixture.filename)
        awaitOne(hasFindMatchCount(1), 10_000)

        (app.realtimeService as TestRealtimeService).invalidate(
            ChatChanges(artifactThreads = setOf(CHAT_PERSONAL)),
        )
        awaitText("No matching messages")
        query.performTextReplacement(fixture.readyAlt)
        awaitOne(hasFindMatchCount(1), 10_000)
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h890dp")
    fun keepsLinkedImagesInsideTheirScrollableTableCell() {
        val fixture = installInlineImage {
            "| Evidence | Note | Source | Owner |\n| --- | --- | --- | --- |\n" +
                "| [![$readyAlt](/artifacts/$readyReference)]" +
                "(https://example.com/report) | Passed | Staging | Mei |"
        }
        val loaded = loadedImage(fixture.readyAlt)
        awaitAny(loaded)
        val horizontal = SemanticsProperties.HorizontalScrollAxisRange
        val grid =
            compose.onNode(SemanticsMatcher.keyIsDefined(horizontal) and hasAnyDescendant(loaded))
        assertTrue(grid.fetchSemanticsNode().config[horizontal].maxValue() > 0f)
        val frame = compose.onNode(loaded).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(144.dp, frame.width)
        assertEquals(130.dp, frame.height)
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun linkedImageOpensTheViewerAndRestoresKeyboardFocus() = compose.withKeyboardInput {
        val fixture = installInlineImage {
            "[![Open comparison](/artifacts/$readyReference)](/artifacts/$earlierReference)"
        }
        val link = hasContentDescription("Open comparison") and hasClickAction()
        awaitOne(link)
        compose.onNode(link).performClick()
        awaitOne(viewerImage("staging-baseline.png"))
        waitUntilMainIdle(8_000) { fixture.earlierReference in fixture.originals }
        assertEquals(listOf(fixture.earlierReference), fixture.originals.toList())
        back()
        awaitOne(link and isFocused())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1400dp-h1460dp")
    fun keepsAllVisibleTableImagesWhenTheResultCacheIsFull() {
        val names = List(25) { "cell-$it.png" }
        val table = buildString {
            appendLine("| A | B | C | D | E |")
            appendLine("| --- | --- | --- | --- | --- |")
            for (row in names.chunked(5)) {
                appendLine(
                    row.joinToString(" | ", "| ", " |") { name ->
                        "![Table cell $name](${app.fixture.server.url("/inline-thumbnail/$name")})"
                    },
                )
            }
        }
        val fixture = installInlineImage { table }
        val loaded = loadedImage("Table cell ", substring = true)
        compose.waitUntil(10_000) {
            compose.onAllNodes(loaded).fetchSemanticsNodes().size == names.size
        }
        assertEquals(names.sorted(), fixture.thumbnails.sorted())
    }

    private fun openFind(text: String) =
        openChatAction("Find messages").let {
            tag("conversation_find_query").apply { performTextReplacement(text) }
        }

    private fun awaitSmallThumbnail(source: String): InlineImageRequest {
        val smallRequest = InlineImageRequest(CHAT_PERSONAL, source, 80)
        val smallRead = compose.runOnIdle {
            compose.activity.lifecycleScope.launch {
                ready.chatArtifacts.inlineImages.observe(smallRequest).first { it?.bitmap != null }
            }
        }
        compose.waitUntil(8_000) { compose.runOnIdle { smallRead.isCompleted } }
        return smallRequest
    }

    private fun awaitOriginalRequest(fixture: InlineImageFixture) {
        compose.waitUntil("original image request", 8_000) {
            // The authorization response resumes on Android Main, outside the Compose clock.
            shadowOf(Looper.getMainLooper()).idle()
            fixture.originals.isNotEmpty()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h1000dp", application = ChatListApplication::class)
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
        interceptPath("/inline-original/updated-cover.png") {
            transferFailed.set(true)
            jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Try again"}}""")
                .setResponseCode(503)
        }
        openConversation()
        compose.waitUntil(8_000) { currentThumbnail(source) != null }
        val first = currentThumbnail(source)
        fixture.revisedImage = "updated-cover.png"
        resumeArtifactRoute()
        compose.waitUntil(8_000) {
            compose.runOnIdle {
                transferFailed.get() &&
                    ready.chatArtifacts.inlineImages.thumbnail(CHAT_PERSONAL, source) === first
            }
        }
        compose.onNode(loadedImage("Comparison")).assertIsDisplayed()
    }

    @Test
    fun temporaryCoverFailureKeepsTheOriginalActionAndRetiresAReplacedImage() {
        val (fixture, source) =
            installCover({ readyReference }, { "/artifacts/$earlierReference" }, open = false)
        val coverUnavailable = AtomicBoolean(true)
        interceptPath("/api/artifact-references/${fixture.earlierReference}") {
            if (coverUnavailable.get()) {
                jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Cover unavailable"}}""")
                    .setResponseCode(503)
            } else null
        }
        openConversation()
        val missing = noThumbnailImage("Comparison")
        awaitOne(missing)
        assertTrue(fixture.originals.isEmpty())

        coverUnavailable.set(false)
        resumeArtifactRoute()
        val rendered = loadedImage("Comparison")
        awaitOne(rendered)
        assertEquals(listOf(fixture.earlierReference), fixture.originals.toList())

        coverUnavailable.set(true)
        fixture.filename = "renamed-original.png"
        resumeArtifactRoute()
        val images = ready.chatArtifacts.inlineImages
        compose.waitUntil(8_000) {
            compose.runOnIdle { images.authorizedNames(CHAT_PERSONAL)[source] == fixture.filename }
        }
        compose.onNode(rendered).assertIsDisplayed()

        fixture.revisedImage = "edited-original.png"
        resumeArtifactRoute()
        awaitOne(missing)
        assertNull(currentThumbnail(source))
        compose.onNode(missing).performClick()
        awaitOne(viewerImage("Comparison"))
        assertEquals(
            listOf(fixture.earlierReference, "edited-original.png"),
            fixture.originals.toList(),
        )
    }

    @Test
    fun rechecksASeparateCoverAndKeepsTheOriginalActionAfterTheCoverIsRevoked() {
        val (fixture, source) = installCover({ earlierReference }, { "/artifacts/$readyReference" })
        compose.waitUntil(8_000) { currentThumbnail(source) != null }
        val first = currentThumbnail(source)
        assertEquals(listOf(fixture.readyReference), fixture.originals.toList())

        fixture.revisedImage = "updated-cover.png"
        resumeArtifactRoute()
        compose.waitUntil(8_000) { currentThumbnail(source)?.let { it !== first } == true }
        assertEquals(
            listOf(fixture.readyReference, "updated-cover.png"),
            fixture.originals.toList(),
        )

        fixture.readyReferenceDenied = true
        resumeArtifactRoute()
        val unavailableCover = noThumbnailImage("Comparison")
        awaitOne(unavailableCover)
        assertNull(currentThumbnail(source))
        compose.onNode(unavailableCover).performClick()
        awaitOne(viewerImage("Comparison"))
        assertTrue(fixture.earlierReference in fixture.originals)
    }

    @Test
    fun deniedCoverTransferLeavesTheSeparatelyAuthorizedOriginalAvailable() {
        val cover = "unavailable-cover.png"
        val (fixture, _) =
            installCover(
                { earlierReference },
                { "/inline-thumbnail/$cover" },
                configure = { deniedExternalFilename = cover },
            )
        val fallback = noThumbnailImage("Comparison")
        awaitOne(fallback)
        assertEquals(listOf(cover), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
        compose.onNode(fallback).performClick()
        awaitOne(viewerImage("Comparison"))
        assertTrue(fixture.earlierReference in fixture.originals)
    }
}
